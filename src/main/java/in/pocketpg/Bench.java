package in.pocketpg;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.util.Arrays;

/**
 * A real load test with the server's own pgbench.
 *
 * pgbench is part of the PostgreSQL package the app already installs, so the
 * benchmark measures the phone rather than a client library: it holds N
 * connections open, runs the built-in TPC-B-ish update/select/insert mix, and
 * writes one line per transaction to a log. Percentiles come from that log, not
 * from an average, and the run reports what the device did while it was under
 * load (peak RAM, CPU, temperature).
 *
 * The scratch database is named pocketpg_bench and is excluded from every dump,
 * so a benchmark never lands in your backups.
 */
final class Bench {
    static final String DB = "pocketpg_bench";
    /**
     * pgbench's own guidance: the scale factor must be at least the client
     * count, otherwise every transaction updates one of a handful of branch
     * rows and the run measures lock contention instead of the server. 100k
     * accounts per branch, so scale 20 is 2M rows.
     */
    private static int scaleFor(int clients) {
        return Math.max(10, Math.min(50, clients));
    }

    static JSONObject run(Engine engine, int clients, int seconds) {
        clients = Math.max(1, Math.min(clients, 200));
        seconds = Math.max(5, Math.min(seconds, 600));
        JSONObject out = new JSONObject();
        long started = System.currentTimeMillis();
        File log = new File(engine.runDir, "pgbench.log");
        // pgbench appends its pid to --log-prefix, so a previous run's file would
        // otherwise be picked up as if it were this one's.
        File[] stale = engine.runDir.listFiles((d, n) -> n.startsWith("pgbench.log"));
        if (stale != null) {
            for (File f : stale) f.delete();
        }
        try {
            out.put("clients", clients);
            out.put("seconds", seconds);
            // After a crash recovery the postmaster is up but not yet accepting
            // connections; starting pgbench there fails with a bare connect
            // timeout. Wait for real readiness first.
            if (!engine.waitForPostgres(30000)) {
                out.put("ok", false);
                out.put("error", "PostgreSQL is not accepting connections yet (starting or "
                        + "recovering). Try again in a moment.");
                return out;
            }
            prepare(engine, out);
            if (!out.optBoolean("ok")) return out;

            int scale = scaleFor(clients);
            out.put("scale", scale);
            Proc.Result branches = engine.psqlAsOwner(DB, "select count(*) from pgbench_branches");
            boolean needInit = !branches.ok() || !branches.out.trim().equals(String.valueOf(scale));
            if (needInit) {
                Proc.Result init = Proc.run(Proc.args(
                        engine.prefix.getPath() + "/bin/pgbench",
                        "-i", "-s", String.valueOf(scale), "-q", "-n",
                        "-h", "127.0.0.1", "-p", String.valueOf(engine.pgPort),
                        "-U", "postgres", DB),
                        engine.psqlEnv(engine.dbPassword()), 900000);
                if (init.code != 0) {
                    out.put("ok", false);
                    out.put("error", "pgbench init failed: " + init.tail(3).trim());
                    return out;
                }
                out.put("initSeconds", (System.currentTimeMillis() - started) / 1000);
            }

            Proc.Result run = Proc.run(Proc.args(
                    engine.prefix.getPath() + "/bin/pgbench",
                    "-c", String.valueOf(clients),
                    "-j", String.valueOf(Math.min(8, clients)),
                    "-T", String.valueOf(seconds),
                    // prepared: the extended protocol with statement caching,
                    // which is what the site's driver actually speaks.
                    "-n", "-M", "prepared",
                    "-l", "--log-prefix=" + log.getPath(),
                    "-h", "127.0.0.1", "-p", String.valueOf(engine.pgPort),
                    "-U", "postgres", DB),
                    engine.psqlEnv(engine.dbPassword()), (seconds + 120) * 1000L);

            // pgbench writes one log per worker thread when -j is in play
            // (pgbench_log.<pid>.<tid>), so reading only the first file counted
            // a fraction of the run: 8 threads produced 27551 of 223545 rows.
            // Every file belongs to this run, because the prefix was cleaned above.
            File[] logs = engine.runDir.listFiles((d, n) -> n.startsWith("pgbench.log"));
            if (logs == null || logs.length == 0) {
                out.put("ok", false);
                out.put("error", "pgbench produced no log: " + run.tail(4).trim());
                return out;
            }
            Stats st = new Stats();
            for (File f : logs) parse(f, st);
            for (File f : logs) f.delete();
            out.put("logFiles", logs.length);

            out.put("ok", true);
            out.put("transactions", st.count);
            out.put("tps", Math.round(st.count / (double) seconds * 10) / 10.0);
            out.put("p50Ms", st.percentile(50));
            out.put("p95Ms", st.percentile(95));
            out.put("p99Ms", st.percentile(99));
            out.put("maxMs", st.maxMs());
            if (st.max > (long) seconds * 2000000L) {
                Logs.warn("bench", "one logged transaction reports " + st.max + " us, more than the "
                        + "run lasted; p50/p95/p99 are unaffected (sample: " + st.worstLine + ")");
            }
            out.put("meanMs", st.mean());
            out.put("peak", engine.metrics == null ? new JSONObject() : engine.metrics.peakSince(started));
            out.put("durationMs", System.currentTimeMillis() - started);
            out.put("mode", "prepared");
            out.put("summary", run.tail(8).trim());
            Logs.add("bench", clients + " clients for " + seconds + "s: "
                    + Math.round(st.count / (double) seconds) + " tps, p95 "
                    + st.percentile(95) + "ms, p99 " + st.percentile(99) + "ms");
            return out;
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {
            }
            Logs.warn("bench", "failed: " + e.getMessage());
            return out;
        }
    }

