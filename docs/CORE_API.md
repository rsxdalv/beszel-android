# `:core` API (chapter B) - Beszel agent protocol in pure Kotlin/JVM

Package `dev.beszel.core.*`, no `android.*` imports, JVM 17 bytecode, runs on Android minSdk 26.
Targets Beszel hub **v0.21.2** (wire formats checked against the Go sources and captured from real Go structs).
Minimum supported hub: **0.19** (needs the `Details` struct; older hubs would not show hostname/CPU/etc.).

## 1. What you code against (chapter D)

```kotlin
val config = AgentConfig(
    hubUrl = "https://beszel.example.com",       // http(s) or ws(s); a base path is kept; http only to local networks (see 2.)
    token = "<registration token from the hub's Add System dialog>",
    hubPublicKeys = "ssh-ed25519 AAAA... ",       // the hub's KEY, authorized_keys text, one or more lines
    dataDir = File(filesDir, "beszel"),           // persists the fingerprint (and the SSH host key)
    fingerprintSeed = "<stable per-install id>",  // see 4. Fingerprint
    logger = AgentLogger { level, msg, err -> /* android.util.Log in :app */ },
)
val agent = BeszelAgent(config, statsProvider, AgentListener { status -> /* post to your own thread */ })
```

`StatsProvider` / `DeviceSnapshot` / `DeviceInfo` are the existing contract in `Snapshot.kt` (unchanged).

### ALWAYS_ON (foreground service)
```kotlin
agent.start()                 // returns at once; daemon supervisor thread "beszel-agent-supervisor"
agent.networkChanged()        // from ConnectivityManager.NetworkCallback: drop the (probably dead) socket, reconnect now
agent.status                  // AgentStatus snapshot (also pushed to AgentListener)
agent.stop()                  // idempotent, any thread (also from the listener), joins its threads (default 5 s)
```
* States: `DISCONNECTED -> CONNECTING -> VERIFYING -> CONNECTED`. `VERIFYING` = socket open, hub's signed challenge not yet
  checked (nothing is served until it is).
* Reconnect: `BackoffPolicy(initial 1 s, max 60 s, x2, jitter 0.5, authFailureMinMs 30 s)`; a session that stayed up >= 20 s
  resets the attempt counter. Auth failures (HTTP 401/403, bad hub signature, fingerprint mismatch) wait at least 30 s and are
  reported in `status.lastError`; they do not stop the loop (the user may fix the token).
* Dead links without FIN/RST are found by the OkHttp WebSocket ping (`pingIntervalMs`, default 30 s; detection <= ~2x), then reconnected.
  Tested with a freezing TCP proxy.
* `AgentStatus`: `state, lastError(+AtMs), requestsServed, dataRequestsServed, lastDataServedAtMs, connectedSinceMs,
  connectAttempts, verifiedConnections, running, nextAttemptInMs, ssh`.
* Listener callbacks run in order on one short-lived daemon thread (`beszel-events-N`); keep them short.

### SLEEPY (WorkManager / alarm window)
```kotlin
val r: WindowResult = agent.runWindow(WindowOptions(maxDurationMs = 90_000, lingerAfterLastRequestMs = 3_000, minDataRequests = 1))
// r.end: SERVED | TIMEOUT | CONNECT_FAILED | AUTH_FAILED | CONNECTION_LOST | CANCELLED
// r.dataRequestsServed, r.requestsServed, r.durationMs, r.error (token and header values are scrubbed to `***` by `AgentConfig.scrub`, see Secrets), r.ok
```
Blocks the calling thread (never the main thread), creates and releases its own HTTP stack, leaves no threads. Cannot run while
`start()` is active. `stop()` from another thread aborts it (`CANCELLED`).
* Persist rates across windows: `agent.rateBaseline()?.serialize()` after a window, `RateBaseline.deserialize(..)` +
  `agent.seedBaseline(..)` before the next one. Without it, the first response of every window has no network/disk rates.
