# Beszel Android Agent — architecture & work contract

Goal: an Android APK that acts as a **Beszel agent** (https://beszel.dev, protocol as of beszel v0.21.2;
reference source unpacked at `/home/user/refs/src/github.com/henrygd/beszel@v0.21.2`), so a phone shows up as a
monitored system in a normal Beszel hub. Two run modes:

* **ALWAYS_ON** — foreground service, persistent connection to the hub, reconnects forever.
* **SLEEPY (lazy)** — nothing resident. A scheduler wakes the app every N minutes; it connects, serves the
  hub's requests for a short awake window, disconnects and goes back to sleep.

## Beszel transports (both carry CBOR `CombinedData`)
1. **WebSocket (agent → hub)**: agent dials `HUB_URL`, authenticates with a token, hub verifies the agent
   via fingerprint, agent verifies the hub via an ed25519 signature over a challenge (hub public key =
   `KEY`). Works through NAT; the primary transport on a phone and the only one SLEEPY uses.
2. **SSH (hub → agent)**: agent runs an SSH server (default :45876) authorising the hub's ed25519 key.
   Optional; ALWAYS_ON only. Must be verified against a real hub or be flagged "experimental".
`docs/PROTOCOL.md` (written by the protocol chapter) is the authoritative wire description.

## Modules
```
:core  pure Kotlin/JVM, NO android.* imports, Java-8-level APIs only (must run on Android API 26+)
       model/wire mapping (DeviceSnapshot -> CombinedData), CBOR, WebSocket client, SSH server,
       hub verification, fingerprint, request handlers. Fully unit/integration-testable on a JVM.
:app   Android: collectors (/proc, /sys, StatFs, BatteryManager, TrafficStats, ...), services,
       scheduler (SLEEPY), settings UI, boot receiver. Implements dev.beszel.core.StatsProvider.
```
Shared contract already in the repo: `core/src/main/kotlin/dev/beszel/core/Snapshot.kt`
(DeviceInfo / DeviceSnapshot / StatsProvider). Extend it only additively.

## Chapters / ownership (each chapter works in its own git worktree & branch; paths are exclusive)
| Chapter | Owns | Delivers |
|---|---|---|
| A protocol + reference harness | `tools/`, `docs/PROTOCOL.md`, `docs/HARNESS.md` | spec; real hub+agent built from source; scripts to run a hub and query it |
| B core protocol library | `core/` (+`docs/CORE_API.md`) | CBOR, mapping, WS client, SSH server, tests |
| C Android collectors | `app/src/main/kotlin/dev/beszel/agent/collect/`, matching tests | `AndroidStatsProvider` |
| D service, modes, UI | rest of `app/` | foreground service, SLEEPY scheduler, settings UI, boot |
| E integration & release | `docs/VERIFICATION.md`, release config | real-hub end-to-end tests, signed APK |

Build: `export ANDROID_HOME=/home/user/refs/sdk` then `./gradlew --no-daemon <tasks>` from the repo root.
JDK 21 only (code targets JVM 17 bytecode). Maven Central is reached through a Google mirror (see
settings.gradle.kts) because repo.maven.apache.org returns 429 through the sandbox proxy.
No emulator/KVM here: Android behaviour is verified with Robolectric + a real hub on localhost.

Shared artefacts outside the repo: reference binaries and the Go source live under
`/home/user/beszel-tools` (built by `tools/`), SDK in `/home/user/refs/sdk`.
