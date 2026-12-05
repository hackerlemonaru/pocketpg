# PocketPG API reference

This is the manual the phone serves at `GET /v1/guide` (no token required).
The machine-readable version is `GET /v1/openapi.json`.


PostgreSQL 18.7 running natively on an Android phone,
with a shell, a client gateway and this control plane. No root, no proot, no Docker.

- This guide (no token needed): GET /v1/guide
- OpenAPI document (no token needed): GET /v1/openapi.json
- Base URL: the hostname configured for the Cloudflare tunnel (Connect tab in the app).

## Authentication

Every /v1 endpoint except /v1/guide and /v1/openapi.json needs a token:

    Authorization: Bearer <token>
    X-PocketPG-Token: <token>            same value, for clients that drop Authorization

Create tokens with POST /v1/tokens or in the app (Agent tab). The plaintext is shown
once; only a verifier is stored afterwards, so a lost token is replaced, not recovered.

| scope  | allows |
| ------ | ------ |
| read   | status, metrics, power state, schema, query, logs, connections, gateway, backups, shell info |
| backup | read, plus POST /v1/backups/run |
| exec   | read and backup, plus POST /v1/exec |
| admin  | exec, plus create/drop databases, tuning, load tests, maintenance, waking the stack |
| owner  | everything: mint and revoke tokens, /v1/credentials, approvals, turning the stack off |

Scopes are additive (admin includes exec, backup and read). An admin token cannot
mint tokens, read credentials or turn the stack off. Destructive work needs an
approval id that only the owner can grant.

## Power: turn the phone's stack on and off

    GET  /v1/power                                  any scope
    POST /v1/power {"state":"off"}                 owner
    POST /v1/power {"state":"on"}                  admin or owner
    POST /v1/power {"state":"off","tunnel":false}  owner; stops the tunnel too

Off stops PostgreSQL (releasing the shared_buffers it reserves), the client gateway,
the metrics sampler and the backup scheduler. Nothing is deleted: the data directory
stays, and waking runs the same crash recovery a power cut would, which is safe.

The API and, by default, the tunnel keep running, because they are how the stack is
switched back on: a switch that killed its own remote control would be a trap. With
"tunnel":false the API is reachable only on the phone and the app must wake it.

GET /v1/status reports "power":"on" or "off", and stage "asleep" while off.
Waking takes about ten seconds.

## Endpoints

Status and measurement:

    GET  /v1/status              stage, ports, uptime, power, battery, backups
    GET  /v1/metrics             connections, tps, cache hit, latency percentiles, RAM, CPU, temperature, history
    GET  /v1/power               power state and what it controls
    GET  /v1/connections         live client backends
    GET  /v1/gateway             tunnel-gateway counters and capacity
    GET  /v1/tuning              effective PostgreSQL settings
    POST /v1/tuning {"maxConnections":200}    admin; restart to apply

Data:

    GET  /v1/databases                        names, sizes, connections
    POST /v1/databases {"name":"shop"}       admin
    POST /v1/approvals {"category":"drop","target":"shop"}
    POST /v1/databases/drop {"name":"shop","approvalId":"..."}
    GET  /v1/schema?database=shop             tables and columns, no rows
    POST /v1/query {"database":"shop","sql":"select * from t limit 100"}

/v1/query runs as the read-only role with a server-side timeout and a row limit, so
an agent cannot write through it. Anything else goes through /v1/exec.

Shell:

    GET  /v1/shell    environment, boot policy, battery exemption, scope catalogue
    POST /v1/exec {"cmd":"ls -la","cwd":"/data/data/in.pocketpg/files","timeoutMs":30000}

exec runs as the app's own Linux user (uid 10069), not root, with the bundled prefix
on PATH, a 128 KB output cap, a 120 s ceiling and three concurrent commands. It
exports PGHOST=127.0.0.1, PGPORT=5432, PGUSER=pocketpg_ro, PGDATABASE=postgres, and
a 0600 .pgpass covers that read-only role, so a bare psql works:

    {"cmd":"psql -X -Atc 'select count(*) from users' -d shop"}

For superuser access set PGUSER=postgres and use the password from /v1/credentials.

Backups and logs:

    GET  /v1/backups                     tiers, manifests, last status
    POST /v1/backups/run                 backup scope
    GET  /v1/logs?file=postgres.log      also cloudflared.log and initdb.log

Load testing:

    POST /v1/bench {"clients":60,"seconds":30}    admin; runs in the background
    GET  /v1/bench                                 last result: real tps, percentiles, peaks

Credentials and tokens:

    GET  /v1/credentials                        owner: database roles, gateway token, hostnames
    GET  /v1/tokens                             verifiers only, never plaintext
    POST /v1/tokens {"name":"agent","scope":"read","days":30}
    POST /v1/tokens/revoke {"id":"..."}       owner

Approvals:

    POST /v1/approvals {"category":"restart","target":"postgres"}   any scope; expires in 5 min
    GET  /v1/approvals
    POST /v1/approve {"id":"..."}                                  owner, also in the app
    POST /v1/maintenance {"action":"restart_postgres","approvalId":"..."}
    POST /v1/maintenance {"action":"checkpoint","approvalId":"..."}

## Limits and errors

- JSON in, JSON out; request bodies up to 64 KB.
- 8 heavy requests at a time (psql, pg_dump), 64 light reads, 3 shell commands.
- 401 wrong or missing token; 403 scope too small; 400 bad request; 404 unknown
  endpoint; 500 the action failed (the JSON says why); 503 busy, or the phone's
  keystore is unavailable (unlock it and retry).
- Every call is written to the app's event log and to logcat under the PocketPG tag.

## What this phone is not

There is no root: pm, am, settings, iptables and privileged ports are unavailable,
and other apps' data is unreadable. exec is a sandboxed shell inside the app's own
prefix, not a virtual machine.
