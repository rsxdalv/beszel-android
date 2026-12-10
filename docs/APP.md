# The app layer (chapter D)

Package `dev.beszel.agent` in `:app`: settings, the ALWAYS_ON foreground service, the SLEEPY (WorkManager) scheduler/worker,
boot handling and the single-screen UI. It glues `:core` (protocol, `BeszelAgent`) to the Android collectors
(`AndroidStatsProvider`, see `COLLECTORS.md`). **Nothing here has run on a physical device or emulator** (none available):
everything is verified with Robolectric (SDK 34) against a fake hub and against a real Beszel v0.21.2 hub on localhost.
Section 9 lists exactly what that leaves unverified.

## 1. Architecture

```
MainActivity (ui/)  ---- AgentController ----+---- AgentService (service/)      ALWAYS_ON: foreground service owning BeszelAgent.start()
   settings form        reconcile():          |        NetworkWatcher -> agent.networkChanged(); wake/wifi lock only if enabled
   status card          mode+enabled -> things |
   diagnostics                                 +---- SleepyScheduler (sleepy/)  SLEEPY: WorkManager unique work
                                                        WindowWorker -> WindowRunner -> BeszelAgent.runWindow()
BootReceiver (boot/) --- onBootOrUpdate() ----+
SettingsStore (private prefs)   RunStateStore (last window, baseline, diagnostics text, service errors)   StatusBus (in-process live state)
AgentFactory: AgentSettings -> AgentConfig + StatsProvider (AndroidStatsProvider wrapped by NamedStatsProvider, token-safe AgentLogger)
```
* `AppGraph` (owned by `BeszelApp`) is a hand-written service locator; tests swap `statsProviderOverride`.
* **User intent** is `AgentSettings.enabled` (+ `mode`). `AgentController.reconcile()` is the only place that turns it into running
  things and is idempotent: ALWAYS_ON+enabled -> service started, SLEEPY work cancelled; SLEEPY+enabled -> service stopped, work
  scheduled; not enabled -> neither. UI, boot receiver and tests all go through it, so a mode switch always cancels the other mode.
* Everything the UI needs after a process death is persisted (`RunStateStore`); the in-process `StatusBus` only carries live data.

## 2. Settings and secrets
Stored in `SharedPreferences` `beszel_agent_settings` (app-private; `allowBackup=false`, `fullBackupContent=false`, and a
`dataExtractionRules` file excluding every domain from cloud backup and device transfer).

| Setting | Notes |
|---|---|
| hub URL | `http(s)://` or `ws(s)://`, checked with core's `AgentConfig.buildWebSocketUrl`. A base path is kept. A warning shows for non-https. An http URL with a public IP is refused unless the next setting is on; an http host name that resolves only to public addresses fails at connect time (core `LocalNetworkOnlyDns`). |
| allow unencrypted connection to a public hub | default **off**, shown only for http/ws URLs. Off = an unencrypted hub must be on a local network or VPN (loopback, RFC1918, 100.64/10, link-local, fc00::/7), so the token is never sent in the clear over the internet. Maps to `AgentConfig.allowCleartextToPublicHosts`. |
| token | non-empty, <= 64 chars, no whitespace. Password field in the UI (no personalized keyboard learning). |
| hub public key | `ssh-ed25519 AAAA...` from the hub's "Add system" dialog; validated with core's `HubPublicKey.parseAuthorizedKeys` (wrong type / bad base64 / malformed blob -> specific message). |
| mode | `ALWAYS_ON` / `SLEEPY` |
| SLEEPY interval | 5, 10 (chained, approximate), 15, 30, 60, 120, 360 min (section 4) |
| SLEEPY max window / linger | 10..300 s (default 90) / 0..30 s (default 3) |
| keep CPU awake | default off; partial wake lock + WifiLock while ALWAYS_ON runs |
| experimental SSH listener + port | ALWAYS_ON only, port 1024..65535 (default 45876), labelled experimental/unverified |
| SSH: accept connections from any network | default **off**: the listener only answers peers on a local network or VPN and never a connection that arrived over mobile data (`AndroidPeerFilter`, section 3). On = any peer, including the internet. |
| start on boot | see section 3/4 |
| extra hub headers | `Name: value` per line/comma (core's `HUB_HEADERS` parser; the value is treated as a secret): masked like the token with a reveal toggle, no personalized keyboard learning |
| device name | optional override of the name the hub shows: it replaces `DeviceInfo.hostname` (`NamedStatsProvider`) and is sent as `systemName`; `[A-Za-z0-9._-]{1,63}` |

Validation errors are per field and **never echo the token or header values**. The Save button validates; invalid input is not persisted.

**Identity.** `fingerprintSeed` = `android-id:<ANDROID_ID>:<package>` (falls back to a random UUID on the broken-emulator id or when
unavailable), created once and stored. `dataDir` = `filesDir/beszel` (core keeps `fingerprint` and the SSH host key there). The hub binds a
token to the fingerprint on the first connect and refuses a different one afterwards, so keep the seed stable. ANDROID_ID survives "clear
data" and reinstall with the same signing key, so the hub keeps recognising the phone; with a different signing key (debug vs release
build) the id differs and the hub will reject the token until you delete the system's fingerprint record (re-add the system).

