package in.pocketpg;

import android.content.Context;
import android.os.Build;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Installs the runtime into app-private internal storage:
 *
 *   files/usr        Termux-style prefix (bootstrap + a pinned package set)
 *   files/pgdata     the cluster (never touched by the installer)
 *   files/dl         downloaded artifacts, reused if already verified
 *
 * Every download is pinned by SHA-256 and resumed with HTTP Range, so an
 * interrupted install continues instead of restarting. Extraction is
 * idempotent: a step's marker file is written only after it succeeded.
 */
final class Installer {
    interface Progress {
        void on(String stage, int percent, String detail);
    }

    /** A pinned file the server no longer serves; the index fallback handles it. */
    private static final class Gone extends IOException {
        Gone(String message) { super(message); }
    }

    private final Context ctx;
    private final File root;
    private final File prefix;
    private final File dl;
    private final File state;

    Installer(Context ctx) {
        this.ctx = ctx;
        this.root = ctx.getFilesDir();
        this.prefix = new File(root, "usr");
        this.dl = new File(root, "dl");
        this.state = new File(root, "state");
    }

    /** Which pinned package set matches this device. */
    static String abi() {
        String best = Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : Build.CPU_ABI;
        if (best == null) best = "";
        if (best.startsWith("arm64")) return "aarch64";
        if (best.startsWith("x86_64")) return "x86_64";
        return null;
    }

    static boolean supported() { return abi() != null; }

    boolean installed() {
        return marker("runtime").isFile()
                && new File(prefix, "bin/postgres").isFile()
                && new File(prefix, "bin/initdb").isFile()
                && shmemPatched();
    }

    /** True once the shim carries our rewritten segment path. */
    boolean shmemPatched() {
        File so = new File(prefix, "lib/libandroid-shmem.so");
        if (!so.isFile()) return false;
        try {
            byte[] b = readAll(so);
            return indexOf(b, SHM_FROM) < 0
                    && indexOf(b, SHM_TO) >= 0
                    && indexOf(b, KEY_FROM) < 0
                    && indexOf(b, KEY_TO) >= 0;
        } catch (IOException e) {
            return false;
        }
    }

    private File marker(String name) { return new File(state, name + ".done"); }

    private void mark(String name) throws IOException {
        state.mkdirs();
        try (FileOutputStream out = new FileOutputStream(marker(name))) {
            out.write(String.valueOf(System.currentTimeMillis()).getBytes("UTF-8"));
        }
    }

    /** Disk space the runtime needs, with headroom for extraction and backups. */
    static long requiredBytes() { return 900L * 1024 * 1024; }

