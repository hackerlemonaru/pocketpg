"""End-to-end checks against PocketPG, driven only through its public API.

The only inputs are the owner token and the API hostname: everything else
(database credentials, backups, scoped tokens, approvals, load test) is done
through /v1 exactly as a remote agent would.
"""
import json
import sys
import time
import urllib.error
import urllib.request

import os

BASE = os.environ.get("POCKETPG_API", "http://127.0.0.1:8444")
# Never commit a real token. Read it from the environment:
#   POCKETPG_OWNER=pgown_... python tools/apitest.py
OWNER = os.environ.get("POCKETPG_OWNER", "")
if not OWNER:
    sys.exit("set POCKETPG_OWNER (App -> API -> Reveal owner token) and POCKETPG_API")

results = []


def emit(line):
    # Windows consoles are cp1252; keep the report printable everywhere.
    print(line.encode("ascii", "replace").decode())


def call(method, path, token=OWNER, body=None, expect=None):
    url = BASE + path
    data = None
    # Cloudflare's browser-integrity check rejects requests with no user agent
    # (error 1010), so an API client must identify itself like any SDK would.
    headers = {"Accept": "application/json", "User-Agent": "PocketPG-apitest/1.0"}
    if body is not None:
        data = json.dumps(body).encode()
        headers["Content-Type"] = "application/json"
    if token:
        headers["Authorization"] = "Bearer " + token
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=90) as r:
            code, text = r.status, r.read().decode()
    except urllib.error.HTTPError as e:
        code, text = e.code, e.read().decode()
    try:
        parsed = json.loads(text) if text else {}
    except json.JSONDecodeError:
        parsed = {"_raw": text[:200]}
    if expect is not None and code != expect:
        raise AssertionError(f"{method} {path} -> {code} (expected {expect}): {text[:220]}")
    return code, parsed


def check(name, fn):
    started = time.time()
    try:
        detail = fn()
        results.append((True, name, detail or "", time.time() - started))
        emit(f"PASS  {name}  {detail or ''}")
    except Exception as e:  # noqa: BLE001 - a failed check is data, not a crash
        results.append((False, name, str(e), time.time() - started))
        emit(f"FAIL  {name}  {e}")


# ---------------------------------------------------------------- unauthenticated
def t_unauth():
    code, _ = call("GET", "/v1/status", token=None, expect=401)
    code2, _ = call("GET", "/v1/databases", token="pgown_wrong", expect=401)
    return f"{code}/{code2}"


def t_status():
    code, s = call("GET", "/v1/status", expect=200)
    assert s["postgres"] and s["gateway"] and s["api"], s
    assert s["tunnelProcess"] is True, "tunnel connector not running"
    return f"v{s['postgresVersion']} stage={s['stage']} up={s['uptimeSeconds']}s"


def t_metrics():
    code, m = call("GET", "/v1/metrics", expect=200)
    sys_ = m["system"]
    gw = m["gateway"]
    sizing = m["sizing"]
    assert sys_["ramTotalMb"] > 0 and sizing["sharedBuffersMb"] > 0, m
    return (f"conn={m['now']['connections']}/{m['now']['maxConnections']} "
            f"tps={m['now']['tps']} ram={sys_['ramUsedPct']}% "
            f"pgRss={sys_['postgresRssMb']}MB shared={sizing['sharedBuffersMb']}MB "
            f"guard={'on' if m['guard']['degraded'] else 'ok'}")


def t_gateway():
    code, g = call("GET", "/v1/gateway", expect=200)
    assert g["up"] is True, g
    m = call("GET", "/v1/metrics", expect=200)[1]
    return (f"up={g['up']} capacity={g['capacity']} tunnelsTotal={m['gateway']['tunnelsTotal']} "
            f"queries={m['gateway']['queries']}")


def t_connections():
    code, c = call("GET", "/v1/connections", expect=200)
    return f"{len(c.get('connections', []))} backends, tuning keys={len(c.get('tuning', {}))}"


def t_tuning():
    code, t = call("GET", "/v1/tuning", expect=200)
    return f"maxConnections={t.get('maxConnections')} shared={t.get('sharedBuffers')}"


