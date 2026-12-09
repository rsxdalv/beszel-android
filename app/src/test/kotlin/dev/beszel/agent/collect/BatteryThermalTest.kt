package dev.beszel.agent.collect

import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import android.os.PowerManager
import androidx.test.core.app.ApplicationProvider
import dev.beszel.core.BatteryState
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BatteryThermalTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun battery(level: Int?, scale: Int? = 100, status: Int? = BatteryManager.BATTERY_STATUS_DISCHARGING,
                        tenthsC: Int? = 312, present: Boolean? = true): Intent = Intent(Intent.ACTION_BATTERY_CHANGED).apply {
        level?.let { putExtra(BatteryManager.EXTRA_LEVEL, it) }
        scale?.let { putExtra(BatteryManager.EXTRA_SCALE, it) }
        status?.let { putExtra(BatteryManager.EXTRA_STATUS, it) }
        tenthsC?.let { putExtra(BatteryManager.EXTRA_TEMPERATURE, it) }
        present?.let { putExtra(BatteryManager.EXTRA_PRESENT, it) }
    }

    // ---- battery ----------------------------------------------------------------------------------------------

    @Test fun readsStickyBroadcastWithoutAnyReceiverLeftBehind() {
        @Suppress("DEPRECATION")
        context.sendStickyBroadcast(battery(87, 100, BatteryManager.BATTERY_STATUS_CHARGING, 312))
        val r = BatteryCollector(context).sample()
        assertEquals(Source.BATTERY_BROADCAST, r.diagnostic.source)
        val b = r.value!!
        assertEquals(87, b.percent)
        assertEquals(BatteryState.CHARGING, b.state)
        assertEquals(31.2, b.temperatureC!!, 1e-9)
    }

    @Test fun percentIsLevelOverScaleRounded() {
        assertEquals(33, BatteryCollector.fromIntent(battery(1, 3))!!.percent)
        assertEquals(67, BatteryCollector.fromIntent(battery(2, 3))!!.percent)
        assertEquals(50, BatteryCollector.fromIntent(battery(127, 254))!!.percent)
        assertEquals(100, BatteryCollector.fromIntent(battery(100, 100))!!.percent)
        assertEquals(100, BatteryCollector.fromIntent(battery(150, 100))!!.percent) // misreporting firmware: clamped
    }

    @Test fun statusMapping() {
        val m = mapOf(
            BatteryManager.BATTERY_STATUS_CHARGING to BatteryState.CHARGING,
            BatteryManager.BATTERY_STATUS_DISCHARGING to BatteryState.DISCHARGING,
            BatteryManager.BATTERY_STATUS_NOT_CHARGING to BatteryState.IDLE,
            BatteryManager.BATTERY_STATUS_FULL to BatteryState.FULL,
            BatteryManager.BATTERY_STATUS_UNKNOWN to BatteryState.UNKNOWN,
            42 to BatteryState.UNKNOWN,
        )
        for ((raw, expected) in m) assertEquals("status $raw", expected, BatteryCollector.fromIntent(battery(50, status = raw))!!.state)
        assertEquals(BatteryState.UNKNOWN, BatteryCollector.fromIntent(battery(50, status = null))!!.state)
    }

    @Test fun unusableIntentsYieldNullNotZeroPercent() {
        assertNull("no battery present", BatteryCollector.fromIntent(battery(50, present = false)))
        assertNull(BatteryCollector.fromIntent(battery(null)))
        assertNull(BatteryCollector.fromIntent(battery(-1)))
        assertNull(BatteryCollector.fromIntent(battery(50, scale = 0)))
        assertNull(BatteryCollector.fromIntent(battery(50, scale = null)))
        assertNull(BatteryCollector.fromIntent(Intent(Intent.ACTION_BATTERY_CHANGED)))
    }

    @Test fun temperatureMissingOrAbsurdIsNull() {
        assertNull(BatteryCollector.fromIntent(battery(50, tenthsC = null))!!.temperatureC)
        assertNull(BatteryCollector.fromIntent(battery(50, tenthsC = 99999))!!.temperatureC)
        assertEquals(-5.5, BatteryCollector.fromIntent(battery(50, tenthsC = -55))!!.temperatureC!!, 1e-9)
    }

    @Test fun nullContextIsUnavailable() {
        val r = BatteryCollector(null).sample()
        assertNull(r.value)
        assertFalse(r.diagnostic.available)
    }

    // ---- thermal parsing ------------------------------------------------------------------------------------------

    @Test fun milliDegreesVsDegreesVsGarbage() {
        assertEquals(45.0, ThermalParser.toCelsius(45000)!!, 1e-9)
        assertEquals(41.3, ThermalParser.toCelsius(41300)!!, 1e-9)
        assertEquals(45.0, ThermalParser.toCelsius(45)!!, 1e-9)       // whole degrees (some vendor drivers)
        assertEquals(-5.0, ThermalParser.toCelsius(-5000)!!, 1e-9)
        assertEquals(1.0, ThermalParser.toCelsius(1000)!!, 1e-9)
        assertNull("ambiguous 150..1000 range is rejected, never guessed", ThermalParser.toCelsius(450))
        assertNull("unpopulated zone", ThermalParser.toCelsius(0))
        assertNull("sensor-error sentinel", ThermalParser.toCelsius(-274000))
        assertNull("200 C is not a phone temperature", ThermalParser.toCelsius(200000))
        assertNull(ThermalParser.toCelsius(Long.MAX_VALUE))
        assertNull(ThermalParser.toCelsius(Long.MIN_VALUE))
    }

    // ---- thermal collector ------------------------------------------------------------------------------------------

    @Test fun zonesInMilliDegreesWithDuplicateNamesAndBadValues() {
        val tree = Fixtures.scenario("open")
        val r = ThermalCollector(Fixtures.files(tree), FakeClock()).sample(batteryTempC = 31.2)
        val t = r.value!!
        assertEquals(Source.THERMAL_ZONES, r.diagnostic.source)
        assertEquals(41.3, t["cpu-0-0-usr"]!!, 1e-9)
        assertEquals(40.1, t["cpu-0-0-usr-7"]!!, 1e-9) // duplicate type gets the zone index
        assertEquals(43.9, t["cpu-1-2-usr"]!!, 1e-9)
        assertEquals(29.5, t["battery"]!!, 1e-9)        // the zone wins over the broadcast value
        assertFalse(t.containsKey("xo-therm"))            // -274 C
        assertFalse(t.containsKey("pa-therm0"))           // 0
        assertEquals(6, t.size)
    }

    @Test fun lockedDownUsesBatteryTemperatureOnly() {
        val tree = Fixtures.scenario("locked")
        val reader = DenyingReader(listOf(File(tree, "sys/class/thermal")))
        val r = ThermalCollector(Fixtures.files(tree, reader), FakeClock()).sample(batteryTempC = 31.2)
        assertEquals(mapOf("battery" to 31.2), r.value)
        assertEquals(Source.BATTERY_TEMPERATURE, r.diagnostic.source)
        assertEquals("battery only", r.diagnostic.note)
    }

    @Test fun batteryAddedAlongsideZonesThatLackOne() {
        val tree = Fixtures.emptyTree()
        Fixtures.write(tree, "sys/class/thermal/thermal_zone0/type", "soc\n")
        Fixtures.write(tree, "sys/class/thermal/thermal_zone0/temp", "50000\n")
        val t = ThermalCollector(Fixtures.files(tree), FakeClock()).sample(33.0).value!!
        assertEquals(mapOf("soc" to 50.0, "battery" to 33.0), t)
    }

    @Test fun nothingAtAllIsUnavailable() {
        val r = ThermalCollector(Fixtures.files(Fixtures.emptyTree()), FakeClock()).sample(null)
        assertNull(r.value)
        assertFalse(r.diagnostic.available)
    }

    @Test fun zoneWithoutTypeFallsBackToDirectoryNameAndGarbageTempIsSkipped() {
        val tree = Fixtures.emptyTree()
        Fixtures.write(tree, "sys/class/thermal/thermal_zone0/temp", "42000\n")
        Fixtures.write(tree, "sys/class/thermal/thermal_zone1/type", "bad\n")
        Fixtures.write(tree, "sys/class/thermal/thermal_zone1/temp", "hot\n")
        Fixtures.write(tree, "sys/class/thermal/thermal_zonefoo/temp", "1\n")
        Fixtures.write(tree, "sys/class/thermal/cooling_device0/cur_state", "0\n")
        val t = ThermalCollector(Fixtures.files(tree), FakeClock()).sample(null).value!!
        assertEquals(mapOf("thermal_zone0" to 42.0), t)
    }

    @Test fun timeBudgetBoundsTheWorkOnSlowSysfs() {
        val tree = Fixtures.emptyTree()
        for (i in 0 until 30) {
            Fixtures.write(tree, "sys/class/thermal/thermal_zone$i/type", "z$i\n")
            Fixtures.write(tree, "sys/class/thermal/thermal_zone$i/temp", "40000\n")
        }
        val clock = FakeClock()
        val slow = TextReader { f, max -> clock.elapsed += 20; TextReader.Default.read(f, max) } // each read costs 20 ms
        val t = ThermalCollector(Fixtures.files(tree, slow), clock, budgetMs = 100).sample(null).value!!
        assertTrue("stopped early: ${t.size}", t.size in 1..4)
    }

    @Test fun thermalStatusIsReportedAsStatusNotTemperature() {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        shadowOf(pm).setCurrentThermalStatus(PowerManager.THERMAL_STATUS_SEVERE)
        assertEquals("SEVERE", thermalStatusName(context))
        shadowOf(pm).setCurrentThermalStatus(PowerManager.THERMAL_STATUS_NONE)
        assertEquals("NONE", thermalStatusName(context))
        assertNotNull(thermalStatusName(context))
        assertNull(thermalStatusName(null))
    }
}
