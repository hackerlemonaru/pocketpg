"""Checks for the new scope-aware endpoints: /v1/shell, /v1/exec, admin/exec scopes."""
import json
import os
import sys
import urllib.error
import urllib.request

BASE = os.environ.get("POCKETPG_API", "http://127.0.0.1:8444")
OWNER = os.environ.get("POCKETPG_OWNER", "")
if not OWNER:
    sys.exit("set POCKETPG_OWNER (App -> API -> Reveal owner token) and POCKETPG_API")
UA = "PocketPG-scopetest/1.0"
results = []


def call(method, path, token=OWNER, body=None, expect=None):
    data = None
    headers = {"Accept": "application/json", "User-Agent": UA}
    if body is not None:
        data = json.dumps(body).encode()
        headers["Content-Type"] = "application/json"
    if token:
        headers["Authorization"] = "Bearer " + token
    req = urllib.request.Request(BASE + path, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=120) as r:
            code, text = r.status, r.read().decode()
    except urllib.error.HTTPError as e:
        code, text = e.code, e.read().decode()
    try:
        parsed = json.loads(text) if text else {}
    except json.JSONDecodeError:
        parsed = {"_raw": text[:300]}
    if expect is not None and code != expect:
        raise AssertionError("%s %s -> %s (want %s): %s" % (method, path, code, expect, text[:300]))
    return code, parsed


def check(name, fn):
    try:
        detail = fn()
        results.append((True, name))
        print("PASS  %-42s %s" % (name, detail or ""))
    except Exception as e:  # noqa: BLE001
        results.append((False, name))
        print("FAIL  %-42s %s" % (name, e))


def t_shell_info():
    code, s = call("GET", "/v1/shell", expect=200)
    scopes = [x["scope"] for x in s["scopes"]]
    assert scopes == ["read", "backup", "exec", "admin", "owner"], scopes
    assert s["shell"].endswith("/bin/sh"), s["shell"]
    assert s["bootStart"] is True, s
    return "shell=%s scopes=%s bootStart=%s batteryExempt=%s" % (
        s["shell"], ",".join(scopes), s["bootStart"], s["batteryExempt"])


def t_make_tokens():
    globals()["EXEC"] = call("POST", "/v1/tokens",
                             body={"name": "probe-exec", "scope": "exec", "days": 1},
                             expect=200)[1]["token"]
    globals()["ADMIN"] = call("POST", "/v1/tokens",
                              body={"name": "probe-admin", "scope": "admin", "days": 1},
                              expect=200)[1]["token"]
    globals()["READ"] = call("POST", "/v1/tokens",
                             body={"name": "probe-read2", "scope": "read", "days": 1},
                             expect=200)[1]["token"]
    lst = call("GET", "/v1/tokens", expect=200)[1]["tokens"]
    globals()["IDS"] = {t["name"]: t["id"] for t in lst if t["name"].startswith("probe-")}
    assert set(globals()["IDS"]) >= {"probe-exec", "probe-admin", "probe-read2"}, lst
    return "exec/admin/read tokens minted"


def t_exec_basic():
    code, r = call("POST", "/v1/exec", token=globals()["EXEC"],
                   body={"cmd": "echo hello from $(uname -m); pwd; psql --version; whoami"},
                   expect=200)
    assert r["ok"] is True and r["exitCode"] == 0, r
    out = r["output"]
    assert "hello from" in out, out
    assert "psql (PostgreSQL)" in out, out
    return "exit 0 in %sms: %s" % (r["durationMs"], out.strip().replace("\n", " | "))


def t_exec_writes():
    probe = "/data/data/in.pocketpg/files/exec_probe.txt"
    code, r = call("POST", "/v1/exec", token=globals()["ADMIN"],
                   body={"cmd": "date +exec-%s > " + probe + " && cat " + probe},
                   expect=200)
    assert r["ok"] is True and "exec-" in r["output"], r
    return r["output"].strip()


def t_exec_no_root():
    code, r = call("POST", "/v1/exec", token=globals()["ADMIN"],
                   body={"cmd": "id -u; ls /data/data | head -3; which pm || echo no-pm"}, expect=200)
    out = r["output"]
    assert out.strip().splitlines()[0] != "0", "commands must not be root"
    return out.strip().replace("\n", " | ")


def t_exec_cwd():
    code, r = call("POST", "/v1/exec", token=globals()["ADMIN"],
                   body={"cmd": "pwd", "cwd": "/data/data/in.pocketpg/files"}, expect=200)
    assert r["cwd"] == "/data/data/in.pocketpg/files" and r["output"].strip().endswith("/files"), r
    return r["output"].strip()