**Token handling.** Plain text in app-private prefs. No Keystore: the agent must read the token unattended at boot, so a
Keystore key could not require user presence, which leaves root/physical access as the only attacker the encryption would have to stop,
and AndroidKeyStore cannot be unit-tested in Robolectric. The token is never logged (`AndroidAgentLogger` redacts the token and header
values from every message and exception text and prints no stack trace below ERROR), never in a notification, never in diagnostics, and
never in an error message (tests assert each). The settings screen sets `FLAG_SECURE`, so the form (and a revealed secret) never shows up
in screenshots, screen recordings or the recents thumbnail; the trade-off is that the user cannot screenshot the screen either.

## 3. ALWAYS_ON (exact semantics)
`AgentService` (foreground, type `specialUse`) owns one `BeszelAgent` in `start()` mode: one WebSocket to the hub, reconnect forever with
core's backoff (1 s .. 60 s, auth failures >= 30 s).
* **Start**: UI switch / boot receiver -> `ContextCompat.startForegroundService`. `onStartCommand` calls `startForeground` first
  (Android allows ~5-10 s), then validates the settings and starts the agent. Invalid settings: service stops itself, `enabled=false`, the
  reason is recorded and shown in the status card. A second START intent restarts the agent with the latest settings.
* **Notification** (channel `agent_status`, IMPORTANCE_LOW, ongoing, no sound): "Connected to hub - last data served 12:03:44" /
  "Connecting..." / "Disconnected, retrying in 12 s", last error as expanded text, **Stop** action. Tap opens the app.
  Updated only when the text changes (the core listener fires often).
* **Stop** (notification action or UI switch): `enabled=false`, agent stopped (socket closed gracefully, threads joined), network callback
  unregistered, wake/wifi lock released, notification removed. `onDestroy` does the same cleanup, so a system-initiated end leaks nothing.
* **Network changes**: `NetworkWatcher` (default-network callback) -> `agent.networkChanged()` (drop the probably dead socket, reconnect
  at once). The initial callback Android delivers right after registration is ignored when we were online (otherwise every start kills its
  own first connection).
* **Wake lock / WifiLock**: only if "keep CPU awake" is on. Android ignores wake locks while the device is in Doze unless the app is exempt
  from battery optimisation, so on a stock phone this option mostly helps on charger/screen-off-but-not-yet-dozed. Costs battery.
* **Notification permission (Android 13+)**: requested when starting ALWAYS_ON. If denied (or later revoked) the service **still runs**
  (the foreground state, not the notification, keeps it alive); the UI says the notification is hidden and offers a button.
* **Process death / restart**: `START_STICKY`. After a kill Android re-creates the service with a null intent; it resumes only if `enabled` is
  still set (nothing but the persisted settings is needed; tested with a fresh `AppGraph`). **Android 12+ caveat:** that restart is a *background
  start of a foreground service*, which Android may refuse (`ForegroundServiceStartNotAllowedException`). The service catches it, records
  "Android refused to start the foreground service..." (status card shows it) and does not crash. Exemptions that make it work: app has a
  visible activity, battery usage set to *Unrestricted/Not optimized* (the "Battery optimization" button), boot/app-update broadcasts, a user
  action on a notification/widget. Without one of them a killed always-on agent stays down until the user opens the app.
* **Boot**: `BootReceiver` handles `BOOT_COMPLETED` (not `LOCKED_BOOT_COMPLETED`: prefs are credential-encrypted) and
  `MY_PACKAGE_REPLACED`. After a reboot the service starts only if *enabled* and *start on boot*; after an app update it is restored whenever it was enabled
  (the update killed it, the user did not). Both broadcasts are exempt from the Android 12 background-FGS rule; with target 34 `specialUse`
  is not one of the types Android 15 forbids from boot receivers.