    void install(Progress cb) throws Exception {
        String abi = abi();
        if (abi == null) {
            throw new IllegalStateException("Unsupported CPU ABI: "
                    + String.join(",", Build.SUPPORTED_ABIS));
        }
        long free = root.getUsableSpace();
        if (free < requiredBytes()) {
            throw new IOException("Not enough free internal storage: "
                    + (free / 1048576) + " MB available, "
                    + (requiredBytes() / 1048576) + " MB needed. Free space and retry.");
        }
        dl.mkdirs();
        state.mkdirs();
        new File(prefix, "tmp").mkdirs();
        new File(prefix, "home").mkdirs();

        boolean x86 = "x86_64".equals(abi);
        String bootUrl = x86 ? DownloadManifest.BOOTSTRAP_X86_64 : DownloadManifest.BOOTSTRAP_AARCH64;
        String bootSha = x86 ? DownloadManifest.BOOTSTRAP_X86_64_SHA : DownloadManifest.BOOTSTRAP_AARCH64_SHA;
        String[][] debs = x86 ? DownloadManifest.DEBS_X86_64 : DownloadManifest.DEBS_AARCH64;
        Logs.add("install", "installing for " + abi + " with " + debs.length + " packages");

        cb.on("Downloading base runtime", 2, "bootstrap " + abi);
        File boot = download(bootUrl, bootSha, "bootstrap-" + abi + ".zip", cb, 2, 22);

        if (!marker("prefix").isFile() || !new File(prefix, "bin/sh").isFile()) {
            cb.on("Extracting base runtime", 22, "");
            unzip(boot, prefix);
            chmod(new File(prefix, "bin"));
            chmod(new File(prefix, "libexec"));
            linkBootstrap(boot);
            mark("prefix");
        } else {
            cb.on("Base runtime present", 22, "reusing");
        }

        // The index is how a decided-once install survives the repository
        // rolling a package: the pinned file is tried first, and only when it
        // is gone (a 404 or a changed file) is today's version used instead.
        Repo repo = Repo.load(abi);
        Repo.save(repo, new File(state, "packages.tsv"));

        int done = 0;
        for (String[] deb : debs) {
            String pkg = deb[0];
            String url = deb[1];
            String sha = deb[2];
            int pct = 22 + (int) (26.0 * done / debs.length);
            cb.on("Downloading packages", pct, pkg);
            File f;
            try {
                f = download(url, sha, pkg + ".deb", cb, pct, pct + 1);
            } catch (Exception pinned) {
                Repo.Entry cur = repo == null ? null : repo.get(pkg);
                if (cur == null || cur.url.equals(url)) throw pinned;
                Logs.warn("install", pkg + " " + deb[3] + " is no longer served ("
                        + pinned.getMessage() + "); using " + cur.version + " from the index");
                cb.on("Downloading packages", pct, pkg + " " + cur.version);
                // A partial of the unserved version would poison the resume.
                new File(dl, pkg + ".deb.part").delete();
                f = download(cur.url, cur.sha256, pkg + ".deb", cb, pct, pct + 1);
            }
            File pkgMarker = marker("pkg-" + pkg);
            if (!pkgMarker.isFile()) {
                cb.on("Extracting " + pkg, pct, "");
                extractDeb(f);
                chmod(new File(prefix, "bin"));
                chmod(new File(prefix, "libexec"));
                mark("pkg-" + pkg);
            }
            done++;
        }

        // Always re-apply modes, even when every marker says a step is done:
        // this repairs an install made by an older build.
        chmod(new File(prefix, "bin"));
        chmod(new File(prefix, "libexec"));
        chmod(new File(prefix, "lib/postgresql"));
        patchShmem();

        cb.on("Verifying PostgreSQL", 50, "");
        Proc.Result v = Proc.run(Proc.args(prefix.getPath() + "/bin/postgres", "--version"),
                Proc.env(prefix.getPath()), 20000);
        if (!v.ok() || !v.out.contains("PostgreSQL")) {
            throw new IOException("PostgreSQL did not start: " + v.tail(6));
        }
        Logs.add("install", "runtime ready: " + v.out.trim());
        Logs.add("install", "modes postgres=" + modeOf(new File(prefix, "bin/postgres"))
                + " initdb=" + modeOf(new File(prefix, "bin/initdb"))
                + " shmem shim=" + (shmemPatched() ? "patched" : "UNPATCHED"));

        cb.on("Downloading cloudflared", 55, "");
        boolean arm = !x86;
        File cf = download(arm ? DownloadManifest.CLOUDFLARED_ARM64 : DownloadManifest.CLOUDFLARED_AMD64,
                arm ? DownloadManifest.CLOUDFLARED_ARM64_SHA : DownloadManifest.CLOUDFLARED_AMD64_SHA,
                "cloudflared", cb, 55, 62);
        File cfDest = new File(root, "bin/cloudflared");
        cfDest.getParentFile().mkdirs();
        if (!cfDest.isFile() || cfDest.length() != cf.length()) {
            Proc.copy(cf, cfDest);
        }
        chmodFile(cfDest);

        cb.on("Runtime installed", 62, "");
        mark("runtime");
    }

    // ------------------------------------------------------------------- shim

    /**
     * Termux's libandroid-shmem publishes each System V segment through a
     * symlink under a hard-coded "/dev/shm/". Android has no /dev/shm, so the
     * link cannot be made; the library then blocks in its own socket read and
     * PostgreSQL's initdb hangs at "selecting default max_connections". proot
     * hid that by trapping the syscall, but proot needs ptrace, which an app
     * cannot rely on.
     *
     * Rewriting the 9-byte prefix to a relative one keeps every offset and
     * size in the shared object identical, so the linker is unaffected. The
     * path then resolves against the child's working directory, which Proc
     * sets to a directory holding "ashv/shm". Scripts never see this: the
     * rewrite is checked by a marker and applied once per install.
     */
    private static final byte[] SHM_FROM = "/dev/shm/".getBytes();
    private static final byte[] SHM_TO = "ashv/shm/".getBytes();
    // Keyed segments are published with a symlink under the build-time
    // scratch path, which points into Termux's own prefix and therefore never
    // exists here. The library loops on symlink() failure forever, which is
    // exactly the 100% CPU hang in initdb. A bare relative name puts the link
    // in the process working directory (the data directory, which every
    // PostgreSQL process shares) with no directory to create.
    private static final byte[] KEY_FROM =
            "/data/data/com.termux/files/usr/tmp/ashv_key_".getBytes();
    private static final byte[] KEY_TO = "shm_ashv_key_".getBytes();