* **What the hub does (measured against the real hub):** right after the signed-challenge exchange it sends the first `GetData`
  at once (IncludeDetails, CacheTimeMs 60000); SMART/ZFS/monitor-sync side requests follow within ms; the next scheduled `GetData`
  comes 30-57 s later. `minDataRequests = 1` therefore gives a ~2-3 s window (observed: `SERVED, dataRequestsServed=1,
  requestsServed=5, durationMs=2119`). Stats are stored by the hub for that one sample.
* **Hub status flaps:** ~5 s after the socket closes the hub marks the system `down` (and sends status alerts per the user's
  alert rules after their delay). A SLEEPY phone is therefore shown `down` between windows. Verified: `up` during, `down` after.
  This is hub behaviour, not fixable agent-side. A single sample per window also means 1-minute charts have gaps.

### Other API
`AgentConfig.parseHubHeaders("A=b;C=d")` (HUB_HEADERS syntax), `AgentConfig.isSupportedAgentVersion`, `RateBaseline`,
`WireCombinedData` (what goes on the wire; useful for diagnostics), `Fingerprint.compute`.

## 2. Behaviour details worth knowing
* **Auth**: WS upgrade carries `X-Token`, `X-Beszel: <agentVersion>`, a browser-like User-Agent plus `hubHeaders`. The hub then sends
  `CheckFingerprint` with a raw ed25519 signature (by the hub key) over the token bytes; the agent verifies it against every
  configured key before answering or serving anything. Unverified requests are never answered; the socket is closed with 1008.
* **Wire**: CBOR maps with integer keys. The hand-written codec (`cbor/Cbor.kt`, ~230 lines) is used instead of a library because
  fxamacker/cbor needs exact control: float64 always 8 bytes, `[N]uint8` as byte strings, int-keyed maps, omitempty. We emit keys in
  ascending order (Go emits declaration order; semantically identical). Validated against 16 captures from the real Go structs
  (`core/src/test/resources/golden`, generator in `core/src/test/golden`) and against the live hub.
* **Mapping**: rates (network, disk) derive from successive snapshots, the first sample has none; counter resets and > 10 GB/s are
  dropped; fields the phone cannot supply are omitted, never faked (no GPU, no containers, no SMART, no systemd, no fans...).
  `Details` is attached to the first default-interval response (or when requested at 60000), never to realtime requests.
  `Info.ConnectionType` = WebSocket(2) / SSH(1); `AgentVersion` from config. Strings are sanitised (the hub rejects invalid UTF-8).
* **Unsupported actions** are answered, not left to time out: container logs/info -> empty text, SMART -> `{}`, ZFS -> null, package
  updates -> empty list, network-monitor sync with nothing to probe -> `{}` else Error "network monitors are not supported by this
  agent", systemd -> Error "unsupported operation", unknown -> Error "unknown action: N". A throwing `StatsProvider` becomes
  `Error("agent error: ...")` (only GetData errors mark the hub system down).
* **CPU unavailable** (question from chapter C): the wire cannot express it. `Stats.Cpu` / `Info.Cpu` are non-omitempty keys in the Go
  structs, an absent key decodes to 0.0 exactly like a sent 0.0, so the hub shows 0 % either way. The mapper therefore sends
  `cpuPercent` as is and per-core usage only when `cpuPerCore != null`. No extra Snapshot field is needed for the protocol; keep
  "cpu unavailable" as a diagnostics flag in :app.
* **Fingerprint**: the hub binds a token to the fingerprint on first connect and refuses a different one afterwards. It is
  `hex(sha256(seed)[:24])` persisted in `dataDir/fingerprint`. Pass a stable `fingerprintSeed` (e.g. derived from ANDROID_ID) and a
  `dataDir` that survives app updates; default seed = hostname + cpu model + device model.
* **agentVersion** must be semver >= 0.13.0 (default `0.21.2`); the hub gates formats on it (ZFS >= 0.18.9, monitors >= 0.20.0).
* Private-CA https hubs: `caCertificatesPem` adds trusted roots; validated when the config is built (a bad PEM throws
  `IllegalArgumentException` at construction, not later inside `runWindow`). Covered by a wss test with a self-signed hub.
