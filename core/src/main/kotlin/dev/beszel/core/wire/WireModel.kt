package dev.beszel.core.wire

import dev.beszel.core.cbor.CborWriter

/*
 * Wire model of Beszel v0.21.2 `system.CombinedData` (internal/entities/system/system.go) — only the parts a phone can
 * fill. Every class has an `encode` that reproduces the Go struct tags:
 *   `cbor:"N,keyasint"`              -> emitted whenever the Kotlin value is non-null (Go: always emitted)
 *   `...,omitempty` / `omitzero`    -> emitted only when non-zero / non-empty
 * Nullable parameters model "Go always emits this, but the phone cannot supply it": the key is left out instead
 * (the hub decodes a missing key as the zero value, which is what Go would have sent anyway, but we never invent data).
 * Units follow the hub: *_GB fields are GiB rounded to 2 decimals (deprecated but still sent, like the real agent, so
 * hubs < 0.21.1 keep working); byte tuples are plain bytes; rates are bytes/second.
 */

/** [percent, state]; Go `Battery [2]uint8`, encoded by fxamacker as a 2-byte CBOR byte string. */
data class WireBattery(val percent: Int, val state: Int) {
    fun isZero() = percent == 0 && state == 0
}

/** `FsStats` for extra filesystems (Stats.ExtraFs values). */
data class WireFsStats(
    val diskTotalGb: Double,      // 0
    val diskUsedGb: Double,       // 1
    val totalRead: Long = 0,      // 9  cumulative bytes, omitzero
    val totalWrite: Long = 0,     // 10
    val readBytesPerSec: Long = 0,  // 6 omitempty
    val writeBytesPerSec: Long = 0, // 7 omitempty
)

data class WireStats(
    val cpu: Double? = null,                 // 0
    val memGb: Double? = null,               // 2  (deprecated GiB)
    val memUsedGb: Double? = null,           // 3
    val memPct: Double? = null,              // 4
    val memBuffCacheGb: Double? = null,      // 5
    val swapGb: Double = 0.0,                // 7  omitempty
    val swapUsedGb: Double = 0.0,            // 8  omitempty
    val diskTotalGb: Double? = null,         // 9
    val diskUsedGb: Double? = null,          // 10
    val diskPct: Double? = null,             // 11
    val temperatures: Map<String, Double> = emptyMap(),        // 20 omitempty
    val extraFs: Map<String, WireFsStats> = emptyMap(),        // 21 omitempty
    val bandwidth: Pair<Long, Long> = 0L to 0L,                // 26 [sent, recv] bytes/s, omitzero
    val loadAvg: DoubleArray? = null,                          // 28 [3]float64 (always emitted by Go)
    val battery: WireBattery = WireBattery(0, 0),              // 29 omitzero
    val networkInterfaces: Map<String, LongArray> = emptyMap(),// 31 [up/s, down/s, total up, total down]
    val diskIo: Pair<Long, Long> = 0L to 0L,                   // 32 [read/s, write/s] omitzero
    val cpuCoresUsage: ByteArray = ByteArray(0),               // 34 omitempty (byte string, one byte per core)
    val diskIoTotal: Pair<Long, Long> = 0L to 0L,              // 38 [read, write] cumulative omitzero
    val wifi: Map<String, Int> = emptyMap(),                   // 40 omitempty, dBm (int8)
    val memBytes: LongArray = LongArray(4),                    // 41 [total, used, buffcache, zfsArc] omitzero
    val swapBytes: LongArray = LongArray(2),                   // 42 [total, used] omitzero
)

data class WireWifi(val ssid: String = "", val signalDbm: Double? = null)

