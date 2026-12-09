# Beszel agent <-> hub protocol (as of beszel v0.21.2)

This is the authoritative wire description for the Android agent. It was written from the Go source
(`/home/user/refs/src/github.com/henrygd/beszel@v0.21.2`, cited as `path:line`, paths relative to that
tree) **and checked against a real hub and a real agent built from that source** (see `docs/HARNESS.md`).

Evidence markers used throughout:

* **[RUN]**  - observed on the wire / in the hub by a script in `tools/` (golden files in `tools/golden/`,
  experiment output in `tools/experiments-results.txt`, re-runnable).
* **[SRC]**  - read from source only; not exercised. Treat as "very likely", not as proven.
* **[?]**    - unresolved, see section 10.

Reference harness facts: hub = `beszel-hub` v0.21.2, agent = `beszel-agent` v0.21.2, both built from the
reference tree. Golden vectors use a fixed throw-away hub key (`tools/golden/test_hub_ed25519`).

---------------------------------------------------------------------------------------------------

## 1. Big picture

```
 WebSocket mode (the only mode SLEEPY can use; works through NAT)
   agent  --- HTTP GET /api/beszel/agent-connect + Upgrade (X-Token, X-Beszel) --->  hub
   agent  <-- binary frame: CheckFingerprint {signature over token, need_sys_info} -  hub   (hub speaks first)
   agent  --- binary frame: AgentResponse{fingerprint [+hostname,port,name]} ------->  hub
   agent  <-- binary frame: GetData{cacheMs,includeDetails}  ... every 60 s ---------  hub   (hub polls)
   agent  --- binary frame: AgentResponse{CombinedData} -------------------------->  hub

 SSH mode (hub dials the agent; optional, always-on only)
   hub  --- ssh user "u", pubkey auth, chacha20-poly1305 + hmac-sha2-256-etm + curve25519 ---> agent :45876
   hub  --- "shell" channel, stdin = one CBOR HubRequest, EOF ---> agent
   hub  <-- stdout = one CBOR AgentResponse{1: CombinedData}, exit 0 --- agent
```

All payloads are **CBOR** (RFC 8949) with **integer map keys**. The agent is a *server* in the logical
sense: it only answers requests; the hub drives everything (polling cadence, what to ask for).

Version gates the hub applies from the agent version string (`beszel.go:14-24`) [SRC]:

| constant | value | effect |
|---|---|---|
| MinVersionCbor | 0.12.0 | below: SSH payload is JSON, not CBOR |
| MinVersionAgentResponse | 0.13.0 | at/above: responses are wrapped in `AgentResponse` (envelope); below: raw payload |
| MinVersionZfsData | 0.18.9 | at/above: hub sends `GetZfsData` |
| MinVersionNetworkMonitors | 0.20.0 | at/above: hub sends `SyncNetworkMonitors` (`internal/hub/systems/network_monitors.go:67`) |

The Android agent should send `X-Beszel: 0.21.2` (it speaks the 0.21.2 dialect). Claiming an older
version silently removes requests (e.g. `0.19.0` => no SyncNetworkMonitors) but also switches the hub to
older decoding; not recommended.

---------------------------------------------------------------------------------------------------

## 2. WebSocket transport

### 2.1 URL and scheme mapping  [SRC agent/client.go:216-228, RUN]

The agent is configured with `HUB_URL` (e.g. `https://hub.example.com` or `http://10.0.0.5:8090/sub/path`).

* scheme `https` -> `wss`; **anything else** -> `ws`.
* path = `path.Join(hubURL.Path, "api/beszel/agent-connect")` (so a hub behind a sub-path works).
* host/port unchanged; query string is not used.
* `http://127.0.0.1:8090` -> `ws://127.0.0.1:8090/api/beszel/agent-connect` [RUN, `golden/ws/agent-happy.log`].

TLS: `wss` uses the platform trust store (or extra roots from `CA_CERT_FILE`); no pinning, no client certs
(`agent/client.go:154-174` [SRC]). Extra static HTTP headers from `HUB_HEADERS` (e.g. Cloudflare Access) are
added to the upgrade request but may not override `X-Token`/`X-Beszel` (`client.go:241-249` [SRC]).

### 2.2 Upgrade request headers  [RUN: golden/vectors.json ws.upgrade_request]

```
GET /api/beszel/agent-connect HTTP/1.1
Connection: Upgrade
Upgrade: websocket
Sec-WebSocket-Version: 13
Sec-WebSocket-Key: <random>
User-Agent: Mozilla/5.0 (Windows NT 11.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36   (or the Macintosh variant, random per connect)
X-Token: golden-token-0001
X-Beszel: 0.21.2
```

The hub reads **only** `X-Token` and `X-Beszel` (`internal/hub/agent_connect.go:139-148`). `User-Agent` is
cosmetic (anti-bot disguise, `agent/client.go:489-501`). No `Sec-WebSocket-Protocol`, no extensions needed.

Hub responses to the upgrade (measured with a raw client) [RUN, `experiments-results.txt` "handshake rejection codes"]:

| request | HTTP result | source |
|---|---|---|
| no `X-Token` and/or no `X-Beszel` | 400, empty body | agent_connect.go:144 |
| token longer than 64 chars | 400 | agent_connect.go:144 |
| unknown token (not universal, no fingerprint row) | 401 `Invalid token` | agent_connect.go:83 |
| `X-Beszel` not valid semver | 401 `Invalid agent version` | agent_connect.go:89 |
| ok | 101 Switching Protocols | |

Everything after the 101 (bad signature, fingerprint mismatch, ...) is reported as a **WebSocket close**
(code 1000, reason = error text, e.g. `fingerprint mismatch`) - not as an HTTP error [RUN].

### 2.3 Tokens, fingerprints, registration  [RUN unless marked]

Two kinds of token exist; the hub decides by lookup (`agent_connect.go:67-84`):

* **per-system token**: created with the system in the UI/API (collection `fingerprints`: rows `system`,
  `token`, `fingerprint`). Connecting with it attaches to *that* system. The first connection stores the
  agent's fingerprint in the row (fingerprint binding / TOFU). Later connections with a different
  fingerprint are rejected: close reason `fingerprint mismatch` [RUN].
* **universal token** ("add system" dialog): a UUID kept in an in-memory map with 1 h expiry
  (`agent_connect.go:46`, `internal/hub/api.go:282-380`), or *permanent* (row in `universal_tokens`, survives
  hub restarts [RUN: restart experiment]). With a universal token the hub sets `NeedSysInfo=true` in
  `CheckFingerprint`; the agent then also sends hostname/port/name and the hub **creates a new system**
  named `Name` (fallback `Hostname`, fallback remote IP) for every *new fingerprint* (`createSystem`
  :267-291). The same universal token with a *different* fingerprint creates a *second* system [RUN];
  with the *same* fingerprint it re-attaches to the existing system [RUN].
