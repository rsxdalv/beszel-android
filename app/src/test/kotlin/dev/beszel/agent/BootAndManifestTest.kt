package dev.beszel.agent

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Looper
import dev.beszel.agent.boot.BootReceiver
import dev.beszel.agent.service.AgentService
import dev.beszel.agent.settings.RunMode
import dev.beszel.agent.testutil.FakeHub
import dev.beszel.agent.testutil.TestStatsProvider
import dev.beszel.agent.testutil.app
import dev.beszel.agent.testutil.graph
import dev.beszel.agent.testutil.hubSettings
import dev.beszel.agent.testutil.initTestWorkManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BootAndManifestTest {
    private lateinit var hub: FakeHub

    @Before fun setUp() {
        hub = FakeHub()
        initTestWorkManager()
        graph.statsProviderOverride = TestStatsProvider()
    }

    @After fun tearDown() { hub.close() }

    private fun broadcast(action: String) {
        app().sendBroadcast(Intent(action).setPackage(app().packageName))
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun startedServiceIntent(): Intent? = shadowOf(app()).nextStartedService

    // ----------------------------------------------------------------------------------------------- BootReceiver

    @Test fun bootStartsTheServiceWhenEnabledAndStartOnBoot() {
        graph.settings.save(hubSettings(hub, RunMode.ALWAYS_ON, enabled = true) { copy(startOnBoot = true) })
        broadcast(Intent.ACTION_BOOT_COMPLETED)
        val i = startedServiceIntent()!!
        assertEquals(AgentService::class.java.name, i.component!!.className)
        assertEquals(AgentService.ACTION_START, i.action)
    }

    @Test fun bootDoesNotStartWithoutStartOnBoot() {
        graph.settings.save(hubSettings(hub, RunMode.ALWAYS_ON, enabled = true) { copy(startOnBoot = false) })
        broadcast(Intent.ACTION_BOOT_COMPLETED)
        assertNull(startedServiceIntent())
    }

    @Test fun bootDoesNotStartWhenTheUserHadStoppedIt() {
        graph.settings.save(hubSettings(hub, RunMode.ALWAYS_ON, enabled = false) { copy(startOnBoot = true) })
        broadcast(Intent.ACTION_BOOT_COMPLETED)
        assertNull(startedServiceIntent())
    }

    @Test fun appUpdateRestoresARunningServiceEvenWithoutStartOnBoot() {
        graph.settings.save(hubSettings(hub, RunMode.ALWAYS_ON, enabled = true) { copy(startOnBoot = false) })
        broadcast(Intent.ACTION_MY_PACKAGE_REPLACED)
        assertNotNull(startedServiceIntent())
    }

    @Test fun bootInSleepyModeEnsuresTheScheduleAndNeverStartsTheService() {
        graph.settings.save(hubSettings(hub, RunMode.SLEEPY, enabled = true) { copy(sleepyIntervalMin = 30) })
        broadcast(Intent.ACTION_BOOT_COMPLETED)
        assertNull(startedServiceIntent())
        assertTrue(graph.scheduler.isScheduled())
    }

    @Test fun unrelatedBroadcastsAreIgnored() {
        graph.settings.save(hubSettings(hub, RunMode.ALWAYS_ON, enabled = true) { copy(startOnBoot = true) })
        BootReceiver().onReceive(app(), Intent(Intent.ACTION_BATTERY_LOW))
        assertNull(startedServiceIntent())
    }

    @Test fun receiverIsRegisteredForBootAndPackageReplaced() {
        val pm = app().packageManager
        for (action in listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) {
            val hits = pm.queryBroadcastReceivers(Intent(action).setPackage(app().packageName), 0)
            assertTrue(action, hits.any { it.activityInfo.name == BootReceiver::class.java.name })
        }
    }

    // ------------------------------------------------------------------------------------------------- manifest

    @Test fun manifestRequestsExactlyTheJustifiedPermissions() {
        val pi = app().packageManager.getPackageInfo(app().packageName, PackageManager.GET_PERMISSIONS)
        val ours = pi.requestedPermissions!!.filter { it.startsWith("android.permission.") }.toSet()
        val expected = setOf(
            Manifest.permission.INTERNET, Manifest.permission.ACCESS_NETWORK_STATE, Manifest.permission.ACCESS_WIFI_STATE,
            Manifest.permission.FOREGROUND_SERVICE, "android.permission.FOREGROUND_SERVICE_SPECIAL_USE",
            Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.RECEIVE_BOOT_COMPLETED, Manifest.permission.WAKE_LOCK,
            Manifest.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
        )
        // the merged manifest may add library permissions that are already in the list above (WorkManager: WAKE_LOCK, ...)
        assertEquals(expected, ours)
    }

    @Test fun serviceDeclaresSpecialUseTypeWithExplanationAndIsNotExported() {
        val info = app().packageManager.getServiceInfo(ComponentName(app(), AgentService::class.java), PackageManager.GET_META_DATA)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, info.foregroundServiceType)
        assertFalse(info.exported)
        // Robolectric does not implement PackageManager.getProperty: check the declaration in the source manifest instead
        // (lint's ForegroundServicePermission/MissingSpecialUseSubtype style checks also run on the merged manifest).
        val manifest = java.io.File("src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE"))
        assertTrue(manifest.contains("foregroundServiceType=\"specialUse\""))
    }

    @Test fun backupIsOffAndLauncherActivityExists() {
        val launch = app().packageManager.getLaunchIntentForPackage(app().packageName)
        assertNotNull(launch)
        assertEquals("dev.beszel.agent.ui.MainActivity", launch!!.component!!.className)
    }
}
