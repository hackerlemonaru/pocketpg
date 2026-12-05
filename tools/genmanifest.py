#!/usr/bin/env python3
"""Regenerate DownloadManifest.java from the live Termux repository index.

The pinned manifest is what a fresh install downloads, so it has to name files
the repository still serves. Termux rolls package versions every few days and
encodes the epoch in the pool filename as "%3A", so hand-editing the list
breaks: a missing file means the phone cannot install PostgreSQL at all.

Run from pocketpg/:
    python tools/genmanifest.py            # rewrite the manifest
    python tools/genmanifest.py --check     # report drift, exit 1 on mismatch

Only the packages in NEEDED are pinned; their dependency closure is resolved
from the index so a new transitive library is picked up automatically.
"""
import gzip
import hashlib
import os
import re
import sys
import urllib.error
import urllib.parse
import urllib.request

BASE = "https://packages.termux.dev/apt/termux-main/"
POSTGRES = "postgresql"
ROOTS = ["postgresql", "ca-certificates"]
ABIS = ["aarch64", "x86_64"]
OUT = os.path.join(os.path.dirname(__file__), "..", "src", "main", "java", "in", "pocketpg",
                   "DownloadManifest.java")
BOOTSTRAP = ("https://github.com/termux/termux-packages/releases/download/"
             "bootstrap-2026.11.29-r1+apt.android-7/bootstrap-%s.zip")
CLOUDFLARED = ("https://github.com/cloudflare/cloudflared/releases/download/"
               "2026.11.2/cloudflared-linux-%s")


def get(url, timeout=60):
    req = urllib.request.Request(url, headers={"User-Agent": "PocketPG-genmanifest"})
    return urllib.request.urlopen(req, timeout=timeout).read()


def index(abi):
    """Parse Packages.xz into {name: {...}} for one ABI."""
    raw = get(BASE + "dists/stable/main/binary-%s/Packages.gz" % abi)
    text = gzip.decompress(raw).decode("utf-8", "replace").replace("\r\n", "\n")
    pkgs = {}
    for block in text.split("\n\n"):
        rec = {}
        for line in block.splitlines():
            m = re.match(r"^([A-Za-z0-9-]+): (.*)$", line)
            if m:
                rec[m.group(1)] = m.group(2).strip()
        if "Package" in rec and "Filename" in rec:
            pkgs[rec["Package"]] = rec
    return pkgs


def closure(pkgs, roots):
    seen, todo = set(), list(roots)
    while todo:
        name = todo.pop()
        if name in seen or name not in pkgs:
            continue
        seen.add(name)
        for dep in re.split(r",\s*", pkgs[name].get("Depends", "")):
            dep = dep.strip()
            if not dep:
                continue
            # Drop version constraints and alternatives: "a (>= 1) | b".
            for alt in dep.split("|"):
                alt = alt.strip().split(" ")[0]
                if alt and alt not in seen:
                    todo.append(alt)
    return seen


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def remote_sha(url):
    h = hashlib.sha256()
    with urllib.request.urlopen(urllib.request.Request(
            url, headers={"User-Agent": "PocketPG-genmanifest"}), timeout=600) as r:
        while True:
            chunk = r.read(1 << 20)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


def java_rows(abi):
    pkgs = index(abi)
    rows = []
    for name in sorted(closure(pkgs, ROOTS)):
        rec = pkgs[name]
        # The index writes the epoch as a literal ':' but the pool serves it
        # percent-encoded (%3A); a '+' stays literal.
        url = BASE + urllib.parse.quote(rec["Filename"], safe="/+")
        req = urllib.request.Request(url, headers={"User-Agent": "PocketPG",
                                                  "Range": "bytes=0-0"})
        try:
            code = urllib.request.urlopen(req, timeout=60).getcode()
        except urllib.error.HTTPError as e:
            code = e.code
        if code not in (200, 206):
            raise SystemExit("index names %s but %s returns HTTP %d" % (name, url, code))
        rows.append((name, url, rec["SHA256"], rec["Version"]))
    return rows