* After a universal token is disabled, an already-registered fingerprint can still reconnect with it (its
  `fingerprints` row still exists) but a new fingerprint is refused [RUN: "universal token lifecycle"].

The **fingerprint** is an opaque string chosen by the agent. The real agent uses `hex(sha256(hostID)[:24])`
= 48 hex chars, cached in `<data dir>/fingerprint` (`agent/fingerprint.go:27-62`). The hub only compares
for equality. **The Android agent must generate once (e.g. random 24 bytes hex) and persist it forever;**
a new value is a new system (universal token) or a refused login (per-system token) [RUN].

The `name`/`hostname`/`port` fields in the fingerprint response only matter for the first registration
via universal token: `hostname` and `port` are what the hub would later use for the SSH fallback dial (the
real agent reports `systemDetails.Hostname` and the port part of its SSH listen address; the hub itself
stores `host = remote IP of the websocket` and `port = reported port or "45876"`, `agent_connect.go:272-282`).
Reporting `port` = `"45876"` is fine even if no SSH server exists.

### 2.4 Frames

* Every protocol message is one **binary** WebSocket frame holding exactly one CBOR item
  (`OpcodeBinary`; text frames from the hub are ignored by the agent, `client.go:331`).
* Hub -> agent messages are `HubRequest`; agent -> hub messages are `AgentResponse` (section 2.5).
* No fragmentation or compression is required. The hub (gws, `ServerOption{}` defaults,
  `internal/hub/ws/ws.go:57`) sends unfragmented frames.
* The hub drops empty binary frames (`ws.go:82`) and ignores non-binary frames.
* Ping/pong: see 2.7.

### 2.5 Envelope  [SRC internal/common/common-ws.go:36-68, RUN]

```
HubRequest   (hub -> agent)  map { 0: action uint8,  1: data (action specific, may be absent), 2: id uint32 }
AgentResponse(agent -> hub)  map { 0: id uint32,
                                   1: CombinedData            (legacy typed field; GetData)
                                   2: FingerprintResponse     (legacy typed field; CheckFingerprint)
                                   3: error string
                                   4: string                  (legacy; container logs/info, systemd logs)
                                   5: map name->SmartData     (legacy; GetSmartData)
                                   6: ServiceDetails          (legacy; GetSystemdInfo)
                                   7: Data = raw CBOR value   (generic, 0.18+)
                                   8: smartComplete bool }
```

* `id` is a hub-chosen uint32 counter starting at 1 per connection; **the response must echo it in key 0**.
  The hub matches responses to pending requests by id (`internal/hub/ws/request_manager.go:111-135`); an
  unknown/expired id is silently discarded. A response **without** key 0 is routed to the *oldest* pending
  request (legacy, `request_manager.go:138-163`) - avoid it.
* Key 7 `Data` is a **raw embedded CBOR item**, *not* a byte string wrapping CBOR (the Go type is
  `cbor.RawMessage`). Verified for GetData: `{0:id, 7:<CombinedData as inline CBOR>}` is accepted and yields
  `up` [RUN, `experiments-results.txt` datakey7, `pyagent --data-key 7`].
* How the hub reads a response (`internal/hub/transport/transport.go:32-45`, `websocket.go:44-57`):
  1. if key 3 (`error`) is non-empty -> request fails with that text;
  2. else if key 7 is non-empty -> decode it into the destination type;
  3. else fall back to the legacy typed field for that action (table below).
  **Exception:** `CheckFingerprint` is read *only* from key 2 (`internal/hub/ws/handlers.go:40-46`); key 7 does
  not work for it [SRC].
* The real 0.21.2 agent answers using legacy fields for known types and key 7 for everything else
  (`agent/response.go:13-34`): GetData -> key 1, fingerprint -> key 2, strings -> key 4, SMART -> key 5
  (+8), systemd detail -> key 6, other (ZFS, monitors, package updates) -> key 7 [RUN golden/ws/resp-*.cbor].
  The Android agent should mimic exactly that; both forms for GetData were verified to be accepted.

CBOR numbers for `Action` (`common-ws.go:12-34`):

| # | name | data (hub->agent) | answer expected by hub |
|---|---|---|---|
| 0 | GetData | `{0: cacheTimeMs uint16, 1: includeDetails bool}` | key 1 (or 7): CombinedData |
| 1 | CheckFingerprint | `{0: signature bytes(64), 1: needSysInfo bool}` | key 2: `{0: fingerprint, [1: hostname, 2: port, 3: name]}` |
| 2 | GetContainerLogs | `{0: containerId string}` | key 4 string |
| 3 | GetContainerInfo | `{0: containerId string}` | key 4 string (JSON text) |
| 4 | GetSmartData | none | key 5 map (+ key 8 complete) |
| 5 | GetSystemdInfo | `{0: serviceName string}` | key 6 ServiceDetails |
| 6 | GetZfsData | `{}` or `{0: force bool}` | key 7 ZfsData |
| 7 | SyncNetworkMonitors | `{0: action, 1: config, 2: configs[], 3: runNow}` | key 7 `{0: Result}` (may be empty map) |
| 8 | GetPackageUpdates | none | key 7 `PackageUpdates` |
| 9 | GetSystemdLogs | `{0: serviceName string}` | key 4 string |

### 2.6 Handshake in bytes  [RUN, golden/vectors.json + golden/ws/*.cbor]

Test setup: hub key = `tools/golden/test_hub_ed25519` (`ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIIOpqAPV0djqCraQLEfY3809iJ631qY15IC7CkTj4NsX`),
token `golden-token-0001`.

1. **Hub -> agent, immediately after the 101** (first message of the connection; request id 1):

   ```
   a3 00 01 01 a2 00 58 40 <64 signature bytes> 01 f5 02 01
   {0: 1 (CheckFingerprint), 1: {0: h'<sig64>', 1: true}, 2: 1}
   ```
   Full hex: `a3000101a2005840623153e6a8769cd0bdfc72357d42d92f10b27ee266ec3f1a20e8d9fea25ffd451b02d3066ba6a166b4afb85bfd8c777efbb8f2c34e95b4ce17a17740efb5d40e01f50201`

   * `signature` = Ed25519 signature (RFC 8032, **raw 64 bytes**, the `Blob` of the SSH signature) made by
     the hub's SSH private key over the **UTF-8 bytes of the token string** (`ws/handlers.go:54-66`:
     `signer.Sign(nil, []byte(token))`). No hashing, no namespace, no length prefix.
     Vector: key above + message `golden-token-0001` -> signature
     `623153e6a8769cd0bdfc72357d42d92f10b27ee266ec3f1a20e8d9fea25ffd451b02d3066ba6a166b4afb85bfd8c777efbb8f2c34e95b4ce17a17740efb5d40e`
     (Ed25519 is deterministic; `golden/ws/signature-over-token.bin`).
   * The agent verifies with every configured `KEY` (public key in `authorized_keys` format), first match
     wins (`client.go:394-405`): `pubKey.Verify([]byte(token), {Format: pubKey.Type(), Blob: sig})`.
     On failure the agent logs `invalid signature - check KEY value` and **sends no response**, and stays
     unverified [RUN golden/ws/transcript-badsig.jsonl + `vectors.json negative_badsig`]. A real hub would then
     time out after 5 s and drop the connection [SRC `request_manager.go:55`, `agent_connect.go:112-116`].
   * `needSysInfo` is `true` iff the hub resolved the token as a universal token.

