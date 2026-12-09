package dev.beszel.agent.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import dev.beszel.agent.R
import dev.beszel.agent.graph
import dev.beszel.agent.runtime.AppGraph
import dev.beszel.agent.runtime.ConfigException
import dev.beszel.agent.settings.AgentSettings
import dev.beszel.agent.settings.RunMode
import dev.beszel.agent.ui.MainActivity
import dev.beszel.core.AgentListener
import dev.beszel.core.AgentStatus
import dev.beszel.core.BeszelAgent
import java.text.DateFormat
import java.util.Date

/**
 * ALWAYS_ON mode: a foreground service that owns one [BeszelAgent] in `start()` mode (persistent WebSocket with
 * backoff reconnect, implemented in :core).
 *
 * - Foreground type `specialUse` (Android 14+ requires a declared type; there is no type for "monitoring agent").
 * - `startForeground` is the first thing done in `onStartCommand`, before any validation (Android gives ~5-10 s).
 * - Denied notification permission does not stop the service (the notification is just not shown).
 * - START_STICKY: after a process kill Android re-creates the service with a null intent; it resumes only if the
 *   user's intent flag (`enabled`) is still set. On Android 12+ that restart is itself a background start of a
 *   foreground service and may be refused by the OS; the refusal is recorded and shown in the UI (docs/APP.md).
 * - Everything acquired (agent threads, network callback, wake/wifi locks) is released in [onDestroy].
 */
class AgentService : Service() {
    private lateinit var graph: AppGraph
    private val lock = Any()
    @Volatile private var agent: BeszelAgent? = null
    private var network: NetworkWatcher? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var lastNotificationText: String? = null
    private var destroyed = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        graph = applicationContext.graph
        createChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            graph.settings.setEnabled(false)
            shutDown(removeNotification = true)
            return START_NOT_STICKY
        }
        if (!enterForeground()) {
            stopSelf()
            return START_NOT_STICKY
        }
        val settings = graph.settings.load()
        val restoredBySystem = intent == null
        if (settings.mode != RunMode.ALWAYS_ON || (restoredBySystem && !settings.enabled)) {
            shutDown(removeNotification = true)
            return START_NOT_STICKY
        }
        return try {
            startAgent(settings)
            graph.runState.setServiceError(null)
            START_STICKY
        } catch (e: ConfigException) {
            graph.runState.setServiceError(e.message)
            graph.settings.setEnabled(false)
            shutDown(removeNotification = true)
            START_NOT_STICKY
        }
    }

    // ------------------------------------------------------------------------------------------------ foreground

    private fun enterForeground(): Boolean {
        return try {
            val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification("Starting…", null), type)
            true
        } catch (e: RuntimeException) {
            // Android 12+: ForegroundServiceStartNotAllowedException when started from the background without an
            // exemption (e.g. sticky restart after a kill). Also SecurityException if the type/permission is missing.
            graph.runState.setServiceError(
                "Android refused to start the foreground service (${e.javaClass.simpleName}). Open the app and tap Start again. " +
                    "To allow restarts without opening the app, set battery usage to Unrestricted.",
            )
            false
        }
    }

    private fun startAgent(settings: AgentSettings) {
        synchronized(lock) {
            if (destroyed) return
            stopAgentLocked() // restart with the latest settings if START arrives while running
            val a = graph.agentFactory.create(settings, AgentListener { st -> onAgentStatus(st) })
            agent = a
            acquireLocks(settings)
            val watcher = NetworkWatcher(this) { agent?.networkChanged() }
            network = watcher
            try {
                watcher.start()
            } catch (e: RuntimeException) {
                // Without the callback the agent still reconnects by itself (ping timeout + backoff), just a bit later.
                android.util.Log.w("BeszelAgent", "network callback unavailable: ${e.javaClass.simpleName}")
            }
            a.start()
        }
        val initial = agent?.status
        val blocked = !NotificationManagerCompat.from(this).areNotificationsEnabled()
        graph.bus.update { copy(serviceRunning = true, agent = initial, notificationsBlocked = blocked) }
    }

    private fun onAgentStatus(st: AgentStatus) {
        graph.bus.update { copy(agent = st) }
        val text = StatusText.notification(st, ::formatTime)
        synchronized(lock) {
            if (destroyed || agent == null || text == lastNotificationText) return
            lastNotificationText = text
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(text, StatusText.shortError(st)))
    }

    private fun formatTime(ms: Long): String = DateFormat.getTimeInstance(DateFormat.MEDIUM).format(Date(ms))

    private fun buildNotification(text: String, error: String?): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this, 1, stopIntent(this), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val b = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_beszel)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(open)
            .addAction(0, getString(R.string.action_stop), stop)
        if (error != null) b.setStyle(NotificationCompat.BigTextStyle().bigText("$text\nLast error: $error"))
        return b.build()
    }

    // ----------------------------------------------------------------------------------------------- wake locks

    // The partial wake lock is a user option ("keep CPU awake") and lives exactly as long as the service, so a timeout
    // would silently turn the option off. It is released in onDestroy().
    @SuppressLint("WakelockTimeout")
    private fun acquireLocks(settings: AgentSettings) {
        if (!settings.keepCpuAwake) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "beszel-agent:always-on").apply {
            setReferenceCounted(false)
            acquire()
        }
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        @Suppress("DEPRECATION")
        val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
        wifiLock = wm.createWifiLock(mode, "beszel-agent:wifi").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseLocks() {
        try { wifiLock?.takeIf { it.isHeld }?.release() } catch (_: RuntimeException) { }
        try { wakeLock?.takeIf { it.isHeld }?.release() } catch (_: RuntimeException) { }
        wifiLock = null
        wakeLock = null
    }

    // ---------------------------------------------------------------------------------------------- shutdown

    private fun stopAgentLocked() {
        network?.stop()
        network = null
        val a = agent
        agent = null
        a?.stop(STOP_TIMEOUT_MS)
        releaseLocks()
    }

    private fun shutDown(removeNotification: Boolean) {
        synchronized(lock) { stopAgentLocked() }
        graph.bus.update { copy(serviceRunning = false, agent = null) }
        if (removeNotification) stopForegroundCompat()
        stopSelf()
    }

    private fun stopForegroundCompat() {
        try { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) } catch (_: RuntimeException) { }
    }

    override fun onDestroy() {
        synchronized(lock) {
            destroyed = true
            stopAgentLocked()
        }
        graph.bus.update { copy(serviceRunning = false, agent = null) }
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "dev.beszel.agent.action.START"
        const val ACTION_STOP = "dev.beszel.agent.action.STOP"
        const val CHANNEL_ID = "agent_status"
        const val NOTIFICATION_ID = 1001
        private const val STOP_TIMEOUT_MS = 3_000L

        fun startIntent(context: Context): Intent = Intent(context, AgentService::class.java).setAction(ACTION_START)
        fun stopIntent(context: Context): Intent = Intent(context, AgentService::class.java).setAction(ACTION_STOP)

        fun createChannel(context: Context) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_ID) != null) return
            val ch = NotificationChannel(CHANNEL_ID, context.getString(R.string.channel_status), NotificationManager.IMPORTANCE_LOW).apply {
                description = context.getString(R.string.channel_status_description)
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
    }
}
