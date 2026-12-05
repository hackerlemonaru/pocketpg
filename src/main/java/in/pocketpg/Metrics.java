package in.pocketpg;

import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The dashboard's data source: one bounded ring of samples taken every few
 * seconds, plus latency rings for the two request paths.
 *
 * Everything here is sized once at construction and reused, so a phone left
 * running for weeks does not grow: no per-tick objects in the ring, a fixed
 * 2048-slot latency buffer per path, and a single psql call per tick whose
 * output is parsed in place.
 */
final class Metrics {
    static final int EVERY_MS = 2500;
    static final int WINDOW = 120;          // five minutes at 2.5 s
    private static final int LATENCY_SLOTS = 2048;

    /** Percentiles over the most recent latency samples. */
    static final class Latency {
        private final int[] ring = new int[LATENCY_SLOTS];
        private int pos, filled;
        private long count, sum;
        private int max;

        synchronized void recordMicros(long micros) {
            int ms = (int) Math.max(0, Math.min(Integer.MAX_VALUE, micros / 1000));
            ring[pos] = ms;
            pos = (pos + 1) % ring.length;
            if (filled < ring.length) filled++;
            count++;
            sum += ms;
            if (ms > max) max = ms;
        }

        synchronized long count() { return count; }

        synchronized int percentile(double p) {
            if (filled == 0) return 0;
            int[] c = Arrays.copyOf(ring, filled);
            Arrays.sort(c);
            int idx = (int) Math.ceil(p / 100.0 * c.length) - 1;
            if (idx < 0) idx = 0;
            if (idx >= c.length) idx = c.length - 1;
            return c[idx];
        }

        synchronized JSONObject json() {
            JSONObject o = new JSONObject();
            try {
                o.put("count", count);
                o.put("meanMs", filled == 0 ? 0 : Math.round((double) sum / count * 10) / 10.0);
                o.put("p50Ms", percentile(50));
                o.put("p95Ms", percentile(95));
                o.put("p99Ms", percentile(99));
                o.put("maxMs", max);
            } catch (Exception ignored) {
            }
            return o;
        }
    }

    static final class Sample {
        long at;
        int active, idle;
        int total;
        int maxConn;
        double tps, rowsPerSec, cacheHitPct;
        double ramUsedPct, cpuPct, tempC;
        long pgRssMb;
        long commits, deadlocks, dbBytes;
        int latencyP95;
        boolean down;
    }

    final Latency gateway = new Latency();
    final Latency api = new Latency();

    private final Engine engine;
    private final Sample[] ring = new Sample[WINDOW];
    private int pos;
    private int filled;

    private Thread thread;
    private volatile boolean running;

    private String lastError = "";

    /** Memory guard state, reported on the dashboard. */
    private volatile boolean degraded;
    private long degradedSince;
    private int workMemBefore = 4;

    Metrics(Engine engine) {
        this.engine = engine;
        for (int i = 0; i < ring.length; i++) ring[i] = new Sample();
    }

    void start() {
        if (thread != null && thread.isAlive()) return;
        running = true;
        thread = new Thread(this::loop, "pocketpg-metrics");
        thread.setDaemon(true);
        thread.start();
    }

    void stop() {
        running = false;
    }