2. **Agent -> hub** (id echoed in key 0):

   ```
   a2 00 01 02 a4 00 78 30 <48 ascii hex chars fingerprint> 01 62 "vm" 02 65 "45876" 03 6c "golden-agent"
   {0: 1, 2: {0: "a3b0c84015f043df642f1b9f3bcc7bd71befb2841c0ff6dd", 1: "vm", 2: "45876", 3: "golden-agent"}}
   ```
   Full hex in `vectors.json` (`checkfingerprint-resp`). When `needSysInfo` is false only `{0: fingerprint}` is
   sent (`client.go:381-386`: name from env `SYSTEM_NAME`, hostname from system details, port from the SSH
   listen address).

3. The real agent only marks the hub *verified* after a good signature (`client.go:372`) and refuses every
   other action before that: error `hub not verified` is logged and **nothing is sent back** (`agent/handlers.go:80-82`,
   [RUN golden/ws/transcript-noverify.jsonl]). The hub never sends anything before CheckFingerprint.

4. Hub-side: after the fingerprint answer the hub looks up/creates the system, **replaces any existing
   connection for that system** (the old socket is closed with code 1000 [RUN "replace" experiment]) and
   starts polling (section 6).

### 2.7 Ping/pong and deadlines

* The **agent never sends pings** (`grep WritePing agent/` = none). It answers hub pings with a pong
  carrying the same payload (`client.go:351-354`).
* Agent read deadline: 120 s, reset on connect, on every hub message and on every hub ping
  (`client.go:34,303,330,352`). If the hub is silent for 120 s the agent's socket dies. The hub talks at
  least every 60 s (GetData), so this never fires in normal operation.
* Hub read deadline: **100 s**, reset on every agent message and on every `Ping()` it sends
  (`internal/hub/ws/ws.go:26,76,81,128`). The hub pings only (a) after a failed poll, to keep a slow agent's
  connection alive (`system.go:183-185`, up to `maxAgentSilence` = 3 min silence, `system.go:840`), and
  (b) every tick while the system is `paused` (`system.go:248-258`). An idle-but-answering agent therefore
  needs **no keep-alive of its own** as long as it answers the 60 s polls.
* Close: either side may close with code 1000. The real agent closes with `WriteClose(1000, nil)`
  (`client.go:409-413`). The hub treats *any* close (clean or not) as "agent gone" and starts the 5 s
  down timer (section 6) [RUN].
* Reconnect (real agent): the connection manager ticks every 10 s (`connection_manager.go:60`) and never
  starts two attempts within 5 s of each other (`:327,364`); between attempts it falls back to running the
  SSH server. [SRC] Not required for the Android agent but a sensible lower bound for retry spacing.

### 2.8 What to answer for each action (minimal agent)

The real agent **does not send error responses over WebSocket**: any handler error (unknown action,
unsupported feature, unverified hub, bad payload) is only logged (`agent/client.go:343-347`) and the request
is left unanswered [RUN: golden/ws/transcript-actions.jsonl - no reply within 4 s for GetContainerLogs,
GetContainerInfo, GetSystemdInfo, GetSystemdLogs and an unknown action 99 on a host without docker/systemd].
Consequences for the hub if a request is left unanswered **[SRC, not run against the real hub]**:

| request | hub timeout | what happens on timeout |
|---|---|---|
| GetData | 30 s (`system.go:834`) | poll fails (no status change); hub pings to keep the socket; retried next tick |
| CheckFingerprint | 5 s (`request_manager.go:55`) | connection closed, no system created |
| SyncNetworkMonitors | 5 s (`network_monitors.go:70`) | hub falls back to *SSH* dial to `host:port` (fails), `monitorsNeedSync` stays set, retried on every poll |
| GetZfsData / GetSmartData | 60 s (`system.go:892-921`) | same SSH fallback attempt; harmless but noisy |
| GetContainer*/GetSystemd*/GetPackageUpdates | 5 s (user-initiated) | UI shows an error |

(`shouldFallbackToSSH`, `system.go:735-757` [SRC]; only `GetData` closes the WS on a *non-timeout* error,
`system.go:807-823`.) **Recommendation for the Android agent:** answer *every* request that arrives with a
valid id, using the minimal replies below, so that nothing ever times out.

| action | minimal valid answer (all verified against the real hub unless noted) |
|---|---|
| GetData | `{0:id, 1:CombinedData}` - see section 4. [RUN] |
| CheckFingerprint | `{0:id, 2:{0:fingerprint, ...}}` [RUN] |
| GetSmartData | `{0:id, 5:{}}` - this is exactly what the real agent answers with no SMART devices [RUN golden `act-GetSmartData`] |
| GetZfsData | `{0:id, 7:{}}` [RUN pyagent]; the real agent (no ZFS) answers `{0:id, 7:{"complete":true,"completeBackends":["zfs","btrfs"]}}` [RUN golden] |
| SyncNetworkMonitors | `{0:id, 7:{}}` [RUN pyagent]; real agent answers `{0:id, 7:{0:{8:0,10:0,11:0,12:0}}}` [RUN golden] |
| GetPackageUpdates | `{0:id, 7:{}}` [RUN pyagent]; real agent answers `{0:id,7:{0:"apt",1:<unix>,2:true,3:null}}` when apt exists |
| GetContainerLogs / Info, GetSystemdInfo / Logs | `{0:id, 3:"unsupported"}` (error text is shown to the user). Not run against a real hub UI [SRC: `ws.go:171-173`, `transport.go`] |
| unknown action | same error answer. (Sent only if a newer hub is used.) |

**Which requests are sent unprompted** (real hub, WS system, 0.21.2) [RUN `experiments-results.txt` cadence]:
at connect: `CheckFingerprint`, `SyncNetworkMonitors`, `GetData`, `GetZfsData`, `GetSmartData` (all within
10 ms of each other, ids 1..5), then only `GetData`. The Zfs/Smart pair is sent when the first GetData
(with details) succeeded and thereafter at the agent-provided interval, default 1 h
(`system.go:216-243`, `system_smart.go:47-66`); a fetch that finds zero devices/pools is counted as "failed"
and is **re-tried on every reconnect** (`system_manager.go:372-398`, `resetFailed*State`), which for SLEEPY
means every wake-up asks again - answer them instantly. Container/systemd/package requests only happen
when a person opens the corresponding UI.

