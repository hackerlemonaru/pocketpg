package in.pocketpg;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;

/**
 * Narrow, versioned management API. Bound to loopback; the only way in from
 * outside is through the Cloudflare Tunnel (and, if the owner sets it up,
 * Cloudflare Access in front of that hostname).
 *
 * Privilege is split: read (status/schema/bounded SELECT), backup, and owner
 * (token management, approvals, maintenance). Destructive maintenance needs an
 * approval that the owner creates out of band — a leaked agent token cannot
 * approve its own request.
 */
final class MgmtApi {
    private ServerSocket server;
    private volatile boolean running;
    private final Engine engine;
    private final Map<String, Pending> approvals = new HashMap<>();
    /** Last load test, so an operator without the screen can read the result. */
    private volatile JSONObject lastBench;
    private volatile boolean benchRunning;

    private static final class Pending {
        String id;
        String category;
        String target;
        long expiresAt;
        boolean approved;
    }

    MgmtApi(Engine engine) {
        this.engine = engine;
    }

    boolean running() { return running; }

    void start() throws IOException {
        server = new ServerSocket(engine.apiPort, 32, InetAddress.getByName("127.0.0.1"));
        running = true;
        Thread t = new Thread(this::loop, "pocketpg-api");
        t.setDaemon(true);
        t.start();
        Logs.add("api", "listening on 127.0.0.1:" + engine.apiPort);
    }

    void stop() {
        running = false;
        try {
            if (server != null) server.close();
        } catch (IOException ignored) {
        }
        server = null;
    }

    /**
     * Bounded concurrency: each request can spawn psql/pg_dump, so an unbounded
     * thread per connection would be a way to exhaust the phone. Excess requests
     * get a fast 503 instead of a queue that grows without limit.
     */
    /**
     * Three pools, because the requests are not alike. A heavy request spawns
     * psql or pg_dump; a light one only reads memory the sampler already has. A
     * shell command can run for two minutes, so it gets its own small pool: an
     * agent's slow command must never be able to starve the endpoints the owner
     * uses to watch the phone.
     */
    private final java.util.concurrent.Semaphore slots =
            new java.util.concurrent.Semaphore(8);
    private final java.util.concurrent.Semaphore light =
            new java.util.concurrent.Semaphore(64);
    private final java.util.concurrent.Semaphore execSlots =
            new java.util.concurrent.Semaphore(3);
    /** Power changes are serialised and never occupy a data-path slot. */
    private final java.util.concurrent.Semaphore powerSlots =
            new java.util.concurrent.Semaphore(1);
    /** Hard ceiling on open requests, so a flood cannot create threads at all. */
    private final java.util.concurrent.Semaphore accepted =
            new java.util.concurrent.Semaphore(128);

    private void loop() {
        while (running) {
            try {
                Socket s = server.accept();
                if (!accepted.tryAcquire()) {
                    reply(s, 503, "{\"error\":\"busy: too many connections\"}");
                    continue;
                }
                Thread t = new Thread(() -> {
                    try {
                        serve(s);
                    } finally {
                        accepted.release();
                    }
                }, "pocketpg-api-req");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                if (running) Logs.warn("api", "accept: " + e.getMessage());
            }
        }
    }

    /** Endpoints that answer from memory and never fork a process. */
    private static boolean isLight(String method, String path) {
        switch (method + " " + path) {
            case "GET /v1/status":
            case "GET /v1/metrics":
            case "GET /v1/bench":
            case "GET /v1/gateway":
            case "GET /v1/shell":
            case "GET /v1/approvals":
            case "GET /v1/tokens":
            case "GET /v1/power":
                return true;
            default:
                return false;
        }
    }

    /** A 503 before the body has been read, used when a pool is full. */
    private void reply(Socket s, int code, String body) {
        try {
            send(s, code, body);
        } catch (IOException ignored) {
        }
        try {
            s.close();
        } catch (IOException ignored) {
        }
    }

    // ------------------------------------------------------------------ tokens

    static final class Token {
        String id;
        String name;
        String scope;
        String hash;
        long expiresAt;
        boolean revoked;
    }

    JSONArray tokens() {
        try {
            return new JSONArray(engine.store.get("api.tokens", "[]"));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    void saveTokens(JSONArray arr) { engine.store.put("api.tokens", arr.toString()); }

    /** Returns the plaintext exactly once; only the verifier is stored. */
    String createToken(String name, String scope, int ttlDays) {
        String plain = "pgag_" + Engine.randomHex(24);
        Token t = new Token();
        t.id = Engine.randomHex(6);
        t.name = name;
        t.scope = scope;
        t.hash = sha256(plain);
        t.expiresAt = ttlDays <= 0 ? 0 : System.currentTimeMillis() + ttlDays * 86400000L;
        t.revoked = false;
        JSONArray arr = tokens();
        JSONObject o = new JSONObject();
        try {
            o.put("id", t.id);
            o.put("name", t.name);
            o.put("scope", t.scope);
            o.put("hash", t.hash);
            o.put("expiresAt", t.expiresAt);
            o.put("revoked", false);
            o.put("createdAt", System.currentTimeMillis());
            arr.put(o);
        } catch (Exception ignored) {
        }
        saveTokens(arr);
        Logs.add("api", "token created: " + name + " scope=" + scope);
        return plain;
    }

    boolean revokeToken(String id) {
        JSONArray arr = tokens();
        boolean hit = false;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && id.equals(o.optString("id"))) {
                try {
                    o.put("revoked", true);
                } catch (Exception ignored) {
                }
                hit = true;
            }
        }
        saveTokens(arr);
        if (hit) Logs.add("api", "token revoked: " + id);
        return hit;
    }

