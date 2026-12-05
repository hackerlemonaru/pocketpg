#!/usr/bin/env python3
"""Fail if a secret from seed.properties appears anywhere in the tree.

The personal build bakes a Cloudflare connector token and an owner token into
Seed.java. The public repository must never contain either value, nor the
keystore that signs the personal APK. Run before every push:

    python tools/leakcheck.py

It prints file names and byte offsets only — never the secret itself.
"""
import os
import re
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
SKIP_DIRS = {".git", "build", "node_modules", "__pycache__"}
SKIP_FILES = {"seed.properties"}
# The signing key for the personal build: publishing it would let anyone sign an
# update Android accepts over the personal install.
FORBIDDEN_FILES = {"debug.keystore"}


def secrets():
    vals = {}
    path = os.path.join(ROOT, "seed.properties")
    if not os.path.isfile(path):
        return vals
    for line in open(path, encoding="utf-8"):
        line = line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        k, v = line.split("=", 1)
        v = v.strip()
        # Short values would match ordinary text; the tokens are long.
        if len(v) >= 24:
            vals[k.strip()] = v
    return vals


def tracked():
    """Exactly what a push would carry: tracked plus untracked, minus ignored."""
    try:
        import subprocess
        out = subprocess.run(["git", "ls-files", "-co", "--exclude-standard"], cwd=ROOT,
                             capture_output=True, text=True, check=True).stdout
        return [os.path.join(ROOT, p) for p in out.splitlines() if p]
    except Exception:
        return list(walk())


def walk():
    for base, dirs, files in os.walk(ROOT):
        dirs[:] = [d for d in dirs if d not in SKIP_DIRS]
        for name in files:
            p = os.path.join(base, name)
            if os.path.getsize(p) > 40 * 1024 * 1024:
                continue
            yield p


def main():
    vals = secrets()
    if not vals:
        print("no seed.properties here; scanning for the known shapes only")
    bad = 0
    for p in tracked():
        rel = os.path.relpath(p, ROOT).replace("\\", "/")
        if os.path.basename(p) in FORBIDDEN_FILES:
            print("FAIL  forbidden file: " + rel)
            bad += 1
            continue
        if rel in SKIP_FILES:
            continue
        try:
            data = open(p, "rb").read()
        except OSError:
            continue
        for name, value in vals.items():
            needle = value.encode()
            at = data.find(needle)
            if at >= 0:
                print("FAIL  %s carries %s at byte %d" % (rel, name, at))
                bad += 1
    # Any stray prefix that looks like a real credential shape.
    for p in tracked():
        rel = os.path.relpath(p, ROOT).replace("\\", "/")
        if rel in SKIP_FILES:
            continue
        try:
            text = open(p, "r", encoding="utf-8", errors="ignore").read()
        except OSError:
            continue
        # A real credential is the prefix plus a long random body; prose like
        # "pgown_..." and the generator prefix alone are not.
        for m in re.finditer(r"\b(pgown_|pgadm_|pgbk_)[A-Za-z0-9]{20,}", text):
            line = text[:m.start()].count("\n") + 1
            print("FAIL  %s:%d has a hardcoded %s credential" % (rel, line, m.group(1)))
            bad += 1
    print("\n%s (%d finding(s))" % ("NO SECRETS FOUND" if not bad else "LEAKS FOUND", bad))
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
