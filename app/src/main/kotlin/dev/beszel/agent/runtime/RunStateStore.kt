package dev.beszel.agent.runtime

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences

/** Result of the most recent SLEEPY window, persisted so the UI can show it after the process died. */
data class StoredWindow(
    val atMs: Long,
    /** [dev.beszel.core.WindowEnd] name, or CONFIG_INVALID / INTERRUPTED for failures that never reached the core. */
    val end: String,
    val dataRequests: Int,
    val requests: Int,
    val durationMs: Long,
    val error: String?,
    /** PERIODIC, CHAIN or WAKE_NOW. */
    val trigger: String,
) {
    val ok: Boolean get() = end == "SERVED"
}

/** Non-secret runtime facts that must outlive the process: last window, rate baseline, diagnostics text, service errors. */
// commit(): results must hit the disk before a worker process can be killed (see SettingsStore).
@SuppressLint("ApplySharedPref")
class RunStateStore(context: Context) {
    private val prefs: SharedPreferences = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    // ---- last window ----
    fun lastWindow(): StoredWindow? {
        if (!prefs.contains(K_W_AT)) return null
        return StoredWindow(
            atMs = prefs.getLong(K_W_AT, 0),
            end = prefs.getString(K_W_END, "") ?: "",
            dataRequests = prefs.getInt(K_W_DATA, 0),
            requests = prefs.getInt(K_W_REQ, 0),
            durationMs = prefs.getLong(K_W_DUR, 0),
            error = prefs.getString(K_W_ERR, null),
            trigger = prefs.getString(K_W_TRIG, "") ?: "",
        )
    }

    fun saveWindow(w: StoredWindow) {
        prefs.edit()
            .putLong(K_W_AT, w.atMs).putString(K_W_END, w.end).putInt(K_W_DATA, w.dataRequests).putInt(K_W_REQ, w.requests)
            .putLong(K_W_DUR, w.durationMs).putString(K_W_ERR, w.error).putString(K_W_TRIG, w.trigger)
            .putInt(K_W_COUNT, prefs.getInt(K_W_COUNT, 0) + 1)
            .commit()
    }

    fun windowCount(): Int = prefs.getInt(K_W_COUNT, 0)

    // ---- rate baseline (network/disk counters) between windows ----
    fun saveBaseline(serialized: String, atMs: Long) {
        prefs.edit().putString(K_BASE, serialized).putLong(K_BASE_AT, atMs).commit()
    }

    /** The stored baseline, or null if none or older than [maxAgeMs]. */
    fun baseline(nowMs: Long, maxAgeMs: Long): String? {
        val s = prefs.getString(K_BASE, null) ?: return null
        val at = prefs.getLong(K_BASE_AT, 0)
        return if (nowMs - at in 0..maxAgeMs) s else null
    }

    fun clearBaseline() { prefs.edit().remove(K_BASE).remove(K_BASE_AT).commit() }

    // ---- schedule hint ----
    /** When the next window is expected (estimate written when scheduling / after each window); 0 = unknown. */
    var nextWindowAtMs: Long
        get() = prefs.getLong(K_NEXT, 0)
        set(v) { prefs.edit().putLong(K_NEXT, v).commit() }

    // ---- diagnostics text of the last sample ----
    fun saveDiagnostics(lines: List<String>, atMs: Long) {
        prefs.edit().putString(K_DIAG, lines.joinToString("\n")).putLong(K_DIAG_AT, atMs).commit()
    }

    fun diagnostics(): Pair<List<String>, Long>? {
        val s = prefs.getString(K_DIAG, null) ?: return null
        return s.split('\n').filter { it.isNotEmpty() } to prefs.getLong(K_DIAG_AT, 0)
    }

    // ---- ALWAYS_ON service problems (e.g. Android refused to start the foreground service) ----
    fun setServiceError(message: String?, atMs: Long = System.currentTimeMillis()) {
        prefs.edit().apply {
            if (message == null) remove(K_SVC_ERR).remove(K_SVC_ERR_AT) else putString(K_SVC_ERR, message).putLong(K_SVC_ERR_AT, atMs)
        }.commit()
    }

    fun serviceError(): Pair<String, Long>? = prefs.getString(K_SVC_ERR, null)?.let { it to prefs.getLong(K_SVC_ERR_AT, 0) }

    companion object {
        const val FILE = "beszel_agent_state"
        private const val K_W_AT = "w_at"
        private const val K_W_END = "w_end"
        private const val K_W_DATA = "w_data"
        private const val K_W_REQ = "w_req"
        private const val K_W_DUR = "w_dur"
        private const val K_W_ERR = "w_err"
        private const val K_W_TRIG = "w_trig"
        private const val K_W_COUNT = "w_count"
        private const val K_BASE = "baseline"
        private const val K_BASE_AT = "baseline_at"
        private const val K_NEXT = "next_window_at"
        private const val K_DIAG = "diag"
        private const val K_DIAG_AT = "diag_at"
        private const val K_SVC_ERR = "svc_err"
        private const val K_SVC_ERR_AT = "svc_err_at"
    }
}
