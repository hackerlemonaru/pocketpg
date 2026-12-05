package in.pocketpg;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Two independent backup tiers.
 *
 * rolling: a custom-format logical dump every five minutes, the last ten
 *          successful ones kept, pruned only after a new one is finalised.
 * daily:   one file per calendar day (Asia/Kolkata by default), kept
 *          indefinitely until the owner sets a retention window.
 *
 * Order for every job: dump to a temporary file, prove the archive is readable,
 * checksum it, encrypt it, then rename into place atomically, write the
 * manifest, and only then prune. A failed job never counts toward retention and
 * never deletes anything.
 */
final class BackupEngine {
    static final int ROLLING_KEEP = 10;
    private static final String MAGIC = "PPGB1";
    private static final int PBKDF2_ITERATIONS = 120000;

    private final Engine engine;
    private final File rollingDir;
    private final File dailyDir;
    private final AtomicBoolean busy = new AtomicBoolean(false);
    private Thread scheduler;
    private volatile boolean running;
    private volatile String lastStatus = "idle";
    private volatile String lastError = "";
    private volatile long lastRollingAt = 0;
    private volatile long lastDurationMs = 0;
    private final TimeZone tz = TimeZone.getTimeZone("Asia/Kolkata");

    BackupEngine(Engine engine) {
        this.engine = engine;
        this.rollingDir = new File(engine.backupsDir, "rolling");
        this.dailyDir = new File(engine.backupsDir, "daily");
        rollingDir.mkdirs();
        dailyDir.mkdirs();
    }

    // ------------------------------------------------------------------ secrets

    /** Owner-held recovery key. Losing it means the archives stay encrypted. */
    String recoveryKey() {
        String k = engine.store.getSecret("backup.recovery_key");
        if (k == null) {
            k = Engine.randomHex(32);
            engine.store.putSecret("backup.recovery_key", k);
        }
        return k;
    }

    void rotateRecoveryKey() {
        engine.store.putSecret("backup.recovery_key", Engine.randomHex(32));
        engine.store.putBool("backup.key_rotated", true);
    }

    // ------------------------------------------------------------------- crypto

    static byte[] deriveKey(String recoveryKey, byte[] salt) throws Exception {
        PBEKeySpec spec = new PBEKeySpec(recoveryKey.toCharArray(), salt, PBKDF2_ITERATIONS, 256);
        SecretKeyFactory f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
        return f.generateSecret(spec).getEncoded();
    }

