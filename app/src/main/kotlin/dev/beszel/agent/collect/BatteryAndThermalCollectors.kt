package dev.beszel.agent.collect

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import dev.beszel.core.BatteryReading
import dev.beszel.core.BatteryState

/**
 * Battery from the sticky `ACTION_BATTERY_CHANGED` broadcast (`registerReceiver(null, filter)`):
 * no permission, no receiver left registered, works on every API level and every device.
 * `percent = round(level * 100 / scale)`, temperature is reported in tenths of a degree Celsius.
 * Returns null when the device has no battery (`EXTRA_PRESENT=false`) or the extras are unusable.
 */
class BatteryCollector(private val context: Context?) {

    fun sample(): Reading<BatteryReading> {
        val intent = guarded {
            context?.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }
        val r = intent?.let { fromIntent(it) }
        return if (r != null) {
            Reading(r, MetricDiagnostic(Metric.BATTERY, Source.BATTERY_BROADCAST, true))
        } else {
            Reading(null, MetricDiagnostic(Metric.BATTERY, Source.NONE, false,
                note = if (intent == null) "no battery broadcast" else "no battery present or unusable extras"))
        }
    }

    companion object {
        fun fromIntent(i: Intent): BatteryReading? {
            if (!i.getBooleanExtra(BatteryManager.EXTRA_PRESENT, true)) return null
            val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            if (level < 0 || scale <= 0) return null
            val percent = Math.round(level.toDouble() * 100.0 / scale).toInt().coerceIn(0, 100)
            val state = when (i.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)) {
                BatteryManager.BATTERY_STATUS_CHARGING -> BatteryState.CHARGING
                BatteryManager.BATTERY_STATUS_DISCHARGING -> BatteryState.DISCHARGING
                BatteryManager.BATTERY_STATUS_NOT_CHARGING -> BatteryState.IDLE
                BatteryManager.BATTERY_STATUS_FULL -> BatteryState.FULL
                else -> BatteryState.UNKNOWN
            }
            val tenths = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            val temp = if (tenths == Int.MIN_VALUE) null else (tenths / 10.0).takeIf { it in -40.0..150.0 }
            return BatteryReading(percent, state, temp)
        }
    }
}

internal object ThermalParser {
    /**
     * Linux thermal sysfs reports milli-degrees C (45000 = 45 C). A few vendor drivers report whole degrees (45).
     * Values in between are ambiguous (tenths? garbage?) and are rejected, as are 0 (unpopulated zone),
     * and anything outside -40..150 C. Never guesses.
     */
    fun toCelsius(raw: Long): Double? {
        val c = when {
            raw == 0L -> return null
            kotlin.math.abs(raw) >= 1000 -> raw / 1000.0
            kotlin.math.abs(raw) <= 150 -> raw.toDouble()
            else -> return null
        }
        return c.takeIf { it > -40.0 && it < 150.0 }
    }
}

/**
 * Temperatures. Chain:
 *  1. `/sys/class/thermal/thermal_zone*` `type` + `temp`. The platform grants apps no access to `sysfs_thermal`
 *     (not in AOSP sepolicy; vendors label it), so on stock Android 8+ this is blocked, hence usually empty.
 *  2. Battery temperature (from the battery broadcast), keyed "battery" (skipped if a zone is already named "battery").
 * `PowerManager.getCurrentThermalStatus()` is NOT a temperature; it is surfaced only in diagnostics.
 * `HardwarePropertiesManager.getDeviceTemperatures` needs a system/VR/device-owner caller and is not used.
 */
class ThermalCollector(
    private val files: SafeFiles,
    private val clock: CollectorClock,
    private val budgetMs: Long = 60,
) {
    fun sample(batteryTempC: Double?): Reading<Map<String, Double>> {
        val tried = ArrayList<String>()
        val zones = readZones()
        val out = LinkedHashMap<String, Double>(zones)
        var source = if (zones.isNotEmpty()) Source.THERMAL_ZONES else Source.NONE
        if (zones.isEmpty()) tried += "/sys/class/thermal unreadable or empty"
        if (batteryTempC != null && "battery" !in out) {
            out["battery"] = batteryTempC
            if (source == Source.NONE) source = Source.BATTERY_TEMPERATURE
        }
        if (out.isEmpty()) {
            return Reading(null, MetricDiagnostic(Metric.TEMPERATURE, Source.NONE, false, tried = tried))
        }
        val note = if (source == Source.BATTERY_TEMPERATURE) "battery only" else null
        return Reading(out, MetricDiagnostic(Metric.TEMPERATURE, source, true, note = note, tried = tried))
    }

    private fun readZones(): Map<String, Double> {
        val names = files.list(files.sys("class/thermal")) ?: return emptyMap()
        val start = clock.elapsedRealtimeMs()
        val out = LinkedHashMap<String, Double>()
        val zoneDirs = names.mapNotNull { n -> ZONE.matchEntire(n)?.let { n to it.groupValues[1].toInt() } }
            .sortedBy { it.second }.take(64)
        for ((dir, idx) in zoneDirs) {
            if (clock.elapsedRealtimeMs() - start > budgetMs) break
            val c = files.readLong(files.sys("class/thermal/$dir/temp"))?.let { ThermalParser.toCelsius(it) } ?: continue
            val type = files.readLine(files.sys("class/thermal/$dir/type"))?.take(48)?.takeIf { it.isNotBlank() } ?: dir
            val key = if (type in out) "$type-$idx" else type
            out[key] = Math.round(c * 10.0) / 10.0
        }
        return out
    }

    private companion object {
        val ZONE = Regex("thermal_zone(\\d+)")
    }
}

/** `PowerManager.getCurrentThermalStatus()` as a name (API 29+); diagnostics only. */
internal fun thermalStatusName(context: Context?): String? = guarded {
    if (Build.VERSION.SDK_INT < 29) return@guarded null
    val pm = context?.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return@guarded null
    when (pm.currentThermalStatus) {
        PowerManager.THERMAL_STATUS_NONE -> "NONE"
        PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT"
        PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE"
        PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
        PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
        PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY"
        PowerManager.THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN"
        else -> null
    }
}