    private void loop() {
        while (running) {
            try {
                tick();
            } catch (Throwable t) {
                lastError = String.valueOf(t.getMessage());
            }
            try {
                Thread.sleep(EVERY_MS);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    // ------------------------------------------------------------------ sampler

    private int ticks;
    private long prevAt, prevCommits, prevRows, prevHits, prevReads;
    private long prevCpuTotal, prevCpuIdle;
    private long pgRssCachedAt;
    private long pgRssMb;
    private double tempCached = -1;
    private long tempCachedAt;

    private void tick() {
        Sample s = ring[pos];
        pos = (pos + 1) % ring.length;
        if (filled < ring.length) filled++;
        s.at = System.currentTimeMillis();
        s.down = !engine.postgresUp();
        s.maxConn = engine.maxConnections();

        long commits = 0, rows = 0, hits = 0, reads = 0, deads = 0, dbBytes = 0;
        int active = 0, idle = 0, total = 0;

        if (!s.down) {
            Proc.Result r = engine.psqlAsOwner(
                    "select (select count(*) from pg_stat_activity where backend_type='client backend'),"
                            + "(select count(*) from pg_stat_activity where state='active' and backend_type='client backend'),"
                            + "(select count(*) from pg_stat_activity where state like 'idle%' and backend_type='client backend'),"
                            + "(select coalesce(sum(xact_commit),0) from pg_stat_database),"
                            + "(select coalesce(sum(tup_returned+tup_fetched),0) from pg_stat_database),"
                            + "(select coalesce(sum(blks_hit),0) from pg_stat_database),"
                            + "(select coalesce(sum(blks_read),0) from pg_stat_database),"
                            + "(select coalesce(sum(deadlocks),0) from pg_stat_database),"
                            + "(select coalesce(sum(pg_database_size(datname)),0) from pg_database where not datistemplate);");
            if (!r.ok()) {
                lastError = r.tail(2).trim();
            } else {
                String[] f = r.out.trim().split("\\|");
                try {
                    if (f.length >= 9) {
                        total = (int) parse(f[0], 0);
                        active = (int) parse(f[1], 0);
                        idle = (int) parse(f[2], 0);
                        commits = parse(f[3], 0);
                        rows = parse(f[4], 0);
                        hits = parse(f[5], 0);
                        reads = parse(f[6], 0);
                        deads = parse(f[7], 0);
                        dbBytes = parse(f[8], 0);
                    }
                } catch (Exception e) {
                    lastError = "parse: " + e.getMessage();
                }
            }
        } else {
            active = idle = total = 0;
        }

        double secs = prevAt == 0 ? 0 : (s.at - prevAt) / 1000.0;
        if (secs > 0.2) {
            s.tps = Math.max(0, (commits - prevCommits) / secs);
            s.rowsPerSec = Math.max(0, (rows - prevRows) / secs);
            long h = hits - prevHits, rd = reads - prevReads;
            s.cacheHitPct = (h + rd) == 0 ? 100 : (100.0 * h / (h + rd));
        } else {
            s.cacheHitPct = 100;
        }
        if (s.down) s.cacheHitPct = 0;

        s.commits = commits;
        s.deadlocks = deads;
        s.dbBytes = dbBytes;
        s.active = active;
        s.idle = idle;
        s.total = total;

        // Clamp the deltas when the server was restarted under us.
        if (commits < prevCommits) prevCommits = commits;
        if (rows < prevRows) prevRows = rows;
        if (hits < prevHits) prevHits = hits;
        if (reads < prevReads) prevReads = reads;
        prevAt = s.at;
        prevCommits = commits;
        prevRows = rows;
        prevHits = hits;
        prevReads = reads;

        long totalRam = Engine.totalRamMb();
        long avail = availableRamMb();
        s.ramUsedPct = totalRam <= 0 ? 0 : Math.max(0, Math.min(100, 100.0 * (totalRam - avail) / totalRam));
        s.cpuPct = cpuPercent();
        s.pgRssMb = postgresRssMb();
        s.tempC = temperatureC();
        guard();

        // The busiest recent latency is what the dashboard shows as "p95 now":
        // the gateway ring is short-lived traffic, so recomputing every tick is
        // both cheap and honest about the last few requests.
        s.latencyP95 = gateway.percentile(95);
    }

    /**
     * The engine that keeps the phone alive: it holds the cluster at the sizing
     * that fits the device, and when free memory actually runs out it gives
     * ground in the one place that can be changed without a restart.
     *
     * - Below the low-water mark: work_mem drops to 4 MB, which is immediate and
     *   needs no restart, and the gateway stops admitting new tunnels.
     * - Back above 2.5x that mark for 30 s: the sizing is restored.
     *
     * It never terminates a backend: a client's query dying under load would be
     * worse than the pressure, and PostgreSQL's own memory accounting keeps a
     * single backend bounded anyway.
     */
    private void guard() {
        long ram = Engine.totalRamMb();
        long avail = availableRamMb();
        if (ram <= 0 || avail <= 0) return;
        long low = Math.max(384, (long) (ram * 0.05));
        long high = (long) (low * 2.5);
        long now = System.currentTimeMillis();
        if (!degraded && avail < low) {
            degraded = true;
            degradedSince = now;
            workMemBefore = engine.workMemMb;
            boolean ok = engine.applyWorkMem(4);
            Logs.warn("memory", "only " + avail + " MB free of " + ram + " MB: "
                    + (ok ? "work_mem cut to 4 MB, new tunnels paused" : "could not lower work_mem"));
        } else if (degraded && avail > high && now - degradedSince > 30000) {
            degraded = false;
            engine.applyWorkMem(workMemBefore);
            Logs.add("memory", avail + " MB free again: work_mem restored to " + workMemBefore
                    + " MB, tunnels reopened");
        }
    }

    boolean degraded() { return degraded; }

    private static long parse(String s, long dflt) {
        try {
            return Long.parseLong(s.trim());
        } catch (Exception e) {
            return dflt;
        }
    }

    // ------------------------------------------------------------------- system

    static long availableRamMb() {
        String m = Proc.readText(new File("/proc/meminfo"), 8192);
        int i = m.indexOf("MemAvailable:");
        if (i < 0) return 0;
        java.util.regex.Matcher mt = java.util.regex.Pattern
                .compile("MemAvailable:\\s+(\\d+)").matcher(m.substring(i));
        return mt.find() ? Long.parseLong(mt.group(1)) / 1024 : 0;
    }

    /** One-minute load average, which says more than CPU% on a busy phone. */
    private static double loadAverage() {
        String s = Proc.readText(new File("/proc/loadavg"), 256).trim();
        int sp = s.indexOf(' ');
        try {
            return Double.parseDouble(sp < 0 ? s : s.substring(0, sp));
        } catch (Exception e) {
            return 0;
        }
    }

    private double cpuPercent() {
        try {
            java.io.RandomAccessFile f = new java.io.RandomAccessFile("/proc/stat", "r");
            String line = f.readLine();
            f.close();
            String[] p = line.trim().split("\\s+");
            long total = 0, idle = 0;
            for (int i = 1; i < p.length; i++) {
                long v = Long.parseLong(p[i]);
                total += v;
                if (i == 4 || i == 5) idle += v;
            }
            double pct;
            if (prevCpuTotal == 0 || total <= prevCpuTotal) {
                pct = 0;
            } else {
                pct = 100.0 * (1.0 - (double) (idle - prevCpuIdle) / (total - prevCpuTotal));
            }
            prevCpuTotal = total;
            prevCpuIdle = idle;
            return Math.max(0, Math.min(100, pct));
        } catch (Exception e) {
            return 0;
        }
    }

    private long residentPages(long pid) {
        try {
            java.io.RandomAccessFile f = new java.io.RandomAccessFile("/proc/" + pid + "/statm", "r");
            String line = f.readLine();
            f.close();
            String[] p = line.trim().split("\\s+");
            return Long.parseLong(p[1]);
        } catch (Exception e) {
            return 0;
        }
    }

    /** Shared pages of a process, from the third /proc/<pid>/statm field. */
    private long sharedPages(long pid) {
        try {
            java.io.RandomAccessFile f = new java.io.RandomAccessFile("/proc/" + pid + "/statm", "r");
            String line = f.readLine();
            f.close();
            String[] p = line.trim().split("\\s+");
            return p.length > 2 ? Long.parseLong(p[2]) : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    private static long pageKb() {
        try {
            return android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE) / 1024;
        } catch (Exception e) {
            return 4;
        }
    }

    /** Proportional set size in KB from smaps_rollup, or 0 when unavailable. */
    private static long pssKb(long pid) {
        String s = Proc.readText(new File("/proc/" + pid + "/smaps_rollup"), 8192);
        int i = s.indexOf("\nPss:");
        if (i < 0) return 0;
        int j = i + 5;
        while (j < s.length() && (s.charAt(j) == ' ' || s.charAt(j) == '\t')) j++;
        int k = j;
        while (k < s.length() && Character.isDigit(s.charAt(k))) k++;
        try {
            return k > j ? Long.parseLong(s.substring(j, k)) : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * Resident memory of the whole postgres tree, counted once.
     *
     * Summing each process's resident pages is wrong here and was wrong in a way
     * that mattered: every backend maps the same shared_buffers region, so a
     * 4 GB setting was reported as 22 GB on a 12 GB phone. Pss divides shared
     * pages between the processes that map them, which sums to the true total;
     * where the kernel has no smaps_rollup, private pages are summed and the
     * largest single shared set is added once. Recomputed at most every 15 s.
     */
    private long postgresRssMb() {
        long now = System.currentTimeMillis();
        if (now - pgRssCachedAt < 15000) return pgRssMb;
        pgRssCachedAt = now;
        long kb = pageKb();
        long pss = 0, priv = 0, shared = 0;
        boolean havePss = false;
        for (long pid : descendants(android.os.Process.myPid())) {
            long p = pssKb(pid);
            if (p > 0) {
                pss += p;
                havePss = true;
                continue;
            }
            long sharedKb = sharedPages(pid) * kb;
            long residentKb = residentPages(pid) * kb;
            priv += Math.max(0, residentKb - sharedKb);
            shared = Math.max(shared, sharedKb);
        }
        pgRssMb = (havePss ? pss : priv + shared) / 1024;
        return pgRssMb;
    }

    private static List<Long> descendants(long root) {
        List<Long> out = new ArrayList<>();
        List<Long> frontier = new ArrayList<>();
        frontier.add(root);
        for (int depth = 0; depth < 3 && !frontier.isEmpty(); depth++) {
            List<Long> next = new ArrayList<>();
            for (Long p : frontier) next.addAll(children(p));
            out.addAll(next);
            frontier = next;
        }
        return out;
    }

    private static List<Long> children(long parent) {
        List<Long> out = new ArrayList<>();
        String[] names = new File("/proc").list();
        if (names == null) return out;
        for (String n : names) {
            if (n.isEmpty() || n.charAt(0) < '0' || n.charAt(0) > '9') continue;
            String stat = Proc.readText(new File("/proc", n + "/stat"), 2048);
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

    /**
     * Battery temperature is available to every app and is what a phone owner
     * actually feels; the thermal zones are tried first and are often readable,
     * but on many devices they need permissions we deliberately do not ask for.
     */
    private double temperatureC() {
        long now = System.currentTimeMillis();
        if (now - tempCachedAt < 10000 && tempCached > -1) return tempCached;
        tempCachedAt = now;
        double best = -1;
        try {
            Intent i = engine.app.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (i != null) {
                int tenths = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1);
                if (tenths > 0) best = tenths / 10.0;
            }
        } catch (Exception ignored) {
        }
        File thermal = new File("/sys/class/thermal");
        String[] zones = thermal.list();
        if (zones != null) {
            for (String z : zones) {
                if (!z.startsWith("thermal_zone")) continue;
                String v = Proc.readText(new File(thermal, z + "/temp"), 64).trim();
                if (v.isEmpty()) continue;
                try {
                    double c = Double.parseDouble(v);
                    if (c > 1000) c /= 1000.0;   // millidegrees
                    if (c > best && c < 120) best = c;
                } catch (NumberFormatException ignored) {
                }
            }
        }
        tempCached = best;
        return best;
    }

    // ------------------------------------------------------------------ reports

    private Sample[] ordered() {
        Sample[] out = new Sample[filled];
        int start = (pos - filled + ring.length) % ring.length;
        for (int i = 0; i < filled; i++) out[i] = ring[(start + i) % ring.length];
        return out;
    }

    /** Highest memory, CPU and temperature seen since {@code since}. */
    JSONObject peakSince(long since) {
        JSONObject o = new JSONObject();
        double ram = 0, cpu = 0, temp = 0;
        int conns = 0;
        double tps = 0;
        for (Sample s : ordered()) {
            if (s.at < since) continue;
            ram = Math.max(ram, s.ramUsedPct);
            cpu = Math.max(cpu, s.cpuPct);
            temp = Math.max(temp, s.tempC);
            tps = Math.max(tps, s.tps);
            conns = Math.max(conns, s.total);
        }
        try {
            o.put("ramUsedPct", Math.round(ram * 10) / 10.0);
            o.put("cpuPct", Math.round(cpu * 10) / 10.0);
            o.put("tempC", Math.round(temp * 10) / 10.0);
            o.put("connections", conns);
            o.put("tps", Math.round(tps * 10) / 10.0);
        } catch (Exception ignored) {
        }
        return o;
    }

    JSONObject snapshot() {
        JSONObject o = new JSONObject();
        Sample[] all = ordered();
        Sample s = all.length == 0 ? new Sample() : all[all.length - 1];
        try {
            JSONObject now = new JSONObject();
            now.put("connections", s.total);
            now.put("active", s.active);
            now.put("idle", s.idle);
            now.put("maxConnections", s.maxConn);
            now.put("tps", Math.round(s.tps * 10) / 10.0);
            now.put("rowsPerSec", Math.round(s.rowsPerSec));
            now.put("cacheHitPct", Math.round(s.cacheHitPct * 100) / 100.0);
            now.put("commits", s.commits);
            now.put("deadlocks", s.deadlocks);
            now.put("dataBytes", s.dbBytes);
            now.put("down", s.down);
            o.put("now", now);

            JSONObject sys = new JSONObject();
            sys.put("ramTotalMb", Engine.totalRamMb());
            sys.put("ramAvailableMb", availableRamMb());
            sys.put("ramUsedPct", Math.round(s.ramUsedPct * 10) / 10.0);
            sys.put("postgresRssMb", s.pgRssMb);
            sys.put("appPid", android.os.Process.myPid());
            sys.put("cpuPct", Math.round(s.cpuPct * 10) / 10.0);
            sys.put("tempC", Math.round(s.tempC * 10) / 10.0);
            sys.put("load1", Math.round(loadAverage() * 100) / 100.0);
            sys.put("freeBytes", engine.root.getUsableSpace());
            sys.put("threads", Thread.activeCount());
            o.put("system", sys);

            o.put("latency", new JSONObject()
                    .put("gateway", gateway.json())
                    .put("api", api.json()));

            JSONObject gw = new JSONObject();
            if (engine.gateway != null) {
                gw.put("open", engine.gateway.connections());
                gw.put("tunnelsTotal", engine.gateway.tunnelsTotal());
                gw.put("queries", engine.gateway.queries());
                gw.put("bytesIn", engine.gateway.bytesIn());
                gw.put("bytesOut", engine.gateway.bytesOut());
            }
            o.put("gateway", gw);

            JSONObject guard = new JSONObject();
            guard.put("degraded", degraded);
            guard.put("freeRamMb", availableRamMb());
            guard.put("lowWaterMb", Math.max(384, (long) (Engine.totalRamMb() * 0.05)));
            o.put("guard", guard);
            o.put("sizing", engine.sizing());

            JSONArray hist = new JSONArray();
            JSONArray histTps = new JSONArray();
            JSONArray histP95 = new JSONArray();
            JSONArray histConns = new JSONArray();
            JSONArray histRam = new JSONArray();
            JSONArray histTemp = new JSONArray();
            for (Sample x : all) {
                histTps.put(Math.round(x.tps * 10) / 10.0);
                histP95.put(x.latencyP95);
                histConns.put(x.total);
                histRam.put(Math.round(x.ramUsedPct * 10) / 10.0);
                histTemp.put(Math.round(x.tempC * 10) / 10.0);
            }
            JSONObject h = new JSONObject();
            h.put("intervalMs", EVERY_MS);
            h.put("tps", histTps);
            h.put("p95Ms", histP95);
            h.put("connections", histConns);
            h.put("ramUsedPct", histRam);
            h.put("tempC", histTemp);
            o.put("history", h);
            o.put("error", lastError);
        } catch (Exception e) {
            try {
                o.put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {
            }
        }
        return o;
    }
}
