package dev.beszel.agent

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.PowerManager
import dev.beszel.agent.runtime.AppGraph
import dev.beszel.agent.service.AgentService
import dev.beszel.agent.settings.AgentSettings
import dev.beszel.agent.testutil.FakeHub
import dev.beszel.agent.testutil.TestStatsProvider
import dev.beszel.agent.testutil.agentThreads
import dev.beszel.agent.testutil.app
import dev.beszel.agent.testutil.await
import dev.beszel.agent.testutil.graph
import dev.beszel.agent.testutil.hubSettings
import dev.beszel.agent.testutil.initTestWorkManager
import dev.beszel.core.ConnectionState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.android.controller.ServiceController
import org.robolectric.shadows.ShadowPowerManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AgentServiceTest {
    private lateinit var hub: FakeHub
    private val controllers = ArrayList<ServiceController<AgentService>>()

    @Before fun setUp() {
        hub = FakeHub()
        initTestWorkManager()
        graph.statsProviderOverride = TestStatsProvider()
    }

    @After fun tearDown() {
        controllers.forEach { try { it.destroy() } catch (_: Exception) { } }
        hub.close()
    }

    private fun configure(f: AgentSettings.() -> AgentSettings = { this }) =
        graph.settings.save(hubSettings(hub, enabled = true, f = f))

    private fun startService(intent: Intent? = AgentService.startIntent(app())): Pair<ServiceController<AgentService>, Int> {
        val c = Robolectric.buildService(AgentService::class.java, intent).create()
        controllers += c
        val rc = c.get().onStartCommand(intent, 0, 1)
        return c to rc
    }

    private fun notificationText(n: Notification?): String = n?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""
    private val nm get() = app().getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    @Test fun startPostsForegroundNotificationWithSpecialUseTypeAndConnects() {
        configure()
        val (c, rc) = startService()
        val svc = c.get()
        assertEquals(android.app.Service.START_STICKY, rc)
        val sh = shadowOf(svc)
        assertEquals(AgentService.NOTIFICATION_ID, sh.lastForegroundNotificationId)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, svc.foregroundServiceType)
        val n = sh.lastForegroundNotification!!
        assertEquals(AgentService.CHANNEL_ID, n.channelId)
        assertTrue("ongoing", n.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertNotNull(nm.getNotificationChannel(AgentService.CHANNEL_ID))
        assertEquals(NotificationManager.IMPORTANCE_LOW, nm.getNotificationChannel(AgentService.CHANNEL_ID).importance)

        await("hub verified the agent") { hub.verifiedConnections() >= 1 }
        await("status CONNECTED and a data request served") {
            graph.bus.state.agent?.let { it.state == ConnectionState.CONNECTED && it.dataRequestsServed >= 1 } == true
        }
        await("notification shows connection state and last served time") {
            val t = notificationText(shadowOf(nm).getNotification(AgentService.NOTIFICATION_ID))
            t.startsWith("Connected to hub") && t.contains("last data served") && !t.contains("no data served")
        }
        val shown = shadowOf(nm).getNotification(AgentService.NOTIFICATION_ID)
        assertFalse("token must never appear in the notification", shown.extras.keySet().any { k -> shown.extras.get(k)?.toString()?.contains(hub.token) == true })
        // the Stop action is a service PendingIntent carrying ACTION_STOP
        val stop = shown.actions.single()
        val pi = shadowOf(stop.actionIntent)
        assertTrue(pi.isService)
        assertEquals(AgentService.ACTION_STOP, pi.savedIntent.action)
        assertTrue(graph.bus.state.serviceRunning)
        // the agent speaks the hub's protocol: token header + agent version header
        assertEquals(hub.token, hub.upgradeRequests.first().getHeader("X-Token"))
    }

    @Test fun stopActionStopsAgentReleasesEverythingAndClearsIntent() {
        configure { copy(keepCpuAwake = true) }
        val (c, _) = startService()
        await("connected") { hub.verifiedConnections() >= 1 }
        val pm = app().getSystemService(Context.POWER_SERVICE) as PowerManager
        val wl = ShadowPowerManager.getLatestWakeLock()!!
        assertTrue(wl.isHeld)
        assertEquals("beszel-agent:always-on", shadowOf(wl).tag)
        val wm = app().applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        assertEquals(1, shadowOf(wm).activeLockCount)
        val cm = app().getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        assertEquals(1, shadowOf(cm).networkCallbacks.size)

        c.get().onStartCommand(AgentService.stopIntent(app()), 0, 2)

        assertFalse("user intent cleared", graph.settings.load().enabled)
        assertTrue(shadowOf(c.get()).isStoppedBySelf)
        assertFalse(wl.isHeld)
        assertEquals(0, shadowOf(wm).activeLockCount)
        assertEquals(0, shadowOf(cm).networkCallbacks.size)
        assertFalse(graph.bus.state.serviceRunning)
        await("hub saw the socket close") { hub.connections.first().closedByPeer }
        c.destroy()
        await("no agent threads left") { agentThreads().none { it.startsWith("beszel-agent") || it.startsWith("beszel-events") } }
    }

    @Test fun destroyReleasesEverythingToo() {
        configure { copy(keepCpuAwake = true) }
        val (c, _) = startService()
        await("connected") { hub.verifiedConnections() >= 1 }
        val pm = app().getSystemService(Context.POWER_SERVICE) as PowerManager
        val wl = ShadowPowerManager.getLatestWakeLock()!!
        c.destroy() // what Android does when the system or stopService() ends the service
        assertFalse(wl.isHeld)
        assertEquals(0, shadowOf(app().getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).networkCallbacks.size)
        await("no agent threads left") { agentThreads().none { it.startsWith("beszel-agent") || it.startsWith("beszel-events") } }
        assertTrue("destroy alone keeps the user's intent (enabled stays true)", graph.settings.load().enabled)
    }

    @Test fun noWakeLockUnlessTheUserAskedForIt() {
        configure()
        startService()
        await("connected") { hub.verifiedConnections() >= 1 }
        val pm = app().getSystemService(Context.POWER_SERVICE) as PowerManager
        assertNull(ShadowPowerManager.getLatestWakeLock())
        assertEquals(0, shadowOf(app().applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).activeLockCount)
    }

    @Test fun systemRestartWithNullIntentResumesOnlyWhenEnabled() {
        configure()
        // "process was killed": a new in-memory graph, everything must come from persisted settings
        app().graph = AppGraph(app()).also { it.statsProviderOverride = TestStatsProvider() }
        val (_, rc) = startService(intent = null)
        assertEquals(android.app.Service.START_STICKY, rc)
        await("resumed and connected") { hub.verifiedConnections() >= 1 }
        controllers.forEach { it.destroy() }
        controllers.clear()

        graph.settings.setEnabled(false)
        val before = hub.connectionCount
        val (c2, rc2) = startService(intent = null)
        assertEquals(android.app.Service.START_NOT_STICKY, rc2)
        assertTrue(shadowOf(c2.get()).isStoppedBySelf)
        Thread.sleep(300)
        assertEquals("nothing may connect when the user had stopped it", before, hub.connectionCount)
    }

    @Test fun deniedNotificationPermissionDoesNotStopTheService() {
        shadowOf(app()).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(nm).setNotificationsEnabled(false)
        configure()
        val (_, rc) = startService()
        assertEquals(android.app.Service.START_STICKY, rc)
        await("connected without a visible notification") { hub.verifiedConnections() >= 1 }
        assertTrue(graph.bus.state.serviceRunning)
        assertTrue(graph.bus.state.notificationsBlocked)
    }

    @Test fun invalidSettingsStopTheServiceAndExplainWhy() {
        configure { copy(token = "") }
        val (c, rc) = startService()
        assertEquals(android.app.Service.START_NOT_STICKY, rc)
        assertTrue(shadowOf(c.get()).isStoppedBySelf)
        assertFalse(graph.settings.load().enabled)
        val err = graph.runState.serviceError()!!.first
        assertTrue(err, err.contains("TOKEN"))
        assertEquals(0, hub.connectionCount)
    }

    @Test fun foregroundStartRefusedByAndroidIsRecordedNotCrashed() {
        configure()
        val c = Robolectric.buildService(AgentService::class.java, AgentService.startIntent(app())).create()
        controllers += c
        shadowOf(c.get()).setThrowInStartForeground(IllegalStateException("startForegroundService() not allowed due to mAllowStartForeground false"))
        val rc = c.get().onStartCommand(AgentService.startIntent(app()), 0, 1)
        assertEquals(android.app.Service.START_NOT_STICKY, rc)
        assertTrue(shadowOf(c.get()).isStoppedBySelf)
        assertTrue(graph.runState.serviceError()!!.first.contains("refused"))
        assertEquals(0, hub.connectionCount)
        assertTrue("the user's intent is kept so the UI can offer a retry", graph.settings.load().enabled)
    }

    @Test fun networkChangeMakesTheAgentReconnectAtOnce() {
        configure()
        val (_, _) = startService()
        await("connected") { hub.verifiedConnections() >= 1 }
        val cm = app().getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val cb = shadowOf(cm).networkCallbacks.single()
        val net = cm.activeNetwork!!
        // Android's first callback after registration only reports the network that already existed: ignored
        cb.onAvailable(net)
        Thread.sleep(300)
        assertEquals("registration callback must not drop the fresh connection", 1, hub.connectionCount)
        cb.onAvailable(net) // a real change
        await("second connection after the network change") { hub.verifiedConnections() >= 2 }
    }

    @Test fun secondStartIntentRestartsWithNewSettingsWithoutDuplicatingThreads() {
        configure()
        val (c, _) = startService()
        await("connected") { hub.verifiedConnections() >= 1 }
        c.get().onStartCommand(AgentService.startIntent(app()), 0, 2)
        await("reconnected after the restart") { hub.verifiedConnections() >= 2 }
        await("exactly one supervisor") { agentThreads().count { it == "beszel-agent-supervisor" } == 1 }
    }
}
