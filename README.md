# Beszel Android Agent

An Android app that makes a phone show up as a monitored system in a [Beszel](https://beszel.dev) hub
(protocol of Beszel v0.21.2; hub >= 0.19). Two run modes:

| Mode | What runs | Hub sees |
|---|---|---|
| **Always on** | Foreground service, persistent WebSocket to the hub, auto-reconnect with backoff, restarts on boot. Optional experimental SSH listener (hub dials the phone). | System `up` continuously, a sample every ~60 s |
| **Sleepy (lazy)** | Nothing resident. WorkManager wakes the app every N minutes (15 min and up are real periodic work), it connects, serves the hub's requests (~2-6 s), disconnects. | `up` during the window, `down` ~5 s after it, one sample per window |

## Install and configure
1. Install `beszel-agent-0.1.0.apk` (sideload; allow unknown sources). It is signed with a throwaway self-signed key
   generated in the build environment, so updates only install over builds signed with that same key; re-sign with
   your own key for long-term use.
2. In the hub: **Add system -> copy the public key and token** (the WebSocket/"universal token" flow).
3. In the app: hub URL, token, hub public key (`ssh-ed25519 ...`), choose a mode, switch it on. Allow notifications
   (Always-on shows one), and consider battery setting "Unrestricted" for reliable always-on.

## Repo layout
`core/` protocol library (pure Kotlin/JVM) | `app/` Android app | `tools/` real-hub test harness (builds the real Beszel hub + agent from source) | `docs/` see below.
Docs: `PROTOCOL.md` wire spec, `CORE_API.md`, `COLLECTORS.md`, `APP.md`, `HARNESS.md`, `VERIFICATION.md` (what was tested and what was NOT).

## Build
```
export ANDROID_HOME=<sdk with platforms;android-35, build-tools;34.0.0>
./gradlew :app:assembleRelease      # signs with keystore/keystore.properties if present (git-ignored)
./gradlew :core:test :app:testDebugUnitTest
```

## CI
`.github/workflows/android.yml` runs the hermetic test suite, the Android API-26 check, lint and builds a debug APK on every push/PR (artifact: `beszel-agent-debug-apk`).
On `main` and `v*` tags it also builds a **signed** release APK if you add these repository secrets: `KEYSTORE_BASE64` (`base64 -w0 release.jks`), `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`.
The real-hub tests (`BESZEL_HUB_URL`) are not run in CI.

## Beszel Droid hub
In Sleepy mode the app sends `X-Beszel-Checkin: <seconds>`. A stock Beszel hub ignores it (and shows the phone down between
windows); the "Beszel Droid" hub fork shows it as sleeping. See `hub-fork/`.
