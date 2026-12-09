# Reference harness: a real Beszel hub + agent for testing

Everything here runs the **unmodified upstream Beszel v0.21.2** (Go) built from
`/home/user/refs/src/github.com/henrygd/beszel@v0.21.2`. No docker, no KVM, no network access to GitHub is
needed. Wire details are in `docs/PROTOCOL.md`; this file is how to run things.

All command output below was produced in this environment on 2026-12-09 (Python 3.13, Go 1.24.7). Where a
block says "isolated hub" I ran it with `BESZEL_TOOLS_DIR=/home/user/beszel-exp HUB_PORT=8191` so that the
shared hub on :8090 (used by other chapters) was not disturbed.

## 1. Layout

| path | what |
|---|---|
| `/home/user/beszel-tools/bin/{beszel-hub,beszel-agent,wirecap}` | built binaries (shared output dir; env `BESZEL_TOOLS_DIR` overrides) |
| `/home/user/beszel-tools/src/beszel` | writable copy of the reference source the binaries were built from |
| `/home/user/beszel-tools/data/hub` | the hub's PocketBase data dir (`hub.sh reset` deletes it) |
| `/home/user/beszel-tools/data/{hub.pid,hub.log,hubctl.token}` | pid file, hub log, cached API token |
| `/home/user/beszel-tools/READY` | marker + short how-to for teammates |
| `tools/lib.sh` | shared defaults/env (sourced by the shell scripts) |
| `tools/build-reference.sh` | build hub, agent and `wirecap` |
| `tools/hub.sh` | start/stop/restart/status/reset/logs for the real hub |
| `tools/hubctl` | python3-stdlib API helper (login, key, tokens, systems, stats) |
| `tools/smoke-real-agent.sh` | real agent <-> real hub, WS universal token, WS per-system token, SSH |
| `tools/pyagent/pyagent.py` | independent minimal **Python agent** (WS mode); the executable form of the PROTOCOL.md checklist |
| `tools/wirecap/` | Go helper compiled inside the beszel module: stub hubs, stub SSH client/server, diag decoder |
| `tools/capture-golden.sh`, `capture-ssh-hub.sh`, `sshproxy.py`, `curate_golden.py` | produce `tools/golden/` |
| `tools/experiments.py`, `experiments_extra.py` | timing / token / payload experiments against the real hub; output in `tools/experiments-results.txt` |
| `tools/golden/` | golden wire vectors (see PROTOCOL.md section 8) |

## 2. Environment variables

| var | default | meaning |
|---|---|---|
| `BESZEL_TOOLS_DIR` | `/home/user/beszel-tools` | root for bin/, src/, data/ |
| `BESZEL_SRC` | auto: `/home/user/refs/src/*/henrygd/beszel@v0.21.2` | read-only reference source |
| `HUB_HOST`, `HUB_PORT`, `HUB_URL` | `127.0.0.1`, `8090`, `http://127.0.0.1:8090` | where the hub listens / where scripts look |
| `HUB_DATA` | `$BESZEL_TOOLS_DIR/data/hub` | hub data dir |
| `HUB_EMAIL`, `HUB_PASSWORD` | `test@example.com`, `beszel-test-pass-123` | throwaway hub user, created on first start |
| extra hub env | inherited | e.g. `DISABLE_SSH=true` (hub: no SSH fallback), `SHARE_ALL_SYSTEMS` - see Beszel docs |

Real **agent** configuration (what `smoke-real-agent.sh` uses): `HUB_URL`, `TOKEN`, `KEY` (hub public key),
`DATA_DIR`, `LISTEN` (SSH server address/port, default 45876), `LOG_LEVEL=debug`.

## 3. Build

```
$ BESZEL_TOOLS_DIR=/home/user/beszel-build-test tools/build-reference.sh      # clean dir, cold module cache hit
total 52384
-rwxr-xr-x 1 root root 10731680 Dec  9 11:29 beszel-agent
-rwxr-xr-x 1 root root 30757024 Dec  9 11:29 beszel-hub
-rwxr-xr-x 1 root root 12144551 Dec  9 11:29 wirecap
beszel-agent 0.21.2
beszel version 0.21.2
real	0m23.617s
```

Notes: `CGO_ENABLED=0`; the hub embeds its web UI via `go:embed internal/site/dist`, so the script creates a
placeholder `index.html` (the real UI needs node/bun and is irrelevant for protocol work: API only). Go
modules come through the environment's module proxy (`GOPROXY`), `GOTOOLCHAIN=auto`. Re-run is idempotent;
the shared binaries already exist (`/home/user/beszel-tools/READY`).

## 4. The real hub

```
$ tools/hub.sh reset            # (isolated hub) stop, wipe data, start, bootstrap user
hub data wiped (/home/user/beszel-exp/data/hub)
bootstrap user test@example.com: HTTP 200
hub up: http://127.0.0.1:8191 (pid 15883, data /home/user/beszel-exp/data/hub, log /home/user/beszel-exp/data/hub.log)
$ tools/hub.sh status
running pid=15883 url=http://127.0.0.1:8191
```

