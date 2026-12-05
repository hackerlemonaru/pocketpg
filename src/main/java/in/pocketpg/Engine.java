package in.pocketpg;

import android.content.Context;
import android.os.BatteryManager;
import android.os.Build;
import android.os.PowerManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;

/**
 * Owns the runtime: PostgreSQL under proot, the WebSocket gateway, the
 * management API, cloudflared and the backup scheduler.
 *
 * Nothing here promises immortality. It starts what it can, reports what
 * actually happened, and restarts a crashed child with bounded backoff while
 * the app process is alive. Android may still kill the process, the user may
 * force-stop it, and the battery or thermal governor may cut it off.
 */
final class Engine {
    interface Cb {
        void on(String stage, int pct, String detail);
    }

    static volatile Engine I;

    final Context app;
    final Store store;
    final Installer installer;
    final File root;
    final File prefix;
    final File pgdata;
    final File runDir;
    final File backupsDir;
    final File logsDir;
    final File stateDir;

    final int pgPort = 5432;
    final int gatewayPort = 8443;
    final int apiPort = 8444;

    private volatile Process pg;
    private volatile Process cf;
    WsGateway gateway;
    MgmtApi api;
    BackupEngine backups;
    Metrics metrics;

    /** What the running cluster was actually sized with, for the dashboard. */
    volatile long sharedBuffersMb;
    volatile int workMemMb;
    volatile int sizeStep;

    private volatile String lastError = "";
    private volatile String stage = "idle";
    private volatile long startedAt = 0;
    private volatile boolean tunnelReady = false;
    private volatile int crashCount = 0;
    private volatile long nextRestartAt = 0;
    /** When PostgreSQL first stopped accepting connections while still alive. */
    private volatile long notReadySince = 0;
    private Thread supervisor;
    private volatile boolean running = false;
    /** True while the serving stack is up; false after POST /v1/power {state:off}. */
    private volatile boolean powered = false;
    /** True only when the stack is deliberately off, so no probe process is spawned. */
    private volatile boolean sleeping = false;
    private volatile long poweredAt = 0;
    private volatile boolean stopping = false;

    Engine(Context ctx) {
        this.app = ctx.getApplicationContext();
        this.store = new Store(app);
        this.installer = new Installer(app);
        this.root = app.getFilesDir();
        this.prefix = new File(root, "usr");
        this.pgdata = new File(root, "pgdata");
        this.runDir = new File(root, "run");
        this.backupsDir = new File(root, "backups");
        this.logsDir = new File(root, "logs");
        this.stateDir = new File(root, "state");
        runDir.mkdirs();
        backupsDir.mkdirs();
        logsDir.mkdirs();
        stateDir.mkdirs();
        new File(root, "tmp").mkdirs();
        new File(prefix, "tmp").mkdirs();
        new File(prefix, "home").mkdirs();
        // The connector token and the owner token come from the build on a
        // fresh install, so the API and tunnel are reachable the moment the
        // stack starts. Existing secrets always win.
        Seed.apply(store);
    }

    static synchronized Engine get(Context ctx) {
        if (I == null) I = new Engine(ctx);
        return I;
    }

    // ------------------------------------------------------------------ access

    /**
     * Generates a secret only when none is stored.
     *
     * A stored secret that cannot be decrypted right now (the keystore is busy,
     * or the device is not unlocked yet) is NOT replaced: minting a new one
     * silently invalidates every client, every automation and — for the
     * database password — the cluster's own role. That is a real failure that
     * happened here once; now it is reported instead of papered over.
     */
    private String secretOrCreate(String name, String prefix, int bytes) {
        String v = store.getSecret(name);
        if (v != null && !v.isEmpty()) return v;
        if (store.hasSecret(name)) {
            lastError = "secret " + name + " is stored but unreadable right now; not replacing it";
            Logs.warn("store", lastError);
            return "";
        }
        String made = prefix + randomHex(bytes);
        store.putSecret(name, made);
        Logs.add("store", "generated " + name);
        return made;
    }

    String dbPassword() {
        return secretOrCreate("db.password", "", 16);
    }

    String roPassword() {
        return secretOrCreate("db.ro_password", "", 16);
    }

    String gatewayToken() {
        return secretOrCreate("gateway.token", "pggw_", 24);
    }

    String ownerToken() {
        return secretOrCreate("owner.token", "pgown_", 24);
    }

