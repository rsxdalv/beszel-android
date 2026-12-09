package dev.beszel.core.wire

import dev.beszel.core.BatteryState
import dev.beszel.core.DeviceInfo
import dev.beszel.core.DeviceSnapshot

/**
 * Maps [DeviceSnapshot]s (cumulative counters, percentages) to the hub's [WireCombinedData] and derives rates
 * (network / disk bytes per second) from successive snapshots, like the Go agent does (agent/network.go,
 * agent/disk.go): one baseline per `CacheTimeMs` interval, per-interface deltas, counter resets handled, the very
 * first sample of an interval carries NO rate (key omitted) instead of a fabricated 0.
 *
 * Not thread-safe; [dev.beszel.core.proto.AgentCore] serialises calls.
 */
class SnapshotMapper(private val agentVersion: String) {

    /** What the next sample of one interval is measured against. */
    class Baseline internal constructor(
        internal val timestampMs: Long,
        internal val net: Map<String, LongArray>,        // iface -> [tx, rx] cumulative
        internal val disk: Map<String, LongArray>,       // disk name -> [read, write] cumulative
    )

    private val baselines = HashMap<Int, Baseline>()
    private var latest: Baseline? = null

    /** Seeds the baseline (all intervals) from a previously persisted state, e.g. across SLEEPY wake-ups. */
    fun seed(b: RateBaseline) {
        val bl = Baseline(b.timestampMs, b.net, b.disk)
        baselines.clear(); latest = bl
    }

    /** Current state of the most recent sample, to persist for the next process / wake-up. */
    fun currentBaseline(): RateBaseline? = latest?.let { RateBaseline(it.timestampMs, it.net, it.disk) }

    fun map(
        info: DeviceInfo,
        snap: DeviceSnapshot,
        cacheTimeMs: Int,
        connectionType: Int,
        includeDetails: Boolean,
    ): WireCombinedData {
        val now = Baseline(
            snap.timestampMs,
            snap.network.associate { it.name to longArrayOf(it.txBytesTotal, it.rxBytesTotal) },
            snap.disks.filter { it.readBytesTotal != null || it.writeBytesTotal != null }
                .associate { it.name to longArrayOf(it.readBytesTotal ?: 0, it.writeBytesTotal ?: 0) },
        )
        // Each CacheTimeMs interval has its own baseline (the hub polls 60 s data and 1 s "realtime" data side by side).
        // The first sample of an interval has no baseline of its own: it may borrow the latest baseline of any
        // interval (e.g. one restored with seed() across a SLEEPY wake-up) but only if that spans at least half the
        // interval — the same guard the Go agent applies to disk I/O so a short startup burst is not reported as the
        // rate for a whole interval. Otherwise no rate is reported.
        val base = baselines[cacheTimeMs]
            ?: latest?.takeIf { snap.timestampMs - it.timestampMs >= cacheTimeMs / 2 }
        val msElapsed = base?.let { snap.timestampMs - it.timestampMs } ?: 0L
        baselines[cacheTimeMs] = now
        latest = now

        // ---- network ----
        val ni = LinkedHashMap<String, LongArray>()
        var sentPs = 0L
        var recvPs = 0L
        var haveRate = false
        for (n in snap.network) {
            var up = 0L
            var down = 0L
            val p = base?.net?.get(n.name)
            if (p != null && msElapsed > 0) {
                up = delta(n.txBytesTotal, p[0]) * 1000 / msElapsed
                down = delta(n.rxBytesTotal, p[1]) * 1000 / msElapsed
                haveRate = true
            }
            sentPs += up; recvPs += down
            ni[n.name] = longArrayOf(up, down, n.txBytesTotal, n.rxBytesTotal)
        }
        // Go resets on implausible values (> 10 GB/s) rather than reporting them.
        if (sentPs > 10_000_000_000L || recvPs > 10_000_000_000L) { sentPs = 0; recvPs = 0; baselines.remove(cacheTimeMs) }
        if (!haveRate) { sentPs = 0; recvPs = 0 }

        // ---- disks ----
        val root = snap.disks.firstOrNull()
        val extraFs = LinkedHashMap<String, WireFsStats>()
        val extraPct = LinkedHashMap<String, Double>()
        var rootRate: Pair<Long, Long> = 0L to 0L
        var rootTotals: Pair<Long, Long> = 0L to 0L
        snap.disks.forEachIndexed { idx, d ->
            val p = base?.disk?.get(d.name)
            var rps = 0L
            var wps = 0L
            if (p != null && msElapsed >= 100 && d.readBytesTotal != null && d.writeBytesTotal != null) {
                rps = delta(d.readBytesTotal, p[0]) * 1000 / msElapsed
                wps = delta(d.writeBytesTotal, p[1]) * 1000 / msElapsed
            }
            if (idx == 0) {
                rootRate = rps to wps
                rootTotals = (d.readBytesTotal ?: 0L) to (d.writeBytesTotal ?: 0L)
            } else if (d.totalBytes > 0) {
                extraFs[d.name] = WireFsStats(
                    diskTotalGb = gb(d.totalBytes), diskUsedGb = gb(d.usedBytes),
                    totalRead = d.readBytesTotal ?: 0, totalWrite = d.writeBytesTotal ?: 0,
                    readBytesPerSec = rps, writeBytesPerSec = wps,
                )
                extraPct[d.name] = round2(d.usedBytes.toDouble() / d.totalBytes * 100)
            }
        }
        val diskPct = root?.takeIf { it.totalBytes > 0 }?.let { round2(it.usedBytes.toDouble() / it.totalBytes * 100) }

        // ---- memory ----
        val haveMem = snap.memTotalBytes > 0
        val memPct = if (haveMem) round2(snap.memUsedBytes.toDouble() / snap.memTotalBytes * 100) else null

        // ---- temperatures ----
        val temps = LinkedHashMap<String, Double>()
        snap.temperaturesC.forEach { (k, v) -> if (!v.isNaN()) temps[k] = round2(v) }
        val dashTemp = temps.values.maxOrNull()?.takeIf { it > 0 } ?: 0.0

        val bat = snap.battery?.let { WireBattery(it.percent.coerceIn(0, 100), batteryStateCode(it.state)) } ?: WireBattery(0, 0)
        val load = snap.loadAvg?.takeIf { it.size == 3 }?.let { l -> DoubleArray(3) { round2(l[it]) } }
        val cpu = round2(snap.cpuPercent)

        val stats = WireStats(
            cpu = cpu,
            memGb = if (haveMem) gb(snap.memTotalBytes) else null,
            memUsedGb = if (haveMem) gb(snap.memUsedBytes) else null,
            memPct = memPct,
            memBuffCacheGb = if (haveMem) gb(snap.memBuffCacheBytes) else null,
            swapGb = gb(snap.swapTotalBytes), swapUsedGb = gb(snap.swapUsedBytes),
            diskTotalGb = root?.let { gb(it.totalBytes) },
            diskUsedGb = root?.let { gb(it.usedBytes) },
            diskPct = diskPct,
            temperatures = temps,
            extraFs = extraFs,
            bandwidth = sentPs to recvPs,
            loadAvg = load,
            battery = bat,
            networkInterfaces = ni,
            diskIo = rootRate,
            cpuCoresUsage = snap.cpuPerCore?.let { c -> ByteArray(c.size) { c[it].coerceIn(0, 100).toByte() } } ?: ByteArray(0),
            diskIoTotal = rootTotals,
            wifi = snap.wifiRssiDbm.mapValues { it.value.coerceIn(-128, 127) },
            memBytes = if (haveMem) longArrayOf(snap.memTotalBytes, snap.memUsedBytes, snap.memBuffCacheBytes, 0) else LongArray(4),
            swapBytes = longArrayOf(snap.swapTotalBytes, snap.swapUsedBytes),
        )
        val wireInfo = WireInfo(
            threads = info.threads,
            uptime = snap.uptimeSeconds.coerceAtLeast(0),
            cpu = cpu,
            memPct = memPct,
            diskPct = diskPct,
            agentVersion = agentVersion,
            dashboardTemp = dashTemp,
            bandwidthBytes = sentPs + recvPs,
            loadAvg = load,
            connectionType = connectionType,
            extraFsPct = extraPct,
            battery = bat,
            wifi = snap.wifiRssiDbm.mapValues { WireWifi(signalDbm = it.value.toDouble()) },
        )
        val details = if (includeDetails) details(info) else null
        return WireCombinedData(stats, wireInfo, details)
    }