---------------------------------------------------------------------------------------------------

## 3. SSH transport (hub dials the agent)  [RUN unless marked]

Captured with the real hub against (a) the real agent through a recording proxy and (b) a stub SSH server
(`tools/wirecap`, `tools/sshproxy.py`, `tools/capture-ssh-hub.sh`).

* Connection target: the system's `host:port` as stored in the hub (default port **45876**).
* SSH client identity string (hub) and server banner (agent): **`SSH-2.0-beszel_<version>`**, e.g.
  `SSH-2.0-beszel_0.21.2` (`system_manager.go:416`, `agent/server.go:122`). The agent parses the *hub*
  version from the client banner after the first `_` (`server.go:231-236`); the hub parses the *agent*
  version from the server banner (`transport/ssh.go:232,258`). A server that does not send
  `SSH-2.0-beszel_x.y.z` gives the hub agent version `0.0.0` (parse error is ignored), which makes the hub
  skip writing a request and read a bare payload instead (legacy path, `system.go:948,964`) [SRC].
* User name: **`u`**. Auth: **publickey only**, the hub's ed25519 key (the same key whose public half is
  the agent's `KEY`). The agent accepts the connection iff the offered key equals one of its `KEY`s
  (`server.go:78-88`). Host key: not verified by the hub (`InsecureIgnoreHostKey`, `system_manager.go:415`);
  the real agent offers an RSA host key (rsa-sha2-256/512, ssh-rsa); any type the Go client supports should
  work (ed25519 untested [?]).
* Algorithms (hub = client KEXINIT, captured in `golden/ssh/kexinit-hub-and-agent.json`):
  * kex: `curve25519-sha256` (+ `curve25519-sha256@libssh.org`, `ext-info-c`, `kex-strict-c-v00@openssh.com`)
  * cipher: **`chacha20-poly1305@openssh.com`** only (both directions)
  * mac: **`hmac-sha2-256-etm@openssh.com`** only (both directions; with chacha20 the MAC is not actually used)
  * compression: `none`
  * host key algs offered by hub: the whole Go default list (rsa-sha2-256/512, ssh-rsa, ecdsa, ssh-ed25519, ...)
  Source: `internal/common/common-ssh.go:3-9`. An SSH server library on Android must therefore support
  curve25519 kex and chacha20-poly1305 (Apache MINA SSHD/BouncyCastle can; JSch default cannot without config).
* Channel: the hub opens a **session channel and sends a `shell` request** (no `pty-req`, no `exec`;
  `system.go:941` `session.Shell()`; PTY is refused by the agent anyway, `server.go:90-92`). It opens one
  such session per request on the same connection (data, then Sync/Zfs/Smart as needed).
* On that shell session the hub writes **one CBOR `HubRequest` to stdin, then closes stdin (EOF)**:

  ```
  hub stdin : a2 00 00 01 a2 00 19 ea60 01 f5      = {0: 0 (GetData), 1: {0: 60000, 1: true}}      (note: NO id key)
  agent stdout: a1 01 <CombinedData>               = {1: CombinedData}  (AgentResponse legacy key 1, no id)
  ```
  (`golden/ssh/ssh-getdata-details-{req.cbor,resp.bin}`, `vectors.json ssh.getdata-details`). Then the agent
  exits the session with status 0. Hub-side decode: `AgentResponse` must have key 1 non-nil, otherwise the hub
  re-reads stdout as bare `CombinedData` (`system.go:948-967`).
* Other actions over SSH use the same request/answer framing without id; `CheckFingerprint` is refused with
  `{3:"unsupported action"}`; an unknown action answers `{3:"unknown action: 99"}`; handler errors answer
  `{3:"<error text>"}` (`server.go:181-211`, golden `ssh-*-resp.bin`) - unlike WebSocket, SSH *does* send errors.
* Legacy: if the hub banner version is `< 0.13.0` the agent does not read stdin and writes the bare payload
  (`CombinedData` as CBOR if hub `>= 0.12.0`, else JSON) and exits 0 (`server.go:147-157,213-229`,
  golden `legacy-cbor`/`legacy-json`). Garbage or empty stdin also yields the bare CBOR `CombinedData`
  (`server.go:159-171`, golden `garbage`, `nostdin-0.21`).
* Idle timeout on the agent side: 70 s (`server.go:94`). Hub bounds one exchange to 20 s
  (`system.go:1049`), SSH dial/session timeout 4 s (`system_manager.go:39`).
* The hub only uses SSH for systems **without** a websocket: it waits 11 s after registering such a system
  before the first dial (`system.go:124`), then polls every 60 s. A WS-connected system is polled over WS;
  SSH is only a fallback when the WS dies or a WS GetData fails with a non-timeout error.