    static String randomHex(int bytes) {
        byte[] b = new byte[bytes];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    String tunnelToken() { return store.getSecret("cf.token"); }

    void setTunnelToken(String t) { store.putSecret("cf.token", t == null ? "" : t.trim()); }

    // ------------------------------------------------------------------- state

    /**
     * A readiness probe spawns a process, and the UI asks every few seconds, so
     * a very short cache keeps an idle screen from forking a probe per tick
     * without ever hiding a state change for long.
     */
    private volatile long upCheckedAt = 0;
    private volatile boolean upCached = false;
    private final Object upProbe = new Object();

    void invalidateUp() {
        upCheckedAt = 0;
    }

    /**
     * One probe, shared. pg_isready is a process spawn, so when the server is
     * down every dashboard poll used to spawn its own and wait out the whole
     * timeout: forty concurrent status reads became forty probes and the API
     * looked hung for 14 s. Now the first caller probes, the rest read the
     * fresh answer, and the timeout is short enough to stay responsive while
     * PostgreSQL is still recovering.
     */
    boolean postgresUp() {
        // Switched off means off: no probe process, no socket, no cost.
        if (sleeping) return false;
        File p = new File(prefix, "bin/pg_isready");
        if (!p.isFile()) return false;
        if (System.currentTimeMillis() - upCheckedAt < 1500) return upCached;
        synchronized (upProbe) {
            if (System.currentTimeMillis() - upCheckedAt < 1500) return upCached;
            Proc.Result r = Proc.run(Proc.args(p.getPath(), "-q", "-h", "127.0.0.1",
                    "-p", String.valueOf(pgPort)), Proc.env(prefix.getPath()), 4000);
            upCached = r.ok();
            upCheckedAt = System.currentTimeMillis();
            return upCached;
        }
    }

    boolean tunnelUp() { return tunnelReady && Proc.alive(cf); }

    boolean gatewayUp() { return gateway != null && gateway.running(); }

    boolean apiUp() { return api != null && api.running(); }

    String stage() { return stage; }

    String lastError() { return lastError; }

    long startedAt() { return startedAt; }

    boolean running() { return running; }

    // ------------------------------------------------------------------ install

    void install(Cb cb) {
        try {
            installer.install(new Installer.Progress() {
                @Override
                public void on(String s, int pct, String detail) {
                    stage = s;
                    cb.on(s, pct, detail);
                }
            });
        } catch (Exception e) {
            lastError = String.valueOf(e.getMessage());
            Logs.warn("install", lastError);
            throw new RuntimeException(e);
        }
    }

    // ------------------------------------------------------------------ cluster

    /** Creates the cluster once. Never re-initialises an existing one. */
    void ensureCluster() throws Exception {
        String major = DownloadManifest.POSTGRES_MAJOR;
        File versionFile = new File(pgdata, "PG_VERSION");
        // pg_control is written last by initdb and by every clean start, so a
        // directory with PG_VERSION but no pg_control is a half-built cluster.
        // Treating it as usable is what makes PostgreSQL exit at boot with
        // "could not find the database system".
        File controlFile = new File(pgdata, "global/pg_control");
        if (versionFile.isFile() && controlFile.isFile()) {
            String have = Proc.readText(versionFile, 64).trim();
            if (!have.isEmpty() && !have.equals(major)) {
                throw new IllegalStateException(
                        "The existing cluster is PostgreSQL " + have + " but this build ships "
                                + major + ". Refusing to touch it. Back it up with the old build, "
                                + "then restore into a fresh cluster.");
            }
            Logs.add("cluster", "existing cluster PG " + have + " kept as-is (shmHome=" + shmHome().getPath() + ")");
            applySettings();
            // Roles are (re)applied once the server accepts connections, not
            // here: this runs before the postmaster starts.
            return;
        }
        // Our own scratch directory lives in pgdata once the cluster runs;
        // initdb needs an empty target, and its contents are disposable.
        File scratch = new File(pgdata, "ashv");
        if (scratch.isDirectory()) {
            cleanDir(scratch);
            scratch.delete();
        }
        String[] entries = pgdata.list();
        if (entries != null && entries.length > 0) {
            // An interrupted initdb leaves a partial directory behind. It is
            // moved aside, never deleted and never initialised over, so
            // nothing is lost if it turns out to matter.
            File aside = new File(root, "pgdata.incomplete-" + System.currentTimeMillis());
            if (pgdata.renameTo(aside)) {
                Logs.warn("cluster", "moved incomplete pgdata to " + aside.getName()
                        + "; will initialise a fresh cluster");
            } else {
                throw new IllegalStateException("pgdata holds no usable cluster and could not be moved aside");
            }
        }
        prepareNative();
        Logs.add("cluster", "initdb (PostgreSQL " + major + ")");
        File pwFile = new File(runDir, ".initpw");
        try (FileOutputStream out = new FileOutputStream(pwFile)) {
            out.write(dbPassword().getBytes("UTF-8"));
        }
        List<String> cmd = new ArrayList<>();
        cmd.add(prefix.getPath() + "/bin/initdb");
        cmd.add("-D"); cmd.add(pgdata.getPath());
        cmd.add("-U"); cmd.add("postgres");
        cmd.add("--pwfile=" + pwFile.getPath());
        cmd.add("--auth-local=scram-sha-256");
        cmd.add("--auth-host=scram-sha-256");
        cmd.add("-E"); cmd.add("UTF8");
        cmd.add("--locale=C.UTF-8");
        // --no-sync is initdb's own supported shortcut for a bulk write; the
        // cluster is single-use until it finishes and a partial one is moved
        // aside below, never opened.
        cmd.add("--no-sync");
        // Streamed to a log rather than buffered: initdb runs for minutes on a
        // phone, and if it fails we want the last lines, not a blank timeout.
        File log = new File(logsDir, "initdb.log");
        Proc.rotate(log, 2L * 1024 * 1024);
        // initdb's own probes create System V segments; they resolve their
        // handles against this working directory (see Installer.patchShmem).
        Process p = Proc.spawn(cmd, Proc.env(prefix.getPath()), log, shmHome());
        boolean finished = false;
        long until = System.currentTimeMillis() + 600000L;
        long startAt = System.currentTimeMillis();
        long nextNudge = startAt + 20000L;
        while (System.currentTimeMillis() < until) {
            if (!Proc.alive(p)) {
                finished = true;
                break;
            }
            // A stuck initdb prints nothing, so describe the process tree while
            // it is stuck. This is what turns "it hangs" into a cause.
            if (System.currentTimeMillis() >= nextNudge) {
                nextNudge = System.currentTimeMillis() + 30000L;
                Logs.warn("cluster", "initdb still running: " + describe(p)
                        + " | log tail: " + lastLine(new File(logsDir, "initdb.log")));
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                break;
            }
        }
        pwFile.delete();
        int code = -1;
        try {
            if (finished) code = p.exitValue();
            else p.destroyForcibly();
        } catch (Exception ignored) {
        }
        if (!finished) {
            throw new IOException("initdb did not finish within 10 minutes. Last output:\n"
                    + Proc.readText(log, 2000));
        }
        if (code != 0 || !new File(pgdata, "PG_VERSION").isFile()) {
            throw new IOException("initdb failed (exit " + code + "):\n"
                    + Proc.readText(log, 2000));
        }
        applySettings();
        writeRecoveryHint();
    }

    /**
     * Durability first: fsync, full_page_writes and synchronous_commit stay on.
     * Only sizing and listen addresses are tuned, and every size is derived
     * from the phone's real RAM, so the same build behaves on a 4 GB budget
     * phone and on a spare flagship.
     */
    private void applySettings() throws IOException {
        File conf = new File(pgdata, "postgresql.auto.conf");
        long ramMb = totalRamMb();
        long availMb = Metrics.availableRamMb();
        int cores = Math.max(2, Runtime.getRuntime().availableProcessors());
        int maxConn = maxConnections();
        int step = Math.max(0, Math.min(2, store.getInt("pg.sizeStep", 0)));
        sizeStep = step;
        // Sizing, from the current PostgreSQL guidance and then measured here:
        // 35% of RAM is the useful ceiling for shared_buffers (the rest of the
        // caching is the OS page cache, which also serves every backend's
        // private memory), but never more than 85% of what is free right now, so
        // starting the server cannot itself push the phone into the low-memory
        // killer. If a start cannot allocate it, the ladder in start() halves it
        // and tries again, rather than leaving the phone with no database.
        long wantShared = (long) (ramMb * 0.35);
        long freeCap = (long) (Math.max(1024, availMb) * 0.85);
        long sharedMb = Math.max(256, Math.min(wantShared, freeCap) >> step);
        sharedBuffersMb = sharedMb;
        // Planner hint only: what is plausibly cached, shared plus page cache.
        long cacheMb = Math.max(512, (long) (ramMb * 0.60));
        // Sorts and hashes: the documented ceiling of (RAM - shared_buffers) /
        // (connections * 3), so a burst of heavy queries cannot add up to an OOM.
        long workMb = Math.max(4, Math.min(64,
                ((long) (ramMb * 0.9) - sharedMb) / Math.max(60, maxConn * 3L)));
        workMemMb = (int) workMb;
        long maintMb = Math.max(64, Math.min(1024, (long) (ramMb * 0.08)));
        long walBuf = Math.min(64, Math.max(16, sharedMb / 32));
        boolean zstd = step == 0 && store.getBool("pg.zstd", false);
        boolean fast = store.getBool("pg.fastCommit", false);
        String desired = "# PocketPG managed settings\n"
                + "listen_addresses = '127.0.0.1'\n"
                + "port = " + pgPort + "\n"
                + "unix_socket_directories = '" + runDir.getPath() + "'\n"
                + "max_connections = " + maxConn + "\n"
                + "superuser_reserved_connections = 3\n"
                + "shared_buffers = " + sharedMb + "MB\n"
                + "effective_cache_size = " + cacheMb + "MB\n"
                + "work_mem = " + workMb + "MB\n"
                + "maintenance_work_mem = " + maintMb + "MB\n"
                + "wal_buffers = " + walBuf + "MB\n"
                + "min_wal_size = 512MB\n"
                + "max_wal_size = 8GB\n"
                + "wal_compression = " + (zstd ? "zstd" : "on") + "\n"
                + "io_workers = " + Math.max(3, Math.min(8, cores / 2 + 1)) + "\n"
                + "dynamic_shared_memory_type = mmap\n"
                + "fsync = on\n"
                + "full_page_writes = on\n"
                // Off trades up to one wal_writer_delay of committed work for
                // throughput; it is opt-in and never the default.
                + "synchronous_commit = " + (fast ? "off" : "on") + "\n"
                + "wal_level = replica\n"
                + "checkpoint_timeout = 15min\n"
                + "checkpoint_completion_target = 0.9\n"
                + "backend_flush_after = 1MB\n"
                + "checkpoint_flush_after = 2MB\n"
                + "random_page_cost = 1.1\n"
                + "effective_io_concurrency = 200\n"
                + "jit = off\n"
                + "max_worker_processes = " + Math.min(32, cores * 2 + 4) + "\n"
                + "max_parallel_workers = " + Math.min(16, cores * 2) + "\n"
                + "max_parallel_workers_per_gather = 4\n"
                + "max_parallel_maintenance_workers = 4\n"
                + "shared_preload_libraries = 'pg_stat_statements'\n"
                + "pg_stat_statements.max = 5000\n"
                + "pg_stat_statements.track = top\n"
                + "track_io_timing = on\n"
                + "autovacuum_max_workers = 4\n"
                + "autovacuum_naptime = 15s\n"
                + "autovacuum_vacuum_cost_limit = 2000\n"
                + "default_statistics_target = 200\n"
                + "track_activity_query_size = 2048\n"
                + "huge_pages = off\n"
                + "autovacuum = on\n"
                + "autovacuum_vacuum_scale_factor = 0.05\n"
                + "autovacuum_analyze_scale_factor = 0.02\n"
                + "tcp_keepalives_idle = 60\n"
                + "tcp_keepalives_interval = 15\n"
                + "tcp_keepalives_count = 4\n"
                + "idle_in_transaction_session_timeout = '10min'\n"
                + "idle_session_timeout = 0\n"
                + "statement_timeout = 0\n"
                + "log_min_messages = warning\n"
                + "log_min_duration_statement = 2000\n"
                + "log_destination = 'stderr'\n"
                + "log_lock_waits = on\n"
                + "deadlock_timeout = 2s\n"
                + "password_encryption = 'scram-sha-256'\n"
                + "timezone = 'Asia/Kolkata'\n"
                + "lc_messages = 'C.UTF-8'\n";
        String current = conf.isFile() ? Proc.readText(conf, 16384) : "";
        String managed = current.replaceAll("(?s)# PocketPG managed settings.*", "");
        try (FileOutputStream out = new FileOutputStream(conf)) {
            out.write((managed + desired).getBytes("UTF-8"));
            out.getFD().sync();
        }
    }

    /** Total RAM in MB, read straight from the kernel. */
    static long totalRamMb() {
        String m = Proc.readText(new File("/proc/meminfo"), 4096);
        int i = m.indexOf("MemTotal:");
        if (i < 0) return 2048;
        java.util.regex.Matcher mt = java.util.regex.Pattern
                .compile("MemTotal:\\s+(\\d+)").matcher(m.substring(i));
        if (!mt.find()) return 2048;
        try {
            return Long.parseLong(mt.group(1)) / 1024;
        } catch (Exception e) {
            return 2048;
        }
    }

    /**
     * Working directory for System V segment handles created by initdb.
     * libandroid-shmem makes its symlink relative to the cwd after the shim
     * patch, so this directory must exist and contain "ashv/shm".
     */
    File shmHome() {
        File base = new File(root, "shm");
        new File(base, "ashv/shm").mkdirs();
        return base;
    }

    /** Creates every scratch directory the native runtime assumes. */
    void prepareNative() {
        shmHome();
        // Deliberately not inside pgdata: initdb refuses a non-empty target.
        // The postmaster's own scratch is created in startPostgres, after the
        // cluster exists.
        new File(prefix, "tmp/ashv/shm").mkdirs();
        new File(prefix, "home").mkdirs();
        new File(root, "tmp").mkdirs();
        runDir.mkdirs();
    }

    static void cleanDir(File dir) {
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            if (k.isDirectory()) cleanDir(k);
            k.delete();
        }
    }