* **Secrets**: `token` is trimmed (`config.authToken` is what is sent) and must be printable ASCII without spaces; `hubHeaders`
  names/values are validated like OkHttp does. Error messages never echo the token or a header value. `AgentConfig.toString()`
  prints `token=<redacted>` and header names only. Everything that reaches `status.lastError`, `WindowResult.error`, the Reply.Error
  sent to the hub and the logger (message and exception messages) goes through `AgentConfig.scrub`, which replaces the token and
  every header value (>= 4 chars) with `***`. A configured `User-Agent` header replaces the default; `X-Token`/`X-Beszel` entries are ignored.
* **Redirects are never followed** (OkHttp would resend `X-Token` and header secrets to the `Location` host); a 3xx is a
  `CONNECT_FAILED` with a non-secret message telling the user to configure the final URL.
* **Cleartext and MITM**: `AgentConfig.isCleartext` is true for `http://`/`ws://` hubs; the app should warn. The hub's signature covers
  **only the token**, not the connection: it proves the peer knows the hub key's signature of *this token*, but it can be replayed
  by anyone who observed it, and over cleartext an attacker on the path can relay the whole session (and read the token, stats and
  headers). Use https/wss for anything but a trusted LAN/VPN. (A real fix needs a fresh agent nonce in the signed challenge, which
  is a Beszel protocol change.)
* **Cleartext only to local networks** (unless `allowCleartextToPublicHosts = true`): an http/ws `hubUrl` whose host is a public IP
  literal (any inet_aton form, e.g. `http://134744072/`) is refused by the `AgentConfig` constructor. For a host name, the
  `OkHttpClient` resolves through `LocalNetworkOnlyDns`, which keeps only the addresses in `PeerFilter` local ranges (loopback,
  RFC1918, 100.64/10 CGNAT/Tailscale, link-local, fc00::/7). A name with only public addresses fails before any connection with
  `CONNECT_FAILED` "... resolves only to public addresses ...", so the token never leaves the device. The system proxy is bypassed
  in this mode (a proxy would resolve the name itself). `AgentConfig.restrictCleartextToLocalNetworks` tells which mode applies.
