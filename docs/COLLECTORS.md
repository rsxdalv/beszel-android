# Android collectors (chapter C)

Package `dev.beszel.agent.collect` (in `:app`). Entry point: `AndroidStatsProvider(context, CollectorConfig())`,
an implementation of `dev.beszel.core.StatsProvider`. It gathers readings only; mapping to Beszel's wire format is `:core`'s job.

```kotlin
val provider = AndroidStatsProvider(applicationContext)
val info = provider.deviceInfo()      // cached after first call
val snap = provider.sample()          // never throws, never blocks long
val why  = provider.diagnostics       // CollectorDiagnostics: per-metric source/available/estimated of the LAST sample()
why[Metric.CPU]!!.describe()          // "estimated from CPU frequency" | "/proc/stat" | "not available (...)"
```

Design rules: pull-based (no threads, no wakelocks, no receivers left registered); every source wrapped (`SecurityException`,
`IOException`, parse errors -> next source); an unreadable metric is `null`/empty in the snapshot, never a made-up number;
`sample()`/`deviceInfo()` are `@Synchronized`. Measured cost of a locked-down `sample()` under Robolectric: about 1 ms
(JVM, fixture files; real sysfs on a phone will be slower but is a few dozen tiny reads).

## What a normal app can read on modern Android (the blunt version)

Source of truth: AOSP `system/sepolicy` (`android14-release`): `private/app_neverallows.te`, `private/untrusted_app_all.te`,
`private/app.te`, `public/domain.te`, `private/genfs_contexts`. Facts below marked **(sepolicy)** were read from there; "device
dependent" means OEM/vendor labels can differ and this repo cannot verify it without hardware. **Nothing here has been run
on a physical device or emulator** (none available); all behaviour is verified against fixture trees in Robolectric.

| Resource | Stock app (targetSdk 34) | Why |
|---|---|---|
| `/proc/stat` | BLOCKED | `neverallow all_untrusted_apps proc_stat` (since Android 8) (sepolicy) |
| `/proc/loadavg`, `/proc/uptime`, `/proc/vmstat`, `/proc/version` | BLOCKED | same neverallow list (sepolicy) |
| `/proc/meminfo` | readable | `allow appdomain proc_meminfo:file r_file_perms` (sepolicy) |
| `/proc/cpuinfo` | readable | `allow domain proc_cpuinfo:file r_file_perms` (sepolicy); on arm64 it has no model string |
| `/proc/net/*` (`dev`, ...) | BLOCKED | `proc_net` is granted to every app domain EXCEPT `untrusted_app_all` (sepolicy); also Android 10 policy |
| `/proc/diskstats`, `/sys/block/*/stat` | BLOCKED (no grant) | no allow rule for apps (sepolicy); device dependent for `/sys/block` |
| `/sys/class/net/*/statistics` | BLOCKED | `neverallow all_untrusted_apps sysfs_net:file no_rw_file_perms` (sepolicy) |
| `/sys/class/thermal/*` | BLOCKED (platform grants nothing) | `sysfs_thermal` has no app allow rule; vendors label it (sepolicy), device dependent |
| `/sys/devices/system/cpu/**` (incl. `cpufreq/`) | readable | `r_dir_file(domain, sysfs_devices_system_cpu)` (sepolicy); `cpufreq` files live under it. Vendors may relabel: device dependent |
| `StatFs`, `ACTION_BATTERY_CHANGED`, `TrafficStats`, `SystemClock`, `Build` | allowed | public APIs |

Consequences you must plan for: **real CPU utilisation, load average, per-interface network counters, per-sensor temperatures
and disk I/O are not available to an ordinary app on Android 8+.** The collectors try each source anyway (cheap, and they
work on rooted devices, emulators, userdebug builds, some custom ROMs and old targetSdk), and say which one worked.

## Per-metric fallback chains

First source that yields a usable value wins; `MetricDiagnostic.tried` lists why earlier ones were skipped.