def t_exec_timeout():
    code, r = call("POST", "/v1/exec", token=globals()["ADMIN"],
                   body={"cmd": "sleep 5", "timeoutMs": 1000}, expect=200)
    assert r["timedOut"] is True and r["ok"] is False, r
    return "killed after %sms (timedOut=%s)" % (r["durationMs"], r["timedOut"])


def t_exec_needs_scope():
    call("POST", "/v1/exec", token=globals()["READ"], body={"cmd": "echo nope"}, expect=403)
    return "read token denied 403"


def t_exec_token_reads():
    call("GET", "/v1/status", token=globals()["EXEC"], expect=200)
    call("POST", "/v1/databases", token=globals()["EXEC"], body={"name": "nope"}, expect=403)
    call("GET", "/v1/credentials", token=globals()["EXEC"], expect=403)
    return "exec can read status, cannot create a db or read credentials"


def t_admin_scope():
    call("GET", "/v1/status", token=globals()["ADMIN"], expect=200)
    call("GET", "/v1/credentials", token=globals()["ADMIN"], expect=403)
    call("POST", "/v1/tokens", token=globals()["ADMIN"],
         body={"name": "escalate", "scope": "owner"}, expect=403)
    call("POST", "/v1/tokens", token=globals()["ADMIN"],
         body={"name": "escalate2", "scope": "read"}, expect=403)
    return "admin reads, but cannot mint tokens or read credentials"


def t_admin_creates_db():
    code, r = call("POST", "/v1/databases", token=globals()["ADMIN"],
                   body={"name": "admin_probe"}, expect=200)
    assert r["ok"] is True and "admin_probe" in [x["name"] for x in r["databases"]], r
    return "admin_probe created"


def t_admin_maintenance_gate():
    code, r = call("POST", "/v1/maintenance", token=globals()["ADMIN"],
                   body={"action": "checkpoint", "approvalId": "bogus"}, expect=200)
    assert r["ok"] is False and "approval" in r["error"], r
    return "refused without a real approval id"


def t_drop_with_approval():
    req = call("POST", "/v1/approvals", token=globals()["ADMIN"],
               body={"category": "drop", "target": "admin_probe"}, expect=200)[1]
    aid = req.get("id")
    assert aid, req
    call("POST", "/v1/approve", token=globals()["ADMIN"], body={"id": aid}, expect=403)
    call("POST", "/v1/approve", body={"id": aid}, expect=200)
    code, r = call("POST", "/v1/databases/drop", token=globals()["ADMIN"],
                   body={"name": "admin_probe", "approvalId": aid}, expect=200)
    assert r["ok"] is True and "admin_probe" not in [x["name"] for x in r["databases"]], r
    return "dropped once, agent approval refused"


def t_openapi_exec():
    code, o = call("GET", "/v1/openapi.json", token=None, expect=200)
    paths = o.get("paths", {})
    assert "/v1/exec" in paths and "/v1/shell" in paths, list(paths)
    return "%d paths incl. /v1/exec and /v1/shell" % len(paths)


def t_cleanup():
    call("POST", "/v1/exec", body={"cmd": "rm -f /data/data/in.pocketpg/files/exec_probe.txt"}, expect=200)
    for name, tid in globals()["IDS"].items():
        call("POST", "/v1/tokens/revoke", body={"id": tid}, expect=200)
    call("POST", "/v1/exec", token=globals()["ADMIN"], body={"cmd": "echo x"}, expect=401)
    call("POST", "/v1/exec", token=globals()["EXEC"],
         body={"cmd": "rm -f /data/data/in.pocketpg/files/exec_probe.txt"}, expect=401)
    call("GET", "/v1/status", token=globals()["READ"], expect=401)
    return "all probe tokens revoked and now 401"


for name, fn in [
    ("shell environment and scope catalogue", t_shell_info),
    ("mint exec/admin/read tokens", t_make_tokens),
    ("exec: psql, uname, whoami", t_exec_basic),
    ("exec: writes inside app storage", t_exec_writes),
    ("exec: runs as app uid, not root", t_exec_no_root),
    ("exec: cwd honoured", t_exec_cwd),
    ("exec: timeout enforced", t_exec_timeout),
    ("exec: read token denied", t_exec_needs_scope),
    ("exec: scope is additive to read", t_exec_token_reads),
    ("admin: no token or credential rights", t_admin_scope),
    ("admin: creates a database", t_admin_creates_db),
    ("admin: maintenance still needs approval", t_admin_maintenance_gate),
    ("admin: drop needs owner approval", t_drop_with_approval),
    ("openapi documents new endpoints", t_openapi_exec),
    ("revoke probe tokens", t_cleanup),
]:
    check(name, fn)

failed = [n for ok, n in results if not ok]
print()
print("%d/%d checks passed" % (len(results) - len(failed), len(results)))
sys.exit(1 if failed else 0)
