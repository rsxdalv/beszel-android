package dev.beszel.agent

import android.util.Log
import dev.beszel.agent.runtime.AndroidAgentLogger
import dev.beszel.agent.runtime.Redactor
import dev.beszel.agent.settings.AgentSettings
import dev.beszel.agent.settings.Field
import dev.beszel.agent.settings.RunMode
import dev.beszel.agent.settings.SettingsStore
import dev.beszel.agent.settings.SettingsValidator
import dev.beszel.agent.testutil.FakeHub
import dev.beszel.agent.testutil.app
import dev.beszel.core.AgentLogger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsTest {
    private val key = FakeHub.authorizedKey(ByteArray(32) { (it + 1).toByte() })
    private fun valid(f: AgentSettings.() -> AgentSettings = { this }) =
        AgentSettings(hubUrl = "https://beszel.example.com", token = "tok-123", hubPublicKey = key).f()

    // ------------------------------------------------------------------------------------------ validation

    @Test fun validSettingsPass() {
        assertTrue(SettingsValidator.validate(valid()).ok)
        assertTrue(SettingsValidator.validate(valid { copy(mode = RunMode.SLEEPY, hubUrl = "http://192.168.1.2:8090/base") }).ok)
        assertTrue(SettingsValidator.validate(valid { copy(hubUrl = "wss://h.example") }).ok)
    }

    @Test fun urlErrors() {
        for (bad in listOf("", "beszel.example.com", "ftp://host", "http://", "https://", "://x")) {
            val r = SettingsValidator.validate(valid { copy(hubUrl = bad) })
            assertTrue("'$bad' should be rejected", Field.HUB_URL in r.errors)
        }
        assertTrue(SettingsValidator.validate(valid { copy(hubUrl = "ssh://host") }).errors[Field.HUB_URL]!!.contains("http"))
    }

    /** Security review, finding 1. */
    @Test fun unencryptedHubOnAPublicAddressNeedsTheExplicitOverride() {
        val err = SettingsValidator.validate(valid { copy(hubUrl = "http://203.0.113.5:8090") }).errors[Field.HUB_URL]
        assertTrue(err, err!!.contains("https://"))
        assertTrue(SettingsValidator.validate(valid { copy(hubUrl = "http://203.0.113.5:8090", allowCleartextPublicHub = true) }).ok)
        assertTrue("LAN / VPN addresses need no override", SettingsValidator.validate(valid { copy(hubUrl = "http://100.101.102.103:8090") }).ok)
        assertTrue("host names are checked when connecting", SettingsValidator.validate(valid { copy(hubUrl = "http://beszel.lan:8090") }).ok)
    }

    @Test fun tokenErrorsNeverEchoTheToken() {
        assertTrue(Field.TOKEN in SettingsValidator.validate(valid { copy(token = "") }).errors)
        assertTrue(Field.TOKEN in SettingsValidator.validate(valid { copy(token = "   ") }).errors)
        assertTrue(Field.TOKEN in SettingsValidator.validate(valid { copy(token = "x".repeat(65)) }).errors)
        val secret = "super secret token"
        val r = SettingsValidator.validate(valid { copy(token = secret) })
        assertTrue(Field.TOKEN in r.errors) // spaces
        assertFalse(r.summary().contains("super"))
    }

    @Test fun hubKeyErrors() {
        assertTrue(Field.HUB_KEY in SettingsValidator.validate(valid { copy(hubPublicKey = "") }).errors)
        assertTrue(Field.HUB_KEY in SettingsValidator.validate(valid { copy(hubPublicKey = "hello") }).errors)
        assertTrue(Field.HUB_KEY in SettingsValidator.validate(valid { copy(hubPublicKey = "ssh-rsa AAAAB3Nza") }).errors)
        assertTrue(Field.HUB_KEY in SettingsValidator.validate(valid { copy(hubPublicKey = "ssh-ed25519 !!!notbase64") }).errors)
        // a comment suffix is fine, like in the hub's dialog
        assertTrue(SettingsValidator.validate(valid { copy(hubPublicKey = "$key extra comment") }).ok)
    }

    @Test fun headersNameAndNumbers() {
        assertTrue(Field.HUB_HEADERS in SettingsValidator.validate(valid { copy(hubHeaders = "no-colon-here") }).errors)
        assertTrue(SettingsValidator.validate(valid { copy(hubHeaders = "CF-Access-Client-Id: abc\nCF-Access-Client-Secret: def") }).ok)
        assertTrue(Field.DEVICE_NAME in SettingsValidator.validate(valid { copy(deviceName = "my phone!") }).errors)
        assertTrue(SettingsValidator.validate(valid { copy(deviceName = "my-phone_1.local") }).ok)
        val sleepy = valid { copy(mode = RunMode.SLEEPY) }
        assertTrue(Field.INTERVAL in SettingsValidator.validate(sleepy.copy(sleepyIntervalMin = 1)).errors)
        assertTrue(Field.INTERVAL in SettingsValidator.validate(sleepy.copy(sleepyIntervalMin = 99999)).errors)
        assertTrue(Field.MAX_WINDOW in SettingsValidator.validate(sleepy.copy(sleepyMaxWindowSec = 3)).errors)
        assertTrue(Field.LINGER in SettingsValidator.validate(sleepy.copy(sleepyLingerSec = -1)).errors)
        // SLEEPY numbers are irrelevant in ALWAYS_ON and the SSH port only matters when SSH is on
        assertTrue(SettingsValidator.validate(valid { copy(sleepyIntervalMin = 1, sshPort = 22) }).ok)
        assertTrue(Field.SSH_PORT in SettingsValidator.validate(valid { copy(sshEnabled = true, sshPort = 22) }).errors)
        assertTrue(SettingsValidator.validate(valid { copy(sshEnabled = true, sshPort = 45876) }).ok)
    }

    @Test fun chainedIntervalsAreBelowWorkManagerMinimum() {
        assertTrue(AgentSettings(sleepyIntervalMin = 5).isSleepyChained)
        assertTrue(AgentSettings(sleepyIntervalMin = 10).isSleepyChained)
        assertFalse(AgentSettings(sleepyIntervalMin = 15).isSleepyChained)
        assertTrue(AgentSettings.INTERVAL_CHOICES_MIN.all { it >= AgentSettings.MIN_INTERVAL_MIN })
    }

    // ------------------------------------------------------------------------------------------ persistence

    @Test fun settingsRoundTripAndTrim() {
        val store = SettingsStore(app())
        assertEquals(AgentSettings(), store.load())
        val s = AgentSettings(
            hubUrl = "  https://h.example  ", allowCleartextPublicHub = true, token = " tok ", hubPublicKey = key, mode = RunMode.SLEEPY, enabled = true,
            sleepyIntervalMin = 30, sleepyMaxWindowSec = 45, sleepyLingerSec = 5, keepCpuAwake = true, sshEnabled = true,
            sshPort = 2222, sshAllowAnyNetwork = true, startOnBoot = true, hubHeaders = "A: b", deviceName = "pixel",
        )
        store.save(s)
        assertEquals(s.copy(hubUrl = "https://h.example", token = "tok"), SettingsStore(app()).load())
        store.setEnabled(false)
        assertFalse(store.load().enabled)
        assertEquals(RunMode.SLEEPY, store.load().mode)
    }

    @Test fun fingerprintSeedIsStablePerInstall() {
        val store = SettingsStore(app())
        val a = store.fingerprintSeed()
        assertTrue(a.isNotBlank())
        assertEquals(a, store.fingerprintSeed())
        assertEquals(a, SettingsStore(app()).fingerprintSeed()) // a new store object (new process) sees the same seed
        assertNotEquals("", a)
    }

    @Test fun androidBackupIsDisabled() {
        val info = app().packageManager.getApplicationInfo(app().packageName, 0)
        assertEquals(0, info.flags and android.content.pm.ApplicationInfo.FLAG_ALLOW_BACKUP)
    }

    // ---------------------------------------------------------------------------------------------- secrets

    @Test fun loggerRedactsTokenAndHeaderValues() {
        ShadowLog.clear()
        val redactor = Redactor.forSettings("tok-SECRET-123", "CF-Access-Client-Secret: header-SECRET-456")
        val logger = AndroidAgentLogger(redactor)
        logger.log(AgentLogger.Level.INFO, "connecting with tok-SECRET-123", null)
        logger.log(AgentLogger.Level.WARN, "failed", IllegalStateException("HTTP 401 for header-SECRET-456"))
        logger.log(AgentLogger.Level.ERROR, "crash", RuntimeException("boom tok-SECRET-123"))
        val all = ShadowLog.getLogs().joinToString("\n") { "${it.tag} ${it.msg} ${it.throwable ?: ""}" }
        assertTrue(all.contains("connecting with ***"))
        assertFalse(all, all.contains("SECRET"))
        assertTrue(ShadowLog.getLogs().any { it.type == Log.ERROR })
    }

    @Test fun redactorLeavesShortOrEmptySecretsAlone() {
        assertEquals("abc", Redactor(listOf("", "ab")).redact("abc"))
        assertEquals(null, Redactor(emptyList()).redact(null))
    }
}