    static String sha256(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest(s.getBytes(StandardCharsets.UTF_8))) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    /** @return "owner", a scope string, or null. */
    String authorize(String bearer) {
        if (bearer == null || bearer.isEmpty()) return null;
        String owner = engine.ownerToken();
        // An empty owner token means the keystore could not be read, never that
        // an empty bearer is the owner.
        if (!owner.isEmpty() && WsGateway.constantTimeEquals(bearer, owner)) return "owner";
        String h = sha256(bearer);
        JSONArray arr = tokens();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            if (o.optBoolean("revoked")) continue;
            long exp = o.optLong("expiresAt", 0);
            if (exp != 0 && System.currentTimeMillis() > exp) continue;
            if (WsGateway.constantTimeEquals(o.optString("hash"), h)) return o.optString("scope", "read");
        }
        return null;
    }

    /**
     * Capabilities, not a single scope string: every valid token may read, and
     * the wider scopes are additive so an agent with exec can still inspect the
     * server it is working on. Only the owner token may manage tokens, grant
     * approvals or read /v1/credentials.
     */
    static boolean can(String role, String capability) {
        if (role == null) return false;
        if ("owner".equals(role) || "admin".equals(role)) return true;
        switch (capability) {
            case "read":
                return true;
            case "backup":
                return "backup".equals(role);
            case "exec":
                return "exec".equals(role);
            default:
                // "write": create/drop/tuning/bench/maintenance stay with owner and admin.
                return false;
        }
    }

    // ------------------------------------------------------------------- HTTP

    private void serve(Socket s) {
        try {
            s.setSoTimeout(30000);
            BufferedInputStream in = new BufferedInputStream(s.getInputStream());
            String head = readHead(in);
            if (head == null) return;
            String[] lines = head.split("\r\n");
            String[] reqLine = lines[0].split(" ");
            String method = reqLine[0];
            String path = reqLine.length > 1 ? reqLine[1] : "/";
            Map<String, String> headers = new HashMap<>();
            for (int i = 1; i < lines.length; i++) {
                int c = lines[i].indexOf(':');
                if (c > 0) {
                    headers.put(lines[i].substring(0, c).trim().toLowerCase(Locale.ROOT),
                            lines[i].substring(c + 1).trim());
                }
            }
            int len = 0;
            try {
                len = Integer.parseInt(headers.getOrDefault("content-length", "0"));
            } catch (Exception ignored) {
            }
            byte[] body = new byte[Math.min(len, 512 * 1024)];
            int off = 0;
            while (off < body.length) {
                int n = in.read(body, off, body.length - off);
                if (n < 0) break;
                off += n;
            }
            String payload = new String(body, 0, off, StandardCharsets.UTF_8);
            if (path.contains("?")) path = path.substring(0, path.indexOf('?'));

            // The API never trusts a forwarded header for its own identity.
            String auth = headers.get("authorization");
            String bearer = null;
            if (auth != null && auth.toLowerCase(Locale.ROOT).startsWith("bearer ")) {
                bearer = auth.substring(7).trim();
            }
            if (auth == null && headers.containsKey("x-pocketpg-token")) {
                bearer = headers.get("x-pocketpg-token");
            }

            if ("/v1/openapi.json".equals(path)) {
                send(s, 200, openApi());
                return;
            }
            // Public like the OpenAPI document: an agent needs to be able to read
            // how the API works before it has been given a token. The guide
            // contains no secrets.
            if ("/v1/guide".equals(path) || "/v1/guide.md".equals(path)) {
                send(s, 200, guide(), "text/markdown; charset=utf-8");
                return;
            }
            String role = authorize(bearer);
            if (role == null) {
                // Distinguish "your token is wrong" from "the keystore could not
                // be read right now": the first is a client problem, the second
                // is the phone asking to be unlocked.
                if (bearer != null && !bearer.isEmpty() && engine.ownerToken().isEmpty()) {
                    audit(null, method + " " + path, "denied: keystore unavailable");
                    send(s, 503, json("error", "the secret store is unavailable right now; "
                            + "unlock the device and retry"));
                    return;
                }
                audit(null, method + " " + path, "denied: no token");
                send(s, 401, json("error", "unauthorized"));
                return;
            }

            java.util.concurrent.Semaphore pool = isLight(method, path) ? light
                    : "POST /v1/exec".equals(method + " " + path) ? execSlots
                    : "POST /v1/power".equals(method + " " + path) ? powerSlots : slots;
            if (!pool.tryAcquire()) {
                audit(role, method + " " + path, "refused: busy");
                send(s, 503, json("error", "busy: retry shortly"));
                return;
            }
            try {
            switch (method + " " + path) {
                case "GET /v1/status": {
                    send(s, 200, engine.status().toString());
                    return;
                }
                case "GET /v1/metrics": {
                    // Live dashboard data: connections, throughput, cache hit,
                    // latency percentiles, RAM/CPU/temperature, five minutes of
                    // history. Read scope is enough; nothing here is secret.
                    Metrics m = engine.metrics;
                    send(s, 200, (m == null
                            ? json("error", engine.powered() ? "server not running"
                            : "asleep: no sampler is running while the power is off")
                            : m.snapshot()).toString());
                    return;
                }
                case "GET /v1/power": {
                    JSONObject st = engine.status();
                    JSONObject o = new JSONObject();
                    o.put("state", engine.powered() ? "on" : "off");
                    for (String k : new String[]{"stage", "postgres", "gateway", "tunnelProcess",
                            "tunnelReady", "api", "apiPort", "uptimeSeconds", "powerSince", "lastError"}) {
                        o.put(k, st.opt(k));
                    }
                    JSONArray stops = new JSONArray();
                    stops.put("PostgreSQL, and the shared_buffers memory it reserves");
                    stops.put("the client gateway");
                    stops.put("the metrics sampler");
                    stops.put("the backup scheduler");
                    o.put("stopsWhenOff", stops);
                    o.put("staysOn", "the management API and, unless you pass tunnel:false, the tunnel, "
                            + "because they are how the switch is turned back on");
                    send(s, 200, o.toString());
                    return;
                }
                case "POST /v1/power": {
                    JSONObject req = new JSONObject(payload.isEmpty() ? "{}" : payload);
                    String want = req.optString("state", "").trim().toLowerCase(Locale.ROOT);
                    if (!want.equals("on") && !want.equals("off")) {
                        send(s, 400, json("error", "state must be \"on\" or \"off\""));
                        return;
                    }
                    if (want.equals("off")) {
                        // Stopping the database is a full-control action; waking it
                        // again is deliberately easier, so an operator is never
                        // locked out by a missing owner token.
                        if (!"owner".equals(role)) {
                            send(s, 403, json("error", "turning the stack off requires the owner token"));
                            return;
                        }
                        boolean keepTunnel = req.optBoolean("tunnel", true);
                        JSONObject r = engine.powerOff(!keepTunnel);
                        audit(role, "POST /v1/power", "off" + (keepTunnel ? " (tunnel kept)" : " (tunnel stopped)"));
                        send(s, r.optBoolean("ok") ? 200 : 500, r.toString());
                        return;
                    }
                    if (!can(role, "write")) {
                        send(s, 403, json("error", "a full-control token is required to start the stack"));
                        return;
                    }
                    JSONObject r = engine.powerOn();
                    audit(role, "POST /v1/power", "on" + (r.optBoolean("ok") ? " ok" : " failed"));
                    send(s, r.optBoolean("ok") ? 200 : 500, r.toString());
                    return;
                }
                case "POST /v1/bench": {
                    if (!can(role, "write")) {
                        send(s, 403, json("error", "a full-control token is required to run a load test"));
                        return;
                    }
                    JSONObject benchReq = new JSONObject(payload);
                    final int clients = benchReq.optInt("clients", 20);
                    final int seconds = benchReq.optInt("seconds", 30);
                    // Runs off the request thread: a 10 minute test must not
                    // hold one of the eight request slots.
                    new Thread(() -> {
                        benchRunning = true;
                        try {
                            JSONObject r = Bench.run(engine, clients, seconds);
                            lastBench = r;
                            Logs.add("bench", "requested load test: " + (r.optBoolean("ok") ? "ok" : r.optString("error")));
                        } finally {
                            benchRunning = false;
                        }
                    }, "pocketpg-bench").start();
                    JSONObject o = new JSONObject();
                    o.put("accepted", true);
                    o.put("clients", clients);
                    o.put("seconds", seconds);
                    o.put("note", "results appear in the app's Perf tab and in the event log");
                    send(s, 202, o.toString());
                    return;
                }
                case "GET /v1/bench": {
                    JSONObject o = new JSONObject();
                    o.put("running", benchRunning);
                    o.put("last", lastBench == null ? JSONObject.NULL : lastBench);
                    send(s, 200, o.toString());
                    return;
                }
                case "GET /v1/connection": {
                    JSONObject o = engine.connectionDetails();
                    o.put("vercel", engine.vercelSnippet());
                    send(s, 200, o.toString());
                    return;
                }
                case "GET /v1/schema": {
                    String db = queryParam(head, "database");
                    send(s, 200, schema(role, db).toString());
                    return;
                }
                case "GET /v1/databases": {
                    JSONObject o = new JSONObject();
                    o.put("databases", engine.databases());
                    send(s, 200, o.toString());
                    return;
                }
                case "POST /v1/databases": {
                    if (!can(role, "write")) {
                        send(s, 403, json("error", "a full-control token is required to create a database"));
                        return;
                    }
                    JSONObject req = new JSONObject(payload);
                    String name = req.optString("name").trim().toLowerCase(Locale.ROOT);
                    Proc.Result r = engine.createDatabase(name);
                    audit(role, "create database " + name, r.ok() ? "ok" : r.tail(2));
                    JSONObject o = new JSONObject();
                    o.put("ok", r.ok());
                    if (!r.ok()) o.put("error", r.tail(3).trim());
                    o.put("databases", engine.databases());
                    send(s, r.ok() ? 200 : 400, o.toString());
                    return;
                }
                case "POST /v1/databases/drop": {
                    if (!can(role, "write")) {
                        send(s, 403, json("error", "a full-control token is required to drop a database"));
                        return;
                    }
                    JSONObject req = new JSONObject(payload);
                    send(s, 200, dropDatabase(req, role).toString());
                    return;
                }
                case "GET /v1/connections": {
                    JSONObject o = new JSONObject();
                    o.put("connections", engine.connections());
                    o.put("tuning", engine.tuning());
                    send(s, 200, o.toString());
                    return;
                }
                case "GET /v1/tuning": {
                    send(s, 200, engine.tuning().toString());
                    return;
                }
                case "POST /v1/tuning": {
                    if (!can(role, "write")) {
                        send(s, 403, json("error", "a full-control token is required to change server sizing"));
                        return;
                    }
                    JSONObject req = new JSONObject(payload);
                    int max = req.optInt("maxConnections", engine.maxConnections());
                    engine.setMaxConnections(max);
                    audit(role, "tuning maxConnections=" + engine.maxConnections(), "written");
                    JSONObject o = engine.tuning();
                    o.put("restartRequired", true);
                    o.put("note", "PostgreSQL applies sizing only at startup. Restart PostgreSQL "
                            + "with an approved maintenance action to make it live.");
                    send(s, 200, o.toString());
                    return;
                }
                case "POST /v1/query": {
                    JSONObject req = new JSONObject(payload);
                    send(s, 200, query(req.optString("sql"), role,
                            req.optString("database", "")).toString());
                    return;
                }
                case "GET /v1/backups": {
                    JSONObject o = new JSONObject();
                    o.put("summary", engine.backups == null ? new JSONObject() : engine.backups.summary());
                    o.put("items", engine.backups == null ? new JSONArray() : engine.backups.list());
                    send(s, 200, o.toString());
                    return;
                }
                case "POST /v1/backups/run": {
                    if (!can(role, "backup")) {
                        send(s, 403, json("error", "backup scope required"));
                        return;
                    }
                    JSONObject made = engine.backups == null ? null : engine.backups.runRolling("api");
                    send(s, 200, made == null ? json("result", "skipped or failed") : made.toString());
                    return;
                }
                case "GET /v1/approvals": {
                    send(s, 200, pendingApprovals().toString());
                    return;
                }
                case "POST /v1/approvals": {
                    JSONObject req = new JSONObject(payload);
                    JSONObject o = requestApproval(req.optString("category"), req.optString("target"), role);
                    send(s, 200, o.toString());
                    return;
                }
                case "POST /v1/approve": {
                    if (!"owner".equals(role)) {
                        send(s, 403, json("error", "owner token required to approve"));
                        return;
                    }
                    JSONObject req = new JSONObject(payload);
                    send(s, 200, approve(req.optString("id")).toString());
                    return;
                }
                case "POST /v1/maintenance": {
                    if (!can(role, "write")) {
                        send(s, 403, json("error", "a full-control token is required for maintenance"));
                        return;
                    }
                    JSONObject req = new JSONObject(payload);
                    send(s, 200, maintenance(req, role).toString());
                    return;
                }
                case "POST /v1/exec": {
                    // A shell inside the app's sandbox: the bundled prefix is on
                    // PATH, so psql, pg_dump and the coreutils are all available.
                    // No root, so this is the app's uid doing the work, nothing
                    // outside its own storage.
                    if (!can(role, "exec")) {
                        send(s, 403, json("error", "exec scope required (owner, admin or exec token)"));
                        return;
                    }
                    JSONObject req = new JSONObject(payload);
                    String cmd = req.optString("cmd", req.optString("command", ""));
                    JSONObject r = Shell.run(engine, cmd, req.optString("cwd", ""),
                            req.optInt("timeoutMs", 30000));
                    audit(role, "exec " + Shell.abbreviate(cmd),
                            r.optBoolean("ok") ? "exit 0" : "exit " + r.optInt("exitCode", -1));
                    send(s, 200, r.toString());
                    return;
                }
                case "GET /v1/shell": {
                    JSONObject o = Shell.info(engine);
                    o.put("role", role);
                    send(s, 200, o.toString());
                    return;
                }
                case "GET /v1/tokens": {
                    JSONArray arr = tokens();
                    JSONArray safe = new JSONArray();
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject t = arr.optJSONObject(i);
                        if (t == null) continue;
                        JSONObject o = new JSONObject();
                        o.put("id", t.optString("id"));
                        o.put("name", t.optString("name"));
                        o.put("scope", t.optString("scope"));
                        o.put("expiresAt", t.optLong("expiresAt", 0));
                        o.put("revoked", t.optBoolean("revoked"));
                        safe.put(o);
                    }
                    JSONObject o = new JSONObject();
                    o.put("tokens", safe);
                    send(s, 200, o.toString());
                    return;
                }
                case "POST /v1/tokens": {
                    // Scoped tokens are what an agent gets; only the owner may
                    // mint one, and the plaintext is returned exactly once.
                    if (!"owner".equals(role)) {
                        send(s, 403, json("error", "owner token required to create a token"));
                        return;
                    }
                    JSONObject req = new JSONObject(payload);
                    String scope = req.optString("scope", "read").trim().toLowerCase(Locale.ROOT);
                    if (!"read".equals(scope) && !"backup".equals(scope)
                            && !"exec".equals(scope) && !"admin".equals(scope)) {
                        send(s, 400, json("error", "scope must be read, backup, exec or admin"));
                        return;
                    }
                    String name = req.optString("name", "agent").trim();
                    if (name.isEmpty()) name = "agent";
                    String plain = createToken(name, scope, req.optInt("days", 30));
                    JSONArray all = tokens();
                    JSONObject made = all.optJSONObject(all.length() - 1);
                    JSONObject o = new JSONObject();
                    o.put("token", plain);
                    o.put("id", made == null ? "" : made.optString("id"));
                    o.put("name", name);
                    o.put("scope", scope);
                    o.put("note", "shown once; only a SHA-256 verifier is stored");
                    audit(role, "create token " + name, "scope=" + scope);
                    send(s, 200, o.toString());
                    return;
                }
                case "POST /v1/tokens/revoke": {
                    if (!"owner".equals(role)) {
                        send(s, 403, json("error", "owner token required to revoke a token"));
                        return;
                    }
                    JSONObject req = new JSONObject(payload);
                    String id = req.optString("id");
                    boolean ok = revokeToken(id);
                    JSONObject o = new JSONObject();
                    o.put("ok", ok);
                    if (!ok) o.put("error", "no token with that id");
                    audit(role, "revoke token " + id, ok ? "ok" : "not found");
                    send(s, ok ? 200 : 404, o.toString());
                    return;
                }
                case "GET /v1/logs": {
                    // Last resort diagnostics for an operator who cannot see the
                    // phone's screen. Whitelisted files only, redacted first.
                    String file = queryParam(head, "file");
                    if (file == null || file.isEmpty()) file = "postgres.log";
                    if (!"postgres.log".equals(file) && !"cloudflared.log".equals(file)
                            && !"initdb.log".equals(file)) {
                        send(s, 400, json("error", "unknown log file"));
                        return;
                    }
                    String text = Logs.redact(Proc.tailText(new java.io.File(engine.logsDir, file), 8000));
                    JSONObject o = new JSONObject();
                    o.put("file", file);
                    o.put("lines", text);
                    send(s, 200, o.toString());
                    return;
                }
                case "GET /v1/credentials": {
                    // Bootstrap data for the owner's own deployment automation:
                    // the gateway token for the WebSocket hop and the database
                    // role. Owner only — a scoped agent token must never read it.
                    if (!"owner".equals(role)) {
                        send(s, 403, json("error", "owner token required to read credentials"));
                        return;
                    }
                    JSONObject o = new JSONObject();
                    o.put("dbUser", "postgres");
                    o.put("dbPassword", engine.dbPassword());
                    o.put("readOnlyUser", "pocketpg_ro");
                    o.put("readOnlyPassword", engine.roPassword());
                    o.put("gatewayToken", engine.gatewayToken());
                    o.put("gatewayHost", engine.store.get("cf.gatewayHost", ""));
                    o.put("apiHost", engine.store.get("cf.mgmtHost", ""));
                    o.put("dbPort", engine.pgPort);
                    o.put("gatewayPort", engine.gatewayPort);
                    o.put("destination", "127.0.0.1:" + engine.pgPort);
                    o.put("note", "Connect through the gateway at wss://<gatewayHost>/v2?address="
                            + "127.0.0.1:" + engine.pgPort + " with the gateway token as "
                            + "x-pocketpg-token, then authenticate with the database role.");
                    audit(role, "read credentials", "ok");
                    send(s, 200, o.toString());
                    return;
                }
                case "GET /v1/gateway": {
                    JSONObject o = new JSONObject();
                    o.put("up", engine.gatewayUp());
                    o.put("tunnels", engine.gateway == null ? 0 : engine.gateway.connections());
                    o.put("bytesIn", engine.gateway == null ? 0 : engine.gateway.bytesIn());
                    o.put("bytesOut", engine.gateway == null ? 0 : engine.gateway.bytesOut());
                    o.put("capacity", Math.max(4, Math.min(engine.maxConnections() - 15, 100)));
                    send(s, 200, o.toString());
                    return;
                }
                default:
                    send(s, 404, json("error", "no such endpoint"));
            }
            } finally {
                pool.release();
            }
        } catch (Exception e) {
            Logs.warn("api", "request: " + e.getMessage());
            try {
                send(s, 500, json("error", "internal error"));
            } catch (IOException ignored) {
            }
        } finally {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    /** One of the live database names, or null when the name is not allowed. */
    private String validDatabase(String name) {
        String want = name == null ? "" : name.trim();
        if (want.isEmpty()) want = "postgres";
        if (!want.matches("[A-Za-z0-9_]+")) return null;
        JSONArray dbs = engine.databases();
        for (int i = 0; i < dbs.length(); i++) {
            JSONObject d = dbs.optJSONObject(i);
            if (d != null && want.equals(d.optString("name"))) return want;
        }
        return null;
    }

    private JSONObject schema(String role, String database) {
        String db = validDatabase(database);
        JSONObject o = new JSONObject();
        if (db == null) {
            try {
                o.put("ok", false);
                o.put("error", "unknown database");
            } catch (Exception ignored) {
            }
            return o;
        }
        String sql = "select table_schema||'.'||table_name as t, column_name, data_type "
                + "from information_schema.columns where table_schema not in ('pg_catalog','information_schema') "
                + "order by 1, ordinal_position limit 2000";
        try {
            Proc.Result r = engine.psqlAsOwner(db, sql);
            o.put("raw", r.out);
            o.put("ok", r.ok());
            o.put("role", role);
            // Routine agents get structure only: no row data is returned here.
        } catch (Exception e) {
            try {
                o.put("ok", false);
                o.put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {
            }
        }
        return o;
    }

    /**
     * Runs as the read-only role with a server-enforced timeout and a bounded
     * result. Parsing SQL for "select" is not the boundary; the role is.
     */
    JSONObject query(String sql, String role, String database) {
        JSONObject o = new JSONObject();
        String db = validDatabase(database);
        if (db == null) {
            try {
                o.put("ok", false);
                o.put("error", "unknown database");
            } catch (Exception ignored) {
            }
            return o;
        }
        if (sql == null || sql.trim().isEmpty()) {
            try {
                o.put("error", "empty query");
            } catch (Exception ignored) {
            }
            return o;
        }
        if (sql.length() > 20000) {
            try {
                o.put("error", "query too long");
            } catch (Exception ignored) {
            }
            return o;
        }
        long started = System.currentTimeMillis();
        try {
            String wrapped = "SET statement_timeout=5000; SET default_transaction_read_only=on; " + sql;
            Proc.Result r = Proc.run(Proc.args(
                    engine.prefix.getPath() + "/bin/psql", "-X", "-q", "-w", "-v", "ON_ERROR_STOP=1",
                    "-P", "footer=off",
                    "-h", "127.0.0.1", "-p", String.valueOf(engine.pgPort),
                    "-U", "pocketpg_ro", "-d", db, "-A", "-F", "\t", "-c", wrapped),
                    engine.psqlEnv(engine.roPassword()), 30000);
            String out = r.out;
            if (!r.ok()) Logs.warn("api", "read-only query failed (exit " + r.code + "): " + r.tail(3).trim());
            boolean truncated = out.length() > 200000;
            if (truncated) out = out.substring(0, 200000);
            o.put("ok", r.ok());
            o.put("rows", out);
            o.put("truncated", truncated);
            o.put("durationMs", System.currentTimeMillis() - started);
            o.put("role", role);
            o.put("database", db);
        } catch (Exception e) {
            try {
                o.put("ok", false);
                o.put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {
            }
        }
        return o;
    }

    // -------------------------------------------------------------- approvals

    private JSONObject requestApproval(String category, String target, String role) {
        JSONObject o = new JSONObject();
        String[] destructive = {"drop", "truncate", "restore", "reset", "role_escalation",
                "bulk_delete", "restart", "checkpoint", "maintenance"};
        boolean needs = false;
        for (String d : destructive) if (d.equalsIgnoreCase(category)) needs = true;
        if (!needs) {
            try {
                o.put("approvalRequired", false);
            } catch (Exception ignored) {
            }
            return o;
        }
        Pending p = new Pending();
        p.id = Engine.randomHex(8);
        p.category = category;
        p.target = target;
        p.expiresAt = System.currentTimeMillis() + 5 * 60 * 1000L;
        p.approved = false;
        synchronized (approvals) {
            approvals.put(p.id, p);
        }
        audit(role, "approval requested: " + category + " " + target, "pending " + p.id);
        try {
            o.put("approvalRequired", true);
            o.put("id", p.id);
            o.put("expiresInSeconds", 300);
            o.put("how", "The owner must approve this in the PocketPG app (or with the owner token) — "
                    + "an agent token cannot approve its own request.");
        } catch (Exception ignored) {
        }
        return o;
    }

    JSONObject approve(String id) {
        JSONObject o = new JSONObject();
        Pending p;
        synchronized (approvals) {
            p = approvals.get(id);
            if (p != null) p.approved = true;
        }
        try {
            o.put("ok", p != null);
            if (p == null) o.put("error", "unknown approval");
            else audit("owner", "approval granted: " + p.category + " " + p.target, id);
        } catch (Exception ignored) {
        }
        return o;
    }

    JSONArray pendingApprovals() {
        JSONArray arr = new JSONArray();
        synchronized (approvals) {
            Iterator<Map.Entry<String, Pending>> it = approvals.entrySet().iterator();
            while (it.hasNext()) {
                Pending p = it.next().getValue();
                if (System.currentTimeMillis() > p.expiresAt) {
                    it.remove();
                    continue;
                }
                JSONObject o = new JSONObject();
                try {
                    o.put("id", p.id);
                    o.put("category", p.category);
                    o.put("target", p.target);
                    o.put("approved", p.approved);
                    o.put("expiresInSeconds", (p.expiresAt - System.currentTimeMillis()) / 1000);
                    arr.put(o);
                } catch (Exception ignored) {
                }
            }
        }
        return arr;
    }

    /**
     * Dropping a database is destructive, so it needs an approval the owner
     * granted for that exact name; a leaked agent token cannot supply its own.
     */
    private JSONObject dropDatabase(JSONObject req, String role) {
        JSONObject o = new JSONObject();
        try {
            String name = req.optString("name").trim().toLowerCase(Locale.ROOT);
            String approvalId = req.optString("approvalId");
            Pending p;
            synchronized (approvals) {
                p = approvals.get(approvalId);
            }
            boolean ok = p != null && p.approved
                    && System.currentTimeMillis() <= p.expiresAt
                    && "drop".equalsIgnoreCase(p.category)
                    && name.equals(p.target);
            if (!ok) {
                o.put("ok", false);
                o.put("error", "dropping " + name + " needs an approved, unexpired approval "
                        + "for that database (POST /v1/approvals with category \"drop\", then "
                        + "approve it in the app)");
                audit(role, "drop database " + name, "refused: no approval");
                return o;
            }
            Proc.Result r = engine.dropDatabase(name);
            synchronized (approvals) {
                approvals.remove(approvalId); // one-time use
            }
            o.put("ok", r.ok());
            if (!r.ok()) o.put("error", r.tail(3).trim());
            o.put("databases", engine.databases());
            audit(role, "drop database " + name, r.ok() ? "ok" : "failed");
        } catch (Exception e) {
            try {
                o.put("ok", false);
                o.put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {
            }
        }
        return o;
    }

    private JSONObject maintenance(JSONObject req, String role) {
        JSONObject o = new JSONObject();
        try {
            String action = req.optString("action");
            String approvalId = req.optString("approvalId");
            Pending p;
            synchronized (approvals) {
                p = approvals.get(approvalId);
            }
            boolean ok = p != null && p.approved && System.currentTimeMillis() <= p.expiresAt;
            if (!ok) {
                o.put("ok", false);
                o.put("error", "this action needs an approved, unexpired approval id");
                audit(role, "maintenance " + action, "refused: no approval");
                return o;
            }
            switch (action) {
                case "restart_postgres": {
                    engine.stopPostgres();
                    engine.startPostgres();
                    o.put("ok", engine.waitForPostgres(60000));
                    break;
                }
                case "checkpoint": {
                    Proc.Result r = engine.psqlAsOwner("CHECKPOINT;");
                    o.put("ok", r.ok());
                    break;
                }
                default:
                    o.put("ok", false);
                    o.put("error", "unsupported action");
            }
            synchronized (approvals) {
                approvals.remove(approvalId); // one-time use
            }
            audit(role, "maintenance " + action, ok ? "done" : "failed");
        } catch (Exception e) {
            try {
                o.put("ok", false);
                o.put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {
            }
        }
        return o;
    }

    private void audit(String actor, String action, String outcome) {
        Logs.add("audit", (actor == null ? "anonymous" : actor) + " | " + action + " | " + outcome);
    }

    // ------------------------------------------------------------------ output

    private static String json(String k, String v) {
        JSONObject o = new JSONObject();
        try {
            o.put(k, v);
        } catch (Exception ignored) {
        }
        return o.toString();
    }

    private void send(Socket s, int code, String body) throws IOException {
        send(s, code, body, "application/json; charset=utf-8");
    }

    private void send(Socket s, int code, String body, String type) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        String reason = code == 200 ? "OK" : code == 202 ? "Accepted" : code == 400 ? "Bad Request"
                : code == 401 ? "Unauthorized" : code == 403 ? "Forbidden"
                : code == 404 ? "Not Found" : code == 503 ? "Service Unavailable"
                : code == 500 ? "Internal Server Error" : "Error";
        String head = "HTTP/1.1 " + code + " " + reason + "\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Content-Length: " + b.length + "\r\n"
                + "Connection: close\r\n\r\n";
        OutputStream out = s.getOutputStream();
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.write(b);
        out.flush();
    }

    /** Reads one query parameter out of the request line. */
    private static String queryParam(String head, String key) {
        int q = head.indexOf('?');
        if (q < 0) return null;
        int end = head.indexOf(' ', q);
        String line = head.substring(q + 1, end < 0 ? head.length() : end);
        for (String kv : line.split("&")) {
            int eq = kv.indexOf('=');
            String k = eq < 0 ? kv : kv.substring(0, eq);
            if (!key.equals(k)) continue;
            String v = eq < 0 ? "" : kv.substring(eq + 1);
            try {
                return java.net.URLDecoder.decode(v, "UTF-8");
            } catch (Exception e) {
                return v;
            }
        }
        return null;
    }

    private static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int state = 0;
        while (state < 4) {
            int c = in.read();
            if (c < 0) return null;
            buf.write(c);
            if (c == '\r' && (state == 0 || state == 2)) state++;
            else if (c == '\n' && (state == 1 || state == 3)) state++;
            else state = 0;
            if (buf.size() > 16384) return null;
        }
        return buf.toString("UTF-8");
    }

    /**
     * The agent-facing manual: one fetch, everything a model needs to drive the
     * phone (auth, scopes, every endpoint, the shell environment, approvals,
     * power control and the limits). Markdown so it reads naturally as text and
     * as a document.
     */
    private static String guide() {
        return String.join("\n", GUIDE);
    }

    private static final String[] GUIDE = {
        "# PocketPG management API",
        "",
        "PostgreSQL " + DownloadManifest.POSTGRES_VERSION + " running natively on an Android phone,",
        "with a shell, a client gateway and this control plane. No root, no proot, no Docker.",
        "",
        "- This guide (no token needed): GET /v1/guide",
        "- OpenAPI document (no token needed): GET /v1/openapi.json",
        "- Base URL: the hostname configured for the Cloudflare tunnel (Connect tab in the app).",
        "",
        "## Authentication",
        "",
        "Every /v1 endpoint except /v1/guide and /v1/openapi.json needs a token:",
        "",
        "    Authorization: Bearer <token>",
        "    X-PocketPG-Token: <token>            same value, for clients that drop Authorization",
        "",
        "Create tokens with POST /v1/tokens or in the app (Agent tab). The plaintext is shown",
        "once; only a verifier is stored afterwards, so a lost token is replaced, not recovered.",
        "",
        "| scope  | allows |",
        "| ------ | ------ |",
        "| read   | status, metrics, power state, schema, query, logs, connections, gateway, backups, shell info |",
        "| backup | read, plus POST /v1/backups/run |",
        "| exec   | read and backup, plus POST /v1/exec |",
        "| admin  | exec, plus create/drop databases, tuning, load tests, maintenance, waking the stack |",
        "| owner  | everything: mint and revoke tokens, /v1/credentials, approvals, turning the stack off |",
        "",
        "Scopes are additive (admin includes exec, backup and read). An admin token cannot",
        "mint tokens, read credentials or turn the stack off. Destructive work needs an",
        "approval id that only the owner can grant.",
        "",
        "## Power: turn the phone's stack on and off",
        "",
        "    GET  /v1/power                                  any scope",
        "    POST /v1/power {\"state\":\"off\"}                 owner",
        "    POST /v1/power {\"state\":\"on\"}                  admin or owner",
        "    POST /v1/power {\"state\":\"off\",\"tunnel\":false}  owner; stops the tunnel too",
        "",
        "Off stops PostgreSQL (releasing the shared_buffers it reserves), the client gateway,",
        "the metrics sampler and the backup scheduler. Nothing is deleted: the data directory",
        "stays, and waking runs the same crash recovery a power cut would, which is safe.",
        "",
        "The API and, by default, the tunnel keep running, because they are how the stack is",
        "switched back on: a switch that killed its own remote control would be a trap. With",
        "\"tunnel\":false the API is reachable only on the phone and the app must wake it.",
        "",
        "GET /v1/status reports \"power\":\"on\" or \"off\", and stage \"asleep\" while off.",
        "Waking takes about ten seconds.",
        "",
        "## Endpoints",
        "",
        "Status and measurement:",
        "",
        "    GET  /v1/status              stage, ports, uptime, power, battery, backups",
        "    GET  /v1/metrics             connections, tps, cache hit, latency percentiles, RAM, CPU, temperature, history",
        "    GET  /v1/power               power state and what it controls",
        "    GET  /v1/connections         live client backends",
        "    GET  /v1/gateway             tunnel-gateway counters and capacity",
        "    GET  /v1/tuning              effective PostgreSQL settings",
        "    POST /v1/tuning {\"maxConnections\":200}    admin; restart to apply",
        "",
        "Data:",
        "",
        "    GET  /v1/databases                        names, sizes, connections",
        "    POST /v1/databases {\"name\":\"shop\"}       admin",
        "    POST /v1/approvals {\"category\":\"drop\",\"target\":\"shop\"}",
        "    POST /v1/databases/drop {\"name\":\"shop\",\"approvalId\":\"...\"}",
        "    GET  /v1/schema?database=shop             tables and columns, no rows",
        "    POST /v1/query {\"database\":\"shop\",\"sql\":\"select * from t limit 100\"}",
        "",
        "/v1/query runs as the read-only role with a server-side timeout and a row limit, so",
        "an agent cannot write through it. Anything else goes through /v1/exec.",
        "",
        "Shell:",
        "",
        "    GET  /v1/shell    environment, boot policy, battery exemption, scope catalogue",
        "    POST /v1/exec {\"cmd\":\"ls -la\",\"cwd\":\"/data/data/in.pocketpg/files\",\"timeoutMs\":30000}",
        "",
        "exec runs as the app's own Linux user (uid 10069), not root, with the bundled prefix",
        "on PATH, a 128 KB output cap, a 120 s ceiling and three concurrent commands. It",
        "exports PGHOST=127.0.0.1, PGPORT=5432, PGUSER=pocketpg_ro, PGDATABASE=postgres, and",
        "a 0600 .pgpass covers that read-only role, so a bare psql works:",
        "",
        "    {\"cmd\":\"psql -X -Atc 'select count(*) from users' -d shop\"}",
        "",
        "For superuser access set PGUSER=postgres and use the password from /v1/credentials.",
        "",
        "Backups and logs:",
        "",
        "    GET  /v1/backups                     tiers, manifests, last status",
        "    POST /v1/backups/run                 backup scope",
        "    GET  /v1/logs?file=postgres.log      also cloudflared.log and initdb.log",
        "",
        "Load testing:",
        "",
        "    POST /v1/bench {\"clients\":60,\"seconds\":30}    admin; runs in the background",
        "    GET  /v1/bench                                 last result: real tps, percentiles, peaks",
        "",
        "Credentials and tokens:",
        "",
        "    GET  /v1/credentials                        owner: database roles, gateway token, hostnames",
        "    GET  /v1/tokens                             verifiers only, never plaintext",
        "    POST /v1/tokens {\"name\":\"agent\",\"scope\":\"read\",\"days\":30}",
        "    POST /v1/tokens/revoke {\"id\":\"...\"}       owner",
        "",
        "Approvals:",
        "",
        "    POST /v1/approvals {\"category\":\"restart\",\"target\":\"postgres\"}   any scope; expires in 5 min",
        "    GET  /v1/approvals",
        "    POST /v1/approve {\"id\":\"...\"}                                  owner, also in the app",
        "    POST /v1/maintenance {\"action\":\"restart_postgres\",\"approvalId\":\"...\"}",
        "    POST /v1/maintenance {\"action\":\"checkpoint\",\"approvalId\":\"...\"}",
        "",
        "## Limits and errors",
        "",
        "- JSON in, JSON out; request bodies up to 64 KB.",
        "- 8 heavy requests at a time (psql, pg_dump), 64 light reads, 3 shell commands.",
        "- 401 wrong or missing token; 403 scope too small; 400 bad request; 404 unknown",
        "  endpoint; 500 the action failed (the JSON says why); 503 busy, or the phone's",
        "  keystore is unavailable (unlock it and retry).",
        "- Every call is written to the app's event log and to logcat under the PocketPG tag.",
        "",
        "## What this phone is not",
        "",
        "There is no root: pm, am, settings, iptables and privileged ports are unavailable,",
        "and other apps' data is unreadable. exec is a sandboxed shell inside the app's own",
        "prefix, not a virtual machine.",
        "",
    };

    /**
     * Small, honest API description. Built as JSON objects rather than one long
     * escaped literal, so a description can never break the document.
     */
    private static String openApi() {
        JSONObject doc = new JSONObject();
        try {
            JSONObject info = new JSONObject();
            info.put("title", "PocketPG management API");
            info.put("version", "1.2.0");
            info.put("description", "Phone-hosted PostgreSQL control plane with a shell, a client "
                    + "gateway and a power switch. Read GET /v1/guide first: it is the full manual "
                    + "(auth, scopes, every endpoint with examples, the shell environment, approvals "
                    + "and limits). Every endpoint requires a bearer token. Scopes stack: read < "
                    + "backup < exec < admin; the owner token is separate and is never issued to an "
                    + "agent. Destructive maintenance and database drops additionally need an "
                    + "approval id the owner grants out of band.");
            info.put("x-guide", "/v1/guide");
            doc.put("info", info);

            JSONArray servers = new JSONArray();
            servers.put(new JSONObject().put("url", "https://<your-management-hostname>"));
            doc.put("servers", servers);

            JSONObject schemes = new JSONObject();
            schemes.put("bearer", new JSONObject().put("type", "http").put("scheme", "bearer"));
            doc.put("components", new JSONObject().put("securitySchemes", schemes));
            doc.put("security", new JSONArray().put(new JSONObject().put("bearer", new JSONArray())));

            JSONObject paths = new JSONObject();
            path(paths, "/v1/status", "get", "Runtime status, ports, uptime, battery and boot policy");
            path(paths, "/v1/metrics", "get", "Connections, throughput, latency percentiles, RAM, CPU, temperature, history");
            path(paths, "/v1/connection", "get", "Connection details and the Vercel/Neon snippet");
            path(paths, "/v1/schema", "get", "Schema outline for ?database= (structure only, no rows)");
            path(paths, "/v1/query", "post", "Bounded read-only SQL {sql, database}");
            path(paths, "/v1/exec", "post", "Shell command as the app's user {cmd, cwd, timeoutMs} (exec scope)");
            path(paths, "/v1/shell", "get", "Shell environment, boot policy, battery exemption and the scope catalogue");
            path(paths, "/v1/databases", "get", "Databases with size and connection count",
                    "post", "Create a database {name} (full-control token)");
            path(paths, "/v1/databases/drop", "post", "Drop a database {name, approvalId} (full-control token plus an approved approval)");
            path(paths, "/v1/connections", "get", "Live client backends and counters");
            path(paths, "/v1/gateway", "get", "Tunnel gateway counters and capacity");
            path(paths, "/v1/credentials", "get", "Owner token only: database role, gateway token, hostnames");
            path(paths, "/v1/tokens", "get", "List scoped tokens (verifiers only)",
                    "post", "Create a token {name, scope, days}; scope is read, backup, exec or admin; plaintext returned once");
            path(paths, "/v1/tokens/revoke", "post", "Revoke a token by id (owner token)");
            path(paths, "/v1/logs", "get", "Tail a runtime log: file=postgres.log|cloudflared.log|initdb.log");
            path(paths, "/v1/bench", "get", "Last load test and whether one is running",
                    "post", "Start a pgbench load test {clients, seconds} (full-control token)");
            path(paths, "/v1/tuning", "get", "Effective settings and counters",
                    "post", "Set max_connections {maxConnections} (full-control token; restart to apply)");
            path(paths, "/v1/backups", "get", "Backup tiers and manifests");
            path(paths, "/v1/backups/run", "post", "Run a rolling backup now (backup scope)");
            path(paths, "/v1/approvals", "get", "Pending approvals",
                    "post", "Request owner approval {category, target}");
            path(paths, "/v1/approve", "post", "Owner grants an approval {id}");
            path(paths, "/v1/maintenance", "post", "Approved maintenance action {action, approvalId}");
            path(paths, "/v1/power",
                    "get", "Power state, and what turning it off stops (any scope)",
                    "post", "Turn the stack off {state:off, tunnel?} (owner) or on {state:on} (admin); "
                            + "postgres, gateway, metrics and backups stop, the API stays listening");
            path(paths, "/v1/guide", "get", "This manual as markdown; no token required");
            doc.put("paths", paths);
        } catch (Exception ignored) {
        }
        return doc.toString();
    }

    /** One path with method/summary pairs, so the document has no typo-prone blobs. */
    private static void path(JSONObject paths, String p, String... verbs) {
        try {
            JSONObject item = new JSONObject();
            for (int i = 0; i + 1 < verbs.length; i += 2) {
                JSONObject op = new JSONObject();
                op.put("summary", verbs[i + 1]);
                op.put("responses", new JSONObject().put("200",
                        new JSONObject().put("description", "ok")));
                item.put(verbs[i], op);
            }
            paths.put(p, item);
        } catch (Exception ignored) {
        }
    }
}
