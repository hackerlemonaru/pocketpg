<p align="center">
  <img src="docs/banner.jpg" alt="PocketPG: PostgreSQL on a phone, reachable through a Cloudflare tunnel" width="100%">
</p>

<h1 align="center">PocketPG</h1>

<p align="center">
  <strong>PostgreSQL 18.7, a WebSocket client gateway and a complete management API,
  running natively on an ordinary Android phone.</strong><br>
  No root. No proot. No Docker. No VPS. No Termux app to install alongside it.
</p>

<p align="center">
  <a href="https://github.com/hackerlemonaru/pocketpg/releases">Download APK</a> ·
  <a href="docs/API.md">API reference</a> ·
  <a href="#build-from-source">Build from source</a>
</p>

---

## Why

A spare phone is a small, quiet, always-on computer with a battery, a modem and a
working Linux kernel. PocketPG turns one into a real PostgreSQL server you can
reach from anywhere, and drive entirely over HTTP:

- **PostgreSQL** built for Termux, extracted into app-private storage and run
  natively — no ptrace, no system-call trampoline, no proot.
- **A client gateway** that speaks the PostgreSQL wire protocol inside
  WebSocket frames, so `psql`, `pg`, `psycopg`, DBeaver and anything else that
  connects can do it through ports 80/443 instead of a raw 5432.
- **A management API** (`/v1`) with a shell, SQL execution, metrics, backups,
  token scopes and a power switch — documented well enough that an AI agent can
  read one URL and operate the whole thing.
- **A Cloudflare tunnel** so the phone needs no port forwarding, no static IP
  and no public listener.

## Screenshots

| Overview | Setup and install |
| --- | --- |
| ![Overview tab](docs/screenshot-overview.png) | ![Setup tab](docs/screenshot-setup.png) |

## Features

**Database**
- PostgreSQL 18.7 with `shared_buffers` sized from the device's RAM, tuned by a
  single restart.
- Databases, roles, SQL, schema introspection and `pg_dump`-based backups, all
  from the API or the app.
- Two backup tiers: rolling sets every five minutes (ten kept) and one daily
  archive at 23:55 Asia/Kolkata, kept indefinitely. Both are gzipped plain SQL
  that loads into any PostgreSQL host.
- Restore *rehearsal*: an archive is restored into a scratch database, checked,
  then dropped, so a backup is proven loadable instead of assumed.

**Access**
- Client gateway on `127.0.0.1:8443` (WebSocket, PostgreSQL wire protocol) and
  management API on `127.0.0.1:8444`, both published through one tunnel.
- Scoped API tokens: `read` < `backup` < `exec` < `admin`, plus a separate
  `owner` scope for minting tokens, reading credentials and destructive work.
- Approval ids for destructive actions: an admin token can *request* a restart
  or a checkpoint, only the owner can grant it, and the grant expires.
- Secrets live in the Android keystore, never in a file, the log or a response.

**Operations**
- **Power switch.** `POST /v1/power {"state":"off"}` stops PostgreSQL and frees
  the memory it reserves, plus the gateway, metrics sampler and backup
  scheduler. Nothing is deleted. The API and tunnel stay up so the switch can be
  turned back on remotely; `{"tunnel":false}` stops the tunnel too.
- Auto-start after reboot, and battery-optimisation handling (the exemption
  itself is still a manual toggle on HyperOS).
- Live metrics: connections, transactions/s, cache hit ratio, latency
  percentiles, RAM, CPU and history.
- A built-in `pgbench` runner and a WebSocket load generator, with real numbers
  rather than estimates.

**Documentation for agents**
- `GET /v1/guide` — the full manual as Markdown, no token required.
- `GET /v1/openapi.json` — OpenAPI 3 document, no token required.

Both are served by the phone itself, so an agent that can reach the tunnel can
always find out what the API accepts.

## Requirements