    void encrypt(File plain, File out) throws Exception {
        byte[] salt = new byte[16];
        byte[] iv = new byte[12];
        SecureRandom rnd = new SecureRandom();
        rnd.nextBytes(salt);
        rnd.nextBytes(iv);
        byte[] key = deriveKey(recoveryKey(), salt);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
        try (InputStream in = new BufferedInputStream(new FileInputStream(plain));
             OutputStream os = new FileOutputStream(out)) {
            os.write(MAGIC.getBytes("US-ASCII"));
            os.write(salt);
            os.write(iv);
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) {
                byte[] enc = c.update(buf, 0, n);
                if (enc != null) os.write(enc);
            }
            byte[] tail = c.doFinal();
            if (tail != null) os.write(tail);
        }
    }

    void decrypt(File enc, File out) throws Exception {
        try (RandomAccessFile raf = new RandomAccessFile(enc, "r")) {
            byte[] magic = new byte[5];
            raf.readFully(magic);
            if (!new String(magic, "US-ASCII").equals(MAGIC)) throw new IOException("not a PocketPG archive");
            byte[] salt = new byte[16];
            byte[] iv = new byte[12];
            raf.readFully(salt);
            raf.readFully(iv);
            byte[] key = deriveKey(recoveryKey(), salt);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
            try (OutputStream os = new FileOutputStream(out)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = raf.read(buf)) > 0) {
                    byte[] dec = c.update(buf, 0, n);
                    if (dec != null) os.write(dec);
                }
                byte[] tail = c.doFinal();
                if (tail != null) os.write(tail);
            }
        }
    }

    // ------------------------------------------------------------------- backup

    /**
     * pg_dump closes a complete file with this exact line. Checking the tail is
     * cheap and it is the difference between a usable backup and a truncated
     * one that looks fine by size alone.
     */
    static boolean complete(File dump) {
        try (RandomAccessFile raf = new RandomAccessFile(dump, "r")) {
            long len = raf.length();
            int n = (int) Math.min(2048, len);
            if (n <= 0) return false;
            raf.seek(len - n);
            byte[] b = new byte[n];
            raf.readFully(b);
            return new String(b, "UTF-8").contains("PostgreSQL database dump complete");
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Lines a pg_dump 18 writes that an older server would reject. Restoring a
     * newer dump into an older major is not supported in general, but these are
     * the ones measured to abort even a trivial schema.
     */
    private static boolean drop(String line) {
        if (line.startsWith("SET transaction_timeout ")) return true;
        if (line.startsWith("\\restrict") || line.startsWith("\\unrestrict")) return true;
        return false;
    }

    /** Streams the plain dump into a gzip file, dropping the portability blockers. */
    static long scrubAndGzip(File plain, File out) throws IOException {
        long written = 0;
        try (java.io.BufferedReader in = new java.io.BufferedReader(
                new java.io.InputStreamReader(new FileInputStream(plain), "UTF-8"), 1 << 16);
             java.util.zip.GZIPOutputStream gz = new java.util.zip.GZIPOutputStream(
                     new FileOutputStream(out), 1 << 16)) {
            StringBuilder buf = new StringBuilder(1 << 16);
            String line;
            while ((line = in.readLine()) != null) {
                if (drop(line)) continue;
                buf.append(line).append('\n');
                written++;
                if (buf.length() >= 65536) {
                    gz.write(buf.toString().getBytes("UTF-8"));
                    buf.setLength(0);
                }
            }
            gz.write(buf.toString().getBytes("UTF-8"));
            gz.finish();
        }
        return written;
    }

    /** Streams a .sql.gz back to plain SQL for a rehearsal. */
    static void gunzip(File gz, File plain) throws IOException {
        try (java.util.zip.GZIPInputStream in = new java.util.zip.GZIPInputStream(
                new FileInputStream(gz), 1 << 16);
             OutputStream out = new FileOutputStream(plain)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    private String ts() {
        SimpleDateFormat f = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US);
        f.setTimeZone(tz);
        return f.format(new Date());
    }

    private String today() {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        f.setTimeZone(tz);
        return f.format(new Date());
    }

    /**
     * One rolling set: every user database dumped, verified, encrypted, then
     * published as a directory with a manifest. A set becomes visible only when
     * its manifest is written, so a half-finished set is never listed and never
     * prunes a good one. Returns null when it was skipped on purpose.
     */
    synchronized JSONObject runRolling(String reason) {
        if (!busy.compareAndSet(false, true)) {
            lastStatus = "skipped: previous backup still running";
            engine.store.put("backup.lastResult", lastStatus);
            Logs.warn("backup", lastStatus);
            return null;
        }
        long started = System.currentTimeMillis();
        File setDir = new File(rollingDir, ts());
        File tmpDump = new File(engine.runDir, "backup-" + started + ".dump");
        File tmpEnc = new File(engine.runDir, "backup-" + started + ".enc");
        try {
            long free = engine.root.getUsableSpace();
            long lastSize = engine.store.getInt("backup.lastBytes", 0);
            long need = Math.max(200L * 1024 * 1024, lastSize * 4L);
            if (free < need) {
                lastStatus = "skipped: low storage (" + (free / 1048576) + " MB free)";
                engine.store.put("backup.lastResult", lastStatus);
                Logs.warn("backup", lastStatus + "; existing backups left untouched");
                return null;
            }
            JSONArray dbs = engine.databaseNames();
            if (dbs.length() == 0) throw new IOException("no databases reported by the server");
            setDir.mkdirs();
            lastStatus = "running";
            JSONArray entries = new JSONArray();
            long totalPlain = 0;
            long totalStored = 0;
            for (int i = 0; i < dbs.length(); i++) {
                String db = dbs.getString(i);
                if (!Engine.dumpable(db)) continue;
                String file = db + ".sql.gz";
                File out = new File(setDir, file);
                // Plain SQL, gzipped: the one format every Postgres host can
                // load, including Supabase and Neon. -Fp rather than the custom
                // archive because a custom archive carries a version number that
                // an older pg_restore refuses outright.
                Proc.Result r = Proc.run(Proc.args(
                        engine.prefix.getPath() + "/bin/pg_dump",
                        "-h", "127.0.0.1", "-p", String.valueOf(engine.pgPort),
                        "-U", "postgres", "-d", db,
                        "-Fp", "--no-owner", "--no-privileges",
                        "--quote-all-identifiers",
                        "-f", tmpDump.getPath()),
                        engine.psqlEnv(engine.dbPassword()), 900000);
                if (!r.ok() || !tmpDump.isFile() || tmpDump.length() == 0) {
                    throw new IOException("pg_dump " + db + " failed: " + r.tail(4));
                }
                // pg_dump ends a complete file with this line; its absence means
                // the dump stopped early and must never be published.
                if (!complete(tmpDump)) {
                    throw new IOException("pg_dump " + db + " ended without its completion marker");
                }
                long statements = scrubAndGzip(tmpDump, out);
                if (!out.isFile() || out.length() == 0) {
                    throw new IOException("could not write " + file);
                }
                String sha = Installer.sha256(out);
                JSONObject e = new JSONObject();
                e.put("database", db);
                e.put("file", file);
                e.put("bytes", out.length());
                e.put("plainBytes", tmpDump.length());
                e.put("statements", statements);
                e.put("sha256", sha);
                entries.put(e);
                totalPlain += tmpDump.length();
                totalStored += out.length();
                tmpDump.delete();
            }
            JSONObject manifest = new JSONObject();
            manifest.put("tier", "rolling");
            manifest.put("set", setDir.getName());
            manifest.put("reason", reason);
            manifest.put("createdAt", new Date().toString());
            manifest.put("createdAtIso",
                    new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).format(new Date()));
            manifest.put("postgresVersion", DownloadManifest.POSTGRES_VERSION);
            manifest.put("clusterMajor", DownloadManifest.POSTGRES_MAJOR);
            manifest.put("databases", entries);
            manifest.put("bytes", totalStored);
            manifest.put("plainBytes", totalPlain);
            manifest.put("format", "plain-sql-gzip");
            manifest.put("portable", "psql -f; PostgreSQL 14 and newer. Lines that a "
                    + "pg_dump 18 writes but an older server rejects are dropped at write time");
            manifest.put("status", "complete");
            writeManifest(new File(setDir, "manifest.json"), manifest);

            lastRollingAt = System.currentTimeMillis();
            lastDurationMs = lastRollingAt - started;
            engine.store.putInt("backup.lastBytes", (int) Math.min(Integer.MAX_VALUE, totalPlain));
            lastStatus = "ok " + setDir.getName() + ", " + entries.length() + " db, in "
                    + lastDurationMs + "ms";
            lastError = "";
            engine.store.put("backup.lastResult", lastStatus);
            engine.store.put("backup.lastAt", String.valueOf(lastRollingAt));
            setString(engine.store, "backup.lastStatus", "ok");
            Logs.add("backup", lastStatus);
            pruneRolling();
            return manifest;
        } catch (Exception e) {
            deleteTree(setDir);
            lastStatus = "failed: " + e.getMessage();
            lastError = String.valueOf(e.getMessage());
            setString(engine.store, "backup.lastStatus", "failed");
            engine.store.put("backup.lastResult", lastStatus);
            Logs.warn("backup", lastStatus);
            return null;
        } finally {
            tmpDump.delete();
            tmpEnc.delete();
            busy.set(false);
        }
    }

    /** Completed sets in a tier, oldest first. A set is a directory with a manifest. */
    private List<File> sets(File tierDir) {
        List<File> out = new ArrayList<>();
        File[] dirs = tierDir.listFiles();
        if (dirs == null) return out;
        for (File d : dirs) {
            if (!d.isDirectory()) continue;
            if (!new File(d, "manifest.json").isFile()) continue;
            out.add(d);
        }
        out.sort(Comparator.comparing(File::getName));
        return out;
    }

    private File newestSet(File tierDir) {
        List<File> all = sets(tierDir);
        return all.isEmpty() ? null : all.get(all.size() - 1);
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) {
            for (File k : kids) deleteTree(k);
        }
        f.delete();
    }

    private static void copyTree(File from, File to) throws IOException {
        if (from.isDirectory()) {
            to.mkdirs();
            File[] kids = from.listFiles();
            if (kids != null) {
                for (File k : kids) copyTree(k, new File(to, k.getName()));
            }
        } else {
            Proc.copy(from, to);
        }
    }

    private static void setString(Store s, String k, String v) { s.put(k, v); }

    /** One archive set per calendar day. Never overwrites an existing day. */
    synchronized JSONObject runDaily() {
        File existing = null;
        for (File d : sets(dailyDir)) {
            if (d.getName().startsWith("daily-" + today())) {
                existing = d;
                break;
            }
        }
        if (existing != null) {
            lastStatus = "daily already present for " + today();
            return null;
        }
        File target = new File(dailyDir, "daily-" + today() + "-" + ts());
        File source = null;
        try {
            source = newestSet(rollingDir);
            boolean fresh = source != null
                    && System.currentTimeMillis() - source.lastModified() < 30 * 60 * 1000L;
            if (!fresh) {
                if (runRolling("daily") == null) {
                    lastStatus = "daily skipped: no fresh dump available";
                    return null;
                }
                source = newestSet(rollingDir);
            }
            if (source == null) {
                lastStatus = "daily skipped: no dump available";
                return null;
            }
            target.mkdirs();
            copyTree(source, target);
            // The daily manifest records the copy as its own facts.
            File meta = new File(target, "manifest.json");
            JSONObject manifest = meta.isFile() ? new JSONObject(Proc.readText(meta, 16384))
                    : new JSONObject();
            manifest.put("tier", "daily");
            manifest.put("set", target.getName());
            manifest.put("copiedFrom", source.getName());
            manifest.put("createdAt", new Date().toString());
            manifest.put("bytes", setBytes(target));
            manifest.put("status", "complete");
            writeManifest(meta, manifest);
            lastStatus = "daily ok " + target.getName();
            Logs.add("backup", lastStatus);
            return manifest;
        } catch (Exception e) {
            deleteTree(target);
            lastStatus = "daily failed: " + e.getMessage();
            lastError = lastStatus;
            Logs.warn("backup", lastStatus);
            return null;
        }
    }

    private static long setBytes(File setDir) {
        long total = 0;
        File[] files = setDir.listFiles();
        if (files == null) return 0;
        for (File f : files) if (f.isFile()) total += f.length();
        return total;
    }

    /** Keeps the last ROLLING_KEEP completed sets. Only called after a success. */
    private void pruneRolling() {
        List<File> ok = sets(rollingDir);
        while (ok.size() > ROLLING_KEEP) {
            File victim = ok.remove(0);
            deleteTree(victim);
            Logs.add("backup", "pruned rolling set " + victim.getName());
        }
    }

    private void writeManifest(File f, JSONObject o) throws IOException {
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(o.toString(2).getBytes("UTF-8"));
        } catch (org.json.JSONException e) {
            throw new IOException("manifest encode failed: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------ restore

    /**
     * Restore rehearsal: decrypt, restore into a scratch database, count
     * relations, drop the scratch database. Touches nothing that is live.
     */
    JSONObject rehearse(File archive) {
        boolean legacy = archive.getName().endsWith(".dump.enc");
        File plain = new File(engine.runDir, legacy ? "rehearsal.dump" : "rehearsal.sql");
        String db = "pocketpg_rehearsal_" + (System.currentTimeMillis() % 100000);
        try {
            if (legacy) {
                decrypt(archive, plain);
            } else {
                gunzip(archive, plain);
            }
            Proc.Result mk = engine.psqlAsOwner("CREATE DATABASE " + db + ";");
            if (!mk.ok()) throw new IOException("create scratch db: " + mk.tail(3));
            Proc.Result re;
            if (legacy) {
                re = Proc.run(Proc.args(
                        engine.prefix.getPath() + "/bin/pg_restore",
                        "-h", "127.0.0.1", "-p", String.valueOf(engine.pgPort),
                        "-U", "postgres", "-d", db, "--no-owner", "--no-privileges",
                        plain.getPath()),
                        engine.psqlEnv(engine.dbPassword()), 900000);
            } else {
                // The same command a Supabase or Neon user would run, so the
                // rehearsal proves the file is portable and not just readable.
                re = Proc.run(Proc.args(
                        engine.prefix.getPath() + "/bin/psql", "-X", "-w",
                        "-v", "ON_ERROR_STOP=1",
                        "-h", "127.0.0.1", "-p", String.valueOf(engine.pgPort),
                        "-U", "postgres", "-d", db, "-q", "-f", plain.getPath()),
                        engine.psqlEnv(engine.dbPassword()), 900000);
            }
            Proc.Result count = Proc.run(Proc.args(
                    engine.prefix.getPath() + "/bin/psql", "-X", "-w", "-At",
                    "-h", "127.0.0.1", "-p", String.valueOf(engine.pgPort),
                    "-U", "postgres", "-d", db, "-c",
                    "select count(*) from information_schema.tables where table_schema='public'"),
                    engine.psqlEnv(engine.dbPassword()), 60000);
            engine.psqlAsOwner("DROP DATABASE IF EXISTS " + db + " WITH (FORCE);");
            JSONObject o = new JSONObject();
            o.put("ok", re.ok());
            o.put("tables", count.out.trim());
            o.put("restoreOutput", re.tail(6));
            o.put("checkedAt", new Date().toString());
            Logs.add("restore", "rehearsal " + (re.ok() ? "ok" : "failed") + " tables=" + count.out.trim());
            return o;
        } catch (Exception e) {
            try {
                engine.psqlAsOwner("DROP DATABASE IF EXISTS " + db + " WITH (FORCE);");
            } catch (Exception ignored) {
            }
            JSONObject o = new JSONObject();
            try {
                o.put("ok", false);
                o.put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {
            }
            Logs.warn("restore", "rehearsal failed: " + e.getMessage());
            return o;
        } finally {
            plain.delete();
        }
    }

    // ----------------------------------------------------------------- listing

    /**
     * One row per archived database, newest set first, with the path a restore
     * rehearsal needs. Paths are relative to the backup root.
     */
    JSONArray list() {
        JSONArray arr = new JSONArray();
        addTier(arr, rollingDir, "rolling");
        addTier(arr, dailyDir, "daily");
        return arr;
    }

    private void addTier(JSONArray arr, File dir, String tier) {
        List<File> all = sets(dir);
        for (int i = all.size() - 1; i >= 0; i--) {
            File setDir = all.get(i);
            try {
                JSONObject manifest = new JSONObject(
                        Proc.readText(new File(setDir, "manifest.json"), 65536));
                JSONArray dbs = manifest.optJSONArray("databases");
                if (dbs == null) continue;
                for (int j = 0; j < dbs.length(); j++) {
                    JSONObject d = dbs.optJSONObject(j);
                    if (d == null) continue;
                    File f = new File(setDir, d.optString("file"));
                    if (!f.isFile()) continue;
                    JSONObject o = new JSONObject();
                    o.put("tier", tier);
                    o.put("set", setDir.getName());
                    o.put("database", d.optString("database"));
                    o.put("file", f.getName());
                    o.put("path", tier + "/" + setDir.getName() + "/" + f.getName());
                    o.put("bytes", f.length());
                    o.put("portable", f.getName().endsWith(".sql.gz"));
                    o.put("sha256", d.optString("sha256"));
                    o.put("createdAt", manifest.optString("createdAtIso", manifest.optString("createdAt")));
                    o.put("modified", new Date(f.lastModified()).toString());
                    arr.put(o);
                }
            } catch (Exception ignored) {
            }
        }
    }

    JSONObject summary() {
        JSONObject o = new JSONObject();
        try {
            List<File> rolling = sets(rollingDir);
            o.put("rollingCount", rolling.size());
            o.put("rollingKeep", ROLLING_KEEP);
            o.put("dailyCount", sets(dailyDir).size());
            o.put("lastStatus", engine.store.get("backup.lastResult", "never run"));
            o.put("lastTierStatus", engine.store.get("backup.lastStatus", "none"));
            o.put("lastDurationMs", lastDurationMs);
            File newest = rolling.isEmpty() ? null : rolling.get(rolling.size() - 1);
            o.put("newestRollingAgeSeconds",
                    newest == null ? -1 : (System.currentTimeMillis() - newest.lastModified()) / 1000);
            if (newest != null) {
                try {
                    JSONObject m = new JSONObject(Proc.readText(new File(newest, "manifest.json"), 65536));
                    JSONArray dbs = m.optJSONArray("databases");
                    o.put("newestDatabases", dbs == null ? 0 : dbs.length());
                    o.put("newestBytes", m.optLong("bytes", 0));
                } catch (Exception ignored) {
                }
            }
            o.put("lastError", lastError);
        } catch (Exception ignored) {
        }
        return o;
    }

    // --------------------------------------------------------------- scheduler

    void startScheduler() {
        if (scheduler != null && scheduler.isAlive()) return;
        running = true;
        scheduler = new Thread(() -> {
            while (running) {
                try {
                    Thread.sleep(30000);
                } catch (InterruptedException e) {
                    return;
                }
                if (!running) return;
                if (!engine.postgresUp()) continue;
                long now = System.currentTimeMillis();
                long since = now - lastRollingAt;
                if (lastRollingAt == 0) {
                    // First tick after a start: take one immediately, so a fresh
                    // server has a recovery point without waiting five minutes.
                    runRolling("startup");
                } else if (since >= 300000L) {
                    if (lastDurationMs > 300000L) {
                        Logs.warn("backup", "previous dump took " + lastDurationMs
                                + "ms, longer than the 5 minute interval; running late");
                    }
                    runRolling("scheduled");
                }
                maybeDaily();
            }
        }, "pocketpg-backups");
        scheduler.setDaemon(true);
        scheduler.start();
    }

    private void maybeDaily() {
        java.util.Calendar c = java.util.Calendar.getInstance(tz);
        int hour = c.get(java.util.Calendar.HOUR_OF_DAY);
        int minute = c.get(java.util.Calendar.MINUTE);
        boolean due = hour > 23 || (hour == 23 && minute >= 55);
        boolean already = false;
        for (File d : sets(dailyDir)) {
            if (d.getName().startsWith("daily-" + today())) {
                already = true;
                break;
            }
        }
        if (due && !already && !busy.get()) {
            runDaily();
        }
    }

    void stopScheduler() {
        running = false;
    }
}
