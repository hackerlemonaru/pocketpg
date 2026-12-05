# Security policy

PocketPG runs a real database and a control API, so a bug here can expose data or
a device. Reports are welcome and handled privately.

## Reporting a vulnerability

Please **do not** open a public issue for a security problem — issues and
comments are restricted on this repository.

Use GitHub's private advisory flow instead:

**Security → Advisories → Report a vulnerability**

That channel reaches the maintainer directly and keeps the details private until a
fix ships. Include the app version, the Android version and ABI, and the smallest
request or sequence that reproduces the problem.

## In scope

- The management API (`/v1`): authentication, token scopes, approval ids,
  command injection through `/v1/exec`, `/v1/query` or `/v1/backup`.
- The WebSocket gateway: authentication, tunnel-header handling, protocol
  handling.
- Secret handling: anything that would write a token to a log file, an API
  response, a backup archive or an exported file.
- The installer: download verification, path traversal while extracting the
  bootstrap or packages.
- The published APK: any credential baked into it.

## Out of scope

- Attacks that need root, an unlocked bootloader or a malicious app holding the
  device's own permissions.
- Denial of service against your own instance (stopping the database is a
  feature: `POST /v1/power {"state":"off"}`).
- Issues in PostgreSQL, the Termux packages or `cloudflared` themselves — report
  those upstream.
- Holding the device awake is expected: it is a server.

## Supported versions

Only the latest published release is supported.

## What this repository will never contain

No tunnel token, no owner token, no zone credentials. The published APK is built
with an empty seed and `tools/leakcheck.py` asserts that against the exact file
list a push would carry.