def render(rows_by_abi, boot, cf):
    def arr(rows):
        out = []
        for name, url, sha, ver in rows:
            out.append('        {"%s", "%s", "%s", "%s"},' % (name, url, sha, ver))
        return "\n".join(out)

    return '''package in.pocketpg;

/**
 * Pinned runtime downloads, generated from the live Termux repository index by
 * tools/genmanifest.py — do not hand-edit. Every entry carries the SHA-256 the
 * repository index publishes, and the installer refuses any byte that does not
 * match.
 *
 * PostgreSQL %(pg)s is what the Termux repository currently ships. The app
 * records the major version it installed and refuses to open a cluster whose
 * PG_VERSION differs from it (see Engine.ensureCluster).
 */
final class DownloadManifest {
    static final String TERMUX_BASE = "%(base)s";
    static final String POSTGRES_VERSION = "%(pg)s";
    static final String POSTGRES_MAJOR = "%(major)s";
    static final String CLOUDFLARED_AMD64 = "%(cfx)s";
    static final String CLOUDFLARED_AMD64_SHA = "%(cfxsha)s";
    static final String CLOUDFLARED_ARM64 = "%(cfa)s";
    static final String CLOUDFLARED_ARM64_SHA = "%(cfasha)s";

    static final String BOOTSTRAP_X86_64 = "%(bootx)s";
    static final String BOOTSTRAP_X86_64_SHA = "%(bootxsha)s";
    static final String[][] DEBS_X86_64 = {
%(x86)s
    };

    static final String BOOTSTRAP_AARCH64 = "%(boota)s";
    static final String BOOTSTRAP_AARCH64_SHA = "%(bootasha)s";
    static final String[][] DEBS_AARCH64 = {
%(arm)s
    };

    private DownloadManifest() {}
}
''' % dict(
        pg=POSTGRES_VERSION, major=POSTGRES_VERSION.split(".")[0], base=BASE,
        cfx=CLOUDFLARED % "amd64", cfxsha=cf["amd64"],
        cfa=CLOUDFLARED % "arm64", cfasha=cf["arm64"],
        bootx=BOOTSTRAP % "x86_64", bootxsha=boot["x86_64"],
        boota=BOOTSTRAP % "aarch64", bootasha=boot["aarch64"],
        x86=arr(rows_by_abi["x86_64"]), arm=arr(rows_by_abi["aarch64"]))


def main():
    check = "--check" in sys.argv
    global POSTGRES_VERSION
    rows = {}
    for abi in ABIS:
        rows[abi] = java_rows(abi)
    # The version is the same for every ABI; take aarch64 as the reference.
    POSTGRES_VERSION = dict((n, v) for n, _, _, v in rows["aarch64"])[POSTGRES]
    boot, cf = {}, {}
    for name in ("aarch64", "x86_64"):
        url = BOOTSTRAP % name
        boot[name] = remote_sha(url)
        if check and boot[name] != _pinned_bootstrap(name):
            raise SystemExit("%s bootstrap checksum drifted: repo %s" % (name, boot[name]))
    for name in ("arm64", "amd64"):
        cf[name] = remote_sha(CLOUDFLARED % name)

    body = render(rows, boot, cf)
    old = open(OUT, "r", encoding="utf-8", newline="").read() if os.path.exists(OUT) else ""
    old_norm = old.replace("\r\n", "\n")
    if check:
        if old_norm == body:
            print("manifest up to date (%d packages per ABI)" % len(rows["aarch64"]))
            return
        raise SystemExit("manifest is stale: run python tools/genmanifest.py")
    if old_norm == body:
        print("manifest already current; nothing written")
        return
    with open(OUT, "w", encoding="utf-8", newline="\r\n") as fh:
        fh.write(body)
    print("wrote %s: %d packages per ABI, postgresql %s"
          % (os.path.normpath(OUT), len(rows["aarch64"]), POSTGRES_VERSION))


def _pinned_bootstrap(abi):
    text = open(OUT, "r", encoding="utf-8").read()
    m = re.search(r"BOOTSTRAP_%s_SHA = \"([0-9a-f]+)\";"
                  % ("AARCH64" if abi == "aarch64" else "X86_64"), text)
    return m.group(1) if m else ""


if __name__ == "__main__":
    main()