    private void writeRecoveryHint() {
        store.put("cluster.created", String.valueOf(System.currentTimeMillis()));
        store.put("cluster.major", DownloadManifest.POSTGRES_MAJOR);
    }

    /** A least-privilege role for read-only agent work. */
    void ensureRoles() {
        String sql = "DO $$ BEGIN "
                + "IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname='pocketpg_ro') THEN "
                + "CREATE ROLE pocketpg_ro LOGIN PASSWORD '" + roPassword() + "'; "
                + "END IF; END $$;";
        psqlAsOwner(sql);
        // The role may pre-date this install, or have been created while the
        // keystore was still empty, which leaves a password that no longer
        // matches the stored one. Setting it on every start makes the pair
        // self-healing instead of leaving read-only access broken for good.
        Proc.Result reset = psqlAsOwner("ALTER ROLE pocketpg_ro WITH LOGIN PASSWORD '"
                + roPassword() + "';");
        if (!reset.ok()) {
            Logs.warn("cluster", "could not set the read-only role password: " + reset.tail(2).trim());
        }
        // Applies to every database, including ones created later (which also
        // get their own grant at creation time).
        psqlAsOwner("DO $$ DECLARE d record; BEGIN "
                + "FOR d IN SELECT datname FROM pg_database WHERE NOT datistemplate LOOP "
                + "EXECUTE 'GRANT CONNECT ON DATABASE \"' || d.datname || '\" TO pocketpg_ro'; "
                + "END LOOP; END $$;");
        // Grants inside every database, not just the maintenance one: the
        // read-only role is also what an agent's bounded SELECT runs as, and a
        // table created after the role existed is not covered by a single
        // grant in postgres.
        java.util.List<String> dbs = new ArrayList<>();
        dbs.add("postgres");
        JSONArray list = databases();
        for (int i = 0; i < list.length(); i++) {
            JSONObject d = list.optJSONObject(i);
            if (d == null) continue;
            String name = d.optString("name");
            if (!name.isEmpty() && !dbs.contains(name)) dbs.add(name);
        }
        for (String db : dbs) {
            psqlAsOwner(db, "GRANT USAGE ON SCHEMA public TO pocketpg_ro;"
                    + "GRANT SELECT ON ALL TABLES IN SCHEMA public TO pocketpg_ro;"
                    + "ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT SELECT ON TABLES TO pocketpg_ro;");
        }
    }

    Proc.Result psqlAsOwner(String sql) {
        return psqlAsOwner("postgres", sql);
    }

    Proc.Result psqlAsOwner(String db, String sql) {
        List<String> cmd = Proc.args(prefix.getPath() + "/bin/psql",
                "-X", "-w", "-v", "ON_ERROR_STOP=1",
                "-h", "127.0.0.1", "-p", String.valueOf(pgPort),
                "-U", "postgres", "-d", db, "-Atc", sql);
        return Proc.run(cmd, psqlEnv(dbPassword()), 60000);
    }

    java.util.Map<String, String> psqlEnv(String password) {
        java.util.Map<String, String> env = Proc.env(prefix.getPath());
        env.put("PGPASSWORD", password);
        env.put("PGCONNECT_TIMEOUT", "10");
        return env;
    }

    // ------------------------------------------------------------------- start

