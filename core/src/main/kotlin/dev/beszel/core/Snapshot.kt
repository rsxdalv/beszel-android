package dev.beszel.core

/*
 * Platform-neutral view of "what the device looks like right now".
 *
 * CONTRACT between :app (Android collectors, which FILL these in) and :core
 * (protocol layer, which MAPS them into Beszel's wire format `CombinedData`).
 * The collectors know nothing about CBOR or key numbers; the protocol layer
 * knows nothing about android.*. Add fields only additively (with defaults).
 *
 * Units: bytes for sizes, percent 0.0..100.0 for percentages, Celsius for
 * temperatures, cumulative counters (since boot) for byte counters. Rates
 * (bytes/s) are derived by :core from successive snapshots.
 */

/** Facts that do not change while the process lives. */
data class DeviceInfo(
    val hostname: String,            // shown as the system's name in the hub; e.g. "Pixel-7"
    val osName: String,              // e.g. "Android 14 (API 34)"
    val kernel: String,              // e.g. "5.10.177-android13-4-..." (os.version); "" if unknown
    val arch: String,                // e.g. "arm64"
    val cpuModel: String,            // e.g. "Google Tensor G2" / "Qualcomm SM8550"; best effort
    val cores: Int,                  // physical-ish cores; use `threads` if unknown
    val threads: Int,                // logical CPUs
    val memoryTotalBytes: Long,
    val deviceModel: String = "",    // e.g. "Google Pixel 7"
)

enum class BatteryState { UNKNOWN, EMPTY, FULL, CHARGING, DISCHARGING, IDLE }

data class BatteryReading(
    val percent: Int,                // 0..100
    val state: BatteryState,
    val temperatureC: Double? = null,
)

data class DiskUsage(
    val name: String,                // e.g. "data"
    val mountPoint: String,          // e.g. "/data"
    val totalBytes: Long,
    val usedBytes: Long,
    val readBytesTotal: Long? = null,   // cumulative, if obtainable
    val writeBytesTotal: Long? = null,
)

data class NetIfaceCounters(
    val name: String,                // "wlan0", "rmnet_data0", or "total" if only aggregates are available
    val rxBytesTotal: Long,
    val txBytesTotal: Long,
)

/** One reading. Anything the device will not tell us is null / empty — never fabricate. */
data class DeviceSnapshot(
    val timestampMs: Long,
    val uptimeSeconds: Long,
    /** Overall CPU busy 0..100. Source/accuracy is the collector's business (see app docs). */
    val cpuPercent: Double,
    val cpuPerCore: List<Int>? = null,        // busy % per logical CPU
    val loadAvg: List<Double>? = null,        // exactly 3 values, or null
    val memTotalBytes: Long,
    val memUsedBytes: Long,                   // total - available
    val memBuffCacheBytes: Long = 0,
    val swapTotalBytes: Long = 0,
    val swapUsedBytes: Long = 0,
    val disks: List<DiskUsage> = emptyList(), // disks[0] is the "root" filesystem (internal data storage)
    val network: List<NetIfaceCounters> = emptyList(),
    val temperaturesC: Map<String, Double> = emptyMap(),  // sensor name -> °C (thermal zones, battery, ...)
    val battery: BatteryReading? = null,
    val wifiRssiDbm: Map<String, Int> = emptyMap(),       // iface -> dBm
)

/**
 * Implemented in :app by the Android collectors, and by fakes in tests.
 * Both calls may block briefly. `sample()` is never invoked concurrently.
 */
interface StatsProvider {
    fun deviceInfo(): DeviceInfo
    fun sample(): DeviceSnapshot
}
