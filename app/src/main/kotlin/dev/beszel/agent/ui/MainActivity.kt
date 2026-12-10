package dev.beszel.agent.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputLayout
import dev.beszel.agent.R
import dev.beszel.agent.graph
import dev.beszel.agent.runtime.DiagnosticsText
import dev.beszel.agent.runtime.LiveState
import dev.beszel.agent.runtime.StoredWindow
import dev.beszel.agent.service.StatusText
import dev.beszel.agent.settings.AgentSettings
import dev.beszel.agent.settings.Field
import dev.beszel.agent.settings.RunMode
import dev.beszel.agent.settings.SettingsValidator
import dev.beszel.agent.settings.ValidationResult
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * The single screen: status card, mode, run switch, settings form, Android/battery helpers, diagnostics.
 * It holds no state of its own beyond what the form shows; the truth is in [dev.beszel.agent.settings.SettingsStore],
 * [dev.beszel.agent.runtime.RunStateStore] and the in-process [dev.beszel.agent.runtime.StatusBus].
 */
class MainActivity : AppCompatActivity() {
    private val g get() = applicationContext.graph

    private lateinit var tvState: TextView
    private lateinit var tvStatusDetail: TextView
    private lateinit var tvModeHelp: TextView
    private lateinit var tvNotifStatus: TextView
    private lateinit var tvBatteryStatus: TextView
    private lateinit var tvDiagnostics: TextView
    private lateinit var rgMode: android.widget.RadioGroup
    private lateinit var switchRun: MaterialSwitch
    private lateinit var switchKeepAwake: MaterialSwitch
    private lateinit var switchSsh: MaterialSwitch
    private lateinit var switchSshAnyNetwork: MaterialSwitch
    private lateinit var switchCleartextPublic: MaterialSwitch
    private lateinit var switchBoot: MaterialSwitch
    private lateinit var groupAlwaysOn: View
    private lateinit var groupSleepy: View
    private lateinit var btnNotifications: MaterialButton
    private lateinit var btnWakeNow: MaterialButton
    private lateinit var acInterval: MaterialAutoCompleteTextView
    private lateinit var etUrl: EditText
    private lateinit var etToken: EditText
    private lateinit var etKey: EditText
    private lateinit var etName: EditText
    private lateinit var etHeaders: EditText
    private lateinit var etSshPort: EditText
    private lateinit var etMaxWindow: EditText
    private lateinit var etLinger: EditText
    private lateinit var tils: Map<Field, TextInputLayout>
    private lateinit var tilUrl: TextInputLayout

    private val handler = Handler(Looper.getMainLooper())
    private var bg: ExecutorService? = null
    private var selectedIntervalMin = AgentSettings.DEFAULT_INTERVAL_MIN
    private var programmatic = false
    private var pendingEnable = false
    /** True from the moment the user flips the switch on until the agent is really enabled (or refused). */
    private var enabling = false
    private var notifRequestFromButton = false
    private var nextWindowMs: Long? = null

    private val busListener: (LiveState) -> Unit = { runOnUiThread { renderStatus() } }
    private val ticker = object : Runnable {
        override fun run() {
            refreshNextWindow()
            renderStatus()
            renderSystem()
            handler.postDelayed(this, TICK_MS)
        }
    }

