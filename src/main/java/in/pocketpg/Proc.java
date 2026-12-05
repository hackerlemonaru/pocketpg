package in.pocketpg;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Runs child processes and captures bounded output. */
final class Proc {
    static final class Result {
        final int code;
        final String out;

        Result(int code, String out) {
            this.code = code;
            this.out = out;
        }

        boolean ok() { return code == 0; }

        String tail(int lines) {
            String[] all = out.split("\n");
            StringBuilder sb = new StringBuilder();
            for (int i = Math.max(0, all.length - lines); i < all.length; i++) {
                sb.append(all[i]).append('\n');
            }
            return sb.toString();
        }
    }

    static Result run(List<String> cmd, Map<String, String> env, long timeoutMs) {
        return run(cmd, env, timeoutMs, null);
    }

    static Result run(List<String> cmd, Map<String, String> env, long timeoutMs, File cwd) {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        if (cwd != null) pb.directory(cwd);
        if (env != null && !env.isEmpty()) pb.environment().putAll(env);
        pb.redirectErrorStream(true);
        Process p = null;
        try {
            p = pb.start();
            p.getOutputStream().close();
            final InputStream in = p.getInputStream();
            final ByteArrayOutputStream buf = new ByteArrayOutputStream();
            Thread reader = new Thread(() -> {
                byte[] b = new byte[8192];
                int n;
                try {
                    while ((n = in.read(b)) > 0) {
                        if (buf.size() < 256 * 1024) buf.write(b, 0, n);
                    }
                } catch (IOException ignored) {
                }
            });
            reader.setDaemon(true);
            reader.start();
            if (!p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                p.destroy();
                return new Result(-1, buf.toString("UTF-8") + "\n[timed out]");
            }
            reader.join(2000);
            return new Result(p.exitValue(), buf.toString("UTF-8"));
        } catch (Exception e) {
            return new Result(-2, String.valueOf(e));
        } finally {
            if (p != null) p.destroy();
        }
    }

    /**
     * The runtime runs natively, with no proot and no ptrace: Android grants an
     * app no tracing primitive it can rely on, and a database server pays for
     * every trapped syscall. Only the library path and the scratch paths are
     * needed. Every child is given an explicit working directory, because
     * libandroid-shmem resolves its segment handles relative to the cwd (see
     * Installer.patchShmem).
     */
    static Map<String, String> env(String prefix) {
        Map<String, String> env = new HashMap<>();
        env.put("LD_LIBRARY_PATH", prefix + "/lib");
        env.put("HOME", prefix + "/home");
        env.put("TMPDIR", prefix + "/tmp");
        env.put("LANG", "C.UTF-8");
        env.put("LC_ALL", "C.UTF-8");
        // Postgres refuses to run with an unusable locale; C.UTF-8 is what the
        // cluster is initialised with, so nothing re-encodes at runtime.
        env.put("PGCLIENTENCODING", "UTF8");
        return env;
    }

    /** Starts a long-lived child, appending stdout+stderr to a log file. */
    static Process spawn(List<String> cmd, Map<String, String> env, File log) throws IOException {
        return spawn(cmd, env, log, null);
    }

    static Process spawn(List<String> cmd, Map<String, String> env, File log, File cwd) throws IOException {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        if (cwd != null) pb.directory(cwd);
        if (env != null && !env.isEmpty()) pb.environment().putAll(env);
        pb.redirectErrorStream(true);
        log.getParentFile().mkdirs();
        pb.redirectOutput(ProcessBuilder.Redirect.appendTo(log));
        return pb.start();
    }

    static boolean alive(Process p) {
        if (p == null) return false;
        try {
            p.exitValue();
            return false;
        } catch (IllegalThreadStateException e) {
            return true;
        }
    }

    static void stop(Process p, long graceMs) {
        if (p == null) return;
        try {
            p.destroy();
            if (!p.waitFor(graceMs, TimeUnit.MILLISECONDS)) {
                p.destroyForcibly();
                p.waitFor(5, TimeUnit.SECONDS);
            }
        } catch (Exception ignored) {
        }
    }

    static List<String> args(String... parts) {
        List<String> l = new ArrayList<>();
        for (String p : parts) if (p != null) l.add(p);
        return l;
    }

    static String readText(File f, int max) {
        if (!f.isFile()) return "";
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] b = new byte[max];
            int n = in.read(b);
            return n <= 0 ? "" : new String(b, 0, n, "UTF-8");
        } catch (IOException e) {
            return "";
        }
    }

    /** The last {@code max} bytes of a log, decoded as UTF-8. */
    static String tailText(File f, int max) {
        if (f == null || !f.isFile()) return "";
        try (java.io.RandomAccessFile r = new java.io.RandomAccessFile(f, "r")) {
            long len = r.length();
            long from = Math.max(0, len - max);
            byte[] b = new byte[(int) (len - from)];
            r.seek(from);
            r.readFully(b);
            return new String(b, "UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * Keeps a child's log bounded: a server that logs for weeks must not fill
     * the phone. The tail is kept because it holds the newest errors.
     */
    static void rotate(File log, long maxBytes) {
        if (log == null || !log.isFile() || log.length() <= maxBytes) return;
        long keep = Math.max(64 * 1024, maxBytes / 4);
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(log, "r")) {
            long from = Math.max(0, raf.length() - keep);
            byte[] tail = new byte[(int) (raf.length() - from)];
            raf.seek(from);
            raf.readFully(tail);
            log.delete();
            try (FileOutputStream out = new FileOutputStream(log)) {
                out.write(tail);
            }
        } catch (Exception e) {
            Logs.warn("proc", "could not rotate " + log.getName() + ": " + e.getMessage());
        }
    }

    static void copy(File from, File to) throws IOException {
        try (InputStream in = new FileInputStream(from);
             OutputStream out = new FileOutputStream(to)) {
            byte[] b = new byte[65536];
            int n;
            while ((n = in.read(b)) > 0) out.write(b, 0, n);
        }
    }
}