### 1. CPU % (`CpuCollector`) -> `cpuPercent`, `cpuPerCore`
1. `/proc/stat` jiffy deltas. busy = total - idle - iowait (steal counts as busy; guest not double counted). Real utilisation.
   Per-core by `cpuN` rows (offline/missing cores = 0). Counter going backwards: re-baseline, keep returning the last good value
   (or "unavailable" if none). Zero elapsed jiffies: keep baseline, reuse last value. Result clamped to 0..100.
2. **Estimate** from `/sys/devices/system/cpu/cpuN/cpufreq/{scaling_cur_freq|cpuinfo_cur_freq}` normalised by
   `cpuinfo_{min,max}_freq` (`scaling_max_freq` as a fallback for max): `(cur-min)/(max-min)`, or `cur/max` if min is unreadable.
   Overall = mean over cores with a readable frequency; cores without one (offline) read 0 and are excluded from the mean.
   Flagged `estimated = true`. It says how hard the governor is clocking, NOT how busy the CPU is: a core can be
   at max clock while 5% busy (and thermal capping makes it worse). Treat as a coarse activity hint. Needs no previous sample.
3. Nothing readable: `cpuPercent = 0.0` with `available = false` (the contract type is non-null `Double`; **consumers must check
   `diagnostics[Metric.CPU].available` before presenting 0.0 as a measurement**), `cpuPerCore = null`.

First-call semantics for source 1 (needs a delta): if `CollectorConfig.cpuWarmupWindowMs` > 0 (default 200) the very first
`sample()` takes a baseline, sleeps that window once and reads again, so even a freshly woken SLEEPY process gets a real value.
With 0 it reports unavailable ("warming up") on the first call. This is the only blocking sleep in the module and is irrelevant on
stock Android (source 1 is blocked there, source 2 needs no delta).

This app's own CPU use (`Process.getElapsedCpuTime`) is computed and exposed as `diagnostics.appCpuPercent` only; it is
deliberately NOT substituted for system CPU. `/proc/<pid>` of other processes is not accessible (hidepid + sepolicy).

### 2. Memory / swap (`MemoryCollector`)
1. `/proc/meminfo`: `used = MemTotal - MemAvailable` (clamped to 0..total; if `MemAvailable` is missing on a pre-3.14 kernel,
   `MemFree + Buffers + Cached`); buff/cache = `Buffers + Cached`; swap = `SwapTotal`, `SwapFree` (on Android this is zram).
   Rejects zero/negative/overflowing values.
2. `ActivityManager.MemoryInfo`: total and available only; buff/cache = 0, swap unavailable. (`totalMem` is not identical to
   `MemTotal`; it is what the framework reports.)
Swap diagnostic `available=false` when the device has no swap/zram.

### 3. Disk (`DiskCollector`)
`StatFs(Environment.getDataDirectory())` -> `disks[0] = "data" @ "/data"`, `used = total - free` (df semantics: reserved blocks
count as used). Extra entries `sdcard1..` for other external volumes (`getExternalFilesDirs`) only when their size differs from
`/data`; emulated shared storage is the same filesystem as `/data` on modern Android and is NOT listed again.
IO counters: `/proc/diskstats` (whole physical disks only: `sd*`, `mmcblk*`, `nvme*n*`, `vd*`; partitions/dm/loop/zram excluded)
then `/sys/block/<dev>/stat`; attached to `disks[0]` as monotonic cumulative bytes (sector = 512 B). Both blocked on stock
Android -> `readBytesTotal/writeBytesTotal = null`. The counters are device-wide, not per-partition.

### 4. Network (`NetworkCollector`)
1. `/proc/net/dev` per interface; 2. `/sys/class/net/<if>/statistics/{rx,tx}_bytes` (names from the directory listing, else
`NetworkInterface`); 3. `TrafficStats` device totals (`getTotalRx/TxBytes`) reported as one entry named `"total"`.
Set `CollectorConfig.splitMobileTraffic = true` to get `"mobile"` + `"non-mobile"` (= total - mobile) instead; they always sum to the total.
`TrafficStats.UNSUPPORTED (-1)` in either direction = unavailable. `lo` and all-zero interfaces are omitted.
**Counters are made monotonic**: any decrease (interface re-created, kernel counter reset, 32-bit wrap) is treated as "restarted from 0"
and the previous value is added to an offset, so `:core` never sees a negative delta (a wrap is bridged with an error < one wrap-gap, i.e. negligible).
On stock Android 14 you will get source 3: a single aggregate, no per-interface split.
`TrafficStats` also does not include everything a router would (e.g. some tethering on some builds) and resets at reboot, like all counters here.

