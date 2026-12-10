package dev.beszel.agent.settings

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.provider.Settings
import java.util.UUID

/**
 * Settings in app-private SharedPreferences (`allowBackup=false`, also excluded from device transfer).
 *
 * The token is a secret. It is stored as plain text in the app's private storage: unreadable by other apps on a normal
 * device, readable with root or on a debuggable build. Keystore-backed encryption was deliberately NOT added: the agent
 * must decrypt unattended at boot (so the key cannot require the user), which leaves root/physical access as the only
 * realistic attacker, and AndroidKeyStore cannot be exercised in unit tests here. See docs/APP.md.
 */
// commit() is deliberate: a boot receiver / restarted service may read the prefs right after a write, possibly in a process
// that is about to die, so writes must be on disk before the call returns.
@SuppressLint("ApplySharedPref")
class SettingsStore(private val context: Context) {
    private val prefs: SharedPreferences = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun load(): AgentSettings {
        val d = AgentSettings()
        return AgentSettings(
            hubUrl = prefs.getString(K_URL, d.hubUrl) ?: d.hubUrl,
            allowCleartextPublicHub = prefs.getBoolean(K_CLEARTEXT_PUBLIC, d.allowCleartextPublicHub),
            token = prefs.getString(K_TOKEN, d.token) ?: d.token,
            hubPublicKey = prefs.getString(K_KEY, d.hubPublicKey) ?: d.hubPublicKey,
            mode = runCatching { RunMode.valueOf(prefs.getString(K_MODE, d.mode.name) ?: d.mode.name) }.getOrDefault(d.mode),
            enabled = prefs.getBoolean(K_ENABLED, d.enabled),
            sleepyIntervalMin = prefs.getInt(K_INTERVAL, d.sleepyIntervalMin),
            sleepyMaxWindowSec = prefs.getInt(K_MAXWIN, d.sleepyMaxWindowSec),
            sleepyLingerSec = prefs.getInt(K_LINGER, d.sleepyLingerSec),
            keepCpuAwake = prefs.getBoolean(K_WAKELOCK, d.keepCpuAwake),
            sshEnabled = prefs.getBoolean(K_SSH, d.sshEnabled),
            sshPort = prefs.getInt(K_SSH_PORT, d.sshPort),
            sshAllowAnyNetwork = prefs.getBoolean(K_SSH_ANY_NETWORK, d.sshAllowAnyNetwork),
            startOnBoot = prefs.getBoolean(K_BOOT, d.startOnBoot),
            hubHeaders = prefs.getString(K_HEADERS, d.hubHeaders) ?: d.hubHeaders,
            deviceName = prefs.getString(K_NAME, d.deviceName) ?: d.deviceName,
        )
    }

    fun save(s: AgentSettings) {
        prefs.edit()
            .putString(K_URL, s.hubUrl.trim())
            .putBoolean(K_CLEARTEXT_PUBLIC, s.allowCleartextPublicHub)
            .putString(K_TOKEN, s.token.trim())
            .putString(K_KEY, s.hubPublicKey.trim())
            .putString(K_MODE, s.mode.name)
            .putBoolean(K_ENABLED, s.enabled)
            .putInt(K_INTERVAL, s.sleepyIntervalMin)
            .putInt(K_MAXWIN, s.sleepyMaxWindowSec)
            .putInt(K_LINGER, s.sleepyLingerSec)
            .putBoolean(K_WAKELOCK, s.keepCpuAwake)
            .putBoolean(K_SSH, s.sshEnabled)
            .putInt(K_SSH_PORT, s.sshPort)
            .putBoolean(K_SSH_ANY_NETWORK, s.sshAllowAnyNetwork)
            .putBoolean(K_BOOT, s.startOnBoot)
            .putString(K_HEADERS, s.hubHeaders.trim())
            .putString(K_NAME, s.deviceName.trim())
            .commit() // synchronous: a receiver/service may read it right after, possibly after the process was killed
    }

    fun update(f: AgentSettings.() -> AgentSettings): AgentSettings = synchronized(this) { f(load()).also { save(it) } }

    /** Only flips the user-intent flag (what the Start/Stop switch and the notification's Stop action change). */
    fun setEnabled(enabled: Boolean) {
        synchronized(this) { prefs.edit().putBoolean(K_ENABLED, enabled).commit() }
    }

    /**
     * Stable per-install input for the Beszel fingerprint (the hub binds a token to the fingerprint on first connect).
     * Created once and kept in the prefs. Preferred input is ANDROID_ID (it survives "clear data" and reinstall with the
     * same signing key, so the hub keeps recognising the phone); a random UUID otherwise. Only its hash leaves the device.
     */
    // ANDROID_ID is used on purpose: it is the only per-install-stable id that survives "clear data"; only its hash leaves the device.
    @SuppressLint("HardwareIds")
    @Synchronized
    fun fingerprintSeed(): String {
        prefs.getString(K_SEED, null)?.let { return it }
        val androidId = try {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        } catch (_: Exception) {
            null
        }
        val seed = if (!androidId.isNullOrBlank() && androidId != BROKEN_ANDROID_ID) "android-id:$androidId:${context.packageName}"
        else "uuid:${UUID.randomUUID()}"
        prefs.edit().putString(K_SEED, seed).commit()
        return seed
    }

    companion object {
        const val FILE = "beszel_agent_settings"
        private const val BROKEN_ANDROID_ID = "9774d56d682e549c"
        private const val K_URL = "hub_url"
        private const val K_CLEARTEXT_PUBLIC = "allow_cleartext_public_hub"
        private const val K_TOKEN = "token"
        private const val K_KEY = "hub_key"
        private const val K_MODE = "mode"
        private const val K_ENABLED = "enabled"
        private const val K_INTERVAL = "sleepy_interval_min"
        private const val K_MAXWIN = "sleepy_max_window_sec"
        private const val K_LINGER = "sleepy_linger_sec"
        private const val K_WAKELOCK = "keep_cpu_awake"
        private const val K_SSH = "ssh_enabled"
        private const val K_SSH_PORT = "ssh_port"
        private const val K_SSH_ANY_NETWORK = "ssh_allow_any_network"
        private const val K_BOOT = "start_on_boot"
        private const val K_HEADERS = "hub_headers"
        private const val K_NAME = "device_name"
        private const val K_SEED = "install_seed"
    }
}