    private val notifPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        renderSystem()
        if (pendingEnable) {
            pendingEnable = false
            doEnable() // the service runs without the permission; the notification is just hidden
        } else if (!granted && notifRequestFromButton) {
            openAppNotificationSettings()
        }
        notifRequestFromButton = false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The form holds the token and header secrets: keep them out of screenshots, screen recordings and the recents thumbnail.
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(R.layout.activity_main)
        bindViews()
        fillForm(g.settings.load())
        wireListeners()
        renderStatus()
        renderSystem()
        renderDiagnostics()
    }

    override fun onStart() {
        super.onStart()
        bg = Executors.newSingleThreadExecutor { r -> Thread(r, "beszel-ui-bg").apply { isDaemon = true } }
        g.bus.addListener(busListener)
        handler.post(ticker)
    }

    override fun onStop() {
        handler.removeCallbacks(ticker)
        g.bus.removeListener(busListener)
        bg?.shutdownNow()
        bg = null
        super.onStop()
    }

    // ------------------------------------------------------------------------------------------------ binding

    private fun bindViews() {
        tvState = findViewById(R.id.tvState)
        tvStatusDetail = findViewById(R.id.tvStatusDetail)
        tvModeHelp = findViewById(R.id.tvModeHelp)
        tvNotifStatus = findViewById(R.id.tvNotifStatus)
        tvBatteryStatus = findViewById(R.id.tvBatteryStatus)
        tvDiagnostics = findViewById(R.id.tvDiagnostics)
        rgMode = findViewById(R.id.rgMode)
        switchRun = findViewById(R.id.switchRun)
        switchKeepAwake = findViewById(R.id.switchKeepAwake)
        switchSsh = findViewById(R.id.switchSsh)
        switchSshAnyNetwork = findViewById(R.id.switchSshAnyNetwork)
        switchCleartextPublic = findViewById(R.id.switchCleartextPublic)
        switchBoot = findViewById(R.id.switchBoot)
        groupAlwaysOn = findViewById(R.id.groupAlwaysOn)
        groupSleepy = findViewById(R.id.groupSleepy)
        btnNotifications = findViewById(R.id.btnNotifications)
        btnWakeNow = findViewById(R.id.btnWakeNow)
        acInterval = findViewById(R.id.acInterval)
        etUrl = findViewById(R.id.etUrl)
        etToken = findViewById(R.id.etToken)
        etKey = findViewById(R.id.etKey)
        etName = findViewById(R.id.etName)
        etHeaders = findViewById(R.id.etHeaders)
        etSshPort = findViewById(R.id.etSshPort)
        etMaxWindow = findViewById(R.id.etMaxWindow)
        etLinger = findViewById(R.id.etLinger)
        tilUrl = findViewById(R.id.tilUrl)
        tils = mapOf(
            Field.HUB_URL to tilUrl,
            Field.TOKEN to findViewById(R.id.tilToken),
            Field.HUB_KEY to findViewById(R.id.tilKey),
            Field.HUB_HEADERS to findViewById(R.id.tilHeaders),
            Field.DEVICE_NAME to findViewById(R.id.tilName),
            Field.INTERVAL to findViewById(R.id.tilInterval),
            Field.MAX_WINDOW to findViewById(R.id.tilMaxWindow),
            Field.LINGER to findViewById(R.id.tilLinger),
            Field.SSH_PORT to findViewById(R.id.tilSshPort),
        )
        acInterval.setSimpleItems(R.array.interval_labels)
    }

    private fun wireListeners() {
        acInterval.setOnItemClickListener { _, _, pos, _ -> selectedIntervalMin = AgentSettings.INTERVAL_CHOICES_MIN[pos] }
        etUrl.addTextChangedListener(afterChange { updateCleartextWarning() })
        rgMode.setOnCheckedChangeListener { _, id ->
            if (!programmatic) onModeChanged(if (id == R.id.rbSleepy) RunMode.SLEEPY else RunMode.ALWAYS_ON)
        }
        switchRun.setOnCheckedChangeListener { _, checked -> if (!programmatic) onRunToggled(checked) }
        findViewById<View>(R.id.btnSave).setOnClickListener { saveForm(showToast = true) }
        btnWakeNow.setOnClickListener { onWakeNow() }
        btnNotifications.setOnClickListener { onNotificationsButton() }
        findViewById<View>(R.id.btnBattery).setOnClickListener { openBatterySettings() }
        findViewById<View>(R.id.btnRefreshDiag).setOnClickListener { refreshDiagnostics() }
    }

    private fun afterChange(f: () -> Unit) = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) = f()
    }

    private fun updateCleartextWarning() {
        val u = etUrl.text.toString().trim().lowercase()
        val clear = u.startsWith("http://") || u.startsWith("ws://")
        tilUrl.helperText = getString(if (clear) R.string.warn_cleartext else R.string.helper_hub_url)
        // The override only means something for an unencrypted URL; hidden otherwise (its stored value is kept).
        switchCleartextPublic.visibility = if (clear) View.VISIBLE else View.GONE
    }

    // ---------------------------------------------------------------------------------------------- form <-> settings

    // The number fields are parsed back with toIntOrNull(), so they must stay ASCII digits (no locale formatting).
    @SuppressLint("SetTextI18n")
    private fun fillForm(s: AgentSettings) {
        programmatic = true
        try {
            etUrl.setText(s.hubUrl)
            switchCleartextPublic.isChecked = s.allowCleartextPublicHub
            etToken.setText(s.token)
            etKey.setText(s.hubPublicKey)
            etName.setText(s.deviceName)
            etHeaders.setText(s.hubHeaders)
            etSshPort.setText(s.sshPort.toString())
            etMaxWindow.setText(s.sleepyMaxWindowSec.toString())
            etLinger.setText(s.sleepyLingerSec.toString())
            switchKeepAwake.isChecked = s.keepCpuAwake
            switchSsh.isChecked = s.sshEnabled
            switchSshAnyNetwork.isChecked = s.sshAllowAnyNetwork
            switchBoot.isChecked = s.startOnBoot
            selectedIntervalMin = s.sleepyIntervalMin
            val idx = AgentSettings.INTERVAL_CHOICES_MIN.indexOf(s.sleepyIntervalMin)
            val labels = resources.getStringArray(R.array.interval_labels)
            acInterval.setText(if (idx >= 0) labels[idx] else "${s.sleepyIntervalMin} minutes", false)
            rgMode.check(if (s.mode == RunMode.SLEEPY) R.id.rbSleepy else R.id.rbAlwaysOn)
            switchRun.isChecked = s.enabled
            applyModeToViews(s.mode)
            updateCleartextWarning()
        } finally {
            programmatic = false
        }
    }

    /** Reads the form into settings (keeps the stored `enabled` flag). Does not validate. */
    private fun readForm(): AgentSettings {
        val stored = g.settings.load()
        return stored.copy(
            hubUrl = etUrl.text.toString().trim(),
            allowCleartextPublicHub = switchCleartextPublic.isChecked,
            token = etToken.text.toString().trim(),
            hubPublicKey = etKey.text.toString().trim(),
            deviceName = etName.text.toString().trim(),
            hubHeaders = etHeaders.text.toString().trim(),
            mode = if (rgMode.checkedRadioButtonId == R.id.rbSleepy) RunMode.SLEEPY else RunMode.ALWAYS_ON,
            sleepyIntervalMin = selectedIntervalMin,
            sleepyMaxWindowSec = etMaxWindow.text.toString().trim().toIntOrNull() ?: -1,
            sleepyLingerSec = etLinger.text.toString().trim().toIntOrNull() ?: -1,
            keepCpuAwake = switchKeepAwake.isChecked,
            sshEnabled = switchSsh.isChecked,
            sshAllowAnyNetwork = switchSshAnyNetwork.isChecked,
            sshPort = etSshPort.text.toString().trim().toIntOrNull() ?: -1,
            startOnBoot = switchBoot.isChecked,
        )
    }

    private fun showErrors(v: ValidationResult) {
        tils.values.forEach { it.error = null }
        v.errors.forEach { (field, msg) -> tils[field]?.error = msg }
    }

    /** Validates the form; on success persists it and re-applies it if the agent is enabled. Returns the settings or null. */
    private fun saveForm(showToast: Boolean): AgentSettings? {
        val s = readForm()
        val v = SettingsValidator.validate(s)
        showErrors(v)
        if (!v.ok) {
            if (showToast) Toast.makeText(this, R.string.toast_invalid, Toast.LENGTH_SHORT).show()
            return null
        }
        g.controller.settingsChanged(s)
        if (showToast) Toast.makeText(this, R.string.toast_saved, Toast.LENGTH_SHORT).show()
        renderStatus()
        return s
    }

    // ---------------------------------------------------------------------------------------------------- actions

    private fun applyModeToViews(mode: RunMode) {
        val sleepy = mode == RunMode.SLEEPY
        groupSleepy.visibility = if (sleepy) View.VISIBLE else View.GONE
        groupAlwaysOn.visibility = if (sleepy) View.GONE else View.VISIBLE
        tvModeHelp.setText(if (sleepy) R.string.mode_help_sleepy else R.string.mode_help_always_on)
        switchRun.setText(if (sleepy) R.string.switch_run_sleepy else R.string.switch_run_always_on)
        btnWakeNow.visibility = if (sleepy) View.VISIBLE else View.GONE
    }

    private fun onModeChanged(mode: RunMode) {
        applyModeToViews(mode)
        val s = g.settings.update { copy(mode = mode) }
        if (s.enabled) {
            // Re-apply under the new mode (cancels the other mode's service/work); if the stored settings do not
            // validate for it, stop instead of leaving something half-configured.
            if (SettingsValidator.validate(s).ok) g.controller.reconcile() else setEnabledUi(false)
        }
        renderStatus()
    }

    private fun onRunToggled(checked: Boolean) {
        if (!checked) {
            g.controller.disable()
            renderStatus()
            return
        }
        enabling = true
        val s = saveForm(showToast = false)
        if (s == null) {
            enabling = false
            setEnabledUi(false)
            return
        }
        if (s.mode == RunMode.ALWAYS_ON && needsNotificationPermission()) {
            pendingEnable = true
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            doEnable()
        }
    }

    private fun doEnable() {
        val v = g.controller.enable()
        enabling = false
        if (!v.ok) {
            showErrors(v)
            setEnabledUi(false)
        }
        renderStatus()
    }

    private fun setEnabledUi(enabled: Boolean) {
        programmatic = true
        switchRun.isChecked = enabled
        programmatic = false
    }

    private fun onWakeNow() {
        if (saveForm(showToast = false) == null) return
        if (g.controller.wakeNow()) {
            Toast.makeText(this, R.string.toast_wake_requested, Toast.LENGTH_SHORT).show()
            handler.postDelayed({ refreshNextWindow(); renderStatus() }, 1500)
        } else {
            Toast.makeText(this, R.string.toast_wake_not_sleepy, Toast.LENGTH_SHORT).show()
        }
    }

    // ----------------------------------------------------------------------------------------------- permissions

    private fun needsNotificationPermission() =
        Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED

    private fun onNotificationsButton() {
        if (needsNotificationPermission()) {
            notifRequestFromButton = true
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            openAppNotificationSettings()
        }
    }

    private fun openAppNotificationSettings() {
        startActivitySafely(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
    }

    /**
     * Sideload build: asks Android's direct "allow always running in background" dialog (needs the
     * REQUEST_IGNORE_BATTERY_OPTIMIZATIONS permission, which Google Play restricts). Falls back to the system list.
     */
    @SuppressLint("BatteryLife") // sideload build; Play policy restricts this action (see manifest comment)
    private fun openBatterySettings() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val listIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        val intent = if (pm.isIgnoringBatteryOptimizations(packageName)) listIntent
        else Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
        if (!startActivitySafely(intent) && intent !== listIntent) startActivitySafely(listIntent)
    }

    private fun startActivitySafely(intent: Intent): Boolean = try {
        startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }

    // ---------------------------------------------------------------------------------------------------- render

    private fun fmt(ms: Long): String = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM).format(Date(ms))

    private fun renderSystem() {
        val notifOk = NotificationManagerCompat.from(this).areNotificationsEnabled() && !needsNotificationPermission()
        tvNotifStatus.setText(if (notifOk) R.string.notif_ok else R.string.notif_denied)
        btnNotifications.visibility = if (notifOk) View.GONE else View.VISIBLE
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        tvBatteryStatus.setText(if (pm.isIgnoringBatteryOptimizations(packageName)) R.string.battery_exempt else R.string.battery_not_exempt)
    }

    private fun refreshNextWindow() {
        val ex = bg ?: return
        try {
            ex.execute {
                val next = try { g.scheduler.nextWindowAtMs() } catch (_: Exception) { null }
                runOnUiThread { if (next != nextWindowMs) { nextWindowMs = next; renderStatus() } }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) { }
    }

    /** Text of the status card for the given inputs; public for tests. */
    internal fun renderStatus() {
        val s = g.settings.load()
        val live = g.bus.state
        val lines = ArrayList<String>()
        val state: String
        if (s.mode == RunMode.ALWAYS_ON) {
            val a = live.agent
            state = when {
                live.serviceRunning && a != null -> StatusText.state(a)
                s.enabled -> "Starting…"
                else -> "Stopped"
            }
            if (a != null) {
                lines += "Requests served: ${a.requestsServed} (data: ${a.dataRequestsServed})"
                lines += "Last data served: " + (a.lastDataServedAtMs?.let(::fmt) ?: "never")
                a.connectedSinceMs?.let { lines += "Connected since: ${fmt(it)}" }
                a.lastError?.let { lines += "Last error: ${StatusText.shortError(a)}" + (a.lastErrorAtMs?.let { t -> " (${fmt(t)})" } ?: "") }
                a.ssh?.let {
                    lines += "SSH listener (experimental): " + (if (it.listening) "listening on port ${it.port}" else "not listening") + (it.lastError?.let { e -> ", error: $e" } ?: "")
                    if (it.refusedPeers > 0) lines += "SSH: refused ${it.refusedPeers} connection(s) from outside your local networks (last from ${it.lastRefusedPeer})"
                }
            }
            g.runState.serviceError()?.let { (msg, at) -> if (s.enabled || !live.serviceRunning) lines += "Problem: $msg (${fmt(at)})" }
            if (live.serviceRunning && live.notificationsBlocked) lines += "Notifications are blocked; the service still runs."
        } else {
            state = when {
                live.windowRunning -> "Window running…"
                s.enabled -> "Scheduled every ${describeInterval(s)}"
                else -> "Not scheduled"
            }
            if (s.enabled) lines += "Next window: " + (nextWindowMs?.let { "about " + fmt(it) } ?: "not scheduled yet")
            val w = g.runState.lastWindow()
            lines += "Last window: " + (w?.let { describeWindow(it) } ?: "none yet")
            if (w != null) lines += "Requests served in last window: ${w.requests} (data: ${w.dataRequests})"
        }
        tvState.text = state
        tvStatusDetail.text = lines.joinToString("\n")
        // the switch follows the stored intent (e.g. after "Stop" in the notification), unless a permission prompt is pending
        if (!enabling && switchRun.isChecked != s.enabled) setEnabledUi(s.enabled)
    }

    private fun describeInterval(s: AgentSettings): String = when {
        s.sleepyIntervalMin % 60 == 0 -> "${s.sleepyIntervalMin / 60} h"
        else -> "${s.sleepyIntervalMin} min"
    } + if (s.isSleepyChained) " (approximate)" else ""

    private fun describeWindow(w: StoredWindow): String {
        val base = "${fmt(w.atMs)} — ${w.end}"
        val dur = if (w.durationMs > 0) " in ${"%.1f".format(w.durationMs / 1000.0)} s" else ""
        val err = w.error?.let { " — ${it.lineSequence().first().take(140)}" } ?: ""
        return base + dur + err + " [${w.trigger.lowercase()}]"
    }

    private fun renderDiagnostics() {
        val live = g.liveDiagnostics()
        val text = if (live != null) {
            DiagnosticsText.lines(live).joinToString("\n")
        } else {
            val saved = g.runState.diagnostics()
            if (saved != null) saved.first.joinToString("\n") + "\n(from the last window, ${fmt(saved.second)})"
            else "No sample taken yet. Start the agent or tap Refresh."
        }
        tvDiagnostics.text = text
    }

    private fun refreshDiagnostics() {
        val ex = bg ?: return
        try {
            ex.execute {
                try { g.statsProvider().sample() } catch (_: Exception) { }
                runOnUiThread { renderDiagnostics() }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) { }
    }

    private companion object {
        const val TICK_MS = 5_000L
    }
}
