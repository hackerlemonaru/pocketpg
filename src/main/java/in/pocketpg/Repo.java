package in.pocketpg;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/**
 * The Termux package index, read at install time.
 *
 * DownloadManifest pins one exact file per package, which is what makes the
 * install verifiable. But the repository rolls versions and deletes the old
 * pool file, and then a pinned URL answers 404 and the whole install fails with
 * "download failed after 3 attempts". This index is the way back: when a pinned
 * file is gone, the same package is fetched at the version the repository
 * serves today, with the SHA-256 the index itself publishes.
 *
 * Best effort by design: an unreachable index leaves {@link #get} empty and the
 * installer reports the original pinned-download error.
 */
final class Repo {
    static final class Entry {
        final String url;
        final String sha256;
        final String version;

        Entry(String url, String sha256, String version) {
            this.url = url;
            this.sha256 = sha256;
            this.version = version;
        }
    }

    private final Map<String, Entry> packages = new HashMap<>();
    private final String abi;

    private Repo(String abi) { this.abi = abi; }

    /** Returns null when the index cannot be fetched or parsed. */
    static Repo load(String abi) {
        Repo repo = new Repo(abi);
        String base = DownloadManifest.TERMUX_BASE;
        String url = base + "dists/stable/main/binary-" + abi + "/Packages.gz";
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(20000);
            c.setReadTimeout(60000);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("User-Agent", "PocketPG/0.1 (Android)");
            int code = c.getResponseCode();
            if (code != 200) throw new IOException("HTTP " + code);
            InputStream raw = new BufferedInputStream(c.getInputStream());
            BufferedReader in = new BufferedReader(new InputStreamReader(
                    new GZIPInputStream(raw), "UTF-8"));
            String pkg = null, version = null, file = null, sha = null;
            String line;
            while ((line = in.readLine()) != null) {
                if (line.isEmpty()) {
                    repo.add(base, pkg, version, file, sha);
                    pkg = version = file = sha = null;
                    continue;
                }
                int sep = line.indexOf(": ");
                if (sep <= 0) continue;
                String key = line.substring(0, sep);
                String value = line.substring(sep + 2).trim();
                if (key.equals("Package")) pkg = value;
                else if (key.equals("Version")) version = value;
                else if (key.equals("Filename")) file = value;
                else if (key.equals("SHA256")) sha = value;
            }
            repo.add(base, pkg, version, file, sha);
            in.close();
            Logs.add("install", "package index read: " + repo.packages.size()
                    + " packages for " + abi);
        } catch (Exception e) {
            Logs.warn("install", "package index unavailable (" + e.getMessage()
                    + "); pinned files only");
            return null;
        }
        return repo;
    }

    private void add(String base, String pkg, String version, String file, String sha) {
        if (pkg == null || file == null || sha == null) return;
        packages.put(pkg, new Entry(base + encode(file), sha, version == null ? "?" : version));
    }

    /**
     * The index writes the package epoch as a literal ':' (ca-certificates_1:
     * 2026.12.03_all.deb) while the pool only answers the percent-encoded form,
     * %3A. A '+' in a version stays literal.
     */
    static String encode(String filename) {
        StringBuilder b = new StringBuilder(filename.length() + 8);
        for (int i = 0; i < filename.length(); i++) {
            char ch = filename.charAt(i);
            if (ch == ':') b.append("%3A");
            else if (ch == '%') b.append("%25");
            else if (ch == ' ') b.append("%20");
            else b.append(ch);
        }
        return b.toString();
    }

    Entry get(String pkg) { return packages.get(pkg); }

    String abi() { return abi; }

    /**
     * Keeps a copy of the index next to the downloads so a later install can
     * still resolve a package after the pool moved on, even with no index.
     */
    static void save(Repo repo, File dest) {
        if (repo == null) return;
        try (FileOutputStream out = new FileOutputStream(dest)) {
            for (Map.Entry<String, Entry> e : repo.packages.entrySet()) {
                Entry v = e.getValue();
                out.write((e.getKey() + "\t" + v.url + "\t" + v.sha256 + "\t" + v.version + "\n")
                        .getBytes("UTF-8"));
            }
        } catch (IOException ignored) {
            // A missing cache only costs a network round trip.
        }
    }
}