data class WireInfo(
    val threads: Int = 0,                    // 3  omitempty
    val uptime: Long? = null,                // 5
    val cpu: Double? = null,                 // 6
    val memPct: Double? = null,              // 7
    val diskPct: Double? = null,             // 8
    val agentVersion: String,                // 10
    val dashboardTemp: Double = 0.0,         // 13 omitempty
    val bandwidthBytes: Long? = null,        // 18
    val loadAvg: DoubleArray? = null,        // 19
    val connectionType: Int = 0,             // 20 omitempty (1 = SSH, 2 = WebSocket)
    val extraFsPct: Map<String, Double> = emptyMap(), // 21 omitempty
    val battery: WireBattery = WireBattery(0, 0),     // 23 omitzero
    val wifi: Map<String, WireWifi> = emptyMap(),     // 26 omitempty
)

data class WireDetails(
    val hostname: String,        // 0
    val kernel: String,          // 1 omitempty
    val cores: Int,              // 2
    val threads: Int,            // 3
    val cpuModel: String,        // 4
    val os: Int = 0,             // 5 (0 = Linux; Android is Linux)
    val osName: String,          // 6
    val arch: String,            // 7
    val memoryTotal: Long,       // 9
)

data class WireCombinedData(
    val stats: WireStats,
    val info: WireInfo,
    val details: WireDetails? = null,
)

object ConnectionType {
    const val NONE = 0
    const val SSH = 1
    const val WEBSOCKET = 2
}

// -------------------------------------------------------------------------------------------------------------------

/** Collects `key -> value-writer` pairs; written sorted by key (deterministic output). */
internal class MapBuilder {
    private val keys = ArrayList<Int>()
    private val values = ArrayList<CborWriter.() -> Unit>()
    fun put(key: Int, value: CborWriter.() -> Unit) { keys.add(key); values.add(value) }
    fun write(w: CborWriter) {
        val order = keys.indices.sortedBy { keys[it] }
        w.mapHeader(order.size)
        for (i in order) { w.uint(keys[i].toLong()); values[i](w) }
    }
}

internal inline fun CborWriter.buildMap(body: MapBuilder.() -> Unit): CborWriter {
    val b = MapBuilder(); b.body(); b.write(this); return this
}

private fun CborWriter.longTuple(vararg v: Long) { arrayHeader(v.size); v.forEach { uint(it) } }
private fun CborWriter.doubleTuple(v: DoubleArray) { arrayHeader(v.size); v.forEach { finiteDouble(it) } }

/** Go `utils.TwoDecimals` = `math.Round(v*100)/100` (half away from zero, unlike Java's Math.round). */
fun round2(v: Double): Double = if (!v.isFinite()) 0.0 else if (v < 0) -Math.floor(-v * 100.0 + 0.5) / 100.0 else Math.floor(v * 100.0 + 0.5) / 100.0

private fun CborWriter.battery(b: WireBattery) = bytes(byteArrayOf(b.percent.coerceIn(0, 255).toByte(), b.state.coerceIn(0, 255).toByte()))

fun WireStats.encode(w: CborWriter) = w.buildMap {
    cpu?.let { put(0) { finiteDouble(it) } }
    memGb?.let { put(2) { finiteDouble(it) } }
    memUsedGb?.let { put(3) { finiteDouble(it) } }
    memPct?.let { put(4) { finiteDouble(it) } }
    memBuffCacheGb?.let { put(5) { finiteDouble(it) } }
    if (swapGb != 0.0) put(7) { finiteDouble(swapGb) }
    if (swapUsedGb != 0.0) put(8) { finiteDouble(swapUsedGb) }
    diskTotalGb?.let { put(9) { finiteDouble(it) } }
    diskUsedGb?.let { put(10) { finiteDouble(it) } }
    diskPct?.let { put(11) { finiteDouble(it) } }
    if (temperatures.isNotEmpty()) put(20) {
        mapHeader(temperatures.size)
        temperatures.entries.sortedBy { it.key }.forEach { (k, v) -> text(k); finiteDouble(v) }
    }
    if (extraFs.isNotEmpty()) put(21) {
        mapHeader(extraFs.size)
        extraFs.entries.sortedBy { it.key }.forEach { (k, v) -> text(k); v.encode(this) }
    }
    if (bandwidth.first != 0L || bandwidth.second != 0L) put(26) { longTuple(bandwidth.first, bandwidth.second) }
    loadAvg?.let { put(28) { doubleTuple(it) } }
    if (!battery.isZero()) put(29) { battery(battery) }
    if (networkInterfaces.isNotEmpty()) put(31) {
        mapHeader(networkInterfaces.size)
        networkInterfaces.entries.sortedBy { it.key }.forEach { (k, v) -> text(k); longTuple(*v) }
    }
    if (diskIo.first != 0L || diskIo.second != 0L) put(32) { longTuple(diskIo.first, diskIo.second) }
    if (cpuCoresUsage.isNotEmpty()) put(34) { bytes(cpuCoresUsage) }
    if (diskIoTotal.first != 0L || diskIoTotal.second != 0L) put(38) { longTuple(diskIoTotal.first, diskIoTotal.second) }
    if (wifi.isNotEmpty()) put(40) {
        mapHeader(wifi.size)
        wifi.entries.sortedBy { it.key }.forEach { (k, v) -> text(k); int(v.toLong()) }
    }
    if (memBytes.any { it != 0L }) put(41) { longTuple(*memBytes) }
    if (swapBytes.any { it != 0L }) put(42) { longTuple(*swapBytes) }
}