def t_databases():
    code, d = call("GET", "/v1/databases", expect=200)
    names = [x["name"] for x in d["databases"]]
    assert "dating_site" in names, names
    return ", ".join(f"{x['name']}({x['size']})" for x in d["databases"])


def t_schema():
    code, s = call("GET", "/v1/schema?database=dating_site", expect=200)
    assert s.get("ok") is True, s
    assert "users" in s.get("raw", ""), "schema does not mention users"
    return f"ok, {len(s.get('raw', ''))} bytes"


def t_query():
    code, q = call("POST", "/v1/query",
                   body={"database": "dating_site",
                         "sql": "select count(*) as users from users"}, expect=200)
    assert q.get("ok") is True, q
    rows = [r for r in q.get("rows", "").strip().splitlines() if r.strip()]
    assert rows and rows[-1].strip() == "2000", rows
    return f"users={rows[-1].strip()} in {q.get('durationMs')}ms as {q.get('role')}"


def t_query_bad_db():
    code, q = call("POST", "/v1/query",
                   body={"database": "no_such_db", "sql": "select 1"}, expect=200)
    assert q.get("ok") is False and "unknown database" in q.get("error", ""), q
    return q["error"]


def t_openapi():
    code, o = call("GET", "/v1/openapi.json", token=None, expect=200)
    paths = o.get("paths", {})
    missing = [p for p in ("/v1/status", "/v1/query", "/v1/databases", "/v1/bench",
                           "/v1/tokens", "/v1/credentials", "/v1/logs")
               if p not in paths]
    assert not missing, f"missing {missing}"
    return f"{len(paths)} documented paths"


def t_create_db():
    code, r = call("POST", "/v1/databases", body={"name": "api_probe"}, expect=200)
    assert r.get("ok") is True, r
    names = [x["name"] for x in r["databases"]]
    assert "api_probe" in names, names
    return "api_probe created"


def t_tokens():
    code, read = call("POST", "/v1/tokens", body={"name": "probe-read", "scope": "read", "days": 1}, expect=200)
    code, backup = call("POST", "/v1/tokens", body={"name": "probe-backup", "scope": "backup", "days": 1}, expect=200)
    code, bad = call("POST", "/v1/tokens", body={"name": "probe-bad", "scope": "owner"}, expect=400)
    for t in (read, backup):
        assert t["token"].startswith("pgag_"), t
    globals()["READ"] = read["token"]
    globals()["BACKUP"] = backup["token"]
    globals()["READ_ID"] = read["id"]
    assert read["id"], read
    code, lst = call("GET", "/v1/tokens", expect=200)
    assert not any("hash" in t for t in lst["tokens"]), "verifier leaked"
    return f"{len(lst['tokens'])} tokens listed, plaintext never stored"


def t_read_scope():
    call("GET", "/v1/status", token=READ, expect=200)
    call("POST", "/v1/bench", token=READ, body={"clients": 1, "seconds": 1}, expect=403)
    call("POST", "/v1/databases", token=READ, body={"name": "nope"}, expect=403)
    call("GET", "/v1/credentials", token=READ, expect=403)
    call("POST", "/v1/backups/run", token=READ, expect=403)
    return "read: status 200; bench/create/credentials/backup all 403"


def t_backup_scope():
    code, b = call("POST", "/v1/backups/run", token=BACKUP, expect=200)
    code2, _ = call("POST", "/v1/databases", token=BACKUP, body={"name": "nope"}, expect=403)
    call("GET", "/v1/backups", token=BACKUP, expect=200)
    assert b.get("set") or b.get("status"), b
    return f"backup ran ({b.get('set', 'set?')}), create denied {code2}"


def t_backups_list():
    code, b = call("GET", "/v1/backups", expect=200)
    summary = b.get("summary", {})
    assert summary.get("rollingCount", 0) >= 1, summary
    assert str(summary.get("lastStatus", "")).startswith("ok"), summary
    names = sorted({i.get("database") for i in b.get("items", [])})
    return f"rolling={summary['rollingCount']} last={summary['lastStatus']} dbs={names}"


def t_logs():
    code, l = call("GET", "/v1/logs?file=cloudflared.log", expect=200)
    assert "Registered tunnel connection" in l.get("lines", ""), l.get("lines", "")[-300:]
    code, bad = call("GET", "/v1/logs?file=../../etc/passwd", expect=400)
    return "tunnel log readable, traversal refused"


