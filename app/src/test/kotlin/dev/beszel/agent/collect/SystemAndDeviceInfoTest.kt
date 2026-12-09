package dev.beszel.agent.collect

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowWifiInfo

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SystemAndDeviceInfoTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    // ---- uptime / load -----------------------------------------------------------------------------------------------

    @Test fun uptimeIsElapsedRealtimeInSeconds() {
        val r = UptimeCollector(FakeClock(elapsed = 3_600_999)).sample()
        assertEquals(3600L, r.value)
        assertEquals(Source.ELAPSED_REALTIME, r.diagnostic.source)
        assertTrue(r.diagnostic.note!!.contains("deep sleep"))
    }

    @Test fun loadAvgParsedWhenReadable() {
        val r = LoadAvgCollector(Fixtures.files(Fixtures.scenario("open"))).sample()
        assertEquals(listOf(4.52, 3.88, 3.21), r.value)
        assertEquals(Source.PROC_LOADAVG, r.diagnostic.source)
    }

    @Test fun loadAvgNullWhenBlockedOrMalformed() {
        val tree = Fixtures.scenario("locked")
        val denied = LoadAvgCollector(Fixtures.files(tree, DenyingReader(listOf(File(tree, "proc/loadavg"))))).sample()
        assertNull(denied.value)
        assertFalse(denied.diagnostic.available)
        for (junk in listOf("", "x y z", "1.0 2.0", "NaN 1 2", "-1 0 0", "1e400 1 1", "\u0000")) {
            assertNull("junk: $junk", LoadAvgParser.parse(junk))
        }
        assertEquals(listOf(0.0, 0.01, 0.05), LoadAvgParser.parse("0.00 0.01 0.05 1/100 5\n"))
    }

    // ---- Wi-Fi -------------------------------------------------------------------------------------------------------

    private fun connectedWifiManager(rssi: Int, enabled: Boolean = true) {
        val wm = context.getSystemService(Context.WIFI_SERVICE) as WifiManager
        @Suppress("DEPRECATION") wm.isWifiEnabled = enabled
        val info = ShadowWifiInfo.newInstance()
        shadowOf(info).setRssi(rssi)
        shadowOf(wm).setConnectionInfo(info)
    }

    @Test fun rssiFromWifiManagerWithoutLocationPermission() {
        connectedWifiManager(-57)
        val r = WifiCollector(context).sample()
        assertEquals(mapOf("wlan0" to -57), r.value)
        assertEquals(Source.WIFI_MANAGER, r.diagnostic.source)
    }

    @Test fun invalidOrDisabledWifiIsEmptyNotMinus127() {
        connectedWifiManager(-127)
        assertNull(WifiCollector(context).sample().value)
        connectedWifiManager(5) // positive dBm is nonsense
        assertNull(WifiCollector(context).sample().value)
        connectedWifiManager(-60, enabled = false)
        assertNull(WifiCollector(context).sample().value)
        assertNull(WifiCollector(null).sample().value)
    }

    @Test fun rssiPreferredFromNetworkCapabilitiesTransportInfo() {
        connectedWifiManager(-90) // the fallback would give -90; the capabilities path must win with -48
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val info = ShadowWifiInfo.newInstance().also { shadowOf(it).setRssi(-48) }
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadowOf(caps).setTransportInfo(info as WifiInfo)
        val net = cm.activeNetwork
        println("robolectric activeNetwork = $net")
        if (net == null) {
            assertEquals(mapOf("wlan0" to -90), WifiCollector(context).sample().value)
            return
        }
        shadowOf(cm).setNetworkCapabilities(net, caps)
        val r = WifiCollector(context).sample()
        assertEquals(mapOf("wlan0" to -48), r.value)
        assertEquals(Source.WIFI_NETWORK_CAPABILITIES, r.diagnostic.source)
    }

    // ---- DeviceInfo --------------------------------------------------------------------------------------------------

    private val pixel = BuildFacts(
        sdkInt = 34, release = "14", manufacturer = "Google", model = "Pixel 7", hardware = "panther",
        supportedAbis = listOf("arm64-v8a", "armeabi-v7a", "armeabi"), socManufacturer = "Google", socModel = "Tensor G2",
        kernel = "5.10.177-android13-4-00003-g7c3a5b0b8c0e-ab10224139\n",
    )

    private fun info(tree: File, facts: BuildFacts = pixel, reader: TextReader = TextReader.Default, procs: Int = 8) =
        DeviceInfoCollector(context, Fixtures.files(tree, reader), MemoryCollector(Fixtures.files(tree, reader), context), facts) { procs }

    @Test fun deviceInfoOnPixel() {
        Settings.Global.putString(context.contentResolver, Settings.Global.DEVICE_NAME, "Alice's Pixel 7")
        val d = info(Fixtures.scenario("locked")).collect()
        assertEquals("Alice-s-Pixel-7", d.hostname)
        assertEquals("Android 14 (API 34)", d.osName)
        assertEquals("5.10.177-android13-4-00003-g7c3a5b0b8c0e-ab10224139", d.kernel)
        assertEquals("arm64", d.arch)
        assertEquals("Google Tensor G2", d.cpuModel)
        assertEquals(8, d.threads)
        assertEquals(8, d.cores)
        assertEquals(7653344L * 1024, d.memoryTotalBytes)
        assertEquals("Google Pixel 7", d.deviceModel)
    }

    @Test fun hostnameFallsBackToModelThenGeneric() {
        Settings.Global.putString(context.contentResolver, Settings.Global.DEVICE_NAME, null)
        assertEquals("Pixel-7", info(Fixtures.emptyTree()).hostname())
        assertEquals("android", info(Fixtures.emptyTree(), pixel.copy(model = "")).hostname())
        Settings.Global.putString(context.contentResolver, Settings.Global.DEVICE_NAME, "   ")
        assertEquals("Pixel-7", info(Fixtures.emptyTree()).hostname())
    }

    @Test fun sanitizeHostname() {
        val s = DeviceInfoCollector.Companion::sanitizeHostname
        assertEquals("Galaxy-S23-Ultra", s("Galaxy S23 Ultra"))
        assertEquals("my-phone.local", s("my-phone.local"))
        assertEquals("a-b", s("a\n\t b"))
        assertEquals("", s("\u0000\u0001"))
        assertEquals("", s("   "))
        assertEquals("", s(null))
        assertEquals("Telefon-Mueller", s("Telefon Müller".replace("ü", "ue")))
        assertEquals(63, s("x".repeat(500)).length)
        assertEquals("phone", s("--phone--"))
        assertEquals("", s("日本語"))
    }

    @Test fun cpuModelChain() {
        // 1. SoC properties (API 31+)
        assertEquals("Google Tensor G2", info(Fixtures.scenario("locked")).cpuModel())
        // maker already in the model string: not duplicated
        assertEquals("Qualcomm SM8550", info(Fixtures.emptyTree(), pixel.copy(socManufacturer = "Qualcomm", socModel = "Qualcomm SM8550")).cpuModel())
        // 2. /proc/cpuinfo Hardware (readable; present on some kernels)
        val noSoc = pixel.copy(socManufacturer = null, socModel = null, sdkInt = 30)
        assertEquals("Qualcomm Technologies, Inc SM8550", info(Fixtures.scenario("open"), noSoc).cpuModel())
        // "unknown" SoC strings are ignored
        assertEquals("Qualcomm Technologies, Inc SM8550", info(Fixtures.scenario("open"), pixel.copy(socModel = "unknown")).cpuModel())
        // 3. arm64 cpuinfo has no model text ("processor : 0" is just an index) -> Build.HARDWARE
        assertEquals("panther", info(Fixtures.scenario("locked"), noSoc).cpuModel())
        // 4. nothing at all -> Build.HARDWARE as well
        assertEquals("panther", info(Fixtures.emptyTree(), noSoc).cpuModel())
    }

    @Test fun cpuInfoParserPreference() {
        assertEquals("Foo SoC", CpuInfoParser.parseModel("processor : 0\nmodel name : ARMv7 Processor rev 4 (v7l)\nHardware : Foo SoC\n"))
        assertEquals("ARMv7 Processor rev 4 (v7l)", CpuInfoParser.parseModel("processor : 0\nmodel name : ARMv7 Processor rev 4 (v7l)\n"))
        assertNull(CpuInfoParser.parseModel("processor : 0\nprocessor : 1\n"))
        assertNull(CpuInfoParser.parseModel(""))
        assertNull(CpuInfoParser.parseModel("Hardware :\n"))
    }

    @Test fun archMapping() {
        fun arch(vararg abis: String) = info(Fixtures.emptyTree(), pixel.copy(supportedAbis = abis.toList())).arch()
        assertEquals("arm64", arch("arm64-v8a", "armeabi-v7a"))
        assertEquals("arm", arch("armeabi-v7a", "armeabi"))
        assertEquals("amd64", arch("x86_64", "x86", "arm64-v8a"))
        assertEquals("386", arch("x86"))
        assertEquals("weird", arch("weird"))
    }

    @Test fun threadsFromPresentRangeElseAvailableProcessors() {
        assertEquals(8, info(Fixtures.scenario("locked"), procs = 4).threadCount())
        assertEquals(4, info(Fixtures.emptyTree(), procs = 4).threadCount())
        val t = Fixtures.emptyTree()
        Fixtures.write(t, "sys/devices/system/cpu/present", "0-3,6-7\n")
        assertEquals(6, info(t, procs = 4).threadCount())
        for (junk in listOf("garbage", "5-2", "0-99999", "", "a-b")) {
            Fixtures.write(t, "sys/devices/system/cpu/present", junk)
            assertEquals("junk: $junk", 4, info(t, procs = 4).threadCount())
        }
        assertEquals(1, info(Fixtures.emptyTree(), procs = 0).threadCount())
    }

    @Test fun deviceModelDedupesManufacturerPrefix() {
        assertEquals("Samsung SM-S918B", info(Fixtures.emptyTree(), pixel.copy(manufacturer = "samsung", model = "SM-S918B")).deviceModel())
        assertEquals("Xiaomi 2201123G", info(Fixtures.emptyTree(), pixel.copy(manufacturer = "Xiaomi", model = "Xiaomi 2201123G")).deviceModel())
    }

    @Test fun deviceInfoSurvivesTotalLockdown() {
        val d = info(Fixtures.scenario("open"), pixel.copy(socModel = null, socManufacturer = null), ExplodingReader).collect()
        assertEquals(8, d.threads)
        assertEquals(0L, d.memoryTotalBytes) // unknown stays 0 rather than a guess (no ActivityManager figure in this shadow)
        assertEquals("panther", d.cpuModel)
    }
}