fun WireFsStats.encode(w: CborWriter) = w.buildMap {
    put(0) { finiteDouble(diskTotalGb) }
    put(1) { finiteDouble(diskUsedGb) }
    if (readBytesPerSec != 0L) put(6) { uint(readBytesPerSec) }
    if (writeBytesPerSec != 0L) put(7) { uint(writeBytesPerSec) }
    if (totalRead != 0L) put(9) { uint(totalRead) }
    if (totalWrite != 0L) put(10) { uint(totalWrite) }
}

fun WireInfo.encode(w: CborWriter) = w.buildMap {
    if (threads != 0) put(3) { uint(threads.toLong()) }
    uptime?.let { put(5) { uint(it) } }
    cpu?.let { put(6) { finiteDouble(it) } }
    memPct?.let { put(7) { finiteDouble(it) } }
    diskPct?.let { put(8) { finiteDouble(it) } }
    put(10) { text(agentVersion) }
    if (dashboardTemp != 0.0) put(13) { finiteDouble(dashboardTemp) }
    bandwidthBytes?.let { put(18) { uint(it) } }
    loadAvg?.let { put(19) { doubleTuple(it) } }
    if (connectionType != 0) put(20) { uint(connectionType.toLong()) }
    if (extraFsPct.isNotEmpty()) put(21) {
        mapHeader(extraFsPct.size)
        extraFsPct.entries.sortedBy { it.key }.forEach { (k, v) -> text(k); finiteDouble(v) }
    }
    if (!battery.isZero()) put(23) { battery(battery) }
    if (wifi.isNotEmpty()) put(26) {
        mapHeader(wifi.size)
        wifi.entries.sortedBy { it.key }.forEach { (k, v) ->
            text(k)
            buildMap {
                if (v.ssid.isNotEmpty()) put(0) { text(v.ssid) }
                v.signalDbm?.let { put(1) { finiteDouble(it) } }
            }
        }
    }
}

fun WireDetails.encode(w: CborWriter) = w.buildMap {
    put(0) { text(hostname) }
    if (kernel.isNotEmpty()) put(1) { text(kernel) }
    put(2) { uint(cores.toLong()) }
    put(3) { uint(threads.toLong()) }
    put(4) { text(cpuModel) }
    put(5) { uint(os.toLong()) }
    put(6) { text(osName) }
    put(7) { text(arch) }
    put(9) { uint(memoryTotal) }
}

/** `CombinedData`: {0: Stats, 1: Info, [4: Details]}. Containers (2) / Monitors (6) are null in Go and omitted here. */
fun WireCombinedData.encode(w: CborWriter) = w.buildMap {
    put(0) { stats.encode(this) }
    put(1) { info.encode(this) }
    details?.let { d -> put(4) { d.encode(this) } }
}