    /** Creates the scratch database, dropping a stale one left by an old run. */
    private static void prepare(Engine engine, JSONObject out) throws Exception {
        Proc.Result has = engine.psqlAsOwner(
                "select count(*) from pg_database where datname='" + DB + "'");
        boolean exists = has.out.trim().startsWith("1");
        out.put("ok", true);
        if (exists) return;
        Proc.Result mk = engine.psqlAsOwner("CREATE DATABASE " + DB + " OWNER postgres;");
        if (!mk.ok()) {
            out.put("ok", false);
            out.put("error", "could not create " + DB + ": " + mk.tail(3).trim());
        }
    }

    /** Latency samples gathered from pgbench's per-transaction log. */
    private static final class Stats {
        int[] micros = new int[1 << 16];
        int count;
        int max;
        String worstLine = "";

        int maxMs() {
            return Math.round(max / 1000f);
        }

        long mean() {
            long sum = 0;
            for (int i = 0; i < count; i++) sum += micros[i];
            return count == 0 ? 0 : Math.round(sum / (double) count / 1000.0);
        }

        int percentile(double p) {
            if (count == 0) return 0;
            int[] c = Arrays.copyOf(micros, count);
            Arrays.sort(c);
            int idx = (int) Math.ceil(p / 100.0 * c.length) - 1;
            if (idx < 0) idx = 0;
            if (idx >= c.length) idx = c.length - 1;
            return (int) Math.round(c[idx] / 1000.0);
        }
    }

    /**
     * pgbench -l writes "client_id transaction_no latency_us script_no epoch
     * epoch_us" per transaction. Only the third column is needed here.
     */
    private static void parse(File f, Stats st) throws Exception {
        try (BufferedReader in = new BufferedReader(new FileReader(f), 1 << 16)) {
            String line;
            while ((line = in.readLine()) != null) {
                int a = line.indexOf(' ');
                if (a < 0) continue;
                int b = line.indexOf(' ', a + 1);
                if (b < 0) continue;
                int c = line.indexOf(' ', b + 1);
                String v = c < 0 ? line.substring(b + 1) : line.substring(b + 1, c);
                try {
                    int us = Integer.parseInt(v.trim());
                    if (st.count == st.micros.length) {
                        st.micros = Arrays.copyOf(st.micros, st.micros.length * 2);
                    }
                    st.micros[st.count++] = us;
                    if (us > st.max) {
                        st.max = us;
                        st.worstLine = line;
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        }
    }

    private Bench() {}
}