* `hub.sh start|stop|restart|status|reset|logs [N]`. `reset` = stop + `rm -rf $HUB_DATA` + start (**destroys
  every system/token/stat** - do not run it on the shared :8090 hub while others use it; use the isolated
  variant `BESZEL_TOOLS_DIR=/some/dir HUB_PORT=8191` after `ln -s /home/user/beszel-tools/bin /some/dir/bin`).
* First start creates the user via the hub's own first-run endpoint `POST /api/beszel/create-user`
  (only available while the DB has no users). Dashboard UI is a placeholder; the full PocketBase REST API is
  at `/api/` (`/api/collections/systems/records`, `/api/collections/system_stats/records`, ...).
* The hub log is terse (no debug logging); use the API and `hubctl` to observe behaviour.

## 5. hubctl

```
$ tools/hubctl pubkey                       # = the agent's KEY, and the key an agent must verify the hub with
ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIEHPoQOubHrsPqyM2koEqPfeR8NUJNm6iue+4QwskFtr
$ tools/hubctl universal-token              # prints the token (line 1) and state (line 2); valid 1 h
163f47cc-6c8d-49a0-bb0e-77a68916a408
active=True permanent=False
$ tools/hubctl universal-token --permanent  # stored in the DB, survives hub restarts
$ tools/hubctl systems
vm                   up       127.0.0.1:45876  id=4nsxcymf1emfaz0  info={"t":4,"cpu":16.67,"mp":2.98,"dp":18.22,"v":"0.21.2","u":1580}
$ tools/hubctl add-system --host 127.0.0.1 --port 45999 --name ws-persystem --token MYTOKEN
{"id": "j7p3pgpksl1h5ny", "name": "ws-persystem", "host": "127.0.0.1", "port": "45999", "token": "MYTOKEN"}
$ tools/hubctl stats ws-persystem [--type 1m] [-n 3] [--raw]
$ tools/hubctl delete-system ws-persystem
$ tools/hubctl api GET "/api/collections/system_stats/records?perPage=5&sort=-created"
```

`add-system` without `--token` creates an **SSH-mode** system (hub dials `host:port`, waits ~11 s first; see
PROTOCOL.md section 3); with `--token` it also creates the `fingerprints` row so an agent can connect over WS
using that per-system token. With a universal token you do not add anything: the system is created on first
connect, named after the agent's reported name (fallback hostname). The API token is cached in
`data/hubctl.token` and refreshed automatically after a `reset`.

## 6. Smoke test with the real Go agent

```
$ BESZEL_TOOLS_DIR=/home/user/beszel-exp HUB_PORT=8191 tools/smoke-real-agent.sh
hub key: ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIEHPoQOubHrsPqyM2koEqPfeR8NUJNm6iue+4QwskFtr
== 1. WebSocket mode, universal token (system auto-created on first connect) ==
PASS: vm is up
vm                   up       127.0.0.1:45876  id=4nsxcymf1emfaz0  info={"t":4,"cpu":16.67,"mp":2.98,"dp":18.22,"v":"0.21.2","u":1580}
== 2. WebSocket mode, per-system token ==
PASS: ws-persystem is up
== 3. SSH mode (agent listens, hub dials) ==
PASS: ssh-system is up
== latest stored stats ==
# system ws-persystem (j7p3pgpksl1h5ny) status=up
# info = {"t":4,"u":1581,"cpu":75,"mp":3.09,"dp":18.22,"v":"0.21.2","bb":0,"la":[0.96,1.17,1.03],"ct":2}
2026-12-09 11:29:00.791Z type=1m stats={"cpu":75,"m":15.71,"mu":0.49,"mp":3.09,"mb":1.07,"d":251.97,"du":12.52,"dp":18.22,"la":[0.96,1.17,1.03],"ni":{"eth0":[0,0,8968088,13363619]},"cpub":[25,50,0,0,25,0,0,0],"cpus":[0,0,0,0],"mem":[16868741120,521953280,1151467520,0]}
# system ssh-system (orfda0sdc3xdwjg) status=up
# info = {"t":4,"u":1581,"cpu":50,"mp":3.09,"dp":18.22,"v":"0.21.2","bb":0,"la":[0.96,1.17,1.03],"ct":1}
SMOKE OK
```

(`ct` in `info` is the connection type: 2 = WebSocket, 1 = SSH.) The universal-token system is named after
the host (`vm` here) because the real agent reports its hostname. Agent logs: `$BESZEL_TOOLS_DIR/data/smoke/`.

## 7. Testing your own agent against the real hub