def t_drop_requires_approval():
    code, r = call("POST", "/v1/databases/drop", body={"name": "api_probe"}, expect=200)
    assert r.get("ok") is False and "approval" in r.get("error", ""), r
    return "refused without approval"


def t_approval_flow():
    code, req = call("POST", "/v1/approvals", token=READ,
                     body={"category": "drop", "target": "api_probe"}, expect=200)
    assert req.get("approvalRequired") is True and req.get("id"), req
    aid = req["id"]
    # An agent token cannot approve its own request.
    call("POST", "/v1/approve", token=READ, body={"id": aid}, expect=403)
    code, ok = call("POST", "/v1/approve", body={"id": aid}, expect=200)
    assert ok.get("ok") is True, ok
    code, drop = call("POST", "/v1/databases/drop", body={"name": "api_probe", "approvalId": aid}, expect=200)
    assert drop.get("ok") is True, drop
    names = [x["name"] for x in drop["databases"]]
    assert "api_probe" not in names, names
    # One-time use: the same approval cannot drop twice.
    code, again = call("POST", "/v1/databases/drop", body={"name": "api_probe", "approvalId": aid}, expect=200)
    assert again.get("ok") is False, again
    return "requested, agent denied, owner approved, dropped once"


def t_bench():
    code, b = call("POST", "/v1/bench", body={"clients": 20, "seconds": 15}, expect=202)
    assert b.get("accepted") is True, b
    for _ in range(40):
        time.sleep(3)
        code, r = call("GET", "/v1/bench", expect=200)
        if not r.get("running") and r.get("last"):
            last = r["last"]
            assert last.get("ok") is True, last
            return (f"{last.get('tps')} tps, p50 {last.get('p50Ms')}ms, "
                    f"p95 {last.get('p95Ms')}ms, {last.get('transactions')} txns")
    raise AssertionError("bench did not finish in 120s")


def t_maintenance():
    code, req = call("POST", "/v1/approvals", body={"category": "restart", "target": "postgres"}, expect=200)
    aid = req["id"]
    call("POST", "/v1/approve", body={"id": aid}, expect=200)
    code, r = call("POST", "/v1/maintenance", body={"action": "restart_postgres", "approvalId": aid}, expect=200)
    assert r.get("ok") is True, r
    for _ in range(20):
        time.sleep(3)
        code, s = call("GET", "/v1/status", expect=200)
        if s.get("postgres"):
            break
    else:
        raise AssertionError("postgres did not come back")
    code, q = call("POST", "/v1/query",
                   body={"database": "dating_site", "sql": "select count(*) from messages"}, expect=200)
    assert q.get("ok") is True, q
    return f"restarted, messages still {q['rows'].strip().splitlines()[1]}"


def t_revoke():
    code, r = call("POST", "/v1/tokens/revoke", body={"id": READ_ID}, expect=200)
    assert r.get("ok") is True, r
    call("GET", "/v1/status", token=READ, expect=401)
    return "revoked token now 401"


for name, fn in [
    ("unauthenticated requests", t_unauth),
    ("status through tunnel", t_status),
    ("metrics", t_metrics),
    ("gateway", t_gateway),
    ("connections", t_connections),
    ("tuning", t_tuning),
    ("databases", t_databases),
    ("schema", t_schema),
    ("read-only query on user data", t_query),
    ("unknown database rejected", t_query_bad_db),
    ("openapi", t_openapi),
    ("create database", t_create_db),
    ("scoped tokens", t_tokens),
    ("read scope limits", t_read_scope),
    ("backup scope", t_backup_scope),
    ("backups list", t_backups_list),
    ("log tail", t_logs),
    ("drop needs approval", t_drop_requires_approval),
    ("approval flow", t_approval_flow),
    ("load test", t_bench),
    ("maintenance restart", t_maintenance),
    ("revoke token", t_revoke),
]:
    check(name, fn)

failed = [r for r in results if not r[0]]
print()
print(f"{len(results) - len(failed)}/{len(results)} checks passed")
sys.exit(1 if failed else 0)