* For SSH-mode systems the hub never sends `CheckFingerprint`; the trust anchor is the hub key authorised by
  the agent (and the agent's address chosen by the user).

---------------------------------------------------------------------------------------------------

## 4. The data model: `CombinedData`

`GetData` answers carry `CombinedData` (`internal/entities/system/system.go:218-229`) as a CBOR map with
**integer keys**; sub-structs likewise. Source of every table below: `system.go` lines cited per table;
the byte-exact real example is `tools/golden/combined-data-with-details.cbor` with a key->name decode in
`combined-data-with-details.named.json`.

```
CombinedData { 0: Stats, 1: Info, 2: [container Stats] | null, 3: [systemd Service] (omit),
               4: Details (only when requested), 5: systemdUpdated bool (omit), 6: {id -> monitor Result} }
```

A GetData with `includeDetails=false` has no key 4; with `true` the key-4 `Details` must be present (the hub
then marks details fetched; *if it is missing the hub asks for details again on the next poll* [SRC
`system.go:172-175,199`]). After the system went `down` the hub forgets that it has details (`setDown`
resets `detailsFetched`), so the **first GetData after every (re)connect asks for details** [RUN cadence:
first GetData `{0:60000, 1:true}` (hex `a3000001a20019ea6001f50203`), the following ones `{0:60000, 1:false}`
(`...01f40206`)].

Always send `2: null` and `6: {}`? The real agent does (`2: null`, `6: {}` in the golden). A missing key 2
works as well [RUN pyagent `payload=minimal`], and `null` entries are tolerated (`sanitizeNilEntries`,
`system.go:381`).

### 4.1 Stats (CombinedData key 0)  - `system.go:22-65`

Units are as the real agent produces them. "send" = what the Android agent should fill. Deprecated GB fields
are still emitted by the real agent for old hubs and **the hub fills the new fields from them only when the
new ones are all zero** (`migrateDeprecatedFields`, `system.go:1116-1168`), so for 0.21.2 hubs the *tuples
are authoritative*; sending both (as the real agent does) is harmless.

| key | name | type / unit | notes |
|---|---|---|---|
| 0 | cpu | float64 % 0..100 | **required** (not omitempty). 2 decimals |
| 2 | mem (deprecated) | float64 GiB total | `bytes/2^30`, 2 decimals |
| 3 | memUsed (deprecated) | float64 GiB | |
| 4 | memPct | float64 % | `used/total*100`, 2 decimals, **required** |
| 5 | memBuffCache (deprecated) | float64 GiB | |
| 6 | memZfsArc (deprecated) | float64 GiB | omit if 0 |
| 7,8 | swap, swapUsed (deprecated) | float64 GiB | omit if 0 |
| 9 | diskTotal | float64 **GiB** (root fs) | `bytes/2^30` 2 decimals; **required** |
| 10 | diskUsed | float64 GiB | |
| 11 | diskPct | float64 % | |
| 12,13 | diskRead/WritePs | deprecated (<0.13) | do not send |
| 16,17 | networkSent/Recv | deprecated MB/s | do not send |
| 20 | temperatures | map string -> float64 °C | sensor name -> temp; 2 decimals |
| 21 | extraFs | map name -> FsStats (4.5) | additional filesystems |
| 22 | gpuData | map -> GPUData | |
| 26 | bandwidth | `[sent, recv]` uint64 **bytes per second** | computed from deltas by the agent (4.8) |
| 28 | loadAvg | `[1m,5m,15m]` float64 | **always sent**; array of exactly 3 |
| 29 | battery | `[percent, state]` uint8 | see 4.6; omit when no battery |
| 31 | networkInterfaces | map name -> `[upBps, downBps, totalSent, totalRecv]` uint64 | first two bytes/s, last two cumulative |
| 32 | diskIO | `[readBps, writeBps]` uint64 bytes/s | |
| 33 | cpuBreakdown | float64 array `[user, system, iowait, steal, idle, irq, softirq, nice]` | % |
| 34 | cpuCoresUsage | **byte string**, one byte per logical CPU, busy % 0..100 | the Go type `[]uint8` encodes as CBOR *bytes* (`h'00640000'` in golden) |
| 35 | diskIoStats | float64[6] | `[read time %, write time %, io util %, r_await ms, w_await ms, weighted io %]` |
| 36 | fans | map name -> uint16 RPM | |
| 37 | batteries | map name -> uint8 percent | |
| 38 | diskIOTotal | `[readBytes, writeBytes]` uint64 cumulative | |
| 39 | zfsPools | map -> ZfsPool | |
| 40 | wifi | map iface -> int8 dBm | |
| 41 | memBytes | uint64 `[total, used, buffCache, zfsArc]` **bytes** | authoritative memory numbers |
| 42 | swapBytes | uint64 `[total, used]` bytes | |

Fields with `cbor:"-"` (MaxCpu, MaxMem, ...) are hub-side only and never on the wire. Keys 23-25 are
reserved (old load average) - do not use.

### 4.2 Info (CombinedData key 1) - `system.go:169-199`

This is the small record the hub shows in the systems table and uses for alerts.

| key | name | type | notes |
|---|---|---|---|
| 3 | threads | int | logical CPUs (used for load-average thresholds) |
| 5 | uptime | uint64 seconds | **required** |
| 6 | cpu | float64 % | **required**, mirrors Stats.cpu |
| 7 | memPct | float64 % | mirrors Stats.memPct |
| 8 | diskPct | float64 % | |
| 9 | bandwidth (deprecated, MB/s) | float64 | send 0 |
| 10 | agentVersion | string | **required**; should equal the `X-Beszel` value |
| 13 | dashboardTemp | float64 °C | optional "primary" temperature; omit if none |
| 18 | bandwidthBytes | uint64 B/s | `sent+recv` |
| 19 | loadAvg | float64[3] | |
| 20 | connectionType | uint8 | 0 none, 1 SSH, **2 WebSocket** - the real agent overwrites it per transport (`agent/handlers.go:109-111`) |
| 21 | extraFsPct | map name -> float64 | optional |
| 22 | services | uint16[2] | `[total, failed]` systemd services; omit |
| 23 | battery | `[percent, state]` | same as Stats.battery |
| 24 | rootDiskName | string | omit |
| 25 | packageUpdates | uint16[2] | omit |
| 26 | wifi | map -> `{0: ssid, 1: rssi float64}` | optional |
| 27 | systemdLogs | bool | omit |

Keys 0,1,2,4,11,14 (hostname, kernel, cores, cpuModel, podman, os) are deprecated copies now living in
`Details` - the hub moves them if it sees them and no `Details` (`migrateDeprecatedFields`); do not send.

### 4.3 Details (CombinedData key 4) - `system.go:201-216`

Only included when the request had `includeDetails=true` (`1: true`). Static facts about the machine.

| key | name | type | notes |
|---|---|---|---|
| 0 | hostname | string | **required**; `os.Hostname` |
| 1 | kernel | string | |
| 2 | cores | int | |
| 3 | threads | int | |
| 4 | cpuModel | string | |
| 5 | os | uint8 | 0 Linux, 1 Darwin, 2 Windows, 3 FreeBSD (`system.go:152-159`). Android = Linux = **0** |
| 6 | osName | string | e.g. `Ubuntu 24.04.5 LTS` |
| 7 | arch | string | e.g. `x86_64`, `arm64` |
| 8 | podman | bool | omit |
| 9 | memoryTotal | uint64 bytes | |
| 10 | smartInterval | int64 ns (Go `time.Duration`) | optional, omit |
| 11 | zfsInterval | int64 ns | optional, omit |
| 12 | sockets | int | omit if unknown |

### 4.4 Container / systemd / monitor stubs

* Containers (key 2): array of `{0: name, 1: cpu%, 2: mem MB(float), 5: health uint8 (0 none,1 starting,2 healthy,3 unhealthy), 6: status string, 7: id, 8: image, 9: [sent,recv] bytes, 10: ports string, 11: updateAvailable}`
  (`internal/entities/container/container.go:186-205`). Android has none: send `null` or omit. When present the hub requires `Containers[0].Id != ""` to create container rows.
* Systemd services (key 3, +5 `true` when the array is authoritative): `{0: name, 1: state, 2: cpu float, 3: mem uint64, 4: memPeak, 5: subState, 6: cpuPeak}` (`systemd.go:69-77`). Omit.
* Monitors (key 6): map monitor-id -> Result (`monitor.go`). Send `{}`; ignore `SyncNetworkMonitors` content
  (answer `{0:id, 7:{}}`) unless network probes are implemented.

### 4.5 FsStats (extra filesystems, Stats key 21) - `system.go:127-143`

`{0: totalGiB, 1: usedGiB, 6: readBps uint64, 7: writeBps uint64, 8: float64[6] ioStats, 9: totalRead uint64, 10: totalWrite uint64}`;
map key = display name. The *root* filesystem is `Stats.9/10/11`, not an entry here.

### 4.6 Battery encoding

`Stats.29` and `Info.23` are `[percent, state]` (two uint8). State numbers (`agent/battery/battery.go:11-18`):
`0 unknown, 1 empty, 2 full, 3 charging, 4 discharging, 5 idle` (maps 1:1 onto `BatteryState` in `Snapshot.kt`).

**Encoding subtlety:** the Go type is `[2]uint8`, and fxamacker/cbor v2.10.0 encodes byte arrays as a **CBOR
byte string** by default (`ByteArrayToByteSlice`, `encode.go:499-507` in the module), i.e. the real agent
sends battery `[80, 4]` as `h'5004'`. The hub's decoder accepted the **array form** `[80, 4]` (pyagent sends
that for both `29` and `23`; hub stored `"bat":[80,4]`) [RUN, `experiments-results.txt` payload section]. Byte
string form is what the real agent emits [SRC; not captured because the capture host has no battery]. Use the
array form (verified) or the byte-string form (identical to the real agent); do not mix up the order
(percent first). `Stats.batteries` (key 37) is `map name -> percent`.