    synchronized void start(Cb cb) throws Exception {
        if (running) {
            cb.on("Already running", 100, "");
            return;
        }
        stopping = false;
        sleeping = false;
        lastError = "";
        if (!installer.installed()) {
            install(cb);
        }
        if (Installer.abi() == null) {
            throw new IllegalStateException("Unsupported ABI " + String.join(",", Build.SUPPORTED_ABIS));
        }
        prepareNative();
        probeZstd();
        stage = "cluster";
        cb.on("Preparing cluster", 64, "");
        ensureCluster();

        // The owner may have switched the stack off before the phone rebooted.
        // Honour that: bring up only the API and the tunnel, which is what can
        // switch the rest back on. A reboot must not quietly undo the saving.
        if (!store.getBool("policy.powerOn", true)) {
            running = true;
            powered = false;
            sleeping = true;
            poweredAt = System.currentTimeMillis();
            stage = "api";
            cb.on("Starting management API", 80, "");
            api = new MgmtApi(this);
            api.start();
            startTunnel();
            startSupervisor();
            stage = "asleep";
            Logs.add("power", "started asleep: the stack was off when the app last ran");
            cb.on("Asleep", 100, "");
            return;
        }

        stage = "postgres";
        // Start, and if the server refuses to come up (most often because the
        // requested shared memory could not be allocated on this device), halve
        // the sizing and try again. A phone with a slightly smaller cache is far
        // better than a phone with no database.
        String startFailure = "";
        for (int attempt = 0; ; attempt++) {
            cb.on("Starting PostgreSQL", 70, "memory step " + store.getInt("pg.sizeStep", 0));
            try {
                startPostgres();
                if (waitForPostgres(90000)) break;
                startFailure = "it never accepted connections";
            } catch (Exception e) {
                startFailure = String.valueOf(e.getMessage());
            }
            String tail = Logs.redact(Proc.readText(new File(logsDir, "postgres.log"), 2048));
            stopPostgres();
            // Only a memory failure is worth retrying smaller: any other cause
            // (a mistyped setting, a corrupt file) fails identically every time.
            boolean memory = tail.contains("shared memory") || tail.contains("Cannot allocate memory")
                    || tail.contains("out of memory") || tail.contains("ENOMEM");
            if (!memory || attempt >= 2) {
                throw new IOException("PostgreSQL did not start (" + startFailure + "). Last log:\n" + tail);
            }
            int step = Math.min(2, store.getInt("pg.sizeStep", 0) + 1);
            store.putInt("pg.sizeStep", step);
            Logs.warn("pg", "start failed at step " + (step - 1) + " (" + startFailure
                    + "); retrying with memory step " + step);
            applySettings();
        }
        // The memory hint is per start: the next start tries the full size again,
        // so a phone that was short of memory once does not stay downsized for
        // good.
        store.putInt("pg.sizeStep", 0);
        // Now that the server answers, the least-privilege role can be created
        // or repaired. Doing this before the start used to fail every time with
        // "Connection refused", leaving read-only access broken.
        ensureRoles();
        running = true;
        powered = true;
        poweredAt = System.currentTimeMillis();
        startedAt = poweredAt;
        crashCount = 0;

        stage = "gateway";
        cb.on("Starting gateway", 82, "");
        gateway = new WsGateway(this);
        gateway.start();

        stage = "api";
        cb.on("Starting management API", 88, "");
        api = new MgmtApi(this);
        api.start();

        backups = new BackupEngine(this);
        backups.startScheduler();

        metrics = new Metrics(this);
        metrics.start();

        stage = "tunnel";
        cb.on("Connecting Cloudflare tunnel", 92, "");
        startTunnel();

        startSupervisor();
        stage = "running";
        cb.on("Running", 100, "");
    }

    /**
     * A killed postmaster leaves postmaster.pid behind, and PostgreSQL refuses
     * to start while that pid still answers kill(pid, 0) — which a zombie child
     * still does until the JVM reaps it. Left alone, the cluster can never start
     * again: exactly what happened after a SIGKILL during a stress test. A pid
     * that is gone, or that is a zombie, is stale, so the file is removed.
     */
    private static boolean alive(long pid) {
        if (pid <= 0) return false;
        File proc = new File("/proc/" + pid);
        if (!proc.isDirectory()) return false;
        String stat = Proc.readText(new File(proc, "stat"), 512);
        int close = stat.lastIndexOf(')');
        String state = close > 0 && stat.length() > close + 2
                ? stat.substring(close + 2, close + 3) : "";
        return !"Z".equals(state);
    }