    private void patchShmem() {
        File so = new File(prefix, "lib/libandroid-shmem.so");
        if (!so.isFile()) {
            Logs.warn("install", "libandroid-shmem.so missing; the cluster cannot start");
            return;
        }
        try {
            byte[] b = readAll(so);
            int hits = 0;
            for (int i = 0; i + SHM_FROM.length <= b.length; i++) {
                boolean match = true;
                for (int j = 0; j < SHM_FROM.length; j++) {
                    if (b[i + j] != SHM_FROM[j]) {
                        match = false;
                        break;
                    }
                }
                if (!match) continue;
                System.arraycopy(SHM_TO, 0, b, i, SHM_TO.length);
                hits++;
                i += SHM_FROM.length - 1;
            }
            int keyAt = indexOf(b, KEY_FROM);
            if (keyAt >= 0) {
                System.arraycopy(KEY_TO, 0, b, keyAt, KEY_TO.length);
                b[keyAt + KEY_TO.length] = 0;
                hits++;
                Logs.add("install", "shmem key path rewritten to " + new String(KEY_TO));
            }
            if (hits == 0) {
                if (indexOf(b, SHM_TO) >= 0) {
                    Logs.add("install", "shmem shim already patched");
                } else {
                    Logs.warn("install", "shmem shim has no known path literal; not patched");
                }
                return;
            }
            File tmp = new File(so.getPath() + ".new");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(b);
                out.getFD().sync();
            }
            if (!tmp.renameTo(so)) {
                so.delete();
                if (!tmp.renameTo(so)) throw new IOException("could not replace " + so);
            }
            Logs.add("install", "shmem shim patched (" + hits + " segment path(s))");
        } catch (Exception e) {
            Logs.warn("install", "shmem shim patch failed: " + e.getMessage());
        }
    }

    private static int indexOf(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= haystack.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    static byte[] readAll(File f) throws IOException {
        if (f.length() > 32L * 1024 * 1024) throw new IOException(f.getName() + " is too large");
        byte[] b = new byte[(int) f.length()];
        try (FileInputStream in = new FileInputStream(f)) {
            int off = 0;
            while (off < b.length) {
                int n = in.read(b, off, b.length - off);
                if (n <= 0) break;
                off += n;
            }
            if (off != b.length) throw new IOException("short read on " + f.getName());
        }
        return b;
    }

    // ---------------------------------------------------------------- download

    /**
     * Downloads are retried: a stalled read on a phone radio is normal, and
     * the partial file is kept so each retry resumes instead of restarting.
     */
    private File download(String url, String sha, String name, Progress cb,
                          int pctFrom, int pctTo) throws Exception {
        Exception last = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                return downloadOnce(url, sha, name, cb, pctFrom, pctTo, attempt);
            } catch (Gone e) {
                // Retrying a file the server says does not exist only delays the
                // index fallback that can actually fix the install.
                throw e;
            } catch (Exception e) {
                last = e;
                Logs.warn("install", name + " attempt " + attempt + " failed: " + e.getMessage()
                        + " (" + url + ")");
                if (attempt < 3) {
                    cb.on("Retrying", pctFrom, name + " (attempt " + (attempt + 1) + ")");
                    Thread.sleep(2000L * attempt);
                }
            }
        }
        throw last == null ? new IOException("download failed: " + name) : new IOException(
                "download failed after 3 attempts for " + name + ": " + last.getMessage());
    }

    private File downloadOnce(String url, String sha, String name, Progress cb,
                              int pctFrom, int pctTo, int attempt) throws Exception {
        Logs.add("install", "fetch " + name + " (attempt " + attempt + ")");
        File dest = new File(dl, name);
        if (dest.isFile() && sha.equalsIgnoreCase(sha256(dest))) {
            cb.on("cached", pctTo, name);
            return dest;
        }
        File part = new File(dl, name + ".part");
        long existing = part.isFile() ? part.length() : 0;
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(30000);
        conn.setReadTimeout(180000);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("User-Agent", "PocketPG/0.1 (Android)");
        if (existing > 0) conn.setRequestProperty("Range", "bytes=" + existing + "-");
        int code = conn.getResponseCode();
        if (code == 416 && existing > 0) {
            // Already complete: verify what we have.
            if (sha.equalsIgnoreCase(sha256(part))) {
                if (dest.exists()) dest.delete();
                part.renameTo(dest);
                return dest;
            }
            part.delete();
            existing = 0;
            return downloadOnce(url, sha, name, cb, pctFrom, pctTo, attempt);
        }
        if (code == 404 || code == 410) {
            throw new Gone("Download failed (HTTP " + code + ") for " + name
                    + ": the file is no longer on the server");
        }
        if (code != 200 && code != 206) {
            throw new IOException("Download failed (HTTP " + code + ") for " + name);
        }
        long total = conn.getContentLengthLong() + (code == 206 ? existing : 0);
        FileOutputStream out = new FileOutputStream(part, code == 206);
        long got = code == 206 ? existing : 0;
        try (InputStream in = new BufferedInputStream(conn.getInputStream())) {
            byte[] buf = new byte[65536];
            int n;
            int lastPct = -1;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                got += n;
                if (total > 0) {
                    int pct = pctFrom + (int) ((pctTo - pctFrom) * got / total);
                    if (pct != lastPct) {
                        lastPct = pct;
                        cb.on("Downloading", pct, name + " " + (got / 1048576) + "/" + (total / 1048576) + " MB");
                    }
                }
            }
        } finally {
            out.close();
            conn.disconnect();
        }
        String gotSha = sha256(part);
        if (!sha.equalsIgnoreCase(gotSha)) {
            part.delete();
            throw new IOException("Checksum mismatch for " + name + " (expected " + sha.substring(0, 12)
                    + "…, got " + gotSha.substring(0, 12) + "…). The partial download was deleted.");
        }
        if (dest.exists()) dest.delete();
        if (!part.renameTo(dest)) throw new IOException("Could not finalise " + name);
        Logs.add("install", "ok " + name + " " + (got / 1048576) + " MB, checksum verified");
        return dest;
    }

    static String sha256(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new BufferedInputStream(new FileInputStream(f))) {
            byte[] b = new byte[65536];
            int n;
            while ((n = in.read(b)) > 0) md.update(b, 0, n);
        }
        StringBuilder sb = new StringBuilder();
        for (byte x : md.digest()) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    // --------------------------------------------------------------- extraction

    private void unzip(File zip, File dest) throws IOException {
        try (ZipInputStream in = new ZipInputStream(new BufferedInputStream(new FileInputStream(zip)))) {
            ZipEntry e;
            while ((e = in.getNextEntry()) != null) {
                String name = e.getName();
                if (name.equals("SYMLINKS.txt") || name.startsWith("SYMLINKS/")) continue;
                File out = new File(dest, name);
                if (!out.getCanonicalPath().startsWith(dest.getCanonicalPath())) {
                    throw new IOException("zip entry escapes prefix: " + name);
                }
                if (e.isDirectory()) {
                    out.mkdirs();
                    continue;
                }
                out.getParentFile().mkdirs();
                try (FileOutputStream fos = new FileOutputStream(out)) {
                    byte[] b = new byte[65536];
                    int n;
                    while ((n = in.read(b)) > 0) fos.write(b, 0, n);
                }
            }
        }
    }

    /** Bootstrap ships a symlink table that a plain unzip cannot reproduce. */
    private void linkBootstrap(File zip) throws IOException {
        try (ZipInputStream in = new ZipInputStream(new BufferedInputStream(new FileInputStream(zip)))) {
            ZipEntry e;
            while ((e = in.getNextEntry()) != null) {
                if (!"SYMLINKS.txt".equals(e.getName())) continue;
                java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
                byte[] b = new byte[8192];
                int n;
                while ((n = in.read(b)) > 0) buf.write(b, 0, n);
                for (String line : buf.toString("UTF-8").split("\n")) {
                    if (line.trim().isEmpty()) continue;
                    int sep = line.indexOf('\u2190');
                    if (sep < 0) continue;
                    String link = line.substring(0, sep).trim();
                    String target = line.substring(sep + 1).trim();
                    File dest = new File(prefix, target);
                    dest.getParentFile().mkdirs();
                    if (dest.exists()) continue;
                    try {
                        java.nio.file.Files.createSymbolicLink(dest.toPath(),
                                java.nio.file.Paths.get(link));
                    } catch (Exception ex) {
                        Logs.warn("install", "symlink " + target + " -> " + link + ": " + ex.getMessage());
                    }
                }
            }
        }
    }

    /** .deb is an ar archive; its data.tar.* member holds the prefix tree. */
    private void extractDeb(File deb) throws Exception {
        try (RandomAccessFile raf = new RandomAccessFile(deb, "r")) {
            byte[] magic = new byte[8];
            raf.readFully(magic);
            if (!new String(magic, "US-ASCII").equals("!<arch>\n")) {
                throw new IOException("not an ar archive: " + deb.getName());
            }
            byte[] hdr = new byte[60];
            while (raf.getFilePointer() + 60 <= raf.length()) {
                raf.readFully(hdr);
                String name = new String(hdr, 0, 16, "US-ASCII").trim().replaceAll("/$", "");
                String sizeStr = new String(hdr, 48, 10, "US-ASCII").trim();
                long size = sizeStr.isEmpty() ? 0 : Long.parseLong(sizeStr);
                if (name.startsWith("data.tar")) {
                    File tmp = new File(dl, "data.tar" + (name.endsWith(".xz") ? ".xz"
                            : name.endsWith(".gz") ? ".gz" : ".bin"));
                    try (FileOutputStream out = new FileOutputStream(tmp)) {
                        byte[] b = new byte[65536];
                        long left = size;
                        while (left > 0) {
                            int n = raf.read(b, 0, (int) Math.min(b.length, left));
                            if (n <= 0) break;
                            out.write(b, 0, n);
                            left -= n;
                        }
                    }
                    extractTar(tmp, name);
                    tmp.delete();
                    return;
                }
                raf.seek(raf.getFilePointer() + size + (size % 2));
            }
        }
        throw new IOException("no data.tar member in " + deb.getName());
    }

    private void extractTar(File archive, String memberName) throws IOException {
        String transform = "s,^\\./data/data/com\\.termux/files/usr/,,";
        List<String> cmd = new ArrayList<>();
        cmd.add(prefix.getPath() + "/bin/tar");
        cmd.add("-x");
        cmd.add(memberName.endsWith(".gz") ? "-z" : "-J");
        cmd.add("-f");
        cmd.add(archive.getPath());
        cmd.add("-C");
        cmd.add(prefix.getPath());
        cmd.add("--no-same-owner");
        cmd.add("--no-same-permissions");
        cmd.add("--transform");
        cmd.add(transform);
        Proc.Result r = Proc.run(cmd, Proc.env(prefix.getPath()), 180000);
        if (!r.ok()) {
            // Fall back to decompressing first, in case tar lacks xz support here.
            throw new IOException("tar failed: " + r.tail(6));
        }
    }

    // ------------------------------------------------------------- permissions

    /**
     * Java has no portable chmod, and files the app creates default to 0600.
     * android.system.Os.chmod sets the mode directly, which is what an exec
     * of these binaries needs; calling out to /system/bin/chmod proved
     * unreliable across images.
     */
    void chmod(File dir) {
        if (!dir.exists()) return;
        walkChmod(dir, 0755);
    }

    private void walkChmod(File f, int mode) {
        if (f.isDirectory()) {
            for (File child : f.listFiles() == null ? new File[0] : f.listFiles()) {
                walkChmod(child, mode);
            }
        }
        try {
            android.system.Os.chmod(f.getPath(), mode);
        } catch (Exception e) {
            Logs.warn("install", "chmod " + f.getPath() + ": " + e.getMessage());
        }
    }

    void chmodFile(File f) {
        try {
            android.system.Os.chmod(f.getPath(), 0755);
        } catch (Exception e) {
            Logs.warn("install", "chmod " + f.getPath() + ": " + e.getMessage());
        }
    }

    /** Reads a real mode back so the log shows what the kernel will see. */
    String modeOf(File f) {
        try {
            int m = android.system.Os.stat(f.getPath()).st_mode & 0777;
            return String.format("%o", m);
        } catch (Exception e) {
            return "? (" + e.getMessage() + ")";
        }
    }

    static Map<String, String> env(String prefixPath) { return Proc.env(prefixPath); }

    static InputStream bytes(byte[] b) { return new ByteArrayInputStream(b); }
}
