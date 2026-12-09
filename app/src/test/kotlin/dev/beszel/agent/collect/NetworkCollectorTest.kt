package dev.beszel.agent.collect

import android.net.TrafficStats
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowTrafficStats

private class FakeTraffic(var rx: Long = 0, var tx: Long = 0, var mrx: Long = 0, var mtx: Long = 0) : TrafficSource {
    override fun totalRx() = rx
    override fun totalTx() = tx
    override fun mobileRx() = mrx
    override fun mobileTx() = mtx
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NetworkCollectorTest {
    private val unsupported = TrafficStats.UNSUPPORTED.toLong()

    private fun collector(tree: File, reader: TextReader = TextReader.Default, traffic: TrafficSource = FakeTraffic(unsupported, unsupported, unsupported, unsupported),
                          split: Boolean = false) =
        NetworkCollector(Fixtures.files(tree, reader), traffic, split) { emptyList() }

    // ---- /proc/net/dev -------------------------------------------------------------------------------------

    @Test fun procNetDevPerInterfaceSkipsLoopbackAndIdleInterfaces() {
        val r = collector(Fixtures.scenario("open")).sample()
        assertEquals(Source.PROC_NET_DEV, r.diagnostic.source)
        assertEquals(listOf("wlan0", "rmnet_data0"), r.value!!.map { it.name })
        assertEquals(2_845_619_932L, r.value!![0].rxBytesTotal)
        assertEquals(312_984_113L, r.value!![0].txBytesTotal)
    }

    @Test fun netDevParserToleratesHeadersAndGarbage() {
        val text = File(Fixtures.scenario("open"), "proc/net/dev").readText()
        val m = NetDevParser.parse(text)
        assertEquals(setOf("lo", "wlan0", "rmnet_data0", "dummy0"), m.keys)
        assertTrue(NetDevParser.parse("").isEmpty())
        assertTrue(NetDevParser.parse("garbage\n:::\n a: b c\n x: 1 2 3\n").isEmpty())
        assertTrue(NetDevParser.parse("if0: -1 0 0 0 0 0 0 0 5 0 0 0 0 0 0 0\n").isEmpty())
        assertTrue(NetDevParser.parse("if0: 99999999999999999999 0 0 0 0 0 0 0 5 0 0 0 0 0 0 0\n").isEmpty())
        assertTrue(NetDevParser.parse("if0: 9223372036854775807 0 0 0 0 0 0 0 5 0 0 0 0 0 0 0\n").isEmpty())
    }

    // ---- /sys/class/net --------------------------------------------------------------------------------------

    @Test fun sysClassNetUsedWhenProcNetBlocked() {
        val tree = Fixtures.scenario("open")
        val r = collector(tree, DenyingReader(listOf(File(tree, "proc")))).sample()
        assertEquals(Source.SYS_CLASS_NET, r.diagnostic.source)
        assertEquals(listOf("rmnet_data0", "wlan0"), r.value!!.map { it.name }) // directory order; lo excluded
        assertEquals(482_913_020L, r.value!!.first { it.name == "rmnet_data0" }.rxBytesTotal)
    }

    // ---- TrafficStats -------------------------------------------------------------------------------------------

    @Test fun lockedDownFallsBackToTrafficStatsTotal() {
        val tree = Fixtures.scenario("locked")
        val reader = DenyingReader(listOf(File(tree, "proc/net"), File(tree, "sys/class/net")))
        val r = collector(tree, reader, FakeTraffic(5000, 7000, 100, 200)).sample()
        assertEquals(Source.TRAFFIC_STATS, r.diagnostic.source)
        assertEquals(1, r.value!!.size)
        assertEquals("total", r.value!![0].name)
        assertEquals(5000L, r.value!![0].rxBytesTotal)
        assertEquals(7000L, r.value!![0].txBytesTotal)
        assertTrue(r.diagnostic.tried.size >= 2)
    }

    @Test fun trafficStatsUnsupportedIsUnavailable() {
        val r = collector(Fixtures.emptyTree()).sample()
        assertNull(r.value)
        assertFalse(r.diagnostic.available)
        assertEquals(Source.NONE, r.diagnostic.source)
        // one direction unsupported is still unsupported
        assertNull(collector(Fixtures.emptyTree(), traffic = FakeTraffic(10, unsupported)).sample().value)
    }

    @Test fun splitMobileSumsToTotalAndClampsMobileAboveTotal() {
        val t = FakeTraffic(1000, 2000, 300, 500)
        val r = collector(Fixtures.emptyTree(), traffic = t, split = true).sample().value!!
        assertEquals(listOf("mobile", "non-mobile"), r.map { it.name })
        assertEquals(1000L, r.sumOf { it.rxBytesTotal })
        assertEquals(2000L, r.sumOf { it.txBytesTotal })
        assertEquals(700L, r[1].rxBytesTotal)
        // non-atomic read: mobile momentarily larger than total
        val c = collector(Fixtures.emptyTree(), traffic = FakeTraffic(1000, 2000, 1500, 100), split = true)
        val x = c.sample().value!!
        assertEquals(1000L, x.sumOf { it.rxBytesTotal })
        assertEquals(2000L, x.sumOf { it.txBytesTotal })
    }

    @Test fun wifiOnlyDeviceWithUnsupportedMobileReportsTotalOnly() {
        val r = collector(Fixtures.emptyTree(), traffic = FakeTraffic(1000, 2000, unsupported, unsupported), split = true).sample().value!!
        assertEquals(listOf("total"), r.map { it.name })
    }

    @Test fun counterResetNeverGoesBackwards() {
        val t = FakeTraffic(1_000_000, 500_000)
        val c = collector(Fixtures.emptyTree(), traffic = t)
        assertEquals(1_000_000L, c.sample().value!![0].rxBytesTotal)
        t.rx = 1_500_000; t.tx = 600_000
        assertEquals(1_500_000L, c.sample().value!![0].rxBytesTotal)
        // reset: raw counter restarts near zero; traffic since reset (2_000) is added on top of the pre-reset total
        t.rx = 2_000; t.tx = 100
        val after = c.sample().value!![0]
        assertEquals(1_502_000L, after.rxBytesTotal)
        assertEquals(600_100L, after.txBytesTotal)
        t.rx = 3_000
        assertEquals(1_503_000L, c.sample().value!![0].rxBytesTotal)
    }

    @Test fun thirtyTwoBitStyleWrapIsBridgedApproximately() {
        val t = FakeTraffic(4_294_967_000L, 10)
        val c = collector(Fixtures.emptyTree(), traffic = t)
        c.sample()
        t.rx = 500 // wrapped past 2^32
        val v = c.sample().value!![0].rxBytesTotal
        assertTrue("monotonic across wrap: $v", v >= 4_294_967_000L)
        assertTrue("error bounded by < 1 KB: $v", v - (4_294_967_296L + 500) < 1024)
    }

    @Test fun realTrafficStatsUnderRobolectricShadow() {
        ShadowTrafficStats.setTotalRxBytes(123_456)
        ShadowTrafficStats.setTotalTxBytes(654_321)
        ShadowTrafficStats.setMobileRxBytes(1_000)
        ShadowTrafficStats.setMobileTxBytes(2_000)
        val c = NetworkCollector(Fixtures.files(Fixtures.emptyTree()), TrafficSource.System, splitMobile = true) { emptyList() }
        val r = c.sample().value!!
        assertEquals(listOf("mobile", "non-mobile"), r.map { it.name })
        assertEquals(123_456L, r.sumOf { it.rxBytesTotal })
        assertEquals(654_321L, r.sumOf { it.txBytesTotal })
        ShadowTrafficStats.restoreDefaults()
    }

    @Test fun exceptionsEverywhereAreContained() {
        val r = collector(Fixtures.scenario("open"), ExplodingReader, object : TrafficSource {
            override fun totalRx(): Long = throw SecurityException("no")
            override fun totalTx(): Long = throw SecurityException("no")
            override fun mobileRx(): Long = throw SecurityException("no")
            override fun mobileTx(): Long = throw SecurityException("no")
        }).sample()
        assertNull(r.value)
        assertFalse(r.diagnostic.available)
    }
}
