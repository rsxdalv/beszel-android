package dev.beszel.agent

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.TextView
import androidx.work.WorkManager
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputLayout
import dev.beszel.agent.runtime.StoredWindow
import dev.beszel.agent.settings.AgentSettings
import dev.beszel.agent.settings.RunMode
import dev.beszel.agent.sleepy.SleepyScheduler
import dev.beszel.agent.testutil.FakeHub
import dev.beszel.agent.testutil.TestStatsProvider
import dev.beszel.agent.testutil.app
import dev.beszel.agent.testutil.await
import dev.beszel.agent.testutil.graph
import dev.beszel.agent.testutil.hubSettings
import dev.beszel.agent.testutil.initTestWorkManager
import dev.beszel.agent.ui.MainActivity
import dev.beszel.core.AgentStatus
import dev.beszel.core.ConnectionState
import dev.beszel.core.SshStatus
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
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MainActivityTest {
    private lateinit var hub: FakeHub
    private var ctl: ActivityController<MainActivity>? = null

    @Before fun setUp() {
        hub = FakeHub()
        initTestWorkManager()
        graph.statsProviderOverride = TestStatsProvider()
    }

    @After fun tearDown() {
        ctl?.let { try { it.pause().stop().destroy() } catch (_: Exception) { } }
        hub.close()
    }

    private fun launch(): MainActivity {
        val c = Robolectric.buildActivity(MainActivity::class.java).create().start().resume().visible()
        ctl = c
        idle()
        return c.get()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun <T : View> MainActivity.v(id: Int): T = findViewById(id)
    private fun MainActivity.text(id: Int) = findViewById<TextView>(id).text.toString()
    private fun MainActivity.err(id: Int) = findViewById<TextInputLayout>(id).error?.toString()
    private fun MainActivity.type(id: Int, s: String) = findViewById<EditText>(id).setText(s)
    private fun MainActivity.fillValid() {
        type(R.id.etUrl, hub.url); type(R.id.etToken, hub.token); type(R.id.etKey, hub.authorizedKey)
    }

    // ----------------------------------------------------------------------------------------------- layout/mode

    @Test fun freshInstallShowsAlwaysOnControlsStoppedAndNoErrors() {
        val a = launch()
        assertEquals("Stopped", a.text(R.id.tvState))
        assertEquals(View.VISIBLE, a.v<View>(R.id.groupAlwaysOn).visibility)
        assertEquals(View.GONE, a.v<View>(R.id.groupSleepy).visibility)
        assertEquals(View.GONE, a.v<View>(R.id.btnWakeNow).visibility)
        assertFalse(a.v<MaterialSwitch>(R.id.switchRun).isChecked)
        assertTrue(a.text(R.id.tvModeHelp).startsWith("Always on"))
        assertEquals("Run the always-on agent", a.v<MaterialSwitch>(R.id.switchRun).text.toString())
        listOf(R.id.tilUrl, R.id.tilToken, R.id.tilKey).forEach { assertNull(a.err(it)) }
        // the token field is a password field
        assertTrue(a.v<EditText>(R.id.etToken).inputType and android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD != 0)
    }

    @Test fun switchingModesTogglesTheRightControlsAndText() {
        val a = launch()
        a.v<View>(R.id.rbSleepy).performClick(); idle()
        assertEquals(View.GONE, a.v<View>(R.id.groupAlwaysOn).visibility)
        assertEquals(View.VISIBLE, a.v<View>(R.id.groupSleepy).visibility)
        assertEquals(View.VISIBLE, a.v<View>(R.id.btnWakeNow).visibility)
        assertTrue(a.text(R.id.tvModeHelp).contains("down about 5 seconds"))
        assertEquals("Schedule sleepy windows", a.v<MaterialSwitch>(R.id.switchRun).text.toString())
        assertEquals("Not scheduled", a.text(R.id.tvState))
        assertEquals(RunMode.SLEEPY, graph.settings.load().mode)
        a.v<View>(R.id.rbAlwaysOn).performClick(); idle()
        assertEquals(View.VISIBLE, a.v<View>(R.id.groupAlwaysOn).visibility)
        assertEquals(View.GONE, a.v<View>(R.id.groupSleepy).visibility)
        assertEquals(RunMode.ALWAYS_ON, graph.settings.load().mode)
    }

    @Test fun intervalDropdownOffersTheDocumentedChoices() {
        val a = launch()
        val dd = a.v<MaterialAutoCompleteTextView>(R.id.acInterval)
        val labels = (0 until dd.adapter.count).map { dd.adapter.getItem(it).toString() }
        assertEquals(AgentSettings.INTERVAL_CHOICES_MIN.size, labels.size)
        assertTrue(labels[0].contains("5 minutes") && labels[0].contains("approximate"))
        assertEquals("15 minutes", labels[2])
        assertEquals("15 minutes", dd.text.toString())
    }

    // ---------------------------------------------------------------------------------------------- validation

    @Test fun saveWithEmptyFormShowsErrorsOnEveryRequiredField() {
        val a = launch()
        a.v<View>(R.id.btnSave).performClick(); idle()
        assertNotNull(a.err(R.id.tilUrl)); assertNotNull(a.err(R.id.tilToken)); assertNotNull(a.err(R.id.tilKey))
        assertEquals(AgentSettings(), graph.settings.load().copy(), "nothing is persisted when invalid")
    }

    private fun assertEquals(expected: Any?, actual: Any?, msg: String) = org.junit.Assert.assertEquals(msg, expected, actual)

    @Test fun badUrlAndBadKeyGiveSpecificMessages() {
        val a = launch()
        a.type(R.id.etUrl, "ftp://x"); a.type(R.id.etToken, "tok"); a.type(R.id.etKey, "ssh-rsa AAAA")
        a.v<View>(R.id.btnSave).performClick(); idle()
        assertTrue(a.err(R.id.tilUrl)!!.contains("http"))
        assertTrue(a.err(R.id.tilKey)!!.contains("ssh-ed25519"))
        assertNull(a.err(R.id.tilToken))
    }

    @Test fun validFormSavesAndClearsErrors() {
        val a = launch()
        a.v<View>(R.id.btnSave).performClick(); idle()
        assertNotNull(a.err(R.id.tilUrl))
        a.fillValid(); a.type(R.id.etName, "my-phone")
        a.v<View>(R.id.btnSave).performClick(); idle()
        listOf(R.id.tilUrl, R.id.tilToken, R.id.tilKey, R.id.tilName).forEach { assertNull(a.err(it)) }
        val s = graph.settings.load()
        assertEquals(hub.url, s.hubUrl); assertEquals(hub.token, s.token); assertEquals("my-phone", s.deviceName)
        assertFalse("saving does not start anything", s.enabled)
    }

    /** Security review, finding 6: header values are secrets like the token. */
    @Test fun secretFieldsAreMaskedKeptOutOfKeyboardLearningAndOutOfScreenshots() {
        val a = launch()
        assertTrue("FLAG_SECURE", a.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
        val headers = a.v<EditText>(R.id.etHeaders)
        assertTrue("headers masked", headers.transformationMethod is PasswordTransformationMethod)
        assertEquals("password variation", InputType.TYPE_TEXT_VARIATION_PASSWORD, headers.inputType and InputType.TYPE_MASK_VARIATION)
        assertTrue("still multi-line", headers.inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE != 0)
        assertEquals("reveal toggle", TextInputLayout.END_ICON_PASSWORD_TOGGLE, a.v<TextInputLayout>(R.id.tilHeaders).endIconMode)
        for (id in listOf(R.id.etToken, R.id.etHeaders)) {
            assertTrue("no personalized learning", a.v<EditText>(id).imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0)
        }
        // masking must not change what is saved
        a.fillValid(); a.type(R.id.etHeaders, "CF-Access-Client-Id: abc\nCF-Access-Client-Secret: s3cr3t")
        a.v<View>(R.id.btnSave).performClick(); idle()
        assertEquals("CF-Access-Client-Id: abc\nCF-Access-Client-Secret: s3cr3t", graph.settings.load().hubHeaders)
    }

    @Test fun sshAnyNetworkSwitchIsOffByDefaultAndSaved() {
        val a = launch()
        val sw = a.v<MaterialSwitch>(R.id.switchSshAnyNetwork)
        assertFalse(sw.isChecked)
        a.fillValid(); sw.isChecked = true
        a.v<View>(R.id.btnSave).performClick(); idle()
        assertTrue(graph.settings.load().sshAllowAnyNetwork)
    }

    @Test fun cleartextUrlShowsAWarningHttpsDoesNot() {
        val a = launch()
        val override = a.v<MaterialSwitch>(R.id.switchCleartextPublic)
        a.type(R.id.etUrl, "http://192.168.1.2:8090"); idle()
        assertTrue(a.findViewById<TextInputLayout>(R.id.tilUrl).helperText.toString().contains("not https"))
        assertEquals("override offered for http", View.VISIBLE, override.visibility)
        a.type(R.id.etUrl, "https://beszel.example.com"); idle()
        assertFalse(a.findViewById<TextInputLayout>(R.id.tilUrl).helperText.toString().contains("not https"))
        assertEquals("no override for https", View.GONE, override.visibility)
    }

    /** Security review, finding 1: an http hub on a public IP is refused until the user explicitly allows it. */
    @Test fun httpHubOnAPublicAddressNeedsTheOverrideSwitch() {
        val a = launch()
        a.fillValid(); a.type(R.id.etUrl, "http://203.0.113.5:8090"); idle()
        a.v<View>(R.id.btnSave).performClick(); idle()
        assertTrue(a.err(R.id.tilUrl)!!.contains("https://"))
        a.v<MaterialSwitch>(R.id.switchCleartextPublic).isChecked = true
        a.v<View>(R.id.btnSave).performClick(); idle()
        assertNull(a.err(R.id.tilUrl))
        assertTrue(graph.settings.load().allowCleartextPublicHub)
    }

    @Test fun sleepyNumbersAreValidatedOnlyInSleepyMode() {
        val a = launch()
        a.fillValid()
        a.v<View>(R.id.rbSleepy).performClick(); idle()
        a.type(R.id.etMaxWindow, "3")
        a.v<View>(R.id.btnSave).performClick(); idle()
        assertNotNull(a.err(R.id.tilMaxWindow))
        a.type(R.id.etMaxWindow, "60")
        a.v<View>(R.id.btnSave).performClick(); idle()
        assertNull(a.err(R.id.tilMaxWindow))
        assertEquals(60, graph.settings.load().sleepyMaxWindowSec)
    }

    // ------------------------------------------------------------------------------------------- start / stop

    @Test fun enablingWithInvalidSettingsRevertsTheSwitchAndShowsErrors() {
        val a = launch()
        a.v<MaterialSwitch>(R.id.switchRun).isChecked = true; idle()
        assertFalse(a.v<MaterialSwitch>(R.id.switchRun).isChecked)
        assertNotNull(a.err(R.id.tilUrl))
        assertFalse(graph.settings.load().enabled)
        assertNull(shadowOf(app()).nextStartedService)
    }

    @Test fun enablingAlwaysOnStartsTheServiceAndDisablingStopsIt() {
        shadowOf(app()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val a = launch()
        a.fillValid()
        a.v<MaterialSwitch>(R.id.switchRun).isChecked = true; idle()
        assertTrue(graph.settings.load().enabled)
        assertEquals("dev.beszel.agent.service.AgentService", shadowOf(app()).nextStartedService.component!!.className)
        a.v<MaterialSwitch>(R.id.switchRun).isChecked = false; idle()
        assertFalse(graph.settings.load().enabled)
        assertEquals("dev.beszel.agent.service.AgentService", shadowOf(app()).nextStoppedService.component!!.className)
    }

    @Test fun enablingAlwaysOnAsksForNotificationPermissionAndStartsEvenIfDenied() {
        val a = launch()
        a.fillValid()
        a.v<MaterialSwitch>(R.id.switchRun).isChecked = true; idle()
        val req = shadowOf(a).lastRequestedPermission
        assertNotNull("permission prompt shown", req)
        assertEquals(listOf(Manifest.permission.POST_NOTIFICATIONS), req.requestedPermissions.toList())
        assertFalse("not enabled before the user answered", graph.settings.load().enabled)
        a.onRequestPermissionsResult(req.requestCode, arrayOf(Manifest.permission.POST_NOTIFICATIONS), intArrayOf(android.content.pm.PackageManager.PERMISSION_DENIED))
        idle()
        assertTrue("the service does not need the permission", graph.settings.load().enabled)
        assertNotNull(shadowOf(app()).nextStartedService)
        assertEquals(View.VISIBLE, a.v<View>(R.id.btnNotifications).visibility)
        assertTrue(a.text(R.id.tvNotifStatus).contains("Notifications are off"))
    }

    @Test fun enablingSleepySchedulesWorkAndWakeNowRunsAWindow() {
        val a = launch()
        a.fillValid()
        a.v<View>(R.id.rbSleepy).performClick(); idle()
        a.v<MaterialSwitch>(R.id.switchRun).isChecked = true; idle()
        assertTrue(graph.settings.load().enabled)
        assertTrue(graph.scheduler.isScheduled())
        assertTrue(a.text(R.id.tvState).startsWith("Scheduled every 15 min"))
        a.v<View>(R.id.btnWakeNow).performClick(); idle()
        val last = graph.runState.lastWindow()!!
        assertEquals("WAKE_NOW", last.trigger)
        assertEquals("SERVED", last.end)
        idle()
        assertTrue(a.text(R.id.tvStatusDetail).contains("Last window"))
        assertTrue(a.text(R.id.tvStatusDetail).contains("SERVED"))
    }

    @Test fun switchingModeWhileEnabledMovesFromServiceToSchedule() {
        shadowOf(app()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val a = launch()
        a.fillValid()
        a.v<MaterialSwitch>(R.id.switchRun).isChecked = true; idle()
        assertNotNull(shadowOf(app()).nextStartedService)
        a.v<View>(R.id.rbSleepy).performClick(); idle()
        assertNotNull("service stopped", shadowOf(app()).nextStoppedService)
        assertTrue(graph.scheduler.isScheduled())
        assertTrue(graph.settings.load().enabled)
        a.v<View>(R.id.rbAlwaysOn).performClick(); idle()
        assertFalse(graph.scheduler.isScheduled())
        assertEquals(0, WorkManager.getInstance(app()).getWorkInfosByTag(SleepyScheduler.TAG_ALL).get().count { !it.state.isFinished })
    }

    // ---------------------------------------------------------------------------------------------- status card

    @Test fun statusCardShowsLiveConnectionStateAndCounters() {
        graph.settings.save(hubSettings(hub, RunMode.ALWAYS_ON, enabled = true))
        val a = launch()
        val now = System.currentTimeMillis()
        graph.bus.update {
            copy(
                serviceRunning = true,
                agent = AgentStatus(
                    state = ConnectionState.CONNECTED, running = true, requestsServed = 7, dataRequestsServed = 3, lastDataServedAtMs = now,
                    connectedSinceMs = now - 5000, lastError = "boom", lastErrorAtMs = now - 9000,
                ),
            )
        }
        idle()
        assertEquals("Connected to hub", a.text(R.id.tvState))
        val d = a.text(R.id.tvStatusDetail)
        assertTrue(d, d.contains("Requests served: 7 (data: 3)"))
        assertTrue(d, d.contains("Last data served:") && !d.contains("never"))
        assertTrue(d, d.contains("Last error: boom"))
        assertFalse(d, d.contains("refused"))
    }

    @Test fun statusCardShowsPeersTheSshListenerRefused() {
        graph.settings.save(hubSettings(hub, RunMode.ALWAYS_ON, enabled = true))
        val a = launch()
        graph.bus.update {
            copy(serviceRunning = true, agent = AgentStatus(state = ConnectionState.CONNECTED, running = true,
                ssh = SshStatus(listening = true, port = 45876, refusedPeers = 3, lastRefusedPeer = "203.0.113.9")))
        }
        idle()
        val d = a.text(R.id.tvStatusDetail)
        assertTrue(d, d.contains("refused 3 connection(s) from outside your local networks (last from 203.0.113.9)"))
    }

    @Test fun statusCardShowsServiceProblemRecordedByAndroidRefusal() {
        graph.settings.save(hubSettings(hub, RunMode.ALWAYS_ON, enabled = true))
        graph.runState.setServiceError("Android refused to start the foreground service (X)")
        val a = launch()
        assertTrue(a.text(R.id.tvStatusDetail).contains("Android refused"))
    }

    @Test fun sleepyStatusShowsLastWindowResultAndErrors() {
        graph.settings.save(hubSettings(hub, RunMode.SLEEPY, enabled = true) { copy(sleepyIntervalMin = 5) })
        graph.runState.saveWindow(StoredWindow(System.currentTimeMillis(), "CONNECT_FAILED", 0, 0, 1500, "timeout connecting", "CHAIN"))
        val a = launch()
        assertTrue(a.text(R.id.tvState), a.text(R.id.tvState).contains("Scheduled every 5 min (approximate)"))
        val d = a.text(R.id.tvStatusDetail)
        assertTrue(d, d.contains("CONNECT_FAILED") && d.contains("timeout connecting") && d.contains("1.5 s"))
    }

    // --------------------------------------------------------------------------------------- diagnostics/battery

    @Test fun diagnosticsListEachMetricsSourceAfterRefresh() {
        graph.statsProviderOverride = null // use the real collectors (reading Robolectric's host /proc)
        val a = launch()
        assertTrue(a.text(R.id.tvDiagnostics).startsWith("No sample taken yet"))
        a.v<View>(R.id.btnRefreshDiag).performClick()
        await("diagnostics rendered") { idle(); a.text(R.id.tvDiagnostics).contains("CPU:") }
        val t = a.text(R.id.tvDiagnostics)
        assertTrue(t, t.contains("Memory:") && t.contains("Network:") && t.contains("Battery:"))
    }

    @Test fun persistedDiagnosticsAreShownWhenNoLiveSampleExists() {
        graph.runState.saveDiagnostics(listOf("CPU: estimated from CPU frequency — Android blocks /proc/stat for apps since 8.0"), System.currentTimeMillis())
        val a = launch()
        assertTrue(a.text(R.id.tvDiagnostics).contains("CPU: estimated from CPU frequency"))
        assertTrue(a.text(R.id.tvDiagnostics).contains("from the last window"))
    }

    @Test fun batteryButtonOpensTheSystemExemptionDialog() {
        val a = launch()
        a.v<View>(R.id.btnBattery).performClick()
        val i: Intent = shadowOf(a).nextStartedActivity
        assertEquals(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, i.action)
        assertEquals(Uri.parse("package:${app().packageName}"), i.data)
        assertTrue(a.text(R.id.tvBatteryStatus).contains("Battery optimization is on"))
    }

    @Test fun runSwitchFollowsAStopFromTheNotification() {
        shadowOf(app()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val a = launch()
        a.fillValid()
        a.v<MaterialSwitch>(R.id.switchRun).isChecked = true; idle()
        assertTrue(a.v<MaterialSwitch>(R.id.switchRun).isChecked)
        graph.settings.setEnabled(false) // what the notification's Stop action does
        graph.bus.update { copy(serviceRunning = false, agent = null) }
        idle()
        assertFalse(a.v<MaterialSwitch>(R.id.switchRun).isChecked)
        assertEquals("Stopped", a.text(R.id.tvState))
    }
}