    /**
     * Takes the data directory back from a previous postmaster.
     *
     * It is only called when the server is not accepting connections, so a
     * process that still holds postmaster.pid is either gone or wedged. A
     * wedged one must be killed: leaving it in place (the old behaviour) gave a
     * cluster that could never start again, because PostgreSQL refuses a
     * data directory whose pid still answers. A pid is only killed when it is
     * really our postmaster, never an unrelated process that reused the number.
     */
    private void reapOldPostmaster() {
        File pidFile = new File(pgdata, "postmaster.pid");
        if (!pidFile.isFile()) return;
        String text = Proc.readText(pidFile, 256).trim();
        long pid = -1;
        try {
            pid = Long.parseLong(text.split("\n")[0].trim());
        } catch (Exception ignored) {
        }
        if (alive(pid)) {
            String comm = Proc.readText(new File("/proc/" + pid + "/comm"), 64).trim();
            if (!"postgres".equals(comm)) {
                Logs.warn("pg", "postmaster.pid names pid " + pid + " (" + comm
                        + "), which is not a postmaster; not killing it");
                return;
            }
            Logs.warn("pg", "postmaster " + pid + " is alive but not accepting; killing it");
            try {
                android.system.Os.kill((int) pid, android.system.OsConstants.SIGKILL);
            } catch (Exception e) {
                Logs.warn("pg", "could not kill pid " + pid + ": " + e);
            }
            for (int i = 0; i < 50 && alive(pid); i++) {
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }
        if (pidFile.delete()) {
            Logs.warn("pg", "removed stale postmaster.pid (pid " + pid + ")");
        }
    }

    /**
     * Removes the shared-memory handles left by a killed postmaster.
     *
     * These are files, so they outlive the process. A leftover handle makes the
     * next postmaster attach the old segment (and report it "still in use"), or
     * allocate a second copy of shared_buffers: on a 12 GB phone that is how a
     * restart loop takes the device down with it.
     */
    private void cleanSegments() {
        cleanDir(shmHome());
        cleanDir(new File(prefix, "tmp/ashv/shm"));
        cleanDir(new File(pgdata, "ashv/shm"));
        cleanDir(new File(root, "tmp/ashv/shm"));
        for (File dir : new File[]{pgdata, new File(root, "shm")}) {
            File[] keys = dir.listFiles();
            if (keys == null) continue;
            for (File k : keys) {
                if (k.getName().startsWith("shm_ashv_key_")) k.delete();
            }
        }
    }

    void startPostgres() throws IOException {
        if (postgresUp()) {
            Logs.add("pg", "already accepting connections");
            return;
        }
        reapOldPostmaster();
        prepareNative();
        // Segment handles from a killed postmaster are files that outlive it;
        // the postmaster is not running here by construction, so they go.
        cleanSegments();
        File log = new File(logsDir, "postgres.log");
        // A fresh log per start: the tail then belongs to this attempt, which is
        // the only thing useful when a start fails.
        log.delete();
        Logs.add("pg", "starting with PG_VERSION="
                + Proc.readText(new File(pgdata, "PG_VERSION"), 16).trim()
                + " step=" + sizeStep + " shared=" + sharedBuffersMb + "MB");
        List<String> cmd = Proc.args(prefix.getPath() + "/bin/postgres",
                "-D", pgdata.getPath(),
                "-k", runDir.getPath(),
                "-h", "127.0.0.1",
                "-p", String.valueOf(pgPort));
        pg = Proc.spawn(cmd, Proc.env(prefix.getPath()), log, pgdata);
        invalidateUp();
        Logs.add("pg", "spawned pid=" + pid(pg) + " (native)");
    }

    /**
     * Describes a child process from /proc: where it is, what state it is in,
     * and what each thread is waiting on. Used while initdb is slow, because a
     * hung child produces no output of its own.
     */
    static String describe(Process p) {
        long pid = pid(p);
        if (pid <= 0) return "pid unknown";
        StringBuilder sb = new StringBuilder();
        describeInto(sb, pid, 0);
        return sb.toString();
    }

    /** Adds this process and up to two levels of children to the description. */
    private static void describeInto(StringBuilder sb, long pid, int depth) {
        if (depth > 0) sb.append(" <- ");
        sb.append(describeOne(pid));
        if (depth >= 2) return;
        // /proc/<pid>/task/<tid>/children is not present on every Android
        // kernel, so the child list comes from the ppid field instead.
        for (long kid : childrenOf(pid)) describeInto(sb, kid, depth + 1);
    }

    private static java.util.List<Long> childrenOf(long parent) {
        java.util.List<Long> out = new java.util.ArrayList<>();
        File proc = new File("/proc");
        String[] names = proc.list();
        if (names == null) return out;
        for (String n : names) {
            if (n.isEmpty() || n.charAt(0) < '0' || n.charAt(0) > '9') continue;
            String stat = Proc.readText(new File(proc, n + "/stat"), 4096).trim();
            int close = stat.lastIndexOf(')');
            if (close < 0) continue;
            String[] f = stat.substring(close + 2).split(" ");
            if (f.length > 1 && f[1].equals(String.valueOf(parent))) {
                try {
                    out.add(Long.parseLong(n));
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return out;
    }

    private static String describeOne(long pid) {
        StringBuilder sb = new StringBuilder("pid " + pid);
        try {
            sb.append(" cwd=").append(java.nio.file.Files.readSymbolicLink(
                    java.nio.file.Paths.get("/proc/" + pid + "/cwd")));
        } catch (Exception e) {
            sb.append(" cwd=?");
        }
        String stat = Proc.readText(new File("/proc/" + pid + "/stat"), 8192).trim();
        int close = stat.lastIndexOf(')');
        String[] f = close > 0 ? stat.substring(close + 2).split(" ") : new String[0];
        if (f.length > 13) {
            sb.append(" state=").append(f[0]);
            sb.append(" cpuTicks=").append(Long.parseLong(f[11]) + Long.parseLong(f[12]));
        }
        File tasks = new File("/proc/" + pid + "/task");
        String[] tids = tasks.list();
        sb.append(" threads=").append(tids == null ? 0 : tids.length);
        if (tids != null) {
            for (String tid : tids) {
                String comm = Proc.readText(new File(tasks, tid + "/comm"), 64).trim();
                String wchan = Proc.readText(new File(tasks, tid + "/wchan"), 128).trim();
                String tstat = Proc.readText(new File(tasks, tid + "/stat"), 8192).trim();
                int c2 = tstat.lastIndexOf(')');
                String[] g = c2 > 0 ? tstat.substring(c2 + 2).split(" ") : new String[0];
                String st = g.length > 0 ? g[0] : "?";
                String cpu = "";
                if (g.length > 12) {
                    try {
                        cpu = " cpu=" + (Long.parseLong(g[11]) + Long.parseLong(g[12]));
                    } catch (NumberFormatException ignored) {
                    }
                }
                sb.append(" | tid ").append(tid).append(' ').append(comm)
                        .append(' ').append(st).append(cpu)
                        .append(" wchan=").append(wchan.isEmpty() ? "-" : wchan);
            }
        }
        return sb.toString();
    }

    static String lastLine(File f) {
        String s = Proc.readText(f, 16384);
        String[] lines = s.split("\n");
        for (int i = lines.length - 1; i >= 0; i--) {
            if (!lines[i].trim().isEmpty()) return lines[i].trim();
        }
        return "(empty)";
    }

    static long pid(Process p) {
        try {
            java.lang.reflect.Field f = p.getClass().getDeclaredField("pid");
            f.setAccessible(true);
            return f.getInt(p);
        } catch (Exception e) {
            return -1;
        }
    }

    boolean waitForPostgres(long timeoutMs) {
        long until = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < until) {
            if (postgresUp()) return true;
            if (pg != null && !Proc.alive(pg) && !postgresUp()) {
                // One crash during boot is often a stale socket; give it a chance.
                if (crashCount == 0) {
                    crashCount++;
                    try {
                        startPostgres();
                    } catch (IOException ignored) {
                    }
                } else {
                    return false;
                }
            }
            try {
                Thread.sleep(700);
            } catch (InterruptedException e) {
                return false;
            }
        }
        return postgresUp();
    }

    void startTunnel() {
        String token = tunnelToken();
        if (token == null || token.isEmpty()) {
            Logs.add("tunnel", "no connector token configured; tunnel stays down");
            tunnelReady = false;
            return;
        }
        File cfBin = new File(root, "bin/cloudflared");
        if (!cfBin.isFile()) {
            Logs.warn("tunnel", "cloudflared binary missing");
            return;
        }
        File log = new File(logsDir, "cloudflared.log");
        try {
            // cloudflared is a Go program: it wants a writable HOME and TMPDIR,
            // and the app's own directory is the only place it is allowed to
            // write. Without them it exits immediately with no output.
            File home = new File(root, "cfhome");
            File tmp = new File(root, "tmp");
            home.mkdirs();
            tmp.mkdirs();
            java.util.Map<String, String> env = Proc.env(prefix.getPath());
            env.put("HOME", home.getPath());
            env.put("TMPDIR", tmp.getPath());
            env.put("TMP", tmp.getPath());
            List<String> cmd = Proc.args(cfBin.getPath(), "tunnel");
            List<String> edges = Cloudflare.edgeAddresses();
            for (String edge : edges) {
                cmd.add("--edge");
                cmd.add(edge);
            }
            cmd.add("--edge-ip-version");
            cmd.add("4");
            cmd.add("--no-autoupdate");
            cmd.add("run");
            cmd.add("--token");
            cmd.add(token);
            cf = Proc.spawn(cmd, env, log);
            Logs.add("tunnel", "edge addresses: " + edges.size()
                    + (edges.isEmpty() ? " (none resolved)" : " (DoH)"));
            Logs.add("tunnel", "connector started pid=" + pid(cf));
            tunnelReady = true;
            final Process proc = cf;
            Thread watch = new Thread(() -> {
                try {
                    int code = proc.waitFor();
                    String tail = Proc.tailText(log, 1200).trim().replace('\n', ' ');
                    if (tail.length() > 500) tail = tail.substring(tail.length() - 500);
                    Logs.warn("tunnel", "connector exited code=" + code
                            + (tail.isEmpty() ? " (no output)" : " | " + tail));
                } catch (InterruptedException ignored) {
                }
            }, "pocketpg-cf-watch");
            watch.setDaemon(true);
            watch.start();
        } catch (IOException e) {
            lastError = "cloudflared: " + e.getMessage();
            Logs.warn("tunnel", lastError);
            tunnelReady = false;
        }
    }

    /** Reconnects the connector without touching PostgreSQL, the gateway or the API. */
    void restartTunnel() {
        Proc.stop(cf, 5000);
        cf = null;
        tunnelReady = false;
        startTunnel();
    }

    // -------------------------------------------------------------------- power

    /**
     * The power switch.
     *
     * Off stops the things that actually cost a phone something: PostgreSQL
     * (which reserves shared_buffers, gigabytes of address space it keeps warm),
     * the client gateway, the metrics sampler's psql every 2.5 s and the backup
     * scheduler. The management API and its tunnel keep running, because they
     * are the only way to switch the stack back on from outside: a switch that
     * turned off its own remote control would be a trap.
     *
     * Data is not touched. Every start goes through the same crash recovery a
     * real power cut would, and the WAL makes that safe.
     */
    synchronized JSONObject powerOff(boolean stopTunnelToo) {
        JSONObject o = new JSONObject();
        try {
            if (!running) {
                o.put("ok", false);
                o.put("error", "the engine is not running");
                return o;
            }
            if (!powered) {
                o.put("ok", true);
                o.put("state", "off");
                o.put("note", "already off");
                return o;
            }
            powered = false;
            sleeping = true;
            poweredAt = System.currentTimeMillis();
            stage = "asleep";
            store.putBool("policy.powerOn", false);
            if (gateway != null) {
                gateway.stop();
                gateway = null;
            }
            if (metrics != null) {
                metrics.stop();
                metrics = null;
            }
            if (backups != null) backups.stopScheduler();
            stopPostgres();
            if (stopTunnelToo) stopTunnel();
            Logs.add("power", "serving stack stopped: PostgreSQL, gateway, metrics and backups off"
                    + (stopTunnelToo ? " (tunnel too: wake only from the app)" : "; API and tunnel stay up"));
            o.put("ok", true);
            o.put("state", "off");
            o.put("stage", stage);
            o.put("api", apiUp());
            o.put("tunnel", Proc.alive(cf));
            o.put("note", stopTunnelToo
                    ? "the tunnel is stopped too, so wake it from the app: there is no remote path left"
                    : "the API and tunnel stay up so this can be reversed with POST /v1/power {\"state\":\"on\"}");
            return o;
        } catch (Exception e) {
            lastError = "power off: " + e;
            Logs.warn("power", lastError);
            try {
                o.put("ok", false);
                o.put("error", lastError);
            } catch (Exception ignored) {
            }
            return o;
        }
    }

    /** Starts the stack again after {@link #powerOff}. */
    synchronized JSONObject powerOn() {
        JSONObject o = new JSONObject();
        long t0 = System.currentTimeMillis();
        try {
            if (!running) {
                o.put("ok", false);
                o.put("error", "the engine is not running; start it from the app");
                return o;
            }
            if (powered) {
                o.put("ok", true);
                o.put("state", "on");
                o.put("note", "already on");
                return o;
            }
            // The probe must ask the real server from here on.
            sleeping = false;
            stage = "postgres";
            startPostgres();
            if (!waitForPostgres(90000)) {
                throw new IOException("PostgreSQL did not accept connections: "
                        + Logs.redact(Proc.readText(new File(logsDir, "postgres.log"), 800)).trim());
            }
            ensureRoles();
            powered = true;
            poweredAt = System.currentTimeMillis();
            startedAt = poweredAt;
            store.putBool("policy.powerOn", true);
            crashCount = 0;
            notReadySince = 0;
            if (gateway == null) {
                gateway = new WsGateway(this);
                gateway.start();
            }
            if (metrics == null) {
                metrics = new Metrics(this);
                metrics.start();
            }
            if (backups == null) backups = new BackupEngine(this);
            backups.startScheduler();
            startTunnel();
            stage = "running";
            lastError = "";
            Logs.add("power", "serving stack started in "
                    + (System.currentTimeMillis() - t0) + " ms");
            o.put("ok", true);
            o.put("state", "on");
            o.put("stage", stage);
            o.put("tookMs", System.currentTimeMillis() - t0);
            return o;
        } catch (Exception e) {
            powered = false;
            stage = "asleep";
            lastError = "power on: " + e.getMessage();
            Logs.warn("power", lastError);
            try {
                o.put("ok", false);
                o.put("error", lastError);
                o.put("stage", stage);
            } catch (Exception ignored) {
            }
            return o;
        }
    }

    boolean powered() { return powered; }

    long poweredAt() { return poweredAt; }

    private void stopTunnel() {
        Proc.stop(cf, 5000);
        cf = null;
        tunnelReady = false;
    }

    // --------------------------------------------------------------- supervisor

    private void startSupervisor() {
        if (supervisor != null && supervisor.isAlive()) return;
        supervisor = new Thread(() -> {
            while (running && !stopping) {
                try {
                    Thread.sleep(5000);
                } catch (InterruptedException e) {
                    return;
                }
                if (stopping) return;
                if (sleeping) continue;
                boolean up = postgresUp();
                // Alive but never accepts: PostgreSQL can sit in its
                // "reinitializing" state for good after a child was killed,
                // holding the data directory without serving a connection. A
                // dead process is handled below; this is the wedged case, and
                // only a real restart clears it. Two minutes is far longer than
                // any legitimate crash recovery on a phone-sized cluster.
                if (!up) {
                    if (notReadySince == 0) {
                        notReadySince = System.currentTimeMillis();
                    } else if (pg != null && Proc.alive(pg)
                            && System.currentTimeMillis() - notReadySince > 120000) {
                        lastError = "PostgreSQL stopped accepting connections; forcing a restart";
                        Logs.warn("pg", lastError);
                        stopPostgres();
                        try {
                            startPostgres();
                        } catch (IOException e) {
                            Logs.warn("pg", "restart after a wedged postmaster failed: " + e.getMessage());
                        }
                        notReadySince = System.currentTimeMillis();
                    }
                } else {
                    notReadySince = 0;
                }
                if (!up && pg != null && !Proc.alive(pg)) {
                    long now = System.currentTimeMillis();
                    if (now >= nextRestartAt) {
                        crashCount++;
                        long backoff = Math.min(60000L, 2000L * (1L << Math.min(5, crashCount)));
                        nextRestartAt = now + backoff;
                        lastError = "PostgreSQL exited (crash " + crashCount + "); restarting in "
                                + (backoff / 1000) + "s";
                        Logs.warn("pg", lastError);
                        try {
                            startPostgres();
                        } catch (IOException e) {
                            Logs.warn("pg", "restart failed: " + e.getMessage());
                        }
                    }
                } else if (up) {
                    crashCount = 0;
                    nextRestartAt = 0;
                }
                if (cf != null && !Proc.alive(cf) && tunnelToken() != null && !tunnelToken().isEmpty()) {
                    Logs.warn("tunnel", "connector exited; restarting in 10s");
                    try {
                        Thread.sleep(10000);
                    } catch (InterruptedException e) {
                        return;
                    }
                    if (!stopping) startTunnel();
                }
                // A crash loop that keeps failing should stop shouting: after
                // five failures the backoff is capped at a minute by design.
            }
        }, "pocketpg-supervisor");
        supervisor.setDaemon(true);
        supervisor.start();
    }

    // -------------------------------------------------------------------- stop

    synchronized void stopPostgres() {
        if (!postgresUp()) {
            Proc.stop(pg, 2000);
            pg = null;
            return;
        }
        Proc.Result r = Proc.run(Proc.args(prefix.getPath() + "/bin/pg_ctl",
                "-D", pgdata.getPath(), "stop", "-m", "fast", "-w", "-t", "45"),
                Proc.env(prefix.getPath()), 60000);
        Logs.add("pg", "pg_ctl stop: " + r.tail(3).trim());
        if (!r.ok()) {
            Proc.stop(pg, 3000);
        }
        pg = null;
        invalidateUp();
    }

    synchronized void stop() {
        stopping = true;
        running = false;
        powered = false;
        if (backups != null) backups.stopScheduler();
        if (metrics != null) {
            metrics.stop();
            metrics = null;
        }
        if (api != null) {
            api.stop();
            api = null;
        }
        if (gateway != null) {
            gateway.stop();
            gateway = null;
        }
        stopTunnel();
        stopPostgres();
        stage = "stopped";
        Logs.add("engine", "stopped");
    }

    // ---------------------------------------------------------------- databases

    /**
     * Names are restricted to what PostgreSQL accepts unquoted. Everything the
     * app sends is also quoted, but a narrow alphabet keeps an accidental
     * quote or semicolon from ever reaching the server.
     */
    static boolean validDbName(String name) {
        return name != null && name.matches("[a-z_][a-z0-9_]{0,62}");
    }

    static boolean reservedDb(String name) {
        return name == null || name.equals("postgres") || name.startsWith("template")
                || name.startsWith("pocketpg_rehearsal_") || name.equals(Bench.DB);
    }

    /**
     * What belongs in a backup: every real database, but never the engine's own
     * scratch space (rehearsal targets and the benchmark database), which can be
     * hundreds of megabytes of generated rows.
     */
    static boolean dumpable(String name) {
        return name != null && !name.startsWith("template")
                && !name.startsWith("pocketpg_rehearsal_") && !name.equals(Bench.DB);
    }

    /** Every database an owner may use, with size and live connection count. */
    JSONArray databases() {
        String sql = "select coalesce(json_agg(x order by x.name), '[]'::json) from ("
                + "select datname as name, pg_size_pretty(pg_database_size(datname)) as size,"
                + " pg_catalog.pg_get_userbyid(datdba) as owner,"
                + " (select count(*) from pg_stat_activity a where a.datname = d.datname) as connections,"
                + " pg_database_size(datname) as bytes"
                + " from pg_database d where not datistemplate) x";
        try {
            Proc.Result r = psqlAsOwner(sql);
            String out = r.out.trim();
            if (out.startsWith("[")) return new JSONArray(out);
            Logs.warn("db", "database list: " + r.tail(2));
        } catch (Exception e) {
            Logs.warn("db", "database list: " + e.getMessage());
        }
        return new JSONArray();
    }

    /** Raw dump of every user database name, as a JSON array of strings. */
    JSONArray databaseNames() {
        String sql = "select coalesce(json_agg(datname order by datname), '[]'::json) "
                + "from pg_database where not datistemplate and datallowconn";
        try {
            Proc.Result r = psqlAsOwner(sql);
            String out = r.out.trim();
            if (out.startsWith("[")) return new JSONArray(out);
        } catch (Exception e) {
            Logs.warn("db", "database names: " + e.getMessage());
        }
        return new JSONArray();
    }

    Proc.Result createDatabase(String name) {
        if (!validDbName(name)) {
            return new Proc.Result(1, "Use lowercase letters, digits and underscores, starting "
                    + "with a letter or underscore (max 63 characters).");
        }
        if (reservedDb(name)) {
            return new Proc.Result(1, "That name is reserved.");
        }
        Proc.Result r = psqlAsOwner("CREATE DATABASE \"" + name + "\" OWNER postgres;");
        if (r.ok()) {
            // The read-only role can look at every database, never write.
            psqlAsOwner("GRANT CONNECT ON DATABASE \"" + name + "\" TO pocketpg_ro;");
            Logs.add("db", "created database " + name);
        }
        return r;
    }

    Proc.Result dropDatabase(String name) {
        if (!validDbName(name) || reservedDb(name)) {
            return new Proc.Result(1, "Refusing to drop a reserved or invalid database name.");
        }
        Proc.Result r = psqlAsOwner("DROP DATABASE IF EXISTS \"" + name + "\" WITH (FORCE);");
        if (r.ok()) Logs.warn("db", "dropped database " + name);
        return r;
    }

    // ------------------------------------------------------------------- tuning

    int maxConnections() {
        int stored = store.getInt("pg.maxConnections", 0);
        if (stored <= 0) stored = defaultMaxConnections(totalRamMb());
        return Math.min(400, Math.max(20, stored));
    }

    /**
     * Each backend costs a few MB of private memory (and a socket, a semaphore
     * set and a shared-memory slot), so the ceiling follows installed RAM. The
     * gateway admits one tunnel per backend, which is what actually limits a
     * site's concurrency here.
     */
    static int defaultMaxConnections(long ramMb) {
        if (ramMb < 4096) return 60;
        if (ramMb < 6144) return 100;
        if (ramMb < 9216) return 150;
        if (ramMb < 13312) return 200;
        return 300;
    }

    /**
     * Writes the sizing settings again. PostgreSQL applies max_connections and
     * the memory sizes only at startup, so the caller restarts the server when
     * it wants the change live; the UI says so rather than pretending.
     */
    void setMaxConnections(int n) throws IOException {
        store.putInt("pg.maxConnections", Math.min(400, Math.max(20, n)));
        applySettings();
    }

    /** Opt-in throughput trade: commits need not be flushed before replying. */
    boolean fastCommit() {
        return store.getBool("pg.fastCommit", false);
    }

    void setFastCommit(boolean on) throws IOException {
        store.putBool("pg.fastCommit", on);
        applySettings();
    }

    /**
     * Whether this build of PostgreSQL can compress WAL with zstd. Probed once
     * from pg_config rather than assumed: setting an unsupported method does not
     * fail at startup, it fails at the first WAL write, which would be far
     * worse.
     */
    void probeZstd() {
        if (store.getBool("pg.zstdProbed", false)) return;
        boolean zstd = false;
        try {
            Proc.Result r = Proc.run(Proc.args(prefix.getPath() + "/bin/pg_config", "--configure"),
                    Proc.env(prefix.getPath()), 20000);
            zstd = r.out.contains("--with-zstd");
        } catch (Exception e) {
            Logs.warn("tuning", "could not read pg_config: " + e.getMessage());
        }
        store.putBool("pg.zstd", zstd);
        store.putBool("pg.zstdProbed", true);
        Logs.add("tuning", "wal_compression: " + (zstd ? "zstd" : "pglz (this build has no zstd)"));
    }

    /**
     * work_mem and maintenance_work_mem can be changed without a restart, which
     * is what lets the memory guard give ground under pressure and take it back
     * afterwards. Returns true when the server accepted the change.
     */
    boolean applyWorkMem(int mb) {
        int value = Math.max(4, Math.min(256, mb));
        Proc.Result r = psqlAsOwner("ALTER SYSTEM SET work_mem = '" + value + "MB';"
                + "SELECT pg_reload_conf();");
        if (r.ok()) workMemMb = value;
        return r.ok();
    }

    /** What the cluster is running with, for the dashboard and the Data tab. */
    JSONObject sizing() {
        JSONObject o = new JSONObject();
        try {
            o.put("sharedBuffersMb", sharedBuffersMb);
            o.put("workMemMb", workMemMb);
            o.put("ramMb", totalRamMb());
            o.put("maxConnections", maxConnections());
            o.put("sizeStep", sizeStep);
            o.put("fastCommit", fastCommit());
            o.put("zstd", store.getBool("pg.zstd", false));
            o.put("cores", Runtime.getRuntime().availableProcessors());
        } catch (Exception ignored) {
        }
        return o;
    }

    /** Effective settings and live counters, read from the server itself. */
    JSONObject tuning() {
        JSONObject o = new JSONObject();
        try {
            String sql = "select json_build_object("
                    + "'maxConnections', current_setting('max_connections')::int,"
                    + "'sharedBuffers', current_setting('shared_buffers'),"
                    + "'workMem', current_setting('work_mem'),"
                    + "'effectiveCache', current_setting('effective_cache_size'),"
                    + "'maxWorkers', current_setting('max_parallel_workers')::int,"
                    + "'jit', current_setting('jit'),"
                    + "'connections', (select count(*) from pg_stat_activity where backend_type='client backend'),"
                    + "'idle', (select count(*) from pg_stat_activity where state='idle'),"
                    + "'active', (select count(*) from pg_stat_activity where state='active'),"
                    + "'cacheHitPct', coalesce((select round(100.0*sum(blks_hit)/nullif(sum(blks_hit+blks_read),0),2)"
                    + " from pg_stat_database), 0),"
                    + "'commits', coalesce((select sum(xact_commit) from pg_stat_database), 0),"
                    + "'rollbacks', coalesce((select sum(xact_rollback) from pg_stat_database), 0),"
                    + "'uptimeSeconds', extract(epoch from now() - pg_postmaster_start_time())::bigint,"
                    + "'dataBytes', coalesce((select sum(pg_database_size(datname)) from pg_database where not datistemplate), 0),"
                    + "'ramMb', " + totalRamMb()
                    + ")";
            Proc.Result r = psqlAsOwner(sql);
            String out = r.out.trim();
            if (out.startsWith("{")) o = new JSONObject(out);
            else o.put("error", r.tail(3));
        } catch (Exception e) {
            try {
                o.put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {
            }
        }
        return o;
    }

    /** Who is connected right now, bounded to what a phone screen can show. */
    JSONArray connections() {
        String sql = "select coalesce(json_agg(x), '[]'::json) from ("
                + "select datname as db, usename as usr, coalesce(client_addr::text,'local') as client,"
                + " coalesce(state,'') as state, coalesce(application_name,'') as app,"
                + " coalesce(extract(epoch from (now()-query_start))::int, 0) as seconds,"
                + " left(coalesce(query,''), 120) as query"
                + " from pg_stat_activity where backend_type='client backend' order by 1 limit 60) x";
        try {
            Proc.Result r = psqlAsOwner(sql);
            String out = r.out.trim();
            if (out.startsWith("[")) return new JSONArray(out);
        } catch (Exception e) {
            Logs.warn("db", "connections: " + e.getMessage());
        }
        return new JSONArray();
    }

    // ---------------------------------------------------------------- telemetry

    JSONObject status() {
        JSONObject o = new JSONObject();
        try {
            o.put("stage", stage);
            o.put("running", running);
            o.put("power", powered ? "on" : "off");
            o.put("powerSince", poweredAt);
            o.put("postgres", postgresUp());
            o.put("postgresVersion", DownloadManifest.POSTGRES_VERSION);
            o.put("clusterMajor", store.get("cluster.major", ""));
            o.put("gateway", gatewayUp());
            o.put("gatewayPort", gatewayPort);
            o.put("api", apiUp());
            o.put("apiPort", apiPort);
            o.put("tunnelConfigured", tunnelToken() != null && !tunnelToken().isEmpty());
            o.put("tunnelProcess", Proc.alive(cf));
            o.put("tunnelReady", tunnelReady);
            o.put("uptimeSeconds", startedAt == 0 ? 0 : (System.currentTimeMillis() - startedAt) / 1000);
            o.put("lastError", lastError);
            o.put("abi", String.valueOf(Installer.abi()));
            o.put("freeBytes", root.getUsableSpace());
            o.put("installed", installer.installed());
            o.put("activeConnections", activeConnections());
            JSONObject b = battery();
            o.put("battery", b);
            if (backups != null) o.put("backup", backups.summary());
        } catch (Exception e) {
            Logs.warn("status", e.getMessage());
        }
        return o;
    }

    private volatile long connsCheckedAt = 0;
    private volatile int connsCached = -1;

    int activeConnections() {
        if (sleeping) return 0;
        long now = System.currentTimeMillis();
        if (now - connsCheckedAt < 4000 && connsCached >= 0) return connsCached;
        Proc.Result r = psqlAsOwner("select count(*) from pg_stat_activity where backend_type='client backend'");
        try {
            connsCached = Integer.parseInt(r.out.trim().split("\n")[0]);
        } catch (Exception e) {
            connsCached = -1;
        }
        connsCheckedAt = System.currentTimeMillis();
        return connsCached;
    }

    JSONObject battery() {
        JSONObject o = new JSONObject();
        try {
            BatteryManager bm = (BatteryManager) app.getSystemService(Context.BATTERY_SERVICE);
            if (bm != null) {
                o.put("percent", bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY));
            }
            PowerManager pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
            o.put("ignoringOptimizations",
                    pm != null && pm.isIgnoringBatteryOptimizations(app.getPackageName()));
            o.put("androidRelease", Build.VERSION.RELEASE);
            o.put("androidSdk", Build.VERSION.SDK_INT);
            o.put("model", Build.MODEL);
        } catch (Exception ignored) {
        }
        return o;
    }

    /** Danforth-style: a stable hostname path for the tunnel, shown in the UI. */
    JSONObject connectionDetails() {
        JSONObject o = new JSONObject();
        try {
            o.put("managementHost", store.get("cf.mgmtHost", ""));
            o.put("gatewayHost", store.get("cf.gatewayHost", ""));
            o.put("localGateway", "http://127.0.0.1:" + gatewayPort);
            o.put("gatewayTokenMasked", Store.mask(gatewayToken()));
            o.put("db", "postgres://postgres:" + Store.mask(dbPassword()) + "@127.0.0.1:" + pgPort + "/postgres");
            o.put("readOnlyRole", "pocketpg_ro");
        } catch (Exception ignored) {
        }
        return o;
    }

    JSONObject vercelSnippet() {
        JSONObject o = new JSONObject();
        String gw = store.get("cf.gatewayHost", "pg-gw.example.com");
        try {
            o.put("neonConfig.wsProxy", gw + "/v2?address=127.0.0.1:" + pgPort);
            o.put("neonConfig.useSecureWebSocket", true);
            o.put("neonConfig.pipelineConnect", false);
            o.put("neonConfig.pipelineTLS", false);
            o.put("neonConfig.webSocketConstructor", "require('ws') in Node runtime");
        } catch (Exception ignored) {
        }
        return o;
    }
}