    fun details(info: DeviceInfo): WireDetails {
        val model = info.deviceModel
        return WireDetails(
            hostname = info.hostname,
            kernel = info.kernel,
            cores = if (info.cores > 0) info.cores else info.threads,
            threads = info.threads,
            cpuModel = info.cpuModel,
            osName = if (model.isNotEmpty() && !info.osName.contains(model)) "${info.osName} ($model)" else info.osName,
            arch = info.arch,
            memoryTotal = info.memoryTotalBytes,
        )
    }

    private fun delta(cur: Long, prev: Long): Long = if (cur >= prev) cur - prev else cur // counter reset, like Go

    private fun gb(bytes: Long): Double = round2(bytes.toDouble() / 1073741824.0)

    companion object {
        /** Beszel battery state codes (agent/battery): unknown 0, empty 1, full 2, charging 3, discharging 4, idle 5. */
        fun batteryStateCode(s: BatteryState): Int = when (s) {
            BatteryState.UNKNOWN -> 0
            BatteryState.EMPTY -> 1
            BatteryState.FULL -> 2
            BatteryState.CHARGING -> 3
            BatteryState.DISCHARGING -> 4
            BatteryState.IDLE -> 5
        }
    }
}

/** Serializable rate baseline ("what the counters were when we last looked"), to survive process restarts. */
class RateBaseline internal constructor(
    internal val timestampMs: Long,
    internal val net: Map<String, LongArray>,
    internal val disk: Map<String, LongArray>,
) {
    /** Compact text form: `ts\nN name tx rx\nD name read write`. Names must not contain whitespace/newlines (sanitised). */
    fun serialize(): String = buildString {
        append(timestampMs).append('\n')
        net.forEach { (k, v) -> append("N ").append(esc(k)).append(' ').append(v[0]).append(' ').append(v[1]).append('\n') }
        disk.forEach { (k, v) -> append("D ").append(esc(k)).append(' ').append(v[0]).append(' ').append(v[1]).append('\n') }
    }

    companion object {
        fun deserialize(s: String): RateBaseline? {
            return try {
            val lines = s.split('\n').filter { it.isNotEmpty() }
            val ts = lines[0].trim().toLong()
            val net = LinkedHashMap<String, LongArray>()
            val disk = LinkedHashMap<String, LongArray>()
            for (l in lines.drop(1)) {
                val p = l.split(' ')
                if (p.size != 4) return null
                val arr = longArrayOf(p[2].toLong(), p[3].toLong())
                if (p[0] == "N") net[unesc(p[1])] = arr else if (p[0] == "D") disk[unesc(p[1])] = arr else return null
            }
            RateBaseline(ts, net, disk)
            } catch (e: Exception) { null }
        }

        private fun esc(s: String) = s.replace("%", "%25").replace(" ", "%20").replace("\n", "%0A")
        private fun unesc(s: String) = s.replace("%0A", "\n").replace("%20", " ").replace("%25", "%")
    }
}
