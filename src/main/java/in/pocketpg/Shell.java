package in.pocketpg;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.Map;

/**
 * Runs shell commands as this app's own Linux user, inside the app's private
 * storage and the Termux-derived prefix it already ships.
 *
 * This is the closest thing to a "container" Android allows without root: the
 * app's uid is the boundary. There is no mount namespace and no systemd, so it
 * is not a VPS — it cannot see other apps' files, cannot bind privileged ports,
 * and cannot start services at the system level. What it can do is everything
 * the phone's database user can do: the full coreutils/bash toolchain in the
 * bundled prefix, Postgres client tools, file operations under the app's own
 * directory, and anything else that runs without root.
 */
final class Shell {
    static final int MAX_COMMAND = 8000;
    static final int MAX_OUTPUT = 128 * 1024;
    static final int MAX_TIMEOUT_MS = 120000;
    private static final int DEFAULT_TIMEOUT_MS = 30000;

    private Shell() {}

    /** Home directory for command execution; also where relative paths land. */
    static File home(Engine engine) {
        File d = new File(engine.prefix, "home");
        d.mkdirs();
        return d;
    }

    /** The prefix's own sh when the bootstrap is installed, else the platform one. */
    static String shellPath(Engine engine) {
        File sh = new File(engine.prefix, "bin/sh");
        if (sh.isFile()) return sh.getPath();
        File bash = new File(engine.prefix, "bin/bash");
        if (bash.isFile()) return bash.getPath();
        return "/system/bin/sh";
    }

    private static String path(Engine engine) {
        String p = engine.prefix.getPath();
        return p + "/bin:" + p + "/bin/applets:" + p + "/libexec:/system/bin:/system/xbin";
    }