### 4.7 Exact CBOR encoding behaviour of the real agent (fxamacker/cbor v2.10.0, default options)  [RUN golden]

* All Go `float64` -> CBOR float64 (`fb`, 8 bytes), **even if integral** (`0.0` = `fb 0000000000000000`). No
  float16/32 shortening (default `ShortestFloat` off). `uint64`/`int` -> shortest CBOR integer.
* Map keys are CBOR unsigned ints (struct tags `keyasint`); map string keys are text strings.
* Definite-length maps/arrays. Key order = struct field order (not sorted; hub does not care).
* `omitempty`/`omitzero` fields are absent, others always present (e.g. `Stats.0` cpu is present even when 0).
* `[]uint8`/`[N]uint8` -> byte string; `nil` slice -> `null` (`f6`), e.g. Containers `2: null`.
* `time.Duration` -> integer nanoseconds.
* Text strings must be valid UTF-8 (CBOR major type 3). **A text string with invalid UTF-8 makes the hub
  reject the entire response**: the system never becomes `up` (status stayed `down`, no stats row) [RUN
  `payload=badutf8`]. Sanitise hostnames/ssid/sensor names (e.g. device names from Android APIs).
* Decoder tolerance of the hub (fxamacker default decode) [RUN `experiments-results.txt` "payload tolerance"]:
  * integers where Go expects float64 (`cpu: 12`) are accepted (`ints` variant -> `up`, cpu 12);
  * canonical (sorted-key) encoding accepted; unknown/extra keys ignored;
  * a minimal payload `{0:{0:cpu,4:memPct,11:diskPct},1:{5:uptime,6:cpu,7:memPct,8:diskPct,10:version}}`
    is accepted: the system goes `up`, missing arrays default to zero (`minimal` variant);
  * omitting `Details` when it was requested is accepted (`nodetails` variant -> `up`).

### 4.8 Rates vs counters (important for SLEEPY)

`bandwidth`, `networkInterfaces[0..1]`, `diskIO` and the per-fs I/O fields are **bytes per second**
computed *inside the agent* as `delta(counter) / elapsed` between two consecutive samples of the same
`cacheTimeMs` key (`agent/network.go:143-199`, a >10 GB/s result is treated as a counter glitch and zeroed,
`:215-227`). Cumulative counters are sent alongside (`ni[2..3]`, `diskIOTotal`). An agent that wakes every N
minutes should persist the previous counters + timestamp and report the average rate over the real
elapsed interval; the very first sample after install has no baseline and the real agent reports 0.
CPU % is likewise a delta between two reads (`agent/cpu.go`); the hub just stores what it receives.

### 4.9 `cacheTimeMs` / `includeDetails`

`GetData` options (`common-ws.go:70-73`): `cacheTimeMs` is `uint16` ms; the real agent keeps a per-key cache
and returns the cached snapshot if it is younger than `cacheTimeMs/2` (`agent/agent_cache.go:34-37`
[SRC]). Hub polls send `60000`
(the 60 s default); the realtime chart sends `1000`. The value is only a hint; **an agent may ignore it**.
`GetData` with no data at all (`{0:0, 2:id}`) is answered with defaults by the real agent
(`golden/ws/req-getdata-nodata.cbor`).

---------------------------------------------------------------------------------------------------

## 5. Hub-side handling worth knowing

* **Status values**: `pending` (new, never connected), `up`, `down`, `paused` (`system_manager.go:29-34`).
  `up` is written by the hub inside the stats transaction after *each successful GetData*
  (`system.go:337`); there is no separate "online" message.
* **One `system_stats` row (type `1m`) per successful GetData** [RUN: 4 rows in 215 s]. The hub also keeps
  rollups (10m, 20m, 120m, 480m; `internal/records/records.go:60-90` [SRC]) derived from these rows; so a SLEEPY agent that wakes every 5 min yields
  gaps in the 1 m series - nothing is back-filled.
* **Data is not validated** beyond CBOR decoding; absurd values are stored as is.
* **Duplicate connections**: a second connection for the same system (same token+fingerprint) replaces the
  first - the hub closes the old one with 1000 (`AddRecord` removes the old `System`, `system_manager.go:326-343`)
  [RUN "replace"]. An agent that reconnects before its old socket is detected as dead is therefore fine.
* **Rate limits**: PocketBase's default request limits are removed by migration; only sign-in is limited
  (10 per 60 s per client IP, `internal/migrations/1792483200_enable_request_limits.go`). The agent-connect
  endpoint is not limited [SRC]; the experiment suite reconnected the same agent dozens of times in
  seconds (restart/quickreconnect/sleepy runs) without any throttling [RUN].
* **Paused systems** [RUN, `experiments-results.txt` paused]: a paused system's record is *not* changed by an
  agent connecting: the hub still performs `CheckFingerprint` and `SyncNetworkMonitors` on connect, but does
  **not** send `GetData` (no stats rows, status stays `paused`, no `down` flip when the socket closes). Changing
  the status to `pending` via the API makes the next agent connection go `pending -> up` within ~0.2 s
  (`system_manager.go:226-240`). While paused with a live socket the hub pings every 60 s (`system.go:248-258`);
  a paused system with *no* socket is removed from the manager.