* **Foreground service type**: Android 14 requires a declared type; there is no type for a monitoring agent, so `specialUse` with
  `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` explaining it (manifest) plus `FOREGROUND_SERVICE_SPECIAL_USE`. `specialUse` apps cannot go on Google Play without review.
* **Experimental SSH listener**: `SshServerConfig(port, peerFilter)` passed to core; lives and dies with the service; status shown in the status card.
  Verified against a JVM, not on Android; carrier NAT usually makes a phone unreachable. WebSocket is the supported transport.
  The socket binds every interface, so who gets an answer is decided per connection before any SSH byte: by default `AndroidPeerFilter`
  accepts a peer only if its address is local (core's `PeerFilter.LOCAL_NETWORKS`: loopback, RFC 1918, 100.64/10, link-local, fc00::/7)
  **and** the connection did not arrive on a cellular network (the local address belongs to a network with `TRANSPORT_CELLULAR` and no
  `TRANSPORT_VPN`). The cellular check exists because carrier-grade NAT puts other subscribers in 100.64/10 or 10/8. A VPN over mobile data
  (Tailscale, WireGuard) is accepted; interfaces Android does not report as a network (hotspot, USB tethering) count as local links.
  The "any network" setting switches to `PeerFilter.ANY`. Refused peers are counted, and the status card shows the count and the last address.

## 4. SLEEPY (exact semantics)
**Between windows nothing of this app is resident**: no service, no foreground notification, no wake lock, no network callback, no thread
(tests assert no `beszel-*` threads remain after a window). WorkManager (JobScheduler) wakes the process, `WindowWorker` runs
`BeszelAgent.runWindow(max, linger, minDataRequests = 1)` (connect -> verify the hub -> serve its requests -> disconnect), persists the result, and the process may die.

* **What the hub does** (measured, see CORE_API.md): it sends the first `GetData` right after verification; side requests follow within ms; the
  next scheduled one comes 30-57 s later. So a window with `minDataRequests = 1` lasts ~2-3 s + linger. The UI help text says: the hub
  marks the phone **down about 5 s after every window**, and each window yields **one sample**, so 1-minute charts have gaps.
  Hub status alerts will fire per the user's alert rules; this is hub behaviour that the agent cannot change.
* **Persisted per window** (`RunStateStore`): time, end reason (`SERVED | TIMEOUT | CONNECT_FAILED | AUTH_FAILED | CONNECTION_LOST | CANCELLED`
  plus `CONFIG_INVALID`, `INTERRUPTED`), data/total requests served, duration, error text (token-free), trigger (`PERIODIC | CHAIN | WAKE_NOW`);
  the **rate baseline** (`rateBaseline().serialize()`, restored with `seedBaseline` if younger than max(1 h, 3x interval)); the diagnostics text.
  Core only borrows a persisted baseline when it spans >= 30 s (half the hub's 60 s cache interval, the Go agent's guard), so network/disk
  *rates* appear from the second window on, with the average over the gap. Verified against the real hub (window 2 stored `b:[15580,31161]`).
* **Intervals >= 15 min** (15, 30, 60, 120, 360): one unique `PeriodicWorkRequest` (`beszel-sleepy-periodic`), constraint `NetworkType.CONNECTED`.
  WorkManager's minimum is 15 min; periodic work is *flexible*, not exact, and Doze / App Standby buckets can delay a window by many minutes
  (hours in the "rare" bucket). The first window runs as soon as the network constraint holds. Changing the interval uses
  `ExistingPeriodicWorkPolicy.UPDATE`.
* **Intervals < 15 min** (5 and 10): offered, but honestly *approximate*. WorkManager rejects periodic work below 15 min, so windows are
  **chained one-time requests**: each finished window enqueues the next with `initialDelay = interval - elapsed` (two alternating unique
  names so a worker can enqueue its successor without cancelling itself; the chain continues even when a window fails). A 15-minute
  **watchdog** periodic work recreates the chain if it was lost (process killed between windows, work cancelled by the system). Under Doze
  the jobs are batched into maintenance windows, so the interval is a lower bound, not a promise; and 5-minute wake-ups cost battery. For
  honest 1-minute data use ALWAYS_ON. (Exact alarms were not used: they need `SCHEDULE_EXACT_ALARM`/USE_EXACT_ALARM, defeat the point of "sleepy", and still do not give network in Doze.)
* **Why plain WorkManager and not expedited/foreground work for scheduled windows**: expedited work cannot be periodic, and on Android < 12
  an expedited request must provide a foreground notification (`getForegroundInfo`) - exactly what SLEEPY promises not to show.
  A window is a few seconds, far below JobScheduler's execution limit, and JobScheduler holds a CPU wake lock for the job, so none is needed.
* **Wake now**: a unique one-time request, *no network constraint* (offline it fails visibly with `CONNECT_FAILED` instead of waiting
  silently), expedited with `RUN_AS_NON_EXPEDITED_WORK_REQUEST` on Android 12+ only (the user has the app open, so a normal job also starts
  promptly on older versions). Works whether or not scheduling is enabled; refused in ALWAYS_ON (two agents with one token would fight).
* **One window at a time per process** (semaphore): the second one is skipped. A stopped worker (constraint lost, user disabled) aborts the
  window via `agent.stop()` and records `INTERRUPTED`.
* **Reboot**: JobScheduler jobs created by WorkManager are persisted and WorkManager reschedules itself (`RECEIVE_BOOT_COMPLETED` is in the
  manifest). `BootReceiver` additionally calls `ensureScheduled` (KEEP policies: a healthy schedule keeps its work ids; a missing one is recreated).
  "Start on boot" has no effect in SLEEPY (the schedule survives reboots anyway). A true reboot cannot be simulated in Robolectric, see section 9.
* **Stale work**: if the mode was switched or scheduling disabled, any leftover work item does nothing (the scheduler also cancels them).

## 5. Permissions (all justified; the test `manifestRequestsExactlyTheJustifiedPermissions` fails on any addition)
| Permission | Why |
|---|---|
| `INTERNET` | WebSocket to the hub; SSH listener |
| `ACCESS_NETWORK_STATE` | default-network callback (reconnect on change), Wi-Fi RSSI collector |
| `ACCESS_WIFI_STATE` | `WifiManager` RSSI fallback; WifiLock of "keep CPU awake" |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_SPECIAL_USE` | ALWAYS_ON service (Android 9+/14+) |
| `POST_NOTIFICATIONS` | Android 13+: the persistent status notification (service runs without it) |
| `RECEIVE_BOOT_COMPLETED` | start on boot; WorkManager job restoration |
| `WAKE_LOCK` | optional wake lock / WifiLock (WorkManager needs it too) |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | the "Battery optimization" button opens the system's direct exemption dialog. **Sideload only**: Google Play restricts this permission (lint `BatteryLife` is suppressed with that comment); a Play build should drop it and use `ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS`. The button falls back to that list if the dialog is unavailable. |

Network security config permits cleartext (Beszel hubs are commonly `http://192.168.x.x:8090`); the UI warns for non-https URLs, and core
only sends cleartext to local/VPN addresses unless the user explicitly allows a public one (section 2). TLS uses the
system trust store (core's `caCertificatesPem` for private CAs is not exposed in the UI; user-installed CAs are not trusted by Android apps targeting 24+).

## 6. UI
One screen (AppCompat + Material 3 DayNight, XML): **Status card** (state, requests served, last data served, connected since, last error,
SSH state; SLEEPY: schedule, *next window* (WorkManager's `nextScheduleTimeMillis` for periodic, the stored estimate for chained work), last window
result, "Window running..."), **Mode** radio (switching while enabled re-applies under the new mode), the **run switch** ("Run the always-on agent" /
"Schedule sleepy windows"; follows `enabled`, e.g. after Stop in the notification), the **hub form**, mode-specific options (Wake now only in SLEEPY),
start on boot, Save, **Android & battery** (notification state + button, battery-optimisation state + button), **Diagnostics** (per metric the source in use, e.g.
"CPU: estimated from CPU frequency - Android blocks /proc/stat for apps since 8.0"; live values after a sample, else the text saved by the last window; Refresh takes one sample).
App name "Beszel Agent", adaptive vector launcher icon (+ monochrome layer), light/dark follow the system.

## 7. Using it with a hub
1. In the hub: **Add system** (any name; host/port are only used for SSH mode). Copy the **public key** line and the **token** (a universal token from the
   same dialog also works: the system is created on first connect, named after the device name).
2. In the app: hub URL (what the phone can reach: LAN address, VPN, or the public https URL; `https://hub.example.com` for a reverse proxy; a base path is kept),
   token, key. Optional device name. **Save**, pick a mode, flip the switch.
3. ALWAYS_ON: status card goes `Connecting -> Connected to hub`; the hub shows the system `up` within seconds, details (hostname, "Android 14 (API 34)", SoC, memory) arrive with the first response.
4. SLEEPY: choose an interval, flip the switch (first window runs immediately), or press **Wake now**. The card shows the last window result; the hub shows `up` for the few seconds of the window and `down` afterwards.
5. "Unauthorized"/`AUTH_FAILED`: wrong token, wrong hub key, or a fingerprint conflict (the token is already bound to another install).
Cloudflare Access and similar: put `CF-Access-Client-Id: ...` / `CF-Access-Client-Secret: ...` into the extra headers.

## 8. Battery, Doze, vendors
* ALWAYS_ON on a phone: set battery usage to **Unrestricted** (button) - otherwise Doze/App Standby may cut the network for the foreground service's app on some
  OEM builds and kill it under memory pressure; vendor skins (Xiaomi, Huawei, Oppo, Samsung "sleeping apps") need their own "auto-start / don't optimise" toggles (dontkillmyapp.com).
  A foreground service keeps the process alive, but whether the network stays usable during deep Doze (and on a given OEM's "background restriction") is not something this repo could
  measure; the core's WebSocket ping (30 s) detects dead sockets and `networkChanged()` reconnects when connectivity returns.
* SLEEPY is the battery-friendly choice (a few seconds of radio per window) but is by nature subject to Doze: with the screen off and the phone idle, windows are
  batched into maintenance windows (minutes to hours apart, growing). Exempting the app from battery optimisation reduces, but does not remove, the delay. Set 30-60 min or more if the hub's "down" flapping alerts annoy you.
* Do not enable "keep CPU awake" unless the hub must see samples while the screen is off on a charger.

## 9. Tests and what is NOT verified
`./gradlew :app:testDebugUnitTest` (Robolectric SDK 34, fake hub = MockWebServer + real core): 89 app tests (87 hermetic + 2 real-hub), plus chapter C's 90.
Hermetic: settings validation/persistence/secret redaction; service lifecycle (foreground type and notification, connect, Stop action, wake/wifi lock and network callback
released, no leaked threads, null-intent restart honoured only when enabled, notification permission denied, invalid config, foreground start refused, network change, restart on second START,
SSH listener lifecycle); scheduler (periodic enqueue/cancel/interval change, <15 min chain + watchdog, mode switches, boot re-schedule, Wake now); worker against the fake hub (window, persisted result/baseline,
CONFIG_INVALID/CONNECT_FAILED/AUTH_FAILED, chain successor with the remaining delay, stale work, cancel -> INTERRUPTED, one window at a time); boot receiver; manifest; MainActivity (validation errors,
mode toggle, enable/disable, permission prompt, Wake now, status text, diagnostics, battery intent).
**Real hub** (`RealHubE2ETest`, JUnit4 `Assume` on `BESZEL_HUB_URL`; creates and deletes its own systems):
```
beszel-hub serve --http 127.0.0.1:18091 --dir /tmp/hubdata     # + create the admin user (tools/hub.sh does this on 8090)
BESZEL_HUB_URL=http://127.0.0.1:18091 ./gradlew --no-daemon :app:testDebugUnitTest --tests '*RealHubE2ETest'
```
`BESZEL_HUB_ADMIN_EMAIL/_PASSWORD` default to the harness's throwaway `test@example.com` / `beszel-test-pass-123`. The variable is a Gradle test input, so changing it re-runs the tests.

**Not verified without a device** (derived from documentation/AOSP, not measured):
1. Real Doze/App Standby behaviour, JobScheduler timing, OEM task killers; whether WorkManager's persisted jobs really survive a reboot on a given ROM.
2. Android 12+ `ForegroundServiceStartNotAllowedException` behaviour (simulated via the shadow only), sticky restart policy, boot-receiver FGS exemption on real OS builds, Android 14 `specialUse` enforcement.
3. The notification's look, channel behaviour, the permission dialog, the battery-exemption dialog, all layouts/dark mode on real screens (only inflated and exercised under Robolectric).
4. Real collector values (Robolectric reads the host's `/proc`): what a phone's sysfs/proc really allows is per COLLECTORS.md.
5. WifiLock mode semantics, wake lock effectiveness, `NetworkCallback` timing on real connectivity changes, IPv6, captive portals, VPN switching.
6. The SSH listener on Android, including whether `AndroidPeerFilter` sees the same local address `ConnectivityManager` reports on real
   devices (dual-stack sockets, VPN apps, hotspot); private-CA https hubs; battery drain numbers.
7. Adaptive icon rendering (vector drawables compile and lint cleanly).