| | |
| --- | --- |
| Android | 8.0 (API 26) or newer; tested on Android 9 |
| CPU | `arm64-v8a` or `x86_64` |
| Free storage | about 900 MB while installing |
| Network | any connection that can reach Cloudflare |
| Cloudflare account | one zone you control, for the tunnel |

## Install

1. Download `pocketpg-0.1.0.apk` from [Releases](https://github.com/hackerlemonaru/pocketpg/releases)
   (or `dist/pocketpg-0.1.0.apk` in the repo) and install it.
   ```
   adb install pocketpg-0.1.0.apk
   ```
2. Open the app and press **Download and install**. It fetches the Termux
   bootstrap, a pinned package set and `cloudflared`, verifying every file
   against its SHA-256. Interrupted downloads resume.
3. Grant the battery-optimisation exemption (Setup tab). On HyperOS/MIUI also
   set **Battery → No restrictions** and lock the app in the recents view.

Nothing is preconfigured: this build ships with no credentials of any kind.

## Connect it to your own domain

The app can create the Cloudflare side for you, or you can bring an existing
tunnel.

**A. Let the app create the tunnel** — Connect tab, paste an API token with
`Account → Cloudflare Tunnel → Edit`, `Zone → DNS → Edit` and `Zone → Zone → Read`,
type your domain, then press **Create tunnel, routes and DNS**. The app creates a
tunnel named `pocketpg` with remote configuration, adds ingress rules for
`pg-gw.<domain>` (gateway) and `pg-api.<domain>` (management API), publishes the
proxied CNAMEs and stores the connector token it receives.

**B. Bring your own tunnel** — create a named tunnel in the Cloudflare dashboard,
point its ingress at `http://127.0.0.1:8443` and `http://127.0.0.1:8444`, then
paste the connector token into the app's **Cloudflare connector token** field.

Either way the token goes into the Android keystore and is passed to
`cloudflared` at start. It is never written to the log.

## Use the API

The API takes a bearer token:

```bash
export POCKETPG=https://pg-api.example.com
export TOKEN=pgown_...        # App → API → Reveal owner token

curl -s -H "Authorization: Bearer $TOKEN" "$POCKETPG/v1/status" | jq
```

The phone must be identified as a client: send a `User-Agent`, otherwise
Cloudflare's browser-integrity check answers `1010`.

Read the manual the phone serves:

```bash
curl -s "$POCKETPG/v1/guide"          # Markdown, no token
curl -s "$POCKETPG/v1/openapi.json"   # OpenAPI 3, no token
```

A five-minute tour:

```bash
# what is running
curl -s -H "Authorization: Bearer $TOKEN" "$POCKETPG/v1/status" | jq '{stage,power,postgres,tunnelReady}'

# SQL
curl -s -X POST -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"database":"postgres","sql":"select version()"}' "$POCKETPG/v1/query" | jq -r .rows

# a shell inside the app's own prefix
curl -s -X POST -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"cmd":"ls -la $PREFIX/bin | head"}' "$POCKETPG/v1/exec" | jq -r .out

# save the battery
curl -s -X POST -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"state":"off"}' "$POCKETPG/v1/power"
```

The full endpoint list, scopes and error codes are in [docs/API.md](docs/API.md),
which is the same text `GET /v1/guide` returns.

## Connect a client

The gateway speaks PostgreSQL inside WebSockets, so a driver needs a stream
adapter. `tools/seed.mjs` in this repository is a working one for `node-postgres`:

```bash
# node tools/seed.mjs <gateway-host> <gateway-token> <db-password> <database>
node tools/seed.mjs pg-gw.example.com pggw_... <db-password> postgres
```

Any client that can wrap a WebSocket in a `Duplex` works the same way. The
gateway port is `127.0.0.1:8443` on the phone and needs the gateway token in
`x-pocketpg-token`.

## Architecture

```mermaid
flowchart LR
  agent["AI agent / laptop"] -->|HTTPS 443| cf["Cloudflare edge"]
  cf -->|tunnel| cfd["cloudflared<br/>(app-private binary)"]
  cfd -->|"127.0.0.1:8444"| api["Management API /v1"]
  cfd -->|"127.0.0.1:8443"| gw["WebSocket gateway"]
  api -->|unix socket| pg[("PostgreSQL 18.7<br/>native, no root")]
  gw -->|TCP 5432| pg
  api --> svc["shell · metrics · backups<br/>bench · power"]
```

Everything runs as one unprivileged app uid, inside `files/usr` (a Termux-derived
prefix) and `files/pgdata` (the cluster). `cloudflared` dials out, so the phone
never listens on a public interface.

## Build from source

There is no Gradle. `build.sh` drives `aapt2`, `javac`, `d8`, `zipalign` and
`apksigner` directly.

```bash
# Android SDK with build-tools 34.0.0 and platform android-34, plus JDK 11+ and Python 3
ANDROID_SDK=/path/to/android-sdk bash build.sh
# -> build/pocketpg-debug.apk
```

The APK is debug-signed with a locally generated key. `build.sh` creates
`debug.keystore` if it is missing; that file is gitignored, because it signs the
maintainer's own install.

Optional build-time seeding: if `seed.properties` exists next to `build.sh` with

```properties
cf.token=<cloudflare connector token>
owner.token=<owner token>
```

the build bakes both into the APK (generated `Seed.java`, never a packaged
resource) so a fresh install serves its API immediately. Values are applied only
when nothing is stored, so upgrading in place keeps a rotated token. Without the
file — which is how the published APK is built — both constants are empty and
the app starts clean.

### Repository layout

```
build.sh                         aapt2 → javac → d8 → zipalign → apksigner
src/main/java/in/pocketpg/
  Installer.java                 bootstrap + pinned packages, SHA-256 verified
  DownloadManifest.java          generated pins (see tools/genmanifest.py)
  Repo.java                      index reader: recovers a moved package
  Engine.java                    cluster lifecycle, power state, tunnel
  MgmtApi.java                   /v1 control plane + /v1/guide + OpenAPI
  WsGateway.java                 PostgreSQL-over-WebSocket gateway
  Cloudflare.java                one-shot tunnel, ingress and DNS setup
  BackupEngine.java              rolling and daily tiers, restore rehearsal
  Shell.java, Proc.java          sandboxed exec inside the app prefix
  Store.java                     keystore-backed secrets
  MainActivity.java, Ui.java     the app
tools/
  genmanifest.py                 regenerate DownloadManifest.java from the index
  verifydownloads.py             download and hash every pinned file
  leakcheck.py                   fail if a secret would be committed
  apitest.py, scopetest.py       end-to-end API and scope checks
  seed.mjs                       node-postgres over the WebSocket gateway
```

### Checks

```bash
python tools/verifydownloads.py    # every pinned URL answers and matches its hash
python tools/genmanifest.py --check# is the manifest still current?
python tools/leakcheck.py          # no secret in anything that would be pushed
POCKETPG_API=https://... POCKETPG_OWNER=... python tools/scopetest.py
```

## Security

- The management API is only as private as its tokens: mint scoped ones, put the
  owner token somewhere safe, and revoke what you no longer use.
- Destructive actions need an owner-granted approval id that expires in minutes.
- This repository contains no credentials. `tools/leakcheck.py` asserts that
  against the exact file list a push would carry, and the published APK is built
  with an empty seed (`seed.properties` absent) — verified byte-wise, not by
  inspection.
- The tunnel token is stored in the Android keystore, so after a reboot the
  device must be unlocked once before the connector can start.
- If you fork this and bake in your own tokens, keep them out of the repository
  and out of your APKs' release assets.

## Limits

- One phone is one database server: no replication, no failover.
- The battery exemption cannot be granted programmatically; the app links to the
  right settings pages and reports the state.
- Temperature reporting depends on the vendor exposing thermal zones.
- `exec` is a sandboxed shell inside the app prefix, not a virtual machine:
  no root, no `iptables`, no privileged ports, no other apps' data.

## License

MIT — see [LICENSE](LICENSE).