    /**
     * Executes one command line through the shell. Output is bounded and
     * redacted; the command itself may create files, so callers must already
     * hold an exec-capable token.
     */
    static JSONObject run(Engine engine, String command, String cwd, int timeoutMs) {
        JSONObject o = new JSONObject();
        long started = System.currentTimeMillis();
        try {
            String cmd = command == null ? "" : command.trim();
            if (cmd.isEmpty()) {
                o.put("ok", false);
                o.put("error", "empty command");
                return o;
            }
            if (cmd.length() > MAX_COMMAND) {
                o.put("ok", false);
                o.put("error", "command longer than " + MAX_COMMAND + " characters");
                return o;
            }
            int timeout = timeoutMs <= 0 ? DEFAULT_TIMEOUT_MS : Math.min(timeoutMs, MAX_TIMEOUT_MS);
            File work = cwd == null || cwd.trim().isEmpty() ? home(engine) : new File(cwd.trim());
            if (!work.isDirectory()) {
                o.put("ok", false);
                o.put("error", "not a directory: " + work.getPath());
                return o;
            }
            Map<String, String> env = Proc.env(engine.prefix.getPath());
            env.put("PATH", path(engine));
            env.put("PREFIX", engine.prefix.getPath());
            env.put("SHELL", shellPath(engine));
            // No terminal: programs must not emit escape sequences into JSON.
            env.put("TERM", "dumb");
            // The bundled psql is built for Termux's own socket directory, so a
            // bare `psql` would look for a socket that does not exist here.
            // These point it at this server, as the read-only role.
            env.put("PGHOST", "127.0.0.1");
            env.put("PGPORT", String.valueOf(engine.pgPort));
            env.put("PGUSER", "pocketpg_ro");
            env.put("PGDATABASE", "postgres");
            env.put("PGPASSFILE", pgpass(engine).getPath());
            Proc.Result r = Proc.run(Proc.args(shellPath(engine), "-c", cmd), env, timeout, work);
            boolean truncated = r.out.length() > MAX_OUTPUT;
            String out = truncated ? r.out.substring(0, MAX_OUTPUT) : r.out;
            o.put("ok", r.code == 0);
            o.put("exitCode", r.code);
            o.put("output", Logs.redact(out));
            o.put("truncated", truncated);
            o.put("timedOut", r.code == -1);
            o.put("cwd", work.getPath());
            o.put("durationMs", System.currentTimeMillis() - started);
            Logs.add("shell", "ran: " + abbreviate(cmd) + " (exit " + r.code + ")");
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
     * A .pgpass for the read-only role, so `psql` and `PGPASSWORD`-free tools
     * just work in the shell. Only the read-only password is written: the
     * owner's stays wrapped by the keystore, and an owner connection is still
     * made explicitly (`PGUSER=postgres psql`, password from /v1/credentials).
     */
    private static File pgpass(Engine engine) {
        File f = new File(home(engine), ".pgpass");
        String ro = engine.roPassword();
        if (ro == null || ro.isEmpty()) return f;
        String line = "127.0.0.1:" + engine.pgPort + ":*:pocketpg_ro:" + ro + "\n";
        if (f.isFile() && line.trim().equals(Proc.readText(f, 4096).trim())) return f;
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(f)) {
            out.write(line.getBytes("UTF-8"));
        } catch (Exception e) {
            Logs.warn("shell", "could not write .pgpass: " + e.getMessage());
            return f;
        }
        // psql ignores a .pgpass that other users could read.
        try {
            android.system.Os.chmod(f.getPath(), 0600);
        } catch (Exception e) {
            Logs.warn("shell", "could not restrict .pgpass: " + e.getMessage());
        }
        return f;
    }

    /** What a remote agent can discover about this runtime before using it. */
    static JSONObject info(Engine engine) {
        JSONObject o = new JSONObject();
        try {
            o.put("shell", shellPath(engine));
            o.put("prefix", engine.prefix.getPath());
            o.put("cwd", home(engine).getPath());
            o.put("path", path(engine));
            o.put("maxCommandChars", MAX_COMMAND);
            o.put("maxTimeoutMs", MAX_TIMEOUT_MS);
            o.put("maxOutputBytes", MAX_OUTPUT);
            o.put("user", "the app's own Linux user (no root, no mount namespace, no init)");
            o.put("postgresEnv", "PGHOST=127.0.0.1 PGPORT=" + engine.pgPort
                    + " PGUSER=pocketpg_ro PGDATABASE=postgres; a 0600 .pgpass in the home "
                    + "directory covers the read-only role, so plain `psql` works. For owner "
                    + "access run `PGUSER=postgres psql` and use the password from /v1/credentials.");
            o.put("note", "POST /v1/exec {\"cmd\":\"...\",\"cwd\":\"...\",\"timeoutMs\":30000}. "
                    + "Commands run as the app's uid: the postgres binaries and data directory are "
                    + "reachable, other apps and system services are not. There is no root, so "
                    + "pm/am/settings and privileged ports are unavailable.");
            o.put("bootStart", engine.store.getBool("policy.bootStart", true));
            o.put("batteryExempt", engine.battery().optBoolean("ignoringOptimizations"));
            o.put("scopes", scopes());
        } catch (Exception ignored) {
        }
        return o;
    }

    /** The complete scope catalogue, so an agent never has to guess. */
    static JSONArray scopes() {
        JSONArray arr = new JSONArray();
        arr.put(scope("read", "Live status, metrics, databases, connections, schema, bounded SELECT "
                + "as pocketpg_ro, backup list, log tail."));
        arr.put(scope("backup", "Everything read allows, plus running a rolling backup now."));
        arr.put(scope("exec", "Everything read allows, plus POST /v1/exec: shell commands as the "
                + "app's user in the bundled prefix."));
        arr.put(scope("admin", "Everything backup and exec allow, plus create/drop database, "
                + "tuning, load tests and approved maintenance. Never token management, approvals "
                + "or /v1/credentials."));
        arr.put(scope("owner", "The owner token itself: every endpoint. Not issued to agents."));
        return arr;
    }

    private static JSONObject scope(String name, String allows) {
        JSONObject o = new JSONObject();
        try {
            o.put("scope", name);
            o.put("allows", allows);
        } catch (Exception ignored) {
        }
        return o;
    }

    /** One short line for an audit entry; commands can be long. */
    static String abbreviate(String cmd) {
        if (cmd == null) return "";
        String one = cmd.replace('\n', ' ').replace('\r', ' ').trim();
        if (one.length() <= 120) return one;
        return one.substring(0, 117) + "…";
    }
}
