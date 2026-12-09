package dev.beszel.core.wire

import dev.beszel.core.BatteryReading
import dev.beszel.core.BatteryState
import dev.beszel.core.DeviceInfo
import dev.beszel.core.DeviceSnapshot
import dev.beszel.core.DiskUsage
import dev.beszel.core.NetIfaceCounters
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SnapshotMapperTest {
    private val gib = 1024L * 1024 * 1024
    private val info = DeviceInfo("Pixel", "Android 14 (API 34)", "5.10", "arm64", "SoC", cores = 8, threads = 8, memoryTotalBytes = 8 * gib, deviceModel = "Google Pixel 7")

    private fun snap(
        t: Long, tx: Long = 0, rx: Long = 0, read: Long? = null, write: Long? = null,
        net: List<NetIfaceCounters>? = null, disks: List<DiskUsage>? = null,
    ) = DeviceSnapshot(
        timestampMs = t, uptimeSeconds = 100, cpuPercent = 10.0, memTotalBytes = 8 * gib, memUsedBytes = 2 * gib,
        disks = disks ?: listOf(DiskUsage("data", "/data", 100 * gib, 25 * gib, read, write)),
        network = net ?: listOf(NetIfaceCounters("wlan0", rx, tx)),
    )

    private fun map(m: SnapshotMapper, s: DeviceSnapshot, cache: Int = 60_000) = m.map(info, s, cache, ConnectionType.WEBSOCKET, false)

    @Test fun firstSampleHasNoRatesAndSecondSampleDerivesBytesPerSecond() {
        val m = SnapshotMapper("0.21.2")
        val first = map(m, snap(1_000_000, tx = 1_000, rx = 5_000, read = 0, write = 0))
        assertEquals(0L to 0L, first.stats.bandwidth)
        assertEquals(0L to 0L, first.stats.diskIo)
        assertEquals(longArrayOf(0, 0, 1_000, 5_000).toList(), first.stats.networkInterfaces["wlan0"]!!.toList())
        assertEquals(0L, first.info.bandwidthBytes)

        // 60 s later: +6 MB sent, +12 MB received, +3 MB read, +1.2 MB written
        val second = map(m, snap(1_060_000, tx = 6_001_000, rx = 12_005_000, read = 3_000_000, write = 1_200_000))
        assertEquals(100_000L to 200_000L, second.stats.bandwidth) // [sent, recv] bytes/s
        assertEquals(longArrayOf(100_000, 200_000, 6_001_000, 12_005_000).toList(), second.stats.networkInterfaces["wlan0"]!!.toList())
        assertEquals(50_000L to 20_000L, second.stats.diskIo)
        assertEquals(3_000_000L to 1_200_000L, second.stats.diskIoTotal)
        assertEquals(300_000L, second.info.bandwidthBytes)
    }

    @Test fun counterResetIsHandledLikeGoAgent() {
        val m = SnapshotMapper("0.21.2")
        map(m, snap(0, tx = 1_000_000, rx = 1_000_000))
        // device rebooted / interface re-created: counters are lower than before -> delta = new value
        val r = map(m, snap(10_000, tx = 50_000, rx = 20_000))
        assertEquals(5_000L to 2_000L, r.stats.bandwidth)
    }

    @Test fun implausibleRateIsDroppedNotReported() {
        val m = SnapshotMapper("0.21.2")
        map(m, snap(0, tx = 0, rx = 0))
        val r = map(m, snap(1_000, tx = 50_000_000_000, rx = 0)) // 50 GB in a second
        assertEquals(0L to 0L, r.stats.bandwidth)
    }

    @Test fun baselinesAreKeptPerCacheInterval() {
        val m = SnapshotMapper("0.21.2")
        map(m, snap(0, tx = 0), 60_000)
        // a realtime (1 s) request in between must not disturb the 60 s baseline
        map(m, snap(30_000, tx = 3_000_000), 1_000)               // new interval; latest baseline is 30 s old >= 500 ms -> may borrow
        val rt = map(m, snap(31_000, tx = 3_100_000), 1_000)
        assertEquals(100_000L, rt.stats.bandwidth.first)
        val minute = map(m, snap(60_000, tx = 6_000_000), 60_000)
        assertEquals(100_000L, minute.stats.bandwidth.first)       // 6 MB over the full 60 s since this interval's own baseline
    }

    @Test fun newIntervalMayBorrowLatestBaselineOnlyIfItSpansHalfTheInterval() {
        val m = SnapshotMapper("0.21.2")
        map(m, snap(0, tx = 0), 1_000)
        // 60 s interval, first sample 5 s after the baseline: too short to represent a minute -> no rate
        val tooShort = map(m, snap(5_000, tx = 1_000_000), 60_000)
        assertEquals(0L to 0L, tooShort.stats.bandwidth)
    }

    @Test fun seededBaselineGivesRateAfterRestartAndSurvivesSerialization() {
        val a = SnapshotMapper("0.21.2")
        map(a, snap(1_000_000, tx = 1_000, rx = 2_000, read = 10, write = 20))
        val saved = a.currentBaseline()!!.serialize()
        val b = SnapshotMapper("0.21.2") // "new process"
        b.seed(RateBaseline.deserialize(saved)!!)
        val r = map(b, snap(1_900_000, tx = 91_000, rx = 182_000, read = 900_010, write = 1_800_020))
        assertEquals(100L to 200L, r.stats.bandwidth)
        assertEquals(1_000L to 2_000L, r.stats.diskIo)
        assertNull(RateBaseline.deserialize("garbage line"))
    }

    @Test fun interfaceAppearingLaterGetsNoRateAndNamesWithSpacesSurvive() {
        val m = SnapshotMapper("0.21.2")
        map(m, snap(0, net = listOf(NetIfaceCounters("wlan 0", 0, 0))))
        val r = map(m, snap(10_000, net = listOf(NetIfaceCounters("wlan 0", 1_000, 10_000), NetIfaceCounters("rmnet0", 5_000_000, 5_000_000))))
        assertEquals(longArrayOf(1_000, 100, 10_000, 1_000).toList(), r.stats.networkInterfaces["wlan 0"]!!.toList()) // [tx/s, rx/s, tx total, rx total]
        assertEquals(0L, r.stats.networkInterfaces["rmnet0"]!![0])
        val restored = RateBaseline.deserialize(m.currentBaseline()!!.serialize())!!
        assertTrue(restored.serialize().contains("wlan%200"))
    }

    @Test fun unitsAndRoundingFollowTheHubConventions() {
        val m = SnapshotMapper("0.21.2")
        val s = DeviceSnapshot(
            timestampMs = 0, uptimeSeconds = 42, cpuPercent = 12.3456, cpuPerCore = listOf(0, 50, 100, 150),
            loadAvg = listOf(0.123, 4.567, 8.0),
            memTotalBytes = 8 * gib, memUsedBytes = 3 * gib, memBuffCacheBytes = gib,
            swapTotalBytes = 2 * gib, swapUsedBytes = gib / 4,
            disks = listOf(DiskUsage("data", "/data", 128 * gib, 32 * gib), DiskUsage("sd", "/sd", 10 * gib, 5 * gib)),
            temperaturesC = mapOf("a" to 40.126, "b" to 55.5),
            battery = BatteryReading(250, BatteryState.CHARGING), wifiRssiDbm = mapOf("wlan0" to -200),
        )
        val d = map(m, s)
        assertEquals(12.35, d.stats.cpu)
        assertEquals(8.0, d.stats.memGb); assertEquals(3.0, d.stats.memUsedGb); assertEquals(37.5, d.stats.memPct); assertEquals(1.0, d.stats.memBuffCacheGb)
        assertEquals(2.0, d.stats.swapGb); assertEquals(0.25, d.stats.swapUsedGb)
        assertEquals(listOf(8 * gib, 3 * gib, gib, 0L), d.stats.memBytes.toList())
        assertEquals(listOf(2 * gib, gib / 4), d.stats.swapBytes.toList())
        assertEquals(128.0, d.stats.diskTotalGb); assertEquals(32.0, d.stats.diskUsedGb); assertEquals(25.0, d.stats.diskPct)
        assertEquals(setOf("sd"), d.stats.extraFs.keys)
        assertEquals(50.0, d.info.extraFsPct["sd"])
        assertEquals(listOf(0.12, 4.57, 8.0), d.stats.loadAvg!!.toList())
        assertEquals(listOf<Byte>(0, 50, 100, 100), d.stats.cpuCoresUsage.toList()) // clamped to 0..100
        assertEquals(40.13, d.stats.temperatures["a"]); assertEquals(55.5, d.info.dashboardTemp) // hottest sensor
        assertEquals(WireBattery(100, 3), d.stats.battery) // percent clamped, CHARGING = 3
        assertEquals(-128, d.stats.wifi["wlan0"])
        assertEquals(42L, d.info.uptime)
        assertEquals(ConnectionType.WEBSOCKET, d.info.connectionType)
        assertEquals("0.21.2", d.info.agentVersion)
        assertEquals(8, d.info.threads)
    }

    @Test fun batteryStateCodesMatchBeszel() {
        assertEquals(listOf(0, 1, 2, 3, 4, 5), BatteryState.entries.map { SnapshotMapper.batteryStateCode(it) })
    }

    @Test fun absentDataIsOmittedNotFaked() {
        val m = SnapshotMapper("0.21.2")
        val bare = DeviceSnapshot(timestampMs = 0, uptimeSeconds = 1, cpuPercent = 5.0, memTotalBytes = 0, memUsedBytes = 0, disks = emptyList())
        val d = map(m, bare)
        val s = d.stats
        assertNull(s.memGb); assertNull(s.memPct); assertNull(s.diskTotalGb); assertNull(s.diskPct); assertNull(s.loadAvg)
        assertTrue(s.temperatures.isEmpty() && s.networkInterfaces.isEmpty() && s.extraFs.isEmpty() && s.wifi.isEmpty())
        assertEquals(0, s.cpuCoresUsage.size)
        assertTrue(s.battery.isZero())
        assertTrue(s.memBytes.all { it == 0L })
        assertNull(d.info.loadAvg); assertNull(d.info.diskPct)
        // and nothing for them ends up on the wire
        val tree = dev.beszel.core.cbor.CborReader.decode(dev.beszel.core.cbor.CborWriter().also { d.encode(it) }.toByteArray()).let { it as Map<*, *> }
        val keys = (tree[0L] as Map<*, *>).keys
        assertEquals(setOf(0L), keys)
    }

    @Test fun detailsCarryDeviceFacts() {
        val d = SnapshotMapper("0.21.2").details(info)
        assertEquals("Pixel", d.hostname); assertEquals("5.10", d.kernel); assertEquals(8, d.cores); assertEquals(8, d.threads)
        assertEquals("SoC", d.cpuModel); assertEquals("arm64", d.arch); assertEquals(0, d.os); assertEquals(8 * gib, d.memoryTotal)
        assertEquals("Android 14 (API 34) (Google Pixel 7)", d.osName)
        // unknown core count falls back to threads
        assertEquals(6, SnapshotMapper("0.21.2").details(info.copy(cores = 0, threads = 6)).cores)
        assertNotNull(d)
    }

    /** Regression: one NaN/Infinity reading was encoded as such and the hub dropped the whole record. */
    @Test fun nonFiniteReadingsNeverReachTheWire() {
        val nan = Double.NaN; val inf = Double.POSITIVE_INFINITY
        val bad = DeviceSnapshot(
            timestampMs = 1, uptimeSeconds = 5, cpuPercent = nan, loadAvg = listOf(nan, inf, 1.0),
            memTotalBytes = 0, memUsedBytes = 0, temperaturesC = mapOf("a" to inf, "b" to nan, "c" to 40.0),
            disks = listOf(DiskUsage("data", "/data", 0, 0)), battery = BatteryReading(50, BatteryState.CHARGING),
        )
        val data = SnapshotMapper("0.21.2").map(info, bad, 60_000, ConnectionType.WEBSOCKET, true)
        val tree = dev.beszel.core.cbor.CborReader.decode(dev.beszel.core.cbor.CborWriter().also { data.encode(it) }.toByteArray())
        fun walk(v: Any?) {
            when (v) {
                is Double -> assertTrue(v.isFinite(), "non-finite double on the wire")
                is Map<*, *> -> v.forEach { (k, x) -> walk(k); walk(x) }
                is List<*> -> v.forEach { walk(it) }
            }
        }
        walk(tree)
        assertEquals(0.0, (tree as Map<*, *>).let { (it[0L] as Map<*, *>)[0L] })
        assertEquals(40.0, ((tree[0L] as Map<*, *>)[20L] as Map<*, *>)["c"])
    }
}
