#!/usr/bin/env python3
"""Download every file DownloadManifest.java pins and check its SHA-256.

A manifest entry that 404s or hashes differently means a fresh install cannot
finish, which is exactly the failure the phone reports as
"download failed after 3 attempts for <name>.deb". Run from pocketpg/:

    python tools/verifydownloads.py            # all files, both ABIs
    python tools/verifydownloads.py aarch64    # one ABI
"""
import hashlib
import os
import re
import sys
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
MANIFEST = os.path.join(HERE, "..", "src", "main", "java", "in", "pocketpg",
                        "DownloadManifest.java")


def field(text, name):
    m = re.search(r'%s = "([^"]+)"' % name, text)
    return m.group(1) if m else None


def rows(text, abi):
    tag = "AARCH64" if abi == "aarch64" else "X86_64"
    body = re.search(r"DEBS_%s = \{(.*?)\n    \};" % tag, text, re.S).group(1)
    return re.findall(r'\{"([^"]+)", "([^"]+)", "([^"]+)", "([^"]+)"\}', body)


def check(url, want, label):
    h = hashlib.sha256()
    try:
        with urllib.request.urlopen(urllib.request.Request(
                url, headers={"User-Agent": "PocketPG/0.1 (Android)"}), timeout=300) as r:
            code = r.getcode()
            while True:
                chunk = r.read(1 << 20)
                if not chunk:
                    break
                h.update(chunk)
    except Exception as e:  # noqa: BLE001 - report, do not raise
        print("FAIL  %-42s %s" % (label, e))
        return False
    got = h.hexdigest()
    if code not in (200, 206) or got != want:
        print("FAIL  %-42s http=%s sha=%s want=%s" % (label, code, got[:16], want[:16]))
        return False
    print("ok    %-42s %s" % (label, url.rstrip("/").rsplit("/", 1)[-1]))
    return True


def main():
    text = open(MANIFEST, encoding="utf-8").read()
    abis = [a for a in sys.argv[1:] if a in ("aarch64", "x86_64")] or ["aarch64", "x86_64"]
    bad = 0
    for abi in abis:
        tag = "AARCH64" if abi == "aarch64" else "X86_64"
        print("== %s" % abi)
        if not check(field(text, "BOOTSTRAP_" + tag), field(text, "BOOTSTRAP_" + tag + "_SHA"),
                     "bootstrap-" + abi + ".zip"):
            bad += 1
        for name, url, sha, _ver in rows(text, abi):
            if not check(url, sha, name + ".deb"):
                bad += 1
    cf = "ARM64" if abis[0] == "aarch64" else "AMD64"
    print("== cloudflared")
    if not check(field(text, "CLOUDFLARED_" + cf), field(text, "CLOUDFLARED_" + cf + "_SHA"),
                 "cloudflared-linux-" + ("arm64" if cf == "ARM64" else "amd64")):
        bad += 1
    print("\n%s (%d problem(s))" % ("ALL FILES VERIFIED" if not bad else "PROBLEMS FOUND", bad))
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
