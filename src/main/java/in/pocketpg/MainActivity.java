package in.pocketpg;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.Arrays;
import java.util.Comparator;

/** Single-activity mobile console: status, setup, backups, connection, agent, SQL, logs. */
public class MainActivity extends Activity {
    private Engine engine;
    private Store store;
    private LinearLayout content;
    private LinearLayout tabBar;
    private TextView statusLine;
    private String tab = "overview";
    private final Handler handler = new Handler(Looper.getMainLooper());
    private EditText tokenField;
    private EditText sqlField;
    private EditText agentNameField;
    /** One automatic start per app process; a shown activity redraws often. */
    private static boolean autoStartTried = false;

    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            refreshStatus();
            if ("overview".equals(tab) || "agent".equals(tab)) render();
            else if ("perf".equals(tab)) updatePerf();
            handler.postDelayed(this, 3000);
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        engine = Engine.get(this);
        store = new Store(this);
        getWindow().setStatusBarColor(Ui.BG);
        buildRoot();
        handler.postDelayed(poll, 1200);
        handler.postDelayed(this::autoStart, 900);
    }

    /**
     * Opening the app is the whole setup: the runtime, the management API and
     * the tunnel start on their own. One attempt per process, and only while
     * nothing is running, so a deliberate Stop is not undone by a redraw.
     */
    private void autoStart() {
        if (autoStartTried) return;
        autoStartTried = true;
        if (!store.getBool("policy.autoStart", true)) return;
        // A deliberate power-off survives being looked at.
        if (!store.getBool("policy.powerOn", true)) return;
        if (PgService.active || engine.running()) return;
        Logs.add("boot", "auto-starting on launch");
        startServer();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshStatus();
        render();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    // ------------------------------------------------------------------- shell

    private void buildRoot() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.BG);
        root.setFitsSystemWindows(true);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        int p = Ui.dp(this, 16);
        header.setPadding(p, Ui.dp(this, 12), p, Ui.dp(this, 6));
        TextView title = Ui.text(this, "PocketPG", 22, Ui.TEXT);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        header.addView(title);
        statusLine = Ui.text(this, "…", 12, Ui.MUTED);
        header.addView(statusLine);
        root.addView(header);

        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        tabBar = new LinearLayout(this);
        tabBar.setOrientation(LinearLayout.HORIZONTAL);
        tabBar.setPadding(p, 0, p, Ui.dp(this, 4));
        String[][] tabs = {
                {"overview", "Overview"}, {"perf", "Perf"}, {"data", "Data"}, {"setup", "Setup"},
                {"backups", "Backups"}, {"connect", "Connect"}, {"agent", "Agent"},
                {"sql", "SQL"}, {"logs", "Diagnostics"},
        };
        for (String[] t : tabs) {
            android.widget.Button button = new android.widget.Button(this);
            button.setText(t[1]);
            button.setAllCaps(false);
            button.setTextSize(12);
            button.setTextColor(Ui.TEXT);
            button.setBackgroundColor(Color.TRANSPARENT);
            button.setPadding(Ui.dp(this, 10), Ui.dp(this, 4), Ui.dp(this, 10), Ui.dp(this, 4));
            button.setOnClickListener(v -> {
                tab = t[0];
                render();
            });
            tabBar.addView(button);
        }
        hs.addView(tabBar);
        root.addView(hs);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(p, 0, p, Ui.dp(this, 28));
        scroll.addView(content);
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
        render();
    }

    private void refreshStatus() {
        boolean pg = engine.postgresUp();
        boolean run = PgService.active;
        String state;
        int color;
        if (pg) {
            state = "PostgreSQL up";
            color = Ui.OK;
        } else if (run) {
            state = "Starting or degraded";
            color = Ui.WARN;
        } else {
            state = "Stopped";
            color = Ui.MUTED;
        }
        long up = engine.startedAt() == 0 ? 0 : (System.currentTimeMillis() - engine.startedAt()) / 1000;
        statusLine.setText(state + " · " + engine.stage()
                + (up > 0 ? " · up " + fmtDuration(up) : "")
                + (engine.lastError().isEmpty() ? "" : " · " + engine.lastError()));
        statusLine.setTextColor(color);
    }

    static String fmtDuration(long s) {
        long h = s / 3600, m = (s % 3600) / 60;
        if (h > 0) return h + "h " + m + "m";
        if (m > 0) return m + "m " + (s % 60) + "s";
        return s + "s";
    }

    private void render() {
        if (content == null) return;
        for (int i = 0; i < tabBar.getChildCount(); i++) {
            android.widget.Button bt = (android.widget.Button) tabBar.getChildAt(i);
            bt.setTextColor(i == Arrays.asList("overview", "perf", "data", "setup", "backups",
                    "connect", "agent", "sql", "logs").indexOf(tab) ? Ui.ACCENT : Ui.MUTED);
        }
        // Cached input fields belong to a card from the previous render. Adding
        // one back before its old parent is gone throws IllegalStateException.
        detach(tokenField);
        detach(sqlField);
        detach(agentNameField);
        detach(hostField);
        detach(cfApiField);
        detach(domainField);
        content.removeAllViews();
        try {
            switch (tab) {
                case "perf": perf(); break;
                case "data": data(); break;
                case "setup": setup(); break;
                case "backups": backups(); break;
                case "connect": connect(); break;
                case "agent": agent(); break;
                case "sql": sql(); break;
                case "logs": logs(); break;
                default: overview();
            }
        } catch (Exception e) {
            content.addView(Ui.body(this, "Could not render: " + e));
        }
    }

    // ---------------------------------------------------------------- overview

    private void overview() {
        JSONObject s = engine.status();
        boolean pg = s.optBoolean("postgres");
        boolean gw = s.optBoolean("gateway");
        boolean api = s.optBoolean("api");
        boolean tunnelConfigured = s.optBoolean("tunnelConfigured");
        boolean tunnelProc = s.optBoolean("tunnelProcess");

        LinearLayout state = Ui.card(this);
        state.addView(Ui.heading(this, "Database"));
        state.addView(Ui.kv(this, "PostgreSQL", pg ? "accepting connections" : "down",
                Ui.stateColor(pg)));
        state.addView(Ui.kv(this, "Version", s.optString("postgresVersion")
                + " (cluster " + s.optString("clusterMajor", "?") + ")", Ui.MUTED));
        state.addView(Ui.kv(this, "Active connections", String.valueOf(s.optInt("activeConnections", -1)), Ui.MUTED));
        state.addView(Ui.kv(this, "Uptime", fmtDuration(s.optLong("uptimeSeconds")), Ui.MUTED));
        content.addView(state);

        LinearLayout net = Ui.card(this);
        net.addView(Ui.heading(this, "Network"));
        net.addView(Ui.kv(this, "WSS gateway", gw ? "127.0.0.1:" + s.optInt("gatewayPort") : "down",
                Ui.stateColor(gw)));
        net.addView(Ui.kv(this, "Management API", api ? "127.0.0.1:" + s.optInt("apiPort") : "down",
                Ui.stateColor(api)));
        net.addView(Ui.kv(this, "Tunnel process", !tunnelConfigured ? "no token configured"
                        : tunnelProc ? "running" : "not running",
                tunnelConfigured ? Ui.stateColor(tunnelProc) : Ui.WARN));
        net.addView(Ui.body(this, "Tunnel reachability is proven only by a request through your hostname. "
                + "A running connector is not the same as a working route."));
        content.addView(net);

        LinearLayout ops = Ui.card(this);
        ops.addView(Ui.heading(this, "Runtime"));
        ops.addView(Ui.kv(this, "Storage free", (s.optLong("freeBytes") / 1048576) + " MB",
                s.optLong("freeBytes") < 900L * 1024 * 1024 ? Ui.WARN : Ui.MUTED));
        JSONObject b = s.optJSONObject("battery");
        if (b != null) {
            ops.addView(Ui.kv(this, "Battery", b.optInt("percent", -1) + "%", Ui.MUTED));
            ops.addView(Ui.kv(this, "Battery exempt", b.optBoolean("ignoringOptimizations") ? "yes" : "no",
                    b.optBoolean("ignoringOptimizations") ? Ui.OK : Ui.WARN));
            ops.addView(Ui.kv(this, "Device", b.optString("model") + " · Android "
                    + b.optString("androidRelease") + " (API " + b.optInt("androidSdk") + ")", Ui.MUTED));
        }
        JSONObject bk = s.optJSONObject("backup");
        if (bk != null) {
            ops.addView(Ui.kv(this, "Backups", "rolling " + bk.optInt("rollingCount")
                    + " · daily " + bk.optInt("dailyCount"), Ui.MUTED));
            ops.addView(Ui.kv(this, "Last backup", bk.optString("lastStatus", "never"),
                    bk.optString("lastStatus", "").startsWith("ok") ? Ui.OK : Ui.WARN));
        }
        content.addView(ops);

        LinearLayout actions = Ui.card(this);
        actions.addView(Ui.heading(this, "Control"));
        LinearLayout r1 = Ui.row(this);
        r1.addView(Ui.button(this, PgService.active ? "Restart" : "Start server", v -> startServer()));
        r1.addView(Ui.button(this, "Stop", v -> stopServer()));
        actions.addView(r1);
        actions.addView(Ui.body(this, "Stopping is explicit. Stops the tunnel, the gateway and PostgreSQL in that order."));
        content.addView(actions);
    }

    // -------------------------------------------------------------------- perf

    private TextView perfNow, perfLatency, perfSystem, perfGateway, perfBench;
    private Chart perfChart;
    private JSONObject lastBench;

    /**
     * The dashboard. Everything on this screen comes from Metrics, which samples
     * every 2.5 s, so opening the tab costs one cached read and never a query of
     * its own.
     */
    private void perf() {
        LinearLayout dash = Ui.card(this);
        dash.addView(Ui.heading(this, "Live"));
        perfNow = mono(13, Ui.TEXT);
        dash.addView(perfNow);
        perfLatency = mono(13, Ui.ACCENT);
        dash.addView(perfLatency);
        perfSystem = mono(12, Ui.MUTED);
        dash.addView(perfSystem);
        perfGateway = mono(12, Ui.MUTED);
        dash.addView(perfGateway);
        content.addView(dash);

        LinearLayout graph = Ui.card(this);
        graph.addView(Ui.heading(this, "Last five minutes"));
        perfChart = new Chart(this);
        perfChart.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 130)));
        graph.addView(perfChart);
        graph.addView(Ui.body(this, "Bars: commits per second. Line: p95 query latency "
                + "through the WebSocket gateway."));
        content.addView(graph);

        LinearLayout bench = Ui.card(this);
        bench.addView(Ui.heading(this, "Load test"));
        bench.addView(Ui.body(this, "Runs the bundled pgbench against a scratch database "
                + "(pocketpg_bench, never dumped). Real clients, real transactions; the "
                + "result is throughput and p50/p95/p99, plus the peak RAM, CPU and "
                + "temperature the phone reached while it ran. Expect the phone to get warm."));
        LinearLayout r1 = Ui.row(this);
        r1.addView(Ui.button(this, "20 clients · 30 s", v -> runBench(20, 30)));
        r1.addView(Ui.button(this, "60 clients · 60 s", v -> runBench(60, 60)));
        r1.addView(Ui.button(this, "120 clients · 60 s", v -> runBench(120, 60)));
        bench.addView(r1);
        perfBench = mono(12, Ui.MUTED);
        bench.addView(perfBench);
        content.addView(bench);

        if (engine.metrics == null) {
            content.addView(Ui.body(this, "Start the server to collect metrics."));
        }
        updatePerf();
    }

    private TextView mono(int size, int color) {
        TextView t = Ui.text(this, "…", size, color);
        t.setTypeface(android.graphics.Typeface.MONOSPACE);
        t.setPadding(0, Ui.dp(this, 2), 0, Ui.dp(this, 2));
        return t;
    }

    /** Refreshed in place by the 3 s poll, so the scroll position survives. */
    private void updatePerf() {
        Metrics m = engine.metrics;
        if (m == null || perfNow == null) return;
        JSONObject s = m.snapshot();
        JSONObject now = s.optJSONObject("now");
        JSONObject lat = s.optJSONObject("latency");
        JSONObject gwl = lat == null ? null : lat.optJSONObject("gateway");
        JSONObject apl = lat == null ? null : lat.optJSONObject("api");
        JSONObject sys = s.optJSONObject("system");
        JSONObject gw = s.optJSONObject("gateway");

        perfNow.setText("connections  " + now.optInt("connections") + "  ("
                + now.optInt("active") + " active, " + now.optInt("idle") + " idle, limit "
                + now.optInt("maxConnections") + ")\n"
                + "throughput   " + now.optDouble("tps", 0) + " tps · "
                + now.optLong("rowsPerSec") + " rows/s\n"
                + "cache hit    " + now.optDouble("cacheHitPct", 0) + "%\n"
                + "commits      " + now.optLong("commits") + " · deadlocks "
                + now.optLong("deadlocks") + "\n"
                + "data         " + (now.optLong("dataBytes") / 1048576) + " MB");

        perfLatency.setText("query  p50 " + pct(gwl, "p50Ms") + " ms · p95 " + pct(gwl, "p95Ms")
                + " ms · p99 " + pct(gwl, "p99Ms") + " ms\n"
                + "api    p50 " + pct(apl, "p50Ms") + " ms · p95 " + pct(apl, "p95Ms")
                + " ms · " + (gwl == null ? 0 : gwl.optLong("count")) + " samples");

        perfSystem.setText("RAM    " + sys.optDouble("ramUsedPct", 0) + "% used of "
                + sys.optLong("ramTotalMb") + " MB · postgres " + sys.optLong("postgresRssMb")
                + " MB\nCPU    " + sys.optDouble("cpuPct", 0) + "%\n"
                + "temp   " + (sys.optDouble("tempC", -1) < 0 ? "n/a"
                : sys.optDouble("tempC", 0) + " °C") + " (battery/thermal)\n"
                + "disk   " + (sys.optLong("freeBytes") / 1048576) + " MB free");

        perfGateway.setText("gateway  " + gw.optInt("open") + " open · "
                + gw.optLong("queries") + " queries · " + gw.optInt("tunnelsTotal") + " tunnels\n"
                + "tunnel   " + (gw.optLong("bytesIn") / 1048576) + " MB in · "
                + (gw.optLong("bytesOut") / 1048576) + " MB out\n"
                + guardLine(s));

        JSONObject h = s.optJSONObject("history");
        if (h != null && perfChart != null) {
            JSONArray tps = h.optJSONArray("tps");
            JSONArray p95 = h.optJSONArray("p95Ms");
            int n = tps == null ? 0 : tps.length();
            float[] a = new float[n];
            int[] b = new int[n];
            for (int i = 0; i < n; i++) {
                a[i] = (float) tps.optDouble(i);
                b[i] = p95 == null ? 0 : p95.optInt(i);
            }
            perfChart.setData(a, b);
        }

        if (perfBench != null) {
            if (lastBench == null) {
                perfBench.setText("No load test run yet on this screen.");
            } else if (!lastBench.optBoolean("ok")) {
                perfBench.setText("Last run failed: " + lastBench.optString("error"));
            } else {
                JSONObject peak = lastBench.optJSONObject("peak");
                perfBench.setText(lastBench.optInt("clients") + " clients · "
                        + lastBench.optInt("seconds") + " s → " + lastBench.optDouble("tps", 0)
                        + " tps\n" + lastBench.optLong("transactions") + " txns · p50 "
                        + lastBench.optInt("p50Ms") + " · p95 " + lastBench.optInt("p95Ms")
                        + " · p99 " + lastBench.optInt("p99Ms") + " · max "
                        + lastBench.optInt("maxMs") + " ms\npeak RAM "
                        + (peak == null ? "?" : peak.optDouble("ramUsedPct", 0) + "% · CPU "
                        + peak.optDouble("cpuPct", 0) + "% · " + peak.optDouble("tempC", 0) + " °C"));
            }
        }
    }

    private static String pct(JSONObject o, String key) {
        if (o == null) return "–";
        long n = o.optLong("count");
        if (n == 0) return "–";
        return String.valueOf(o.optInt(key));
    }

    /** One line that says whether the memory guard has given ground. */
    private static String guardLine(JSONObject s) {
        JSONObject g = s.optJSONObject("guard");
        JSONObject z = s.optJSONObject("sizing");
        if (g == null || z == null) return "";
        String state = g.optBoolean("degraded")
                ? "GUARD: free " + g.optLong("freeRamMb") + " MB, work_mem cut, tunnels paused"
                : "guard normal (free " + g.optLong("freeRamMb") + " MB, low-water "
                + g.optLong("lowWaterMb") + " MB)";
        return state + "\nbuffers  " + z.optLong("sharedBuffersMb") + " MB · work_mem "
                + z.optInt("workMemMb") + " MB · step " + z.optInt("sizeStep")
                + " · " + z.optInt("cores") + " cores";
    }

    private void runBench(int clients, int seconds) {
        new AlertDialog.Builder(this)
                .setTitle("Run a load test?")
                .setMessage(clients + " clients for " + seconds + " seconds against pocketpg_bench. "
                        + "The phone will use most of its CPU and RAM, and it gets warm. "
                        + "Your own site keeps working but will be slower while this runs.")
                .setPositiveButton("Run", (d, w) -> {
                    perfBench.setText("Running… " + clients + " clients for " + seconds + "s");
                    new Thread(() -> {
                        JSONObject r = Bench.run(engine, clients, seconds);
                        lastBench = r;
                        runOnUiThread(this::updatePerf);
                    }, "pocketpg-bench-ui").start();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    // -------------------------------------------------------------------- data

    /**
     * Databases, who is connected, and the sizing controls. Sizing is written
     * to disk immediately and applies at the next PostgreSQL start, which the
     * screen says out loud instead of pretending it is already live.
     */
    private void data() {
        LinearLayout dbs = Ui.card(this);
        dbs.addView(Ui.heading(this, "Databases"));
        JSONArray list = engine.databases();
        if (list.length() == 0) {
            dbs.addView(Ui.body(this, engine.postgresUp() ? "No databases reported."
                    : "Start the server to list databases."));
        }
        for (int i = 0; i < list.length(); i++) {
            JSONObject o = list.optJSONObject(i);
            if (o == null) continue;
            String name = o.optString("name");
            dbs.addView(Ui.text(this, name + "\n" + o.optString("size") + " · "
                    + o.optInt("connections") + " open · owner " + o.optString("owner"), 13, Ui.TEXT));
            if (Engine.reservedDb(name)) continue;
            LinearLayout row = Ui.row(this);
            row.addView(Ui.button(this, "Drop " + name, v -> confirmDrop(name)));
            dbs.addView(row);
        }
        dbs.addView(Ui.button(this, "Create database", v -> promptCreateDatabase()));
        dbs.addView(Ui.body(this, "Every database is dumped by both backup tiers. Names are "
                + "lowercase letters, digits and underscores. Dropping needs a confirmation here."));
        content.addView(dbs);

        JSONObject t = engine.tuning();
        LinearLayout tune = Ui.card(this);
        tune.addView(Ui.heading(this, "Capacity and tuning"));
        if (t.has("error")) {
            tune.addView(Ui.body(this, "Readings need a running server: " + t.optString("error")));
        } else {
            tune.addView(Ui.kv(this, "Connections", t.optInt("active", 0) + " active · "
                    + t.optInt("idle", 0) + " idle · limit " + t.optInt("maxConnections", 0), Ui.MUTED));
            tune.addView(Ui.kv(this, "Cache hit", t.optString("cacheHitPct", "?") + "%", Ui.MUTED));
            tune.addView(Ui.kv(this, "Commits", String.valueOf(t.optLong("commits", 0)), Ui.MUTED));
            tune.addView(Ui.kv(this, "Data", (t.optLong("dataBytes", 0) / 1048576) + " MB · device RAM "
                    + t.optLong("ramMb", 0) + " MB", Ui.MUTED));
            tune.addView(Ui.kv(this, "Shared buffers", t.optString("sharedBuffers", "?") + " · work_mem "
                    + t.optString("workMem", "?"), Ui.MUTED));
        }
        JSONObject sz = engine.sizing();
        tune.addView(Ui.kv(this, "Sized for", sz.optLong("ramMb") + " MB RAM · " + sz.optInt("cores")
                + " cores · memory step " + sz.optInt("sizeStep"), Ui.MUTED));
        tune.addView(Ui.kv(this, "wal_compression", sz.optBoolean("zstd") ? "zstd" : "pglz", Ui.MUTED));
        final boolean fast = engine.fastCommit();
        tune.addView(Ui.kv(this, "Durability", fast
                ? "fast: commits reply before the WAL flush (up to ~200 ms of commits can be lost on a sudden power loss)"
                : "strict: every commit is on disk before it returns", fast ? Ui.WARN : Ui.OK));
        tune.addView(Ui.button(this, fast ? "Use strict durability" : "Use fast commits", v -> {
            new AlertDialog.Builder(this)
                    .setTitle(fast ? "Strict durability" : "Fast commits?")
                    .setMessage(fast
                            ? "Commits will wait for the WAL flush again. Slower writes, nothing lost on power loss."
                            : "Writes get much faster, but a power cut can lose the last ~200 ms of committed "
                            + "transactions. Restart PostgreSQL to apply.")
                    .setPositiveButton("Apply", (d, w) -> {
                        try {
                            engine.setFastCommit(!fast);
                            toast("Saved — restart PostgreSQL to apply");
                            render();
                        } catch (Exception e) {
                            toast("Could not save: " + e.getMessage());
                        }
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
        }));
        final int current = engine.maxConnections();
        tune.addView(Ui.kv(this, "max_connections setting", String.valueOf(current), Ui.TEXT));
        LinearLayout row = Ui.row(this);
        row.addView(Ui.button(this, "−20", v -> setMaxConnections(engine.maxConnections() - 20)));
        row.addView(Ui.button(this, "+20", v -> setMaxConnections(engine.maxConnections() + 20)));
        row.addView(Ui.button(this, "Apply", v -> restartPostgres()));
        tune.addView(row);
        tune.addView(Ui.body(this, "Each connection costs memory, so the limit is kept between 20 and "
                + "400. The value is written at once and PostgreSQL reads it at startup; \"Apply\" "
                + "restarts PostgreSQL, which closes open connections."));
        content.addView(tune);

        LinearLayout conns = Ui.card(this);
        conns.addView(Ui.heading(this, "Open connections"));
        JSONArray list2 = engine.connections();
        if (list2.length() == 0) conns.addView(Ui.body(this, "No client connections."));
        for (int i = 0; i < Math.min(list2.length(), 20); i++) {
            JSONObject o = list2.optJSONObject(i);
            if (o == null) continue;
            conns.addView(Ui.text(this, o.optString("db") + " ← " + o.optString("usr")
                    + " @ " + o.optString("client") + " · " + o.optString("state")
                    + (o.optString("app").isEmpty() ? "" : " · " + o.optString("app")), 12, Ui.MUTED));
        }
        content.addView(conns);
    }

    private void promptCreateDatabase() {
        EditText input = new EditText(this);
        input.setHint("dating_site");
        input.setInputType(InputType.TYPE_CLASS_TEXT);
        input.setTextColor(Ui.TEXT);
        input.setHintTextColor(Ui.MUTED);
        new AlertDialog.Builder(this)
                .setTitle("New database")
                .setMessage("Lowercase letters, digits and underscores.")
                .setView(input)
                .setPositiveButton("Create", (d, w) -> new Thread(() -> {
                    Proc.Result r = Engine.get(this).createDatabase(
                            input.getText().toString().trim().toLowerCase(java.util.Locale.ROOT));
                    toastOnUi(r.ok() ? "Database created" : "Failed: " + r.tail(3).trim());
                    runOnUiThread(this::render);
                }).start())
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void confirmDrop(String name) {
        new AlertDialog.Builder(this)
                .setTitle("Drop " + name + "?")
                .setMessage("This deletes the database and everything in it. Backups already taken "
                        + "keep their copy. This cannot be undone.")
                .setPositiveButton("Drop", (d, w) -> new Thread(() -> {
                    Proc.Result r = Engine.get(this).dropDatabase(name);
                    toastOnUi(r.ok() ? name + " dropped" : "Failed: " + r.tail(3).trim());
                    runOnUiThread(this::render);
                }).start())
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void setMaxConnections(int value) {
        try {
            engine.setMaxConnections(value);
            toast("max_connections = " + engine.maxConnections() + " (restart to apply)");
            render();
        } catch (Exception e) {
            toast("Could not write settings: " + e.getMessage());
        }
    }

    private void restartPostgres() {
        new AlertDialog.Builder(this)
                .setTitle("Restart PostgreSQL?")
                .setMessage("Open connections are closed. Sizing changes take effect on start.")
                .setPositiveButton("Restart", (d, w) -> new Thread(() -> {
                    Engine e = Engine.get(this);
                    e.stopPostgres();
                    try {
                        e.startPostgres();
                    } catch (Exception ignored) {
                    }
                    boolean up = e.waitForPostgres(60000);
                    toastOnUi(up ? "PostgreSQL restarted" : "Restart failed — see Diagnostics");
                    runOnUiThread(this::render);
                }).start())
                .setNegativeButton("Cancel", null)
                .show();
    }

    // ------------------------------------------------------------------- setup

    private void setup() {
        LinearLayout intro = Ui.card(this);
        intro.addView(Ui.heading(this, "First run"));
        intro.addView(Ui.body(this, "The runtime is installed into app-private storage: a Termux-derived "
                + "prefix, PostgreSQL " + DownloadManifest.POSTGRES_VERSION + ", and cloudflared. "
                + "PostgreSQL runs natively, with no proot and no ptrace, so there is no syscall "
                + "trampoline in the way of the database. Every download is pinned by SHA-256 and "
                + "resumed if interrupted. Installation is idempotent and never touches an "
                + "existing cluster."));
        intro.addView(Ui.kv(this, "Prefix", engine.prefix.getPath(), Ui.MUTED));
        intro.addView(Ui.kv(this, "Data", engine.pgdata.getPath(), Ui.MUTED));
        intro.addView(Ui.kv(this, "ABI", String.valueOf(Installer.abi()), Ui.MUTED));
        content.addView(intro);

        LinearLayout install = Ui.card(this);
        install.addView(Ui.heading(this, "Install runtime"));
        boolean done = engine.installer.installed();
        install.addView(Ui.kv(this, "Status", done ? "installed" : "not installed",
                done ? Ui.OK : Ui.WARN));
        install.addView(Ui.button(this, done ? "Verify / repair" : "Download and install", v -> install()));
        install.addView(Ui.body(this, "Needs roughly 900 MB free. Interrupted downloads resume; "
                + "a checksum mismatch deletes only the bad partial file."));
        content.addView(install);

        LinearLayout reliability = Ui.card(this);
        reliability.addView(Ui.heading(this, "Reliability checklist"));
        boolean exempt = engine.battery().optBoolean("ignoringOptimizations");
        boolean boot = store.getBool("policy.bootStart", true);
        reliability.addView(Ui.kv(this, "Battery optimisation exemption",
                exempt ? "granted" : "not granted", exempt ? Ui.OK : Ui.WARN));
        reliability.addView(Ui.button(this, "Request exemption", v -> requestBatteryExemption()));
        reliability.addView(Ui.button(this, "Open battery settings", v -> {
            try {
                Intent i = new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
                startActivity(i);
            } catch (Exception e) {
                openAppSettings();
            }
        }));
        reliability.addView(Ui.kv(this, "Restart after reboot", boot ? "enabled" : "disabled",
                boot ? Ui.OK : Ui.MUTED));
        reliability.addView(Ui.button(this, boot ? "Disable boot start" : "Enable boot start", v -> {
            store.putBool("policy.bootStart", !boot);
            render();
        }));
        reliability.addView(Ui.body(this, "HyperOS / Poco: Battery → No restrictions, and lock the app "
                + "in the recent-apps view. These screens cannot be inspected programmatically, so this "
                + "row stays manual. Boot start needs the device unlocked once before the tunnel can "
                + "read its token from the keystore."));
        content.addView(reliability);

        LinearLayout power = Ui.card(this);
        power.addView(Ui.heading(this, "Power"));
        boolean on = engine.powered();
        power.addView(Ui.kv(this, "Database and gateway", on ? "running" : "off (API stays up)",
                on ? Ui.OK : Ui.WARN));
        power.addView(Ui.button(this, on ? "Turn off and save battery" : "Turn on", v -> togglePower()));
        power.addView(Ui.body(this, "Off stops PostgreSQL and releases the memory it reserves, plus "
                + "the gateway, the metrics sampler and the backup scheduler. Nothing is deleted. "
                + "The management API and the tunnel stay up, so an agent can turn it back on with "
                + "POST /v1/power; pass tunnel false there to stop the tunnel too, after which only "
                + "this button can wake it. The choice is remembered across reboots."));
        content.addView(power);
    }

    /** Turns the serving stack off or on without stopping the app or the API. */
    private void togglePower() {
        boolean turnOn = !engine.powered();
        toastOnUi(turnOn ? "Starting PostgreSQL…" : "Stopping PostgreSQL…");
        new Thread(() -> {
            org.json.JSONObject r = turnOn ? engine.powerOn() : engine.powerOff(false);
            toastOnUi(r.optBoolean("ok")
                    ? (turnOn ? "Stack is running" : "Stack is off; the API stays reachable")
                    : "Failed: " + r.optString("error"));
            runOnUiThread(this::render);
        }, "pocketpg-power-ui").start();
    }

    // ----------------------------------------------------------------- backups

    private void backups() {
        BackupEngine be = engine.backups;
        LinearLayout c = Ui.card(this);
        c.addView(Ui.heading(this, "Rolling (5 minute) tier"));
        if (be == null) {
            c.addView(Ui.body(this, "Start the server to enable the backup scheduler."));
        } else {
            JSONObject sum = be.summary();
            c.addView(Ui.kv(this, "Kept", sum.optInt("rollingCount") + " of "
                    + BackupEngine.ROLLING_KEEP + " sets", Ui.MUTED));
            c.addView(Ui.kv(this, "Databases per set", String.valueOf(sum.optInt("newestDatabases", 0)),
                    Ui.MUTED));
            c.addView(Ui.kv(this, "Last run", sum.optString("lastStatus", "never"),
                    sum.optString("lastStatus", "").startsWith("ok") ? Ui.OK : Ui.WARN));
            int age = sum.optInt("newestRollingAgeSeconds", -1);
            c.addView(Ui.kv(this, "Newest", age < 0 ? "none" : age + "s ago",
                    age < 0 || age > 420 ? Ui.WARN : Ui.OK));
            c.addView(Ui.button(this, "Back up now", v -> {
                new Thread(() -> {
                    JSONObject made = Engine.get(this).backups.runRolling("manual");
                    toastOnUi(made == null ? "Backup skipped or failed — see Diagnostics" : "Backup complete");
                    runOnUiThread(this::render);
                }).start();
            }));
            c.addView(Ui.body(this, "Five minutes is a best-effort interval, not a recovery-point "
                    + "guarantee. A run that overruns is reported, never stacked."));
        }
        content.addView(c);

        LinearLayout d = Ui.card(this);
        d.addView(Ui.heading(this, "Daily archive tier"));
        d.addView(Ui.body(this, "One archive per calendar day in Asia/Kolkata, taken at 23:55 "
                + "(or on the next healthy tick after a gap). Kept indefinitely, independently of "
                + "rolling cleanup. Indefinite retention also keeps deleted personal data — set a "
                + "retention window when you are ready."));
        if (be != null) {
            d.addView(Ui.button(this, "Create today's archive", v -> {
                new Thread(() -> {
                    Engine.get(this).backups.runDaily();
                    toastOnUi("Daily archive attempted");
                    runOnUiThread(this::render);
                }).start();
            }));
        }
        content.addView(d);

        LinearLayout format = Ui.card(this);
        format.addView(Ui.heading(this, "Format and export"));
        format.addView(Ui.body(this, "Every backup is plain SQL, gzipped: <database>.sql.gz. That is "
                + "the format `psql -f` loads anywhere, and it is what this app's own restore "
                + "rehearsal uses, so the rehearsal proves the export works. Owner and privileges "
                + "are stripped so the file restores as whoever you connect as."));
        format.addView(Ui.body(this, "Supabase runs PostgreSQL 17 and Neon runs 18, and a dump from "
                + "this server loads into both: the two lines a pg_dump 18 writes that an older "
                + "server rejects (SET transaction_timeout and the \\restrict marker) are removed as "
                + "the file is written. Import with `gunzip -c db.sql.gz | psql -d <target>` against "
                + "the project's direct connection string. There is no need to go back to 16."));
        format.addView(Ui.body(this, "Archives are not encrypted: they are ordinary SQL that any "
                + "Postgres host accepts. They live in app-private storage; export is an explicit "
                + "copy to a file you choose."));
        content.addView(format);

        LinearLayout list = Ui.card(this);
        list.addView(Ui.heading(this, "Archives"));
        if (be == null) {
            list.addView(Ui.body(this, "No backup engine yet."));
        } else {
            JSONArray items = be.list();
            if (items.length() == 0) list.addView(Ui.body(this, "Nothing archived yet."));
            for (int i = 0; i < Math.min(items.length(), 16); i++) {
                JSONObject o = items.optJSONObject(i);
                if (o == null) continue;
                String name = o.optString("database");
                long size = o.optLong("bytes");
                final String path = o.optString("path");
                TextView t = Ui.text(this, (o.optString("tier").equals("daily") ? "daily  " : "rolling  ")
                        + o.optString("set") + " · " + name + "\n" + (size / 1024) + " KB · "
                        + o.optString("modified"), 12, Ui.MUTED);
                t.setOnClickListener(v -> confirmRestore(path));
                t.setOnLongClickListener(v -> {
                    exportArchive(new File(engine.backupsDir, path));
                    return true;
                });
                list.addView(t);
            }
            list.addView(Ui.body(this, "Tap an archive for a restore rehearsal (restores into a "
                    + "scratch database, counts tables, then drops it). Long-press to export it "
                    + "with the system file picker."));
        }
        content.addView(list);
    }

    private void setupTunnel() {
        String api = cfApiField == null ? "" : cfApiField.getText().toString().trim();
        String domain = domainField == null ? "" : domainField.getText().toString().trim();
        if (api.isEmpty()) {
            toast("Paste the Cloudflare API token first");
            return;
        }
        toastOnUi("Talking to Cloudflare…");
        new Thread(() -> {
            Engine e = Engine.get(this);
            e.store.putSecret("cf.apiToken", api);
            JSONObject res = null;
            String failure = null;
            try {
                res = new Cloudflare(e).setup(api, domain);
            } catch (Exception ex) {
                failure = String.valueOf(ex.getMessage());
            }
            final JSONObject r = res != null ? res : errorJson(failure);
            if (r.optBoolean("ok") && PgService.active) e.restartTunnel();
            runOnUiThread(() -> {
                StringBuilder sb = new StringBuilder();
                JSONArray steps = r.optJSONArray("steps");
                for (int i = 0; steps != null && i < steps.length(); i++) {
                    JSONObject s = steps.optJSONObject(i);
                    if (s == null) continue;
                    sb.append(s.optBoolean("ok") ? "ok   " : "fail ").append(s.optString("step"))
                            .append(" — ").append(s.optString("detail")).append('\n');
                }
                if (!r.optBoolean("ok")) {
                    sb.append('\n').append(r.optString("error"));
                } else {
                    sb.append("\nConnector token stored. Restart the server if it was not running.");
                }
                new AlertDialog.Builder(this)
                        .setTitle(r.optBoolean("ok") ? "Cloudflare setup complete" : "Cloudflare setup failed")
                        .setMessage(sb.toString().trim())
                        .setPositiveButton("Close", null)
                        .show();
                render();
            });
        }).start();
    }

    private static JSONObject errorJson(String message) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("error", message == null ? "setup failed" : message);
        } catch (Exception ignored) {
        }
        return o;
    }

    private void confirmRestore(String path) {
        File f = new File(engine.backupsDir, path);
        new AlertDialog.Builder(this)
                .setTitle("Restore rehearsal")
                .setMessage("Decrypt and restore " + path + " into a scratch database, verify it, then "
                        + "drop it. The live database is not touched.")
                .setPositiveButton("Run", (d, w) -> new Thread(() -> {
                    JSONObject r = Engine.get(this).backups.rehearse(f);
                    runOnUiThread(() -> new AlertDialog.Builder(this)
                            .setTitle(r.optBoolean("ok") ? "Rehearsal succeeded" : "Rehearsal failed")
                            .setMessage("Tables restored: " + r.optString("tables", "?") + "\n\n"
                                    + r.optString("restoreOutput", r.optString("error", "")))
                            .setPositiveButton("Close", null).show());
                }).start())
                .setNegativeButton("Cancel", null)
                .show();
    }

    // ----------------------------------------------------------------- connect

    private void connect() {
        LinearLayout auto = Ui.card(this);
        auto.addView(Ui.heading(this, "Automatic setup"));
        auto.addView(Ui.body(this, "Paste an account API token (Account → Cloudflare Tunnel → Edit, "
                + "Zone → DNS → Edit on this zone, Zone → Zone → Read). The app then creates the named "
                + "tunnel with remote configuration, the two ingress rules and the proxied CNAMEs, and "
                + "stores the connector token it gets back. The token is kept in the keystore and never "
                + "written to the event log."));
        if (cfApiField == null) {
            cfApiField = new EditText(this);
            cfApiField.setHint("cfat_… API token");
            cfApiField.setTextSize(12);
            cfApiField.setTextColor(Ui.TEXT);
            cfApiField.setHintTextColor(Ui.MUTED);
            cfApiField.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            String saved = engine.store.getSecret("cf.apiToken");
            if (saved != null && !saved.isEmpty()) cfApiField.setText(saved);
        }
        auto.addView(cfApiField);
        if (domainField == null) {
            domainField = new EditText(this);
            domainField.setHint("your-domain.com");
            domainField.setTextSize(12);
            domainField.setTextColor(Ui.TEXT);
            domainField.setHintTextColor(Ui.MUTED);
            domainField.setText(store.get("cf.domain", ""));
        }
        auto.addView(domainField);
        auto.addView(Ui.button(this, "Create tunnel, routes and DNS", v -> setupTunnel()));
        auto.addView(Ui.body(this, "Re-running is safe: an existing pocketpg tunnel and its CNAMEs "
                + "are reused and their configuration replaced, not duplicated."));
        content.addView(auto);

        LinearLayout c = Ui.card(this);
        c.addView(Ui.heading(this, "Cloudflare connector token"));
        c.addView(Ui.body(this, "Paste the token for the named tunnel you created in the Cloudflare "
                + "dashboard (path A). A connector token starts an existing tunnel; it cannot create "
                + "routes or DNS records."));
        if (tokenField == null) {
            tokenField = new EditText(this);
            tokenField.setHint("eyJhIjoi… connector token");
            tokenField.setTextSize(12);
            tokenField.setTextColor(Ui.TEXT);
            tokenField.setHintTextColor(Ui.MUTED);
            tokenField.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            tokenField.setText(store.get("cf.tokenDraft", ""));
        }
        c.addView(tokenField);
        LinearLayout r = Ui.row(this);
        r.addView(Ui.button(this, "Save token", v -> {
            engine.setTunnelToken(tokenField.getText().toString());
            tokenField.setText("");
            store.remove("cf.tokenDraft");
            toast("Connector token saved in the keystore");
            if (PgService.active) toast("Restart the server to reconnect with it");
            render();
        }));
        r.addView(Ui.button(this, "Restart tunnel", v -> {
            new Thread(() -> {
                Engine e = Engine.get(this);
                e.stop();
                try {
                    e.start((s, p, d) -> { });
                } catch (Exception ex) {
                    Logs.warn("tunnel", String.valueOf(ex.getMessage()));
                }
                toastOnUi("Restarted");
            }).start();
        }));
        c.addView(r);
        c.addView(Ui.kv(this, "Stored token", Store.mask(engine.tunnelToken()), Ui.MUTED));
        content.addView(c);

        LinearLayout hosts = Ui.card(this);
        hosts.addView(Ui.heading(this, "Routes to create in Cloudflare"));
        String domain = store.get("cf.domain", "clgwalamatch.in");
        hosts.addView(Ui.body(this, "Named tunnel, two public hostnames, both protected by Cloudflare Access:"));
        hosts.addView(Ui.kv(this, "pg-gw." + domain, "→ http://127.0.0.1:8443  (WebSocket gateway)", Ui.MUTED));
        hosts.addView(Ui.kv(this, "pg-api." + domain, "→ http://127.0.0.1:8444  (management API)", Ui.MUTED));
        hosts.addView(Ui.body(this, "Nothing else is exposed. PostgreSQL stays on 127.0.0.1 and cannot be "
                + "reached directly: the gateway only accepts the one exact destination "
                + "127.0.0.1:5432 and only with a valid token."));

        if (hostField == null) {
            hostField = new EditText(this);
            hostField.setHint("pg-gw." + domain);
            hostField.setTextSize(12);
            hostField.setTextColor(Ui.TEXT);
            hostField.setHintTextColor(Ui.MUTED);
            hostField.setText(store.get("cf.gatewayHost", ""));
        }
        hosts.addView(hostField);
        hosts.addView(Ui.button(this, "Save gateway hostname", v -> {
            String h = hostField.getText().toString().replaceAll("^https?://", "").replaceAll("/$", "");
            store.put("cf.gatewayHost", h);
            toast("Saved");
            render();
        }));
        content.addView(hosts);

        LinearLayout vercel = Ui.card(this);
        vercel.addView(Ui.heading(this, "Vercel configuration"));
        JSONObject snip = engine.vercelSnippet();
        String code = "neonConfig.wsProxy = (host, port) => `" + snip.optString("neonConfig.wsProxy")
                + "`;\n"
                + "neonConfig.useSecureWebSocket = true;\n"
                + "neonConfig.pipelineConnect = false;\n"
                + "neonConfig.pipelineTLS = false;\n"
                + "neonConfig.webSocketConstructor = require('ws');";
        TextView codeView = Ui.text(this, code, 12, Ui.ACCENT);
        codeView.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 6));
        vercel.addView(codeView);
        vercel.addView(Ui.button(this, "Copy Vercel config", v -> copy(code, "Vercel config")));
        vercel.addView(Ui.body(this, "The gateway token travels as a header from your server-side "
                + "WebSocket client. Use a separate Cloudflare Access service token as well — those "
                + "must not be the database password."));
        content.addView(vercel);

        LinearLayout creds = Ui.card(this);
        creds.addView(Ui.heading(this, "Credentials"));
        creds.addView(Ui.kv(this, "Gateway token", Store.mask(engine.gatewayToken()), Ui.MUTED));
        creds.addView(Ui.button(this, "Reveal gateway token", v -> new AlertDialog.Builder(this)
                .setTitle("Gateway token")
                .setMessage(engine.gatewayToken())
                .setPositiveButton("Copy", (d, w) -> copy(engine.gatewayToken(), "gateway token"))
                .setNegativeButton("Close", null).show()));
        creds.addView(Ui.kv(this, "DB role", "postgres / pocketpg_ro", Ui.MUTED));
        creds.addView(Ui.button(this, "Reveal database password", v -> new AlertDialog.Builder(this)
                .setTitle("Database password")
                .setMessage(engine.dbPassword())
                .setPositiveButton("Copy", (d, w) -> copy(engine.dbPassword(), "password"))
                .setNegativeButton("Close", null).show()));
        content.addView(creds);
    }

    private EditText hostField;
    private EditText cfApiField;
    private EditText domainField;

    private static void detach(View v) {
        if (v == null) return;
        ViewGroup parent = v.getParent() instanceof ViewGroup ? (ViewGroup) v.getParent() : null;
        if (parent != null) parent.removeView(v);
    }

    // ------------------------------------------------------------------- agent

    private void agent() {
        LinearLayout c = Ui.card(this);
        c.addView(Ui.heading(this, "Scoped agent tokens"));
        if (agentNameField == null) {
            agentNameField = new EditText(this);
            agentNameField.setHint("token name, e.g. ops-agent");
            agentNameField.setTextSize(12);
            agentNameField.setTextColor(Ui.TEXT);
            agentNameField.setHintTextColor(Ui.MUTED);
        }
        c.addView(agentNameField);
        LinearLayout r = Ui.row(this);
        r.addView(Ui.button(this, "New read token", v -> makeToken("read", 30)));
        r.addView(Ui.button(this, "New backup token", v -> makeToken("backup", 30)));
        c.addView(r);
        LinearLayout r2 = Ui.row(this);
        r2.addView(Ui.button(this, "New exec token", v -> makeToken("exec", 30)));
        r2.addView(Ui.button(this, "New admin token", v -> makeToken("admin", 30)));
        c.addView(r2);
        c.addView(Ui.body(this, "Only a SHA-256 verifier is stored. The token is shown once. "
                + "Scopes stack: read (status, schema, bounded SELECT, logs) · backup (+ run a backup) "
                + "· exec (+ shell commands in the bundled prefix via POST /v1/exec) · admin (+ create/drop "
                + "database, tuning, load tests, approved maintenance). Token management, approvals and "
                + "/v1/credentials stay with the owner token, which is never issued to an agent."));
        c.addView(Ui.body(this, "Commands run as this app's own Linux user: the whole prefix (bash, "
                + "coreutils, psql, pg_dump) is on PATH, but there is no root, so other apps' data, "
                + "system settings and privileged ports stay out of reach."));
        JSONArray arr = engine.api == null ? new JSONArray() : engine.api.tokens();
        // Live tokens first; revoked ones are history, so they are capped and
        // never push the tokens that still work off the card.
        java.util.List<JSONObject> ordered = new java.util.ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && !o.optBoolean("revoked")) ordered.add(o);
        }
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && o.optBoolean("revoked")) ordered.add(o);
        }
        int shown = 0;
        for (JSONObject o : ordered) {
            if (shown++ >= 8) break;
            boolean revoked = o.optBoolean("revoked");
            long exp = o.optLong("expiresAt", 0);
            String line = o.optString("name") + " · " + o.optString("scope")
                    + (revoked ? " · revoked" : exp == 0 ? " · no expiry"
                    : " · expires " + new java.text.SimpleDateFormat("dd MMM", java.util.Locale.US)
                    .format(new java.util.Date(exp)));
            TextView t = Ui.text(this, line, 13, revoked ? Ui.MUTED : Ui.TEXT);
            t.setPadding(0, Ui.dp(this, 6), 0, 0);
            c.addView(t);
            if (!revoked) {
                c.addView(Ui.button(this, "Revoke " + o.optString("name"), v -> {
                    if (engine.api != null) engine.api.revokeToken(o.optString("id"));
                    render();
                }));
            }
        }
        if (ordered.size() > shown || (ordered.size() == shown && shown == 8)) {
            c.addView(Ui.body(this, (ordered.size() - Math.min(shown, 8)) + " older tokens not shown."));
        }
        if (ordered.isEmpty()) c.addView(Ui.body(this, "No tokens yet."));
        content.addView(c);

        LinearLayout ap = Ui.card(this);
        ap.addView(Ui.heading(this, "Pending approvals"));
        JSONArray pend = engine.api == null ? new JSONArray() : engine.api.pendingApprovals();
        if (pend.length() == 0) ap.addView(Ui.body(this, "Nothing waiting."));
        for (int i = 0; i < pend.length(); i++) {
            JSONObject o = pend.optJSONObject(i);
            if (o == null) continue;
            ap.addView(Ui.text(this, o.optString("category") + " → " + o.optString("target")
                    + " (" + o.optInt("expiresInSeconds") + "s left)", 13, Ui.WARN));
            ap.addView(Ui.button(this, "Approve " + o.optString("id"), v -> {
                if (engine.api != null) engine.api.approve(o.optString("id"));
                toast("Approved once; it expires in five minutes");
                render();
            }));
        }
        ap.addView(Ui.body(this, "Destructive requests are bound to one operation, expire in five "
                + "minutes and can only be granted here or with the owner token."));
        content.addView(ap);

        LinearLayout api = Ui.card(this);
        api.addView(Ui.heading(this, "API"));
        api.addView(Ui.body(this, "Versioned JSON at /v1. The OpenAPI document is served at "
                + "/v1/openapi.json."));
        api.addView(Ui.body(this, "The owner token is the full-control credential for /v1: database "
                + "create and drop, approvals, maintenance, credentials and load tests. Give agents "
                + "scoped tokens instead."));
        api.addView(Ui.button(this, "Reveal owner token", v -> new AlertDialog.Builder(this)
                .setTitle("Owner token")
                .setMessage(engine.ownerToken())
                .setPositiveButton("Copy", (d, w) -> copy(engine.ownerToken(), "owner token"))
                .setNegativeButton("Close", null).show()));
        content.addView(api);
    }

    private void makeToken(String scope, int days) {
        if (engine.api == null) {
            toast("Start the server first");
            return;
        }
        String name = agentNameField == null || agentNameField.getText().toString().trim().isEmpty()
                ? "agent" : agentNameField.getText().toString().trim();
        String plain = engine.api.createToken(name, scope, days);
        new AlertDialog.Builder(this)
                .setTitle("Token for " + name)
                .setMessage(plain + "\n\nCopy it now; it cannot be shown again.")
                .setPositiveButton("Copy", (d, w) -> copy(plain, "agent token"))
                .setNegativeButton("Close", null).show();
        render();
    }

    // --------------------------------------------------------------------- sql

    private void sql() {
        LinearLayout c = Ui.card(this);
        c.addView(Ui.heading(this, "Read-only SQL"));
        c.addView(Ui.body(this, "Runs as the pocketpg_ro role with a 5 second statement timeout and a "
                + "read-only transaction. The role, not a string check, is the boundary."));
        if (sqlField == null) {
            sqlField = new EditText(this);
            sqlField.setHint("select now();");
            sqlField.setTextSize(12);
            sqlField.setTextColor(Ui.TEXT);
            sqlField.setHintTextColor(Ui.MUTED);
            sqlField.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
            sqlField.setMinLines(3);
            sqlField.setTypeface(android.graphics.Typeface.MONOSPACE);
        }
        c.addView(sqlField);
        final TextView out = Ui.text(this, "", 11, Ui.ACCENT);
        out.setTypeface(android.graphics.Typeface.MONOSPACE);
        LinearLayout r = Ui.row(this);
        r.addView(Ui.button(this, "Run", v -> new Thread(() -> {
            Engine e = Engine.get(this);
            if (e.api == null) {
                runOnUiThread(() -> out.setText("Start the server first."));
                return;
            }
            JSONObject res = e.api.query(sqlField.getText().toString(), "owner", null);
            runOnUiThread(() -> out.setText(res.optBoolean("ok")
                    ? res.optString("rows") : "Error: " + res.optString("rows", res.optString("error"))));
        }).start()));
        r.addView(Ui.button(this, "Tables", v -> new Thread(() -> {
            Engine e = Engine.get(this);
            if (e.api == null) {
                runOnUiThread(() -> out.setText("Start the server first."));
                return;
            }
            JSONObject res = e.api.query("select table_schema, table_name, "
                    + "pg_size_pretty(pg_total_relation_size(format('%I.%I', table_schema, table_name))) as size "
                    + "from information_schema.tables where table_schema not in "
                    + "('pg_catalog','information_schema') order by 1,2", "owner", null);
            runOnUiThread(() -> out.setText(res.optBoolean("ok") ? res.optString("rows") : "Error"));
        }).start()));
        c.addView(r);
        c.addView(out);
        content.addView(c);
    }

    // -------------------------------------------------------------------- logs

    private void logs() {
        LinearLayout c = Ui.card(this);
        c.addView(Ui.heading(this, "Event log"));
        c.addView(Ui.body(this, "Tokens, passwords and connection strings are redacted before they reach "
                + "this list, the notification or any export."));
        TextView t = Ui.text(this, Logs.text().isEmpty() ? "(empty)" : Logs.text(), 11, Ui.MUTED);
        t.setTypeface(android.graphics.Typeface.MONOSPACE);
        c.addView(t);
        content.addView(c);

        LinearLayout engineLog = Ui.card(this);
        engineLog.addView(Ui.heading(this, "PostgreSQL log (tail)"));
        TextView pg = Ui.text(this, tailLog("postgres.log"), 10, Ui.MUTED);
        pg.setTypeface(android.graphics.Typeface.MONOSPACE);
        engineLog.addView(pg);
        engineLog.addView(Ui.heading(this, "initdb log (tail)"));
        TextView init = Ui.text(this, tailLog("initdb.log"), 10, Ui.MUTED);
        init.setTypeface(android.graphics.Typeface.MONOSPACE);
        engineLog.addView(init);
        engineLog.addView(Ui.heading(this, "Tunnel log (tail)"));
        TextView cf = Ui.text(this, tailLog("cloudflared.log"), 10, Ui.MUTED);
        cf.setTypeface(android.graphics.Typeface.MONOSPACE);
        engineLog.addView(cf);
        LinearLayout r = Ui.row(this);
        r.addView(Ui.button(this, "Copy diagnostics", v -> copy(Logs.text() + "\n\n"
                + tailLog("postgres.log") + "\n" + tailLog("cloudflared.log"), "diagnostics")));
        r.addView(Ui.button(this, "Clear log", v -> {
            Logs.clear();
            render();
        }));
        engineLog.addView(r);
        content.addView(engineLog);
    }

    private String tailLog(String name) {
        String s = Proc.tailText(new File(engine.logsDir, name), 4096);
        if (s.isEmpty()) return "(empty)";
        String[] lines = s.split("\n");
        StringBuilder sb = new StringBuilder();
        for (int i = Math.max(0, lines.length - 14); i < lines.length; i++) {
            sb.append(Logs.redact(lines[i])).append('\n');
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ export

    private static final int REQ_EXPORT = 41;
    private File pendingExport;

    /** Copies one archive out through the system file picker, byte for byte. */
    private void exportArchive(File f) {
        if (f == null || !f.isFile()) {
            toast("That archive is missing");
            return;
        }
        pendingExport = f;
        try {
            Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("application/gzip")
                    .putExtra(Intent.EXTRA_TITLE, f.getName());
            startActivityForResult(i, REQ_EXPORT);
        } catch (Exception e) {
            pendingExport = null;
            toast("No file picker available: " + e.getMessage());
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != REQ_EXPORT) return;
        Uri uri = data == null ? null : data.getData();
        File src = pendingExport;
        pendingExport = null;
        if (result != RESULT_OK || uri == null || src == null) return;
        new Thread(() -> {
            try (java.io.InputStream in = new java.io.FileInputStream(src);
                 java.io.OutputStream out = getContentResolver().openOutputStream(uri)) {
                if (out == null) throw new java.io.IOException("the picker returned no writable stream");
                byte[] buf = new byte[1 << 16];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            } catch (Exception e) {
                toastOnUi("Export failed: " + e.getMessage());
                return;
            }
            toastOnUi("Exported " + src.getName());
        }, "pocketpg-export").start();
    }

    // ----------------------------------------------------------------- actions

    private void startServer() {
        Intent i = new Intent(this, PgService.class).setAction(PgService.ACTION_START);
        if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(i);
        else startService(i);
        toast("Starting — progress appears in the notification");
        handler.postDelayed(() -> {
            refreshStatus();
            render();
        }, 2500);
    }

    private void stopServer() {
        new AlertDialog.Builder(this)
                .setTitle("Stop the server?")
                .setMessage("Stops the tunnel, the gateway and PostgreSQL. Running queries are cut off.")
                .setPositiveButton("Stop", (d, w) -> {
                    startService(new Intent(this, PgService.class).setAction(PgService.ACTION_STOP));
                    refreshStatus();
                    render();
                })
                .setNegativeButton("Cancel", null).show();
    }

    private void install() {
        toast("Installing… progress appears in the notification");
        startServer();
    }

    /**
     * One tap for the battery-optimisation exemption. HyperOS still has its own
     * per-app "no restrictions" switch, which no app can set for itself.
     */
    private void requestBatteryExemption() {
        try {
            startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName())));
        } catch (Exception e) {
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception e2) {
                openAppSettings();
            }
        }
    }

    private void openAppSettings() {
        Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + getPackageName()));
        startActivity(i);
    }

    private void copy(String text, String what) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("PocketPG " + what, text));
            toast(what + " copied");
        }
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    private void toastOnUi(String s) {
        runOnUiThread(() -> toast(s));
    }
}
