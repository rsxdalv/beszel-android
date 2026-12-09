package dev.beszel.agent.collect

import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import android.net.wifi.WifiManager
import androidx.test.core.app.ApplicationProvider
import dev.beszel.core.BatteryState
import dev.beszel.core.DeviceSnapshot
import dev.beszel.core.StatsProvider
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowStatFs
import org.robolectric.shadows.ShadowTrafficStats
import org.robolectric.shadows.ShadowWifiInfo

/** End-to-end `sample()` under the three realities a phone can be in. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidStatsProviderTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val facts = BuildFacts(34, "14", "Google", "Pixel 7", "panther", listOf("arm64-v8a"), "Google", "Tensor G2", "5.10.177-android13-4")

    @Before fun setUp() {
        ShadowStatFs.registerStats("/fake-data", 2_000_000, 500_000, 480_000)
        @Suppress("DEPRECATION")
        context.sendStickyBroadcast(
            Intent(Intent.ACTION_BATTERY_CHANGED)
                .putExtra(BatteryManager.EXTRA_LEVEL, 64).putExtra(BatteryManager.EXTRA_SCALE, 100)
                .putExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_DISCHARGING)
                .putExtra(BatteryManager.EXTRA_TEMPERATURE, 301).putExtra(BatteryManager.EXTRA_PRESENT, true),
        )
        ShadowTrafficStats.setTotalRxBytes(9_000_000)
        ShadowTrafficStats.setTotalTxBytes(3_000_000)
        val wm = context.getSystemService(Context.WIFI_SERVICE) as WifiManager
        @Suppress("DEPRECATION") wm.isWifiEnabled = true
        shadowOf(wm).setConnectionInfo(ShadowWifiInfo.newInstance().also { shadowOf(it).setRssi(-63) })
    }

    private fun provider(tree: File, reader: TextReader = TextReader.Default, clock: FakeClock = FakeClock(), warmup: Long = 0) =
        AndroidStatsProvider(
            context,
            CollectorConfig(
                procRoot = File(tree, "proc").path, sysRoot = File(tree, "sys").path, clock = clock, textReader = reader,
                buildFacts = facts, cpuWarmupWindowMs = warmup, dataDir = { File("/fake-data") },
                appCpuTimeMs = { 0L }, includeExtraVolumes = false,
            ),
        )

    // ---- everything readable -----------------------------------------------------------------------------------

    @Test fun everythingReadable() {
        val tree = Fixtures.scenario("open")
        val clock = FakeClock()
        // /proc/stat advances while the first sample sleeps through its warm-up window
        val base = File(tree, "proc/stat").readText()
        clock.onSleep = {
            File(tree, "proc/stat").writeText(
                Fixtures.stat(*Array(8) { i -> longArrayOf(512345L + i * 1000 + 40, 11234, 298765L + i * 500 + 10, 8923456L + i * 2000 + 50, 5678, 0, 15432, 0) }),
            )
        }
        val p = provider(tree, clock = clock, warmup = 200)
        val s = p.sample()
        assertNotNull(base)

        // CPU: each core +50 busy (40 user + 10 system) of +100 total
        assertEquals(50.0, s.cpuPercent, 1e-9)
        assertEquals(List(8) { 50 }, s.cpuPerCore)
        assertEquals(listOf(4.52, 3.88, 3.21), s.loadAvg)
        assertEquals(7653344L * 1024, s.memTotalBytes)
        assertEquals((7653344L - 3865408) * 1024, s.memUsedBytes)
        assertEquals((5748L + 3532768) * 1024, s.memBuffCacheBytes)
        assertEquals(4194300L * 1024, s.swapTotalBytes)
        assertEquals(1, s.disks.size)
        assertEquals(2_000_000L * ShadowStatFs.BLOCK_SIZE, s.disks[0].totalBytes)
        assertEquals(1_500_000L * ShadowStatFs.BLOCK_SIZE, s.disks[0].usedBytes)
        assertEquals(9_876_544L * 512, s.disks[0].readBytesTotal)
        assertEquals(listOf("wlan0", "rmnet_data0"), s.network.map { it.name })
        assertEquals(41.3, s.temperaturesC["cpu-0-0-usr"]!!, 1e-9)
        assertEquals(64, s.battery!!.percent)
        assertEquals(BatteryState.DISCHARGING, s.battery!!.state)
        assertEquals(mapOf("wlan0" to -63), s.wifiRssiDbm)
        assertEquals(3600L, s.uptimeSeconds)
        assertEquals(clock.wall, s.timestampMs)

        val d = p.diagnostics
        assertEquals(Source.PROC_STAT, d[Metric.CPU]!!.source)
        assertEquals(Source.PROC_LOADAVG, d[Metric.LOAD_AVERAGE]!!.source)
        assertEquals(Source.PROC_NET_DEV, d[Metric.NETWORK]!!.source)
        assertEquals(Source.THERMAL_ZONES, d[Metric.TEMPERATURE]!!.source)
        assertEquals(Source.PROC_DISKSTATS, d[Metric.DISK_IO]!!.source)
        assertTrue(Metric.values().all { it in d.metrics })
        assertTrue(Metric.values().all { d[it]!!.available })
    }

    // ---- stock Android 14 -------------------------------------------------------------------------------------------

    @Test fun lockedDownAndroid14() {
        val tree = Fixtures.scenario("locked")
        val denied = DenyingReader(
            listOf("proc/stat", "proc/loadavg", "proc/net", "proc/diskstats", "sys/class/thermal", "sys/class/net", "sys/block").map { File(tree, it) },
        )
        val p = provider(tree, denied)
        val s = p.sample()
        val d = p.diagnostics

        // CPU: only a labelled frequency estimate is possible
        assertEquals(Source.CPUFREQ_ESTIMATE, d[Metric.CPU]!!.source)
        assertTrue(d[Metric.CPU]!!.estimated)
        assertEquals(81.94, s.cpuPercent, 0.05)
        assertEquals(8, s.cpuPerCore!!.size)
        // no load average on stock Android
        assertNull(s.loadAvg)
        assertFalse(d[Metric.LOAD_AVERAGE]!!.available)
        // memory is the one /proc file apps may read
        assertEquals(7653344L * 1024, s.memTotalBytes)
        assertEquals(Source.PROC_MEMINFO, d[Metric.MEMORY]!!.source)
        // disk usage yes, IO no
        assertEquals(1, s.disks.size)
        assertNull(s.disks[0].readBytesTotal)
        assertFalse(d[Metric.DISK_IO]!!.available)
        // network totals only, from TrafficStats
        assertEquals(listOf("total"), s.network.map { it.name })
        assertEquals(9_000_000L, s.network[0].rxBytesTotal)
        assertEquals(Source.TRAFFIC_STATS, d[Metric.NETWORK]!!.source)
        // temperature: battery only
        assertEquals(mapOf("battery" to 30.1), s.temperaturesC)
        assertEquals(Source.BATTERY_TEMPERATURE, d[Metric.TEMPERATURE]!!.source)
        // battery, wifi, uptime fine
        assertEquals(64, s.battery!!.percent)
        assertEquals(30.1, s.battery!!.temperatureC!!, 1e-9)
        assertEquals(mapOf("wlan0" to -63), s.wifiRssiDbm)
        assertEquals(3600L, s.uptimeSeconds)
    }

    // ---- hostile environments -----------------------------------------------------------------------------------------

    @Test fun nothingReadableAtAllStillReturnsAValidSnapshot() {
        ShadowTrafficStats.setTotalRxBytes(-1)
        ShadowTrafficStats.setTotalTxBytes(-1)
        ShadowStatFs.reset()
        val p = AndroidStatsProvider(
            context,
            CollectorConfig(
                procRoot = "/nonexistent/proc", sysRoot = "/nonexistent/sys", buildFacts = facts, includeExtraVolumes = false,
                dataDir = { File("/no/such/dir") }, trafficSource = object : TrafficSource {
                    override fun totalRx() = -1L
                    override fun totalTx() = -1L
                    override fun mobileRx() = -1L
                    override fun mobileTx() = -1L
                },
            ),
        )
        val s: DeviceSnapshot = p.sample()
        assertEquals(0.0, s.cpuPercent, 0.0)
        assertNull(s.cpuPerCore)
        assertNull(s.loadAvg)
        assertTrue(s.disks.isEmpty())
        assertTrue(s.network.isEmpty())
        assertFalse(p.diagnostics[Metric.CPU]!!.available)
        assertFalse(p.diagnostics[Metric.DISK]!!.available)
        assertFalse(p.diagnostics[Metric.NETWORK]!!.available)
        assertTrue(s.uptimeSeconds >= 0)
        assertTrue(Metric.values().all { it in p.diagnostics.metrics })
    }

    @Test fun everyFileReadThrowingNeverPropagates() {
        val tree = Fixtures.scenario("open")
        for (mode in DenyingReader.Mode.values()) {
            val s = provider(tree, DenyingReader(listOf(tree), mode)).sample()
            assertNotNull(s)
            assertEquals(0.0, s.cpuPercent, 0.0)
        }
        val s = provider(tree, ExplodingReader).sample() // even a non-IO RuntimeException is contained
        assertNotNull(s)
        assertTrue(s.memTotalBytes >= 0)
    }

    @Test fun garbageEverywhereIsHandled() {
        val tree = Fixtures.emptyTree()
        val junk = listOf("", "\u0000\u0000\u0000", "999999999999999999999999999 x y z\n", "cpu  -1 -2 -3 -4\n", "a:b:c\n".repeat(1000), "MemTotal: x kB\n")
        for (j in junk) {
            for (f in listOf("proc/stat", "proc/meminfo", "proc/loadavg", "proc/net/dev", "proc/diskstats", "proc/cpuinfo",
                "sys/devices/system/cpu/present", "sys/devices/system/cpu/cpu0/cpufreq/scaling_cur_freq",
                "sys/devices/system/cpu/cpu0/cpufreq/cpuinfo_max_freq", "sys/class/thermal/thermal_zone0/temp", "sys/class/thermal/thermal_zone0/type",
                "sys/class/net/wlan0/statistics/rx_bytes", "sys/class/net/wlan0/statistics/tx_bytes")) {
                Fixtures.write(tree, f, j)
            }
            val p = provider(tree)
            val s = p.sample()
            p.sample()
            assertNotNull(p.deviceInfo())
            assertTrue("cpu in range for junk '$j'", s.cpuPercent in 0.0..100.0)
            assertTrue(s.memUsedBytes in 0..maxOf(s.memTotalBytes, 0))
        }
    }

    @Test fun hugeCountersDoNotOverflowOrGoNegative() {
        val tree = Fixtures.emptyTree()
        Fixtures.write(tree, "proc/net/dev", "wlan0: 9000000000000000000 0 0 0 0 0 0 0 9000000000000000000 0 0 0 0 0 0 0\n")
        Fixtures.write(tree, "proc/stat", "cpu  900000000000000 0 0 900000000000000\ncpu0 900000000000000 0 0 900000000000000\n")
        val p = provider(tree)
        val s = p.sample()
        p.sample()
        assertTrue(s.network.all { it.rxBytesTotal >= 0 && it.txBytesTotal >= 0 })
    }

    // ---- behaviour over time ----------------------------------------------------------------------------------------------

    @Test fun repeatedSamplesAreStableAndFast() {
        val tree = Fixtures.scenario("locked")
        val p = provider(tree, DenyingReader(listOf(File(tree, "proc/stat"))))
        p.sample()
        val t0 = System.nanoTime()
        repeat(20) { p.sample() }
        val perSampleMs = (System.nanoTime() - t0) / 20 / 1_000_000.0
        println("locked-down sample() avg = %.2f ms".format(perSampleMs))
        assertTrue("sample too slow: $perSampleMs ms", perSampleMs < 100)
    }

    @Test fun networkCountersStayMonotonicAcrossSamplesWhenKernelResets() {
        val tree = Fixtures.emptyTree()
        Fixtures.write(tree, "proc/net/dev", "wlan0: 5000 1 0 0 0 0 0 0 700 1 0 0 0 0 0 0\n")
        val p = provider(tree)
        assertEquals(5000L, p.sample().network[0].rxBytesTotal)
        Fixtures.write(tree, "proc/net/dev", "wlan0: 100 1 0 0 0 0 0 0 20 1 0 0 0 0 0 0\n")
        val s = p.sample().network[0]
        assertEquals(5100L, s.rxBytesTotal)
        assertEquals(720L, s.txBytesTotal)
    }

    @Test fun deviceInfoIsComputedOnceAndIsSane() {
        val p = provider(Fixtures.scenario("locked"))
        val a = p.deviceInfo()
        assertSame(a, p.deviceInfo())
        assertEquals("Google Tensor G2", a.cpuModel)
        assertEquals("arm64", a.arch)
        assertTrue(a.hostname.isNotEmpty() && a.hostname.none { it.isWhitespace() })
    }

    @Test fun implementsTheCoreContract() {
        val sp: StatsProvider = provider(Fixtures.scenario("locked"))
        assertNotNull(sp.deviceInfo())
        assertNotNull(sp.sample())
    }

    // ---- sanity against this machine's REAL /proc and /sys (a stock Linux, i.e. the "everything readable" extreme) ------------

    @Test fun realProcfsSmoke() {
        val p = AndroidStatsProvider(
            context,
            CollectorConfig(buildFacts = facts, cpuWarmupWindowMs = 150, dataDir = { File("/fake-data") }, includeExtraVolumes = false, appCpuTimeMs = { 0L }),
        )
        val s = p.sample()
        // Real clock: the collector really sleeps 150 ms between two reads of this machine's /proc/stat.
        assertEquals(Source.PROC_STAT, p.diagnostics[Metric.CPU]!!.source)
        assertTrue(s.cpuPercent in 0.0..100.0)
        assertTrue(s.cpuPerCore!!.isNotEmpty() && s.cpuPerCore!!.all { it in 0..100 })
        assertTrue("memTotal=${s.memTotalBytes}", s.memTotalBytes > 0)
        assertTrue(s.memUsedBytes in 0..s.memTotalBytes)
        assertNotNull(s.loadAvg)
        assertEquals(3, s.loadAvg!!.size)
        println("real host: cpu=${s.cpuPercent}% cores=${s.cpuPerCore?.size} mem=${s.memUsedBytes / 1_000_000}/${s.memTotalBytes / 1_000_000} MB " +
            "net=${s.network.map { it.name }} diag.cpu=${p.diagnostics[Metric.CPU]!!.describe()}")
    }
}