Point it at `ws://127.0.0.1:8090/api/beszel/agent-connect` (for an Android emulator/device the hub must be
reachable on a LAN address: start with `HUB_HOST=0.0.0.0 tools/hub.sh restart` and use `http://<lan-ip>:8090`
as the app's hub URL), give it the key from `hubctl pubkey` and a token from `hubctl universal-token`, and
watch `tools/hubctl systems` / `tools/hubctl stats <name>`.

The reference Python agent shows the expected behaviour (isolated hub; first lines abbreviated):

```
$ tools/pyagent/pyagent.py --hub-url http://127.0.0.1:8191 --token "$TOK" --key "$KEY" --name pyphone \
      --state-dir /home/user/beszel-exp/data/pystate --session 3
  0.000 agent      connecting {"url": "ws://127.0.0.1:8191/api/beszel/agent-connect"}
  0.016 agent      connected  {"status": 101}
  0.016 hub->agent CheckFingerprint {"id": 1, ...}
  0.017 agent->hub response   {"id": 1}
  0.018 hub->agent SyncNetworkMonitors {"id": 2, "payload": "{0: 0, 1: {0: '', 1: '', 2: '', 4: 0}}"}
  0.018 hub->agent GetData    {"id": 3, "payload": "{0: 60000, 1: True}"}
  0.019 hub->agent GetZfsData {"id": 4, "payload": "{}"}
  0.019 hub->agent GetSmartData {"id": 5, "payload": "None"}
  3.017 agent      session-timeout {"secs": 3.0}
$ tools/hubctl systems
pyphone   up   127.0.0.1:45876  id=xxlpkko0t4gvd8z  info={"t":8,"cpu":12.5,"mp":37.5,"dp":40,"v":"0.21.2","u":12345,"bat":[80,4]}
```

Useful pyagent switches: `--session SECS` (close after N s = SLEEPY emulation), `--payload
{full,minimal,ints,nodetails,badutf8,canonical}` (encoding/tolerance variants), `--unsupported {error,silent}`,
`--data-key {1,7}`, `--log FILE.jsonl` (every frame as hex + timestamps), `--version X.Y.Z` (value of `X-Beszel`),
`--fingerprint FP`/`--state-dir` (identity). Needs `pip install websockets cbor2 cryptography`.

## 8. Golden vectors and captures

* `tools/capture-golden.sh` - runs the real agent against **stub hubs** (`wirecap stubhub`, scenarios
  `happy`, `badsig`, `noverify`, `actions`, `silent`) and a stub SSH client, using the fixed test hub key
  `tools/golden/test_hub_ed25519`, token `golden-token-0001`. Raw output: `$BESZEL_TOOLS_DIR/data/capture/`.
* `tools/capture-ssh-hub.sh` - runs the **real hub** against (a) the real agent behind a recording TCP proxy
  (`sshproxy.py`: banners + plaintext KEXINIT lists) and (b) a stub SSH server (`wirecap sshserver`: auth user,
  channel requests, request bytes). Needs a running hub. It deletes its own leftover systems first.
* `tools/curate_golden.py` - turns the raw captures (+ real-hub captures made with pyagent) into the small,
  committed `tools/golden/` tree incl. `vectors.json`.
* Note: capture-golden.sh wipes `data/capture/`, including the ssh-hub output; run `capture-ssh-hub.sh` after
  it, then `curate_golden.py`.

## 9. Experiments (timing, tokens, payload tolerance)

```
$ BESZEL_TOOLS_DIR=/home/user/beszel-exp HUB_PORT=8191 python3 tools/experiments.py all     # ~5 min, resets the hub!
$ ... python3 tools/experiments_extra.py paused|restart|cadence|datakey7|quickreconnect
```

They `reset` the hub they are pointed at - always use an isolated hub. Latest complete output (checked in):
`tools/experiments-results.txt`; summarised in PROTOCOL.md sections 2.3, 5, 6.

## 10. Quirks and gotchas

* **Do not `hub.sh reset` the shared :8090 hub** (wipes teammates' systems). Use another `BESZEL_TOOLS_DIR`
  + `HUB_PORT` (symlink `bin`), as in the examples above.
* A **down** system is only flagged ~5 s after its websocket closed, and `up` appears only after the hub has
  *stored* a GetData answer; poll the API with a timeout instead of sleeping fixed times.
* **Universal-token systems are created per fingerprint**: a client that regenerates its fingerprint on every
  start (e.g. a state dir that is wiped) creates a new system each time. This bit the first version of my
  paused-system experiment (three "pausetest" systems from three runs) - check `hubctl systems` for
  duplicates when counts look odd.
* Ephemeral universal tokens expire after 1 h and do not survive a hub restart; use `--permanent` for long tests.
* The hub rate-limits only sign-in (10/min). `hubctl` caches its token, so normal use never hits it.
* A hub SSH-mode system (`add-system` without token) is dialled only after an initial 11 s wait; the
  smoke test waits up to 60 s.
* The hub listens on 127.0.0.1 by default. For devices/emulators use `HUB_HOST=0.0.0.0 tools/hub.sh restart`
  (checked: `hub up: http://0.0.0.0:8191`, `curl http://<lan-ip>:8191/api/health` -> 200; the Android emulator
  reaches the host as `10.0.2.2` - Android knowledge, not tested here). Use the same `HUB_HOST` for later
  `hubctl`/`hub.sh status` calls or they look at 127.0.0.1.
* The real agent's WebSocket never answers errors (see PROTOCOL.md 2.8); use `pyagent --unsupported silent|error`
  to test either behaviour from the hub side.
* No TLS in the harness (plain `ws://`). `wss://` has not been exercised (PROTOCOL.md section 10).
