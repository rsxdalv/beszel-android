package dev.beszel.agent.collect

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build

/**
 * Uptime = `SystemClock.elapsedRealtime()`, i.e. CLOCK_BOOTTIME: it keeps counting during deep sleep, so it
 * matches "time since the phone booted" (what a user expects), not "time the CPU was awake"
 * (`uptimeMillis`). Always available.
 */
class UptimeCollector(private val clock: CollectorClock) {
    fun sample(): Reading<Long> {
        val s = clock.elapsedRealtimeMs() / 1000
        return Reading(s.coerceAtLeast(0), MetricDiagnostic(Metric.UPTIME, Source.ELAPSED_REALTIME, true, note = "includes deep sleep"))
    }
}

internal object LoadAvgParser {
    /** "0.52 0.58 0.59 1/467 12345" -> [0.52, 0.58, 0.59]; null on anything malformed. */
    fun parse(text: String): List<Double>? {
        val p = text.trim().split(Regex("\\s+"))
        if (p.size < 3) return null
        val v = p.take(3).map { it.toDoubleOrNull() ?: return null }
        if (v.any { !it.isFinite() || it < 0 || it > 1e6 }) return null
        return v
    }
}

/**
 * Load average from `/proc/loadavg`. AOSP sepolicy has `neverallow all_untrusted_apps proc_loadavg`, so on any
 * stock device this is null for a normal app; it works only where the file is readable (rooted/emulator).
 * There is no other legitimate source, so no estimate is attempted.
 */
class LoadAvgCollector(private val files: SafeFiles) {
    fun sample(): Reading<List<Double>> {
        val v = files.readText(files.proc("loadavg"), 4096)?.let { LoadAvgParser.parse(it) }
        return if (v != null) {
            Reading(v, MetricDiagnostic(Metric.LOAD_AVERAGE, Source.PROC_LOADAVG, true))
        } else {
            Reading(null, MetricDiagnostic(Metric.LOAD_AVERAGE, Source.NONE, false, note = "/proc/loadavg blocked by SELinux for apps"))
        }
    }
}

/**
 * Wi-Fi signal strength in dBm, never requiring location permission (RSSI is not location-sensitive; SSID/BSSID are,
 * and we never read them). Needs only the normal permissions ACCESS_NETWORK_STATE and ACCESS_WIFI_STATE.
 * Chain: active network's `NetworkCapabilities.transportInfo as WifiInfo` (API 29+, the non-deprecated route on 31+)
 * -> `WifiManager.getConnectionInfo()` (deprecated in API 31 but still returns RSSI). Anything outside
 * -126..0 dBm (e.g. -127 "invalid") is treated as not connected. The interface name is not exposed by WifiInfo, so the
 * conventional "wlan0" key is used.
 */
class WifiCollector(private val context: Context?, private val ifaceName: String = "wlan0") {

    fun sample(): Reading<Map<String, Int>> {
        val tried = ArrayList<String>()
        fromCapabilities()?.let {
            return Reading(mapOf(ifaceName to it), MetricDiagnostic(Metric.WIFI_RSSI, Source.WIFI_NETWORK_CAPABILITIES, true))
        }
        tried += "active network is not Wi-Fi or exposes no RSSI"
        fromWifiManager()?.let {
            return Reading(mapOf(ifaceName to it), MetricDiagnostic(Metric.WIFI_RSSI, Source.WIFI_MANAGER, true, tried = tried))
        }
        tried += "WifiManager: not connected, disabled, or permission missing"
        return Reading(null, MetricDiagnostic(Metric.WIFI_RSSI, Source.NONE, false, note = "not connected to Wi-Fi", tried = tried))
    }

    private fun valid(rssi: Int): Int? = rssi.takeIf { it in -126..0 }

    private fun fromCapabilities(): Int? = guarded {
        if (Build.VERSION.SDK_INT < 29) return@guarded null
        val cm = context?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return@guarded null
        val net = cm.activeNetwork ?: return@guarded null
        val caps = cm.getNetworkCapabilities(net) ?: return@guarded null
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return@guarded null
        (caps.transportInfo as? WifiInfo)?.rssi?.let { valid(it) }
            ?: caps.signalStrength.takeIf { it != NetworkCapabilities.SIGNAL_STRENGTH_UNSPECIFIED }?.let { valid(it) }
    }

    @Suppress("DEPRECATION")
    private fun fromWifiManager(): Int? = guarded {
        val wm = context?.applicationContext?.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return@guarded null
        if (!wm.isWifiEnabled) return@guarded null
        valid(wm.connectionInfo.rssi)
    }
}