* **Input limits**: before verification a WebSocket message above 256 KiB is refused (close 1009, `CONNECT_FAILED` "hub sent a message of
  N bytes (limit L)"), after verification above 4 MiB (`LOST`); CBOR decoding is capped at 100 000 items (1 000 before verification)
  and 64 levels. OkHttp 4.12 has no frame-size option and buffers a whole message before our callback, so the socket itself is also
  capped: until the hub's signature verifies, at most 1 MiB is read from the connection (HTTP upgrade response, frames, anything);
  past that the socket is closed (`CONNECT_FAILED` "hub sent more than ... bytes before proving its identity"). The cap is lifted
  once verified. It is enforced by `ReadLimitedSocketFactory` on the plain TCP socket, which fully covers http/ws. With https/wss
  OkHttp reads through the TLS socket, and Android's Conscrypt can read the underlying file descriptor directly, so the cap may not
  apply there; the peer is then at least authenticated by its certificate.
* Non-finite readings (NaN/Infinity) from the `StatsProvider` are sent as 0 so one bad sensor cannot make the hub reject the record.

## 3. SSH server (hub dials the phone) - EXPERIMENTAL
`AgentConfig(experimentalSshServer = SshServerConfig(port = 45876, bindAddress = "0.0.0.0", idleTimeoutMs = 70_000, maxConnections = 4, peerFilter = PeerFilter.LOCAL_NETWORKS))`,
used with or without `hubUrl` (`hubUrl = null` = SSH only, then the supervisor does nothing and `start()` only opens the listener).
The hub must be able to reach the phone (same LAN/VPN); add the system in the hub with the phone's IP and port.
* Offers exactly what the hub is configured with: `curve25519-sha256`, `ssh-ed25519` host key, `chacha20-poly1305@openssh.com`, auth
  `publickey` for the configured hub key(s) only. No pty, no exec, no env, no forwarding, no subsystems; only `session` + `shell`.
  Server version `SSH-2.0-beszel_<agentVersion>`. 70 s idle timeout, max 6 authentication attempts (key queries count), and an **absolute** login deadline
  (`loginTimeoutMs`, 30 s from accept, handshake + auth together, so dripping bytes cannot extend it). An `accept()` error (EMFILE...)
  is logged, backed off and retried; a connection that fails to set up only drops that connection. The registration message reports the
  actually bound SSH port (also for `port = 0`).
* **Who may connect** (`peerFilter`): checked on the accepted socket before any SSH byte; a refused peer is closed unanswered, counted in
  `status.ssh.refusedPeers` / `lastRefusedPeer` and logged (at most once per second). Default `PeerFilter.LOCAL_NETWORKS`: loopback,
  RFC 1918, 100.64/10 (CGNAT, Tailscale), IPv4/IPv6 link-local and fc00::/7; `PeerFilter.ANY` accepts everyone. The Android app adds a
  "not over mobile data" check, because carriers put other subscribers in those private ranges (APP.md, section 3).
* **Pending-connection budget**: peers that have not authenticated yet get `maxUnauthenticated` slots (default 8), independent of
  `maxConnections` (authenticated connections, default 4), and one address holds at most `maxUnauthenticatedPerAddress` (default 2; an
  IPv6 /64 counts as one address). When the budget is full, a newcomer takes the slot of the oldest pending connection of the address
  holding the most slots, if that address holds more than the newcomer's; otherwise the newcomer is closed. So idle or dripping
  connections from one address can never keep the hub out, and peers on equal footing do not knock each other out. A connection that
  authenticates at the moment it would be evicted is left alone.
* **Strict key exchange** (`kex-strict-s-v00@openssh.com`, the Terrapin / CVE-2023-48795 countermeasure) is offered and used whenever the
  client offers `kex-strict-c-v00@openssh.com` (Go x/crypto >= 0.17, so every supported hub; OpenSSH >= 9.6): the client's KEXINIT must
  be its first packet, nothing but key exchange messages (not even IGNORE) may arrive before NEWKEYS, and each direction's sequence
  number restarts at 0 after its NEWKEYS. Older clients get the previous behaviour. Re-keying is not supported, so a connection is closed
  before either direction sends 2^31 packets under one key (the 32-bit sequence number is the cipher nonce and must never repeat).
* Per session (like `agent/server.go`), gated by the hub version in the client's version string: hub >= 0.13: one CBOR `HubRequest` on
  stdin -> one `AgentResponse` on stdout, `exit-status` 0 (CheckFingerprint -> Error "unsupported action"; unparsable request ->
  one-shot payload); hub 0.12.x: bare CBOR `CombinedData` without a request; hub < 0.12 would get JSON in the Go agent - **not
  implemented**, the session ends with exit status 1 (those hubs cannot render modern data anyway).
* Differences to the Go agent: it listens always while started (Go only listens while the WebSocket is down); a bind failure is
  reported in `status.ssh.lastError` (not thrown); host key persisted in `dataDir/ssh_host_key` (written owner-only via a 0600 temp file + atomic rename; a corrupt file is replaced with a warning in the log).
* **Library verdict**: custom ~940-line implementation (`core/ssh/`), because Apache MINA SSHD is not credible on Android. Evidence
  (animal-sniffer 1.24 run of the android-api-level-26 signature over sshd-core+sshd-common 2.12.1, 1018 classes): 165 classes
  reference `org.slf4j` (mandatory dependency), 14 classes reference JDK packages that do not exist on Android (`javax.security.auth.login`,
  `java.rmi`, `javax.management`, `org.ietf.jgss`), 10 reference `net.i2p.crypto.eddsa` and 4 `org.bouncycastle` (optional crypto
  providers, needed for ed25519 host keys / PEM keys on JDK < 15), 19 call into `org.apache.tomcat.jni`; `curve25519-sha256` goes
  through JCA `KeyAgreement "XDH"` (JDK 11+, or BouncyCastle, whose package clashes with Android's stripped platform copy). The 1.8 MB
  of jars would also bring the nio2/JGSS/file-system machinery that a single-purpose server does not need. The custom server uses Tink
  for X25519/Ed25519/Poly1305 and a 40-line ChaCha20.
* **Verified**: against the real hub's Go SSH client on a JVM (hub shows `up`, `ct = 1`, sane stats, details, the hub reuses one connection
  and issued a second poll over it; wrong key refused) and against an independent test client (18 tests: cipher vectors, auth negatives,
  channel refusals, limits, idle close, host key persistence, no thread leaks).
* **NOT verified**: on a real Android device or emulator (no device in this environment), Doze/standby behaviour, listening on a mobile
  network (carrier NAT usually makes the phone unreachable), IPv6. Treat as experimental; WebSocket is the supported transport.

## 4. Dependencies (each with reason)
| Dependency | Why |
|---|---|
| `com.squareup.okhttp3:okhttp:4.12.0` (api) | WebSocket client with ping, TLS, custom headers; the standard stack on Android (minSdk 21). 4.x as required. |
| `com.google.crypto.tink:tink-android:1.24.0` (impl) | Ed25519 verify/sign, X25519, Poly1305 in pure Java with a unique package (`com.google.crypto.tink`). The JDK has no Ed25519 before Android 13/JDK 15, and BouncyCastle clashes with the platform's `org.bouncycastle`. Transitives: androidx.annotation, gson, jsr305, error_prone annotations. Poly1305 is in Tink's `aead.internal` package: pinned version, covered by cipher vectors. |
| test: `kotlin("test")` (JUnit 5), `okhttp3:mockwebserver:4.12.0`, `gson:2.13.2` | Fake hub, hermetic tests; gson reads the real hub's REST JSON (already a Tink transitive). |
| build: animal-sniffer plugin 2.0.1 + `android-api-level-26` signature | Mechanical Android API 26 check. |

## 5. Android API 26 check
`./gradlew :core:animalsnifferMain` verifies all `main` classes against the API 26 signature: **passes**; sanity-checked that it fails on
`Files.readString` (API 33). Compiler flags avoid invokedynamic. Limits: it checks our classes only (not okhttp/tink, which are
Android libraries), and it cannot see runtime behaviour. No instrumented/device test was run.

## 6. Tests
`./gradlew :core:test` -> 116 tests: 109 hermetic (CBOR, golden vectors, mapper, hub key verification incl. negatives, backoff/reconnect
with a fake WS hub, network loss via a freezing proxy, windows, stop/idempotency, thread-leak check, SSH server) and 7 `@Tag("hub")`.
Hub tests run only when `BESZEL_HUB_URL` is set (admin `BESZEL_HUB_ADMIN_EMAIL`/`_PASSWORD`, default `test@example.com` /
`beszel-test-pass-123`; `BESZEL_HUB_SSH_DIAL_HOST` = address the hub uses to reach the JVM, default 127.0.0.1):
```
BESZEL_TOOLS_DIR=<dir with bin/ and tools/ of the harness> HUB_PORT=18090 tools/hub.sh start
BESZEL_HUB_URL=http://127.0.0.1:18090 ANDROID_HOME=... ./gradlew :core:test
```
Real-hub tests (all passed, hub v0.21.2): WS always-on registers, hub `up`, stats/details stored with the expected values; SLEEPY window
SERVED then hub `down`; wrong hub key / wrong token / different fingerprint rejected; SSH hub-dials-agent `up` with `ct=1` and a second poll
over the same connection; SSH with a foreign key never served.

## 7. Open issues
* SSH server unverified on Android; JSON (hub < 0.12) not implemented; hubs < 0.19 unsupported.
* SSH **client-initiated re-keying** is not supported (a second KEXINIT after authentication is answered with UNIMPLEMENTED, so the peer's
  re-key fails, and the connection is closed before the packet limit per key); the hub never re-keys on its short sessions, but a
  long-lived hub connection could in principle. Strict KEX (Terrapin) is implemented, see section 3.
* With https/wss on Android the read cap before verification may be bypassed by Conscrypt (see Input limits).
* SLEEPY flapping to `down` and 1 sample per window are hub-side facts.
* `Info.Hostname` etc. (deprecated fields) are not sent; the hub shows details from `Details` only.
* No GPU/containers/SMART/fans/services data by design (never faked).