* **Hub restart** [RUN, restart experiment]: systems persist in the DB; after restart the record is `down`,
  a *permanent* universal token still works and re-attaches the same fingerprint to the same system (`up` in
  0.18 s), `systems=1`. Ephemeral universal tokens (1 h, memory) do not survive a restart [SRC].

---------------------------------------------------------------------------------------------------

## 6. Hub timing as seen by a SLEEPY agent

Every number is `[RUN]` unless marked. Raw outputs: `tools/experiments-results.txt`; scripts
`tools/experiments.py`, `tools/experiments_extra.py`. Times are seconds relative to the TCP/WS connect.
Constants: poll interval `interval = 60_000 ms` (`system_manager.go:35`), WS GetData timeout 30 s
(`system.go:834`), hub read deadline 100 s (`ws.go:26`), down-delay 5 s (`ws.go:104`).

| event | measured | source of the number |
|---|---|---|
| 101 -> CheckFingerprint arrives | ~0.00-0.02 s | cadence, every stub capture |
| fingerprint answered -> first `GetData` | < 10 ms (ids 1..5 all within 0.01 s of each other) | cadence run |
| first GetData `includeDetails` | true (`{0:60000,1:true}`) | golden `req-getdata-details.cbor` |
| `up` visible in the hub DB | within the 100 ms polling step of the answer (0.11-0.21 s after connect) | sleepy, paused, quickreconnect runs |
| 2nd GetData | **jittered: 56.08 s** in one run, 44.46 s in an earlier run; range by source `0.51*60 s ... 0.95*60 s` = 30.6-57.0 s after the first (`getJitter`, `system.go:1103-1109`) | cadence run; [SRC] for range |
| 3rd, 4th ... GetData | exactly **+60.00 s** each (116.08, 176.08) | cadence run |
| stats rows | one per GetData: 4 rows for 4 polls in 215 s; one row for an 8 s session | cadence, sleepy |
| agent closes socket -> `down` | **5.04-5.07 s** later (13.05 for an 8 s session ended at 7.98; 13.21/13.33 in quickreconnect) | sleepy, quickreconnect |
| reconnect *within* 5 s of a close | **no `down` ever written** (status stays `up`, second window just adds a row) | quickreconnect: gap 2 s -> `up` throughout |
| reconnect after `down` | `up` in ~0.1 s (first poll answered) | sleepy: +0.10 s after reconnect |
| `Status` alert (min=1) after the agent stops | triggered at 59.9 s after `down` (72.99 vs 13.05), i.e. **~65 s after the socket closed**; value used by the hub is `max(1, alert.min)` minutes (`alerts_status.go:53-56`) | sleepy |
| reconnect before the alert fires | the pending alert is cancelled silently; if it already fired a recovery is sent at once (`alerts_status.go:84-97`) | sleepy: `triggered` -> `false` in the same 100 ms step as `up` |
| silent but connected agent | hub pings after failed polls for up to 3 min of silence, then lets the 100 s deadline kill the socket [SRC] | `system.go:183`, `ws.go:26` |
| WS closed but system not removed | the hub keeps its updater; every 60 s it tries SSH to `host:port` (4 s dial timeout) and fails quietly (already `down`) [SRC] | `system.go:147,807-823` |

### Implications / recommendations for the SLEEPY scheduler

1. **Awake window needed for one datapoint: ~1 s.** Connect, wait for the first `GetData` (arrives within
   10 ms of the fingerprint exchange), answer it, optionally answer the 4 unsolicited requests
   (Sync/Zfs/Smart) and close. One awake window = one `system_stats` row and a fresh `up`.
2. **Do not stay for the second poll** (30.6-57 s later) unless you want a second row.
3. **The hub shows `down` 5 s after you close** and sends the "down" notification only if a `Status` alert
   exists and the agent has not reconnected within `max(1, min)` minutes of that `down`. The gap between
   closing and the next connect must therefore stay below `5 s + 60 s * max(1, alert.min)` to avoid an
   alert - i.e. below ~65 s for the smallest setting, which is impractical for SLEEPY (wake periods of
   minutes). Expect SLEEPY phones to show `down` between wake-ups; users should set the Status alert delay
   (`min`) to the wake period plus a margin, or not configure one for that system.
4. **Closing cleanly** (WS close frame, code 1000) vs dropping the TCP connection: both trigger the same
   5 s down timer (`OnClose` has no distinction, `ws.go:95-110`).
5. The first request after every reconnect asks for **details** again; always include `Details` when asked.
6. Reconnect storms are harmless to the hub (no rate limit), but each connect re-asks Smart/Zfs/Sync, so keep
   those answers trivial.

---------------------------------------------------------------------------------------------------

## 7. Minimal viable agent - checklist

Verified end to end by `tools/pyagent/pyagent.py`, a ~225-line Python agent that implements exactly this
checklist without any Beszel code (needs `websockets cbor2 cryptography`); the real hub registers it, shows
`up` and stores stats (`tools/experiments-results.txt`, `tools/experiments.py`).

