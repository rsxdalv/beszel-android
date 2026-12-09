package dev.beszel.agent.collect

import android.net.TrafficStats
import dev.beszel.core.NetIfaceCounters
import java.net.NetworkInterface

/** Abstraction over [TrafficStats] (static API) so it can be faked. Values < 0 mean UNSUPPORTED. */
interface TrafficSource {
    fun totalRx(): Long
    fun totalTx(): Long
    fun mobileRx(): Long
    fun mobileTx(): Long

    object System : TrafficSource {
        override fun totalRx() = TrafficStats.getTotalRxBytes()
        override fun totalTx() = TrafficStats.getTotalTxBytes()
        override fun mobileRx() = TrafficStats.getMobileRxBytes()
        override fun mobileTx() = TrafficStats.getMobileTxBytes()
    }
}

internal object NetDevParser {
    private const val MAX_BYTES = Long.MAX_VALUE / 4

    /** /proc/net/dev: "  wlan0: rxbytes rxpackets ... (8 rx fields) txbytes ...". Returns name -> (rx, tx). */
    fun parse(text: String): Map<String, Pair<Long, Long>> {
        val out = LinkedHashMap<String, Pair<Long, Long>>()
        for (line in text.lineSequence()) {
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val name = line.substring(0, colon).trim()
            if (name.isEmpty() || name.contains(' ')) continue // header lines "Inter-|   Receive ..." have spaces
            val f = line.substring(colon + 1).trim().split(Regex("\\s+"))
            if (f.size < 9) continue
            val rx = f[0].toLongOrNull() ?: continue
            val tx = f[8].toLongOrNull() ?: continue
            if (rx < 0 || tx < 0 || rx > MAX_BYTES || tx > MAX_BYTES) continue
            out[name] = rx to tx
        }
        return out
    }
}

/**
 * Cumulative network byte counters.
 *
 * Chain:
 *  1. `/proc/net/dev` (per interface). Blocked for apps: sepolicy no longer grants `proc_net` to
 *     `untrusted_app_all` and Android 10+ restricts it by design. Works on rooted/old/emulator setups.
 *  2. `/sys/class/net/<if>/statistics/{rx,tx}_bytes` (`neverallow all_untrusted_apps sysfs_net`, so also
 *     normally blocked). Interface names from the directory listing, else `NetworkInterface`.
 *  3. [TrafficStats]: device-wide totals since boot (no permission, always available on a normal device).
 *     Reported as a single interface named `"total"`, or as `"mobile"` + `"non-mobile"` (= total - mobile; Wi-Fi,
 *     Ethernet, tethering, VPN overhead...) when [splitMobile] is set; the two always sum to the total.
 *     Caveat: TrafficStats counts only traffic the kernel/netd attributes to UIDs on non-loopback ifaces and
 *     on some builds undercounts tethering.
 *
 * Counters are made monotonic: a decrease (interface re-created, counter reset, 32-bit wrap) is treated as a
 * restart from zero, so consumers never see a negative delta. Interfaces with zero traffic and `lo` are omitted.
 */
class NetworkCollector(
    private val files: SafeFiles,
    private val traffic: TrafficSource = TrafficSource.System,
    private val splitMobile: Boolean = false,
    private val interfaceNames: () -> List<String> = {
        NetworkInterface.getNetworkInterfaces()?.toList()?.map { it.name } ?: emptyList()
    },
) {
    private val counters = HashMap<String, Pair<MonotonicCounter, MonotonicCounter>>()

    fun sample(): Reading<List<NetIfaceCounters>> {
        val tried = ArrayList<String>()

        files.readText(files.proc("net/dev"), 256 * 1024)?.let { NetDevParser.parse(it) }
            ?.let { m -> perIface(m) }?.takeIf { it.isNotEmpty() }
            ?.let { return Reading(it, MetricDiagnostic(Metric.NETWORK, Source.PROC_NET_DEV, true, tried = tried)) }
        tried += "/proc/net/dev unreadable"

        fromSysClassNet()?.let { perIface(it) }?.takeIf { it.isNotEmpty() }
            ?.let { return Reading(it, MetricDiagnostic(Metric.NETWORK, Source.SYS_CLASS_NET, true, tried = tried)) }
        tried += "/sys/class/net/*/statistics unreadable"

        fromTrafficStats()?.let {
            return Reading(it, MetricDiagnostic(Metric.NETWORK, Source.TRAFFIC_STATS, true,
                note = if (splitMobile) "mobile + non-mobile" else "device totals only, no per-interface data", tried = tried))
        }
        tried += "TrafficStats unsupported"
        return Reading(null, MetricDiagnostic(Metric.NETWORK, Source.NONE, false, tried = tried))
    }

    private fun perIface(m: Map<String, Pair<Long, Long>>): List<NetIfaceCounters> =
        m.filter { (n, v) -> n != "lo" && (v.first > 0 || v.second > 0) }
            .map { (n, v) -> adjusted(n, v.first, v.second) }

    private fun adjusted(name: String, rx: Long, tx: Long): NetIfaceCounters {
        val (rc, tc) = counters.getOrPut(name) { MonotonicCounter() to MonotonicCounter() }
        return NetIfaceCounters(name, rc.adjust(rx), tc.adjust(tx))
    }

    private fun fromSysClassNet(): Map<String, Pair<Long, Long>>? {
        val names = files.list(files.sys("class/net")) ?: guarded { interfaceNames() } ?: return null
        val out = LinkedHashMap<String, Pair<Long, Long>>()
        for (n in names.take(64)) {
            if (n.contains('/') || n.startsWith(".")) continue
            val rx = files.readLong(files.sys("class/net/$n/statistics/rx_bytes")) ?: continue
            val tx = files.readLong(files.sys("class/net/$n/statistics/tx_bytes")) ?: continue
            if (rx < 0 || tx < 0) continue
            out[n] = rx to tx
        }
        return out
    }

    private fun fromTrafficStats(): List<NetIfaceCounters>? = guarded {
        val rx = traffic.totalRx()
        val tx = traffic.totalTx()
        if (rx == TrafficStats.UNSUPPORTED.toLong() || tx == TrafficStats.UNSUPPORTED.toLong() || rx < 0 || tx < 0) return@guarded null
        if (!splitMobile) return@guarded listOf(adjusted("total", rx, tx))
        val mrx = traffic.mobileRx()
        val mtx = traffic.mobileTx()
        if (mrx < 0 || mtx < 0) return@guarded listOf(adjusted("total", rx, tx)) // no mobile radio: all traffic is non-mobile
        // Mobile can momentarily exceed the total (counters are read non-atomically): clamp so the split sums to total.
        val mr = minOf(mrx, rx)
        val mt = minOf(mtx, tx)
        listOf(adjusted("mobile", mr, mt), adjusted("non-mobile", rx - mr, tx - mt))
    }
}