### 5. Battery (`BatteryCollector`)
Sticky `ACTION_BATTERY_CHANGED` via `registerReceiver(null, filter)` (no permission, nothing stays registered).
`percent = round(level*100/scale)` clamped 0..100; status CHARGING/DISCHARGING/FULL map 1:1, `NOT_CHARGING -> IDLE`, anything else `UNKNOWN`
(`EMPTY` is never produced: Android has no such status); temperature = tenths of a degree C /10, rejected outside -40..150.
`null` when `EXTRA_PRESENT=false` or level/scale unusable.

### 6. Temperatures (`ThermalCollector`)
1. `/sys/class/thermal/thermal_zone*/{type,temp}` (max 64 zones, 60 ms time budget). Milli-degrees (|v| >= 1000) are /1000; |v| <= 150 is taken as whole degrees;
   the ambiguous 151..999 range, 0 (unpopulated), anything outside -40..150 C (e.g. the -274000 sentinel) is dropped, never guessed.
   Duplicate type names get `-<zoneIndex>`. 2. Battery temperature, added as `"battery"` (not added if a zone is already named `battery`).
   `PowerManager.currentThermalStatus` (API 29+) is **not** a temperature and is only exposed as `diagnostics.thermalStatus`
   (NONE..SHUTDOWN). `HardwarePropertiesManager.getDeviceTemperatures` is not used: it throws `SecurityException` for ordinary apps.
   Expect on stock Android: `{"battery": 3x.x}` only.

### 7. Uptime, load average, Wi-Fi RSSI
* Uptime = `SystemClock.elapsedRealtime()/1000`: **includes deep sleep** (time since boot), not awake time.
* Load average: `/proc/loadavg` only (blocked for apps) -> `null`. There is no legitimate alternative and none is faked.
* Wi-Fi RSSI -> `{"wlan0": dBm}` (WifiInfo has no interface name, so the conventional key is used). RSSI is not location-sensitive; SSID/BSSID
  are and are never read, so no location permission. Chain: active network's `NetworkCapabilities.transportInfo as WifiInfo`
  (API 29+; the non-deprecated route on 31+) -> `WifiManager.connectionInfo` (deprecated in API 31, still returns RSSI).
  Values outside -126..0 (e.g. -127 "invalid") and disabled Wi-Fi give an empty map. Not verified on a real Android 12+ device that
  the redacted-for-no-location `WifiInfo` still carries RSSI: this is based on the documented redaction list, which only covers SSID/BSSID/etc.

### 8. DeviceInfo (`DeviceInfoCollector`)
* hostname: `Settings.Global.DEVICE_NAME` else `Build.MODEL` else `"android"`, sanitised to `[A-Za-z0-9._-]`, runs of other chars -> `-`, max 63.
* osName `"Android <release> (API <sdk>)"`; kernel = `os.version`; arch from `Build.SUPPORTED_ABIS[0]` mapped to Go names (`arm64`, `arm`, `amd64`, `386`).
* cpuModel: `SOC_MANUFACTURER + SOC_MODEL` (API 31+, ignoring "unknown", not repeating the maker) -> `/proc/cpuinfo` `Hardware`/`model name`
  (digits-only `processor` lines ignored) -> `Build.HARDWARE`.
* threads: `/sys/devices/system/cpu/present` range count, else `availableProcessors()`; `cores = threads` (phone SoCs have no SMT).
* memoryTotal from the memory chain above (0 if unknown). deviceModel `"<Manufacturer> <Model>"` without duplicating the prefix.