1. Configuration: `HUB_URL`, `TOKEN` (universal or per-system), `KEY` (hub public key in `authorized_keys`
   format, `ssh-ed25519 AAAA...`, shown in the hub's "Add system" dialog / `GET /api/beszel/info` -> `key`),
   persistent random `fingerprint`.
2. Dial `ws(s)://<host>/<path>/api/beszel/agent-connect` with headers `X-Token`, `X-Beszel: 0.21.2`
   (any valid semver >= 0.13). Expect 101. 400/401 -> bad token/config (2.2). Allow 5-10 s for the dial.
3. Wait for the first binary frame; decode CBOR; expect `{0:1, 1:{0:sig,1:bool}, 2:id}`.
4. Parse `KEY` (ssh wire blob -> 32 raw bytes), verify `sig` over `token.getBytes(UTF_8)` with Ed25519.
   **If it fails: close, never answer** (this is what protects the user from rogue hubs).
5. Answer `{0:id, 2:{0:fingerprint}}`; if `needSysInfo`: add `1:hostname, 2:port("45876"), 3:name`.
6. Loop on binary frames. Per request: decode `{0:action,1:data,2:id}`; answer per 2.8 echoing `id`. **Never
   answer before step 5 succeeded.**
7. `GetData`: build `CombinedData` (section 4). Minimum that makes the hub happy and useful:
   Stats `{0:cpu, 4:memPct, 9:diskTotalGiB, 10:diskUsedGiB, 11:diskPct, 28:[l1,l5,l15], 41:[total,used,buff,0]}`,
   Info `{5:uptime, 6:cpu, 7:memPct, 8:diskPct, 10:"0.21.2", 18:bandwidthBytes, 19:loadAvg, 20:2}`, and when
   `data[1] == true`, Details `{0:hostname, 1:kernel, 2:cores, 3:threads, 4:cpuModel, 5:0, 6:osName, 7:arch, 9:memTotal}`.
   Add `26`, `31`, `32`, `20` (temps), `29`/`23` (battery) when available.
8. CBOR: use definite-length maps with **int keys**, float64 for float fields (ints also accepted), valid UTF-8
   in all strings, a CBOR byte string for key 34 if sent.
9. Answer every other action with the minimal replies of 2.8 (never leave a request pending).
10. Respond to WebSocket ping frames with pong (any WS library does it automatically). No own pings needed.
11. On close: ALWAYS_ON -> reconnect with exponential backoff starting at >= 5 s (real agent: 10 s ticker,
    5 s min spacing). SLEEPY -> go to sleep.
12. Never send anything unsolicited; the hub ignores messages whose id it does not know.

Optional SSH server (ALWAYS_ON): listen on 45876, banner `SSH-2.0-beszel_0.21.2`, curve25519-sha256 +
chacha20-poly1305@openssh.com (+ hmac-sha2-256-etm), accept user `u` with publickey = hub key, on `shell`
read one CBOR request until EOF, write `{1: CombinedData}`, exit 0 (section 3). **Experimental - this repo
has no Android implementation test; only the wire is verified, with the stub server `wirecap sshserver`.**

---------------------------------------------------------------------------------------------------

## 8. Golden vectors (files under `tools/golden/`)

| file | content |
|---|---|
| `test_hub_ed25519`, `.pub` | fixed throw-away hub key (seed = SHA-256 of `beszel-android-test-hub-key-v1`); PKCS8 PEM |
| `vectors.json` | everything below in one place: ws upgrade headers, signature vector, CheckFingerprint request/response hex + diag, GetData request/response (details / no details / cache 1000 / no options), actions answered by the real agent, negative cases (bad signature, unverified GetData), SSH banners + KEXINIT lists + stdin/stdout bytes, the requests the real hub actually sent (`realhub`) |
| `ws/req-*.cbor`, `ws/resp-*.cbor` | individual hub->agent / agent->hub frames from the real agent in a stub hub |
| `ws/transcript-{happy,badsig,noverify,actions}.jsonl` | complete message transcripts (stub hub <-> real agent) |
| `ws/signature-over-token.bin` | 64-byte signature of `golden-token-0001` |
| `combined-data-with-details.cbor` (+ `.named.json`) | one real 0.21.2 `CombinedData` incl. Details, with a key->field-name rendering |
| `ssh/*` | request/response bytes for SSH sessions (details, nodetails, legacy cbor/json, garbage stdin, unknown action, checkfingerprint), `kexinit-hub-and-agent.json`, `real-hub-to-stub-agent.jsonl` |
| `realhub/realhub-{universal,persystem}.jsonl` | every request the **real hub** sent to a Python agent (timestamps, hex) |

Reproduce: `tools/capture-golden.sh`, `tools/capture-ssh-hub.sh`, `tools/curate_golden.py` (see `docs/HARNESS.md`).

---------------------------------------------------------------------------------------------------

## 9. Source index (v0.21.2)

| topic | file:lines |
|---|---|
| actions, envelope, fingerprint structs | `internal/common/common-ws.go:12-93` |
| SSH algorithm lists | `internal/common/common-ssh.go:4-8` |
| agent WS client (URL, headers, handshake, verify) | `agent/client.go:34, 216-251, 280-306, 325-347, 351-354, 357-391, 394-405, 489-501` |
| agent request dispatch / "unknown action" / "hub not verified" | `agent/handlers.go:53-88` |
| agent response layout per type | `agent/response.go:13-34` |
| agent SSH server (banner, version gating, request handling) | `agent/server.go:74-100, 113-124, 141-229` |
| agent reconnect | `agent/connection_manager.go:60, 315-372` |
| fingerprint | `agent/fingerprint.go:27-62` |
| hub: agent connect | `internal/hub/agent_connect.go:59-137, 139-148, 171-291` |
| hub: ws wrapper, deadlines, down timer, ping | `internal/hub/ws/ws.go:26, 75-130, 152-179` |
| hub: request manager (ids, timeouts) | `internal/hub/ws/request_manager.go:45-163` |
| hub: fingerprint challenge | `internal/hub/ws/handlers.go:48-72` |
| hub: response decoding | `internal/hub/transport/transport.go:32-129`, `websocket.go:27-62` |
| hub: updater (immediate update, jitter, 60 s ticker, down chan) | `internal/hub/systems/system.go:108-161, 164-246, 1103-1109` |
| hub: records written, status `up` | `system.go:262-380` (status at 337) |
| hub: setDown, request fallback, timeouts | `system.go:684-703, 714-757, 807-855, 892-921, 1049` |
| hub: SSH fetch | `system.go:933-987`; client config `system_manager.go:399-419` |
| hub: paused/pending hooks | `system_manager.go:190-260` |
| hub: status alerts | `internal/alerts/alerts_status.go:32-135` |
| hub: legacy-field migration | `system.go:1116-1168` |
| entities | `internal/entities/system/system.go:22-229`, `container/container.go:186-205`, `systemd/systemd.go:69-77`, `monitor/monitor.go` |
| universal token API | `internal/hub/api.go:204-207, 282-380` |

---------------------------------------------------------------------------------------------------

## 10. Unresolved / not verified

* **Real hub UI-driven actions** (GetContainerLogs/Info, GetSystemdInfo/Logs, GetPackageUpdates, ZFS/SMART
  refresh buttons) were not triggered against the real hub; the recommended error answer `{0:id,3:"..."}` is
  derived from the source (`ws.go:171-173`) and from the working GetData/Sync/Zfs paths.
* **A GetData answered with an error** (`{0:id,3:"x"}`): per source the hub *closes the websocket* and tries
  SSH (`system.go:807-823`); not run. If the Android agent cannot sample, prefer answering with a minimal
  valid payload or stay silent (30 s timeout, no close) rather than sending key 3.
* **SSH server with an ed25519 host key / Android SSH library**: only the wire (kex lists, user, shell
  channel, bytes) was verified, using the real Go agent and a Go stub. No Android/Java SSH server was run.
* **Battery as a CBOR byte string** (what the real agent emits) was not captured (no battery on the capture
  host); the array form `[pct,state]` is verified accepted.
* **Reverse proxies / TLS (`wss`)**: no TLS hub was run (hub serves plain HTTP in the harness). The scheme
  mapping is source-only for `https -> wss`.
* **Hub behaviour after a long silence over WS** (agent holds the socket but never answers GetData for
  > 100 s) was not measured, only derived from source.
* **Time to `down` for a *dropped* TCP connection (no close frame)**: expected to depend on TCP/gws; only clean
  closes were measured.
