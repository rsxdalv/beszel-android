package dev.beszel.agent

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import dev.beszel.agent.runtime.AppGraph
import dev.beszel.agent.service.AgentService
import dev.beszel.agent.settings.AgentSettings
import dev.beszel.agent.settings.RunMode
import dev.beszel.agent.settings.SettingsValidator
import dev.beszel.agent.settings.ValidationResult

/**
 * The single place that turns the user's intent (mode + enabled) into running things:
 *  - ALWAYS_ON + enabled  -> foreground service running; SLEEPY work cancelled.
 *  - SLEEPY + enabled     -> service stopped; WorkManager schedule in place.
 *  - not enabled          -> nothing running, nothing scheduled.
 * [reconcile] is idempotent; the UI, the boot receiver and the tests all go through it.
 */
class AgentController(private val graph: AppGraph) {
    private val context: Context get() = graph.app

    /** Validates the stored settings and, if valid, sets enabled=true and reconciles. Otherwise changes nothing. */
    fun enable(): ValidationResult {
        val s = graph.settings.load()
        val v = SettingsValidator.validate(s)
        if (!v.ok) return v
        graph.settings.setEnabled(true)
        reconcile()
        return v
    }

    fun disable() {
        graph.settings.setEnabled(false)
        reconcile()
    }

    /** Brings services/work in line with the stored settings. [restart] re-applies settings to a running service/schedule. */
    fun reconcile() {
        val s = graph.settings.load()
        when (s.mode) {
            RunMode.ALWAYS_ON -> {
                graph.scheduler.cancelAll()
                if (s.enabled) startService() else stopService()
            }
            RunMode.SLEEPY -> {
                stopService()
                if (s.enabled) graph.scheduler.schedule(s) else graph.scheduler.cancelAll()
            }
        }
    }

    /** Runs a SLEEPY window now. False if the mode is not SLEEPY. */
    fun wakeNow(): Boolean {
        if (graph.settings.load().mode != RunMode.SLEEPY) return false
        graph.scheduler.wakeNow()
        return true
    }

    /**
     * Boot / app update. ALWAYS_ON: restart the service if the user had it running (and, after a reboot, only if
     * "start on boot" is set; after an app update the service is restored whenever it was enabled). SLEEPY: WorkManager
     * keeps its own schedule across reboots; this only guarantees one exists (idempotent).
     */
    fun onBootOrUpdate(isBoot: Boolean) {
        val s = graph.settings.load()
        if (!s.enabled) return
        when (s.mode) {
            RunMode.ALWAYS_ON -> if (!isBoot || s.startOnBoot) startService()
            RunMode.SLEEPY -> graph.scheduler.ensureScheduled(s)
        }
    }

    private fun startService() {
        try {
            ContextCompat.startForegroundService(context, AgentService.startIntent(context))
            graph.runState.setServiceError(null)
        } catch (e: RuntimeException) {
            graph.runState.setServiceError(
                "Android refused to start the foreground service in the background (${e.javaClass.simpleName}). Open the app and tap Start.",
            )
        }
    }

    private fun stopService() {
        val intent = Intent(context, AgentService::class.java)
        context.stopService(intent)
    }

    /** Settings the Save button applies without touching enabled. Re-applies if currently running. */
    fun settingsChanged(newSettings: AgentSettings) {
        graph.settings.save(newSettings)
        reconcile()
    }
}
