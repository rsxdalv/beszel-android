# Verification report (what was actually run, and what was not)

Environment: Linux container, JDK 21, Android SDK 35 / build-tools 34, **no emulator, no device, no KVM**.
Reference: a REAL Beszel v0.21.2 hub (and Go agent) built from source by `tools/build-reference.sh`, running on localhost.

## Ran and passed
| Check | Result |
|---|---|
| `:core:test` (hermetic + real hub, hub on 127.0.0.1:8090) | 137 tests, 0 failures, 1 skipped (soak, below); re-run after the hardening below |
| `:app:testDebugUnitTest` (Robolectric, incl. 2 real-hub end-to-end tests) | 192 tests, 0 failures, 0 skipped; re-run after the hardening below |
| Real-hub soak, ALWAYS_ON, 3.5 min (`BESZEL_SOAK=1`, `RealHubSoakTest`) | hub status `up` in all 105 samples, 4 hub polls answered, 4 stats rows stored, 1 connection / 0 reconnects |
| Real hub <-> our WebSocket agent | registers, `up`, details + stats stored with expected values; wrong hub key / wrong token / fingerprint mismatch rejected; wss with a private CA served |
| Real hub <-> our SSH server (hub dials JVM listener) | `up`, `ct=1`, second poll over same connection; foreign key never served |
| SLEEPY against real hub (core window + app `WindowWorker`) | `up` during window, `down` ~5 s after; 2nd window's stats carry rates (persisted baseline works) |
| ALWAYS_ON `AgentService` against real hub (Robolectric) | hub `up`, hostname/OS from the app, `down` after Stop |
| `:core:animalsnifferMain` (Android API 26 signature, our classes) | pass |
| `:app:lintDebug` | 0 errors, 1 warning (targetSdk 34 "OldTargetApi") |
| `assembleRelease` + `apksigner verify` | signed (APK Sig Scheme v2), minSdk 26, targetSdk 34, 9 expected permissions, all classes present in dex |
| Independent security review of `:core` | 6 defects confirmed (SSH pre-auth lockout, secret leakage via error text, redirect credential forwarding, unbounded pre-auth decode, bad-CA wedging windows, cleartext caveat) - all fixed with regression tests; hub-verification and SSH state machine found sound |
| Real Go agent + Python reference agent against the hub (chapter A harness) | `tools/smoke-real-agent.sh` -> SMOKE OK |
| SSH hardening (second security review: pending-slot lockout, all-interfaces listener, strict KEX/Terrapin, header field) | regression tests for each; each fix was broken on purpose once and its test failed; real hub v0.21.2 (x/crypto v0.59) still dials the SSH server (`RealHubSshTest`, 5 reruns green) |
| Cleartext only to local networks, read cap before verification (security review findings 1, 5) | public IP literals refused at config time (all inet_aton forms, parser checked against `InetAddress`); a cleartext host name resolving only to public addresses makes no connection and sends no token; a mixed answer connects only to the local address; a raw socket announcing a 64 MiB frame before verification is cut off at 1 MiB; the cap is lifted after verification. Each guard was removed once and its test failed |
| SSH strict KEX against an independent client | Go `golang.org/x/crypto/ssh` v0.61 negotiates strict KEX and serves 3 sessions over one connection; it fails against a build that skips the sequence reset (so strict mode was really in effect); x/crypto v0.16 (no strict KEX) still works |

Known test flakiness: two timing-sensitive hermetic tests failed intermittently when core and app suites ran in parallel on 4 cores
(an async-callback race and a tight 10 s timeout). Both were fixed in the tests (not product code); 10/10 isolated reruns and the final sequential run are green.

## NOT verified (be aware before relying on it)
* **Nothing has run on a real Android device or emulator.** Robolectric simulates the framework on a JVM; collectors there read the *host's* /proc.
* Real Doze/App-Standby behaviour, OEM task killers, WorkManager surviving a real reboot, Android 12+ foreground-service start restrictions (simulated only).
* Real metric values on a phone. Per AOSP sepolicy a normal app **cannot read** `/proc/stat`, `/proc/loadavg`, `/proc/net`, thermal zones or disk IO counters on Android 10+:
  CPU is an *estimate from CPU frequency* (labelled in the UI), load average is absent, network is one aggregate "total", the only temperature is the battery's.
* SSH listener on Android: the custom server passes the real Go hub client on a JVM, but is unverified on-device (carrier NAT also usually blocks inbound). Marked experimental.
* https against a public-CA hub, IPv6, battery drain, UI appearance, notification permission dialogs.
* Beszel features not provided (by design, never faked): containers, GPU, SMART, systemd, fans, package updates, network monitors.

## SLEEPY semantics you should expect (measured on the real hub)
The hub marks a system `down` ~5 s after a disconnect, so a sleepy phone shows `down` between windows and one sample per window (1-minute charts have gaps).
Status alerts can fire ~65 s after a close; disable the "Status" alert for the phone or accept the notifications.

## Release signing
APKs are no longer committed. Releases are signed by `.github/workflows/android.yml` (jobs `release`, `publish`) with the owner's key from repository
secrets (`docs/RELEASING.md`). The signing and packaging steps were dry-run locally with a test keystore (tag check, signing, `apksigner verify`
v2, versionCode 2 / versionName 0.2.0); the first real tag push is the actual test of the publish job. The old 0.1.0 APK used a throwaway sandbox key.