## Manifest permissions required (add to AndroidManifest.xml; this chapter does not edit it)
```xml
<uses-permission android:name="android.permission.ACCESS_NETWORK_STATE"/>  <!-- ConnectivityManager: Wi-Fi RSSI via NetworkCapabilities -->
<uses-permission android:name="android.permission.ACCESS_WIFI_STATE"/>     <!-- WifiManager.getConnectionInfo / isWifiEnabled -->
```
Both are normal (install-time) permissions. Nothing else: no location, no `PACKAGE_USAGE_STATS`, no `READ_PHONE_STATE`, no `BATTERY_STATS`.
(The service/network chapters will additionally need `INTERNET`, foreground-service permissions, etc.; not this module's business.)
Without the two permissions the affected readings degrade to null (SecurityException is caught); nothing crashes.

## Android versions that matter
* API 26 (O): `/proc/stat`, `/proc/loadavg`, `/proc/uptime`, `/proc/vmstat` closed to apps.
* API 29 (Q): `/proc/net` closed for apps (policy), thermal status API appears (used for diagnostics only), `NetworkCapabilities.transportInfo`.
* API 30-31: `NetworkInterface.getNetworkInterfaces()` becomes unreliable for apps (netlink restrictions), hence the directory listing is used first;
  `WifiManager.getConnectionInfo` deprecated (still used as fallback); `Build.SOC_*` appear (API 31).
* API 34 (target): nothing new affects these collectors; `registerReceiver(null, filter)` for sticky broadcasts needs no export flag.

## Known limitations / open issues
* Everything about the real device behaviour is derived from AOSP sepolicy and documentation, not measured on hardware. Vendor
  ROMs can be looser (readable `/proc/stat` on some Chinese ROMs, readable thermal zones on some Samsung/Xiaomi builds) or stricter. The fallback
  chains are designed so the answer is "whatever this device allows", visible in `diagnostics`.
* The CPU number on a stock phone is a frequency proxy; it will not match what `top` shows. Do not alert on it as if it were load.
* `cpuPercent = 0.0` is overloaded (real 0% vs unavailable): check the diagnostic. A nullable `cpuPercent` would be cleaner but would change the shared contract.
* `/sys/devices/system/cpu` listing is itself device dependent; if unlistable, CPUs `0 until availableProcessors()` are probed.
* Thermal-zone reads on real sysfs can be slow (each read may take ms); a 60 ms budget caps the work per sample.
* Disk `used` includes ext4/f2fs reserved blocks (df semantics); Android's Settings app computes a different "used" from storage stats.

## Tests and Robolectric setup (reused by later chapters)

`app/build.gradle.kts`, delimited by `// --- collectors ... ---` comments:
* `testImplementation("org.robolectric:robolectric:4.16.1")` and `androidx.test:core:1.6.1` (`ApplicationProvider`).
* `testOptions.unitTests.isIncludeAndroidResources = true` (already there) plus `unitTests.all { ... }` setting
  `robolectric.dependency.repo.url=https://maven-central.storage-download.googleapis.com/maven2/` (+ `repo.id`) so Robolectric downloads its
  `android-all-instrumented` jar from the same Google mirror as the build (repo.maven.apache.org returns 429), and `maxHeapSize = "2g"`.
* Tests use `@RunWith(RobolectricTestRunner::class) @Config(sdk = [34])`. First run downloads `android-all-instrumented-14-robolectric-10818077-i7.jar` into
  `~/.m2/repository/org/robolectric/...` (cached afterwards; no network needed on later runs).
* Pure parsing/maths tests (`CpuCollectorTest`) are plain JUnit4 and need no Robolectric.

Test layout (`app/src/test/kotlin/dev/beszel/agent/collect/`): `TestSupport.kt` (FakeClock, `DenyingReader` = SELinux simulation by throwing
`SecurityException`/`IOException`/`FileNotFoundException` for paths under a prefix because the sandbox runs as root so chmod 000 would not deny,
`ExplodingReader`, fixture copier), fixtures in `app/src/test/resources/collect/{open,locked,empty}` (format of real Android devices:
Pixel-style meminfo, 8-core `/proc/stat`, big.LITTLE cpufreq, Qualcomm thermal zones in milli-degrees, `/proc/net/dev` with Android interface names).
`open` = everything readable (rooted/emulator), `locked` = what a stock Android 14 app sees (fixture files exist; the test denies them as SELinux would), `empty` = nothing.

Run: `export ANDROID_HOME=/home/user/refs/sdk; ./gradlew --no-daemon :app:testDebugUnitTest`
