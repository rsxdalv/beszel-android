package dev.beszel.core

import dev.beszel.core.crypto.HubKeyException
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AgentConfigTest {
    private val key = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIE4IhJFgyX2mQthiaylj/e4hu2kwZ3I78cADcSIvEr94"

    @Test fun httpAndHttpsAreMappedToWsAndWssWithApiPath() {
        assertEquals("ws://hub:8090/api/beszel/agent-connect", AgentConfig.buildWebSocketUrl("http://hub:8090"))
        assertEquals("wss://hub.example.com/api/beszel/agent-connect", AgentConfig.buildWebSocketUrl("https://hub.example.com/"))
        assertEquals("wss://hub.example.com/beszel/api/beszel/agent-connect", AgentConfig.buildWebSocketUrl("https://hub.example.com/beszel/"))
        assertEquals("ws://10.0.0.5:8090/api/beszel/agent-connect", AgentConfig.buildWebSocketUrl("ws://10.0.0.5:8090"))
        assertEquals("wss://h/api/beszel/agent-connect", AgentConfig.buildWebSocketUrl("wss://h"))
        assertEquals("ws://[::1]:8090/api/beszel/agent-connect", AgentConfig.buildWebSocketUrl("http://[::1]:8090"))
        assertFailsWith<IllegalArgumentException> { AgentConfig.buildWebSocketUrl("hub:8090") }
        assertFailsWith<IllegalArgumentException> { AgentConfig.buildWebSocketUrl("ftp://hub") }
        assertFailsWith<IllegalArgumentException> { AgentConfig.buildWebSocketUrl("http://") }
    }

    @Test fun hubHeadersParseLikeGoAgentAndNeverEchoSecrets() {
        assertEquals(
            listOf("CF-Access-Client-Id" to "abc.access", "CF-Access-Client-Secret" to "def456"),
            AgentConfig.parseHubHeaders("CF-Access-Client-Id: abc.access, CF-Access-Client-Secret: def456"),
        )
        assertEquals(listOf("A" to "1", "B" to "2"), AgentConfig.parseHubHeaders("A:1\nB: 2\r\n"))
        assertEquals(emptyList(), AgentConfig.parseHubHeaders("   "))
        assertEquals(listOf("A" to "x:y"), AgentConfig.parseHubHeaders("A: x:y"))
        val e = assertFailsWith<IllegalArgumentException> { AgentConfig.parseHubHeaders("novalue") }
        assertTrue(e.message!!.contains("entry 1"))
        val e2 = assertFailsWith<IllegalArgumentException> { AgentConfig.parseHubHeaders("X-Secret: top\u0001secret") }
        assertFalse(e2.message!!.contains("topsecret") || e2.message!!.contains("top"), "value must not leak into the message")
        assertFailsWith<IllegalArgumentException> { AgentConfig.parseHubHeaders("bad name: v") }
    }

    @Test fun validation() {
        AgentConfig(hubUrl = "http://h", token = "tok", hubPublicKeys = key)
        assertFailsWith<IllegalArgumentException> { AgentConfig(hubUrl = "http://h", token = "", hubPublicKeys = key) }
        assertFailsWith<IllegalArgumentException> { AgentConfig(hubUrl = "http://h", token = "x".repeat(65), hubPublicKeys = key) }
        assertFailsWith<IllegalArgumentException> { AgentConfig(hubUrl = null, hubPublicKeys = key) }
        AgentConfig(hubUrl = null, hubPublicKeys = key, experimentalSshServer = SshServerConfig())
        assertFailsWith<HubKeyException> { AgentConfig(hubUrl = "http://h", token = "tok", hubPublicKeys = "nope") }
        assertFailsWith<IllegalArgumentException> { AgentConfig(hubUrl = "http://h", token = "tok", hubPublicKeys = key, agentVersion = "1.0") }
        assertFailsWith<IllegalArgumentException> { AgentConfig(hubUrl = "http://h", token = "tok", hubPublicKeys = key, agentVersion = "0.12.9") }
        AgentConfig(hubUrl = "http://h", token = "tok", hubPublicKeys = key, agentVersion = "0.21.2-android.1+b5")
    }

    @Test fun backoffGrowsExponentiallyIsCappedAndJittered() {
        val p = BackoffPolicy(initialMs = 1_000, maxMs = 30_000, multiplier = 2.0, jitter = 0.5, authFailureMinMs = 20_000)
        val rnd = Random(42)
        // upper bounds: 1,2,4,8,16,30,30...
        val caps = listOf(1_000L, 2_000, 4_000, 8_000, 16_000, 30_000, 30_000, 30_000)
        caps.forEachIndexed { n, cap ->
            repeat(200) {
                val d = p.delayMs(n, rnd)
                assertTrue(d in (cap / 2)..cap, "attempt $n delay $d not in [${cap / 2}, $cap]")
            }
        }
        // jitter really varies
        assertTrue((1..50).map { p.delayMs(5, rnd) }.toSet().size > 10)
        // auth failures never retry faster than the floor
        assertTrue((1..100).all { p.delayMs(0, rnd, authFailure = true) in 10_000..20_000 })
        // huge attempt numbers do not overflow
        assertTrue(p.delayMs(10_000, rnd) in 15_000..30_000)
        // zero jitter = deterministic
        assertEquals(4_000, BackoffPolicy(1_000, 60_000, 2.0, 0.0).delayMs(2, rnd))
    }

    // ---- secrets (reviewer findings) ----

    @Test fun tokenIsTrimmedAndValidatedWithoutEchoingIt() {
        val c = AgentConfig(hubUrl = "http://h", token = "  abc-123\n", hubPublicKeys = key)
        assertEquals("abc-123", c.authToken)
        for (bad in listOf("sec\u0001ret-token", "sec ret-token", "sécret-token")) {
            val e = assertFailsWith<IllegalArgumentException> { AgentConfig(hubUrl = "http://h", token = bad, hubPublicKeys = key) }
            assertFalse(e.message!!.contains("ret-token"), "message must not echo the token: ${e.message}")
        }
    }

    @Test fun hubHeadersAreValidatedWithoutEchoingValues() {
        val e = assertFailsWith<IllegalArgumentException> {
            AgentConfig(hubUrl = "http://h", token = "tok", hubPublicKeys = key, hubHeaders = listOf("CF-Access-Client-Secret" to "top\nsecret-value"))
        }
        assertFalse(e.message!!.contains("secret-value") || e.message!!.contains("top"), e.message)
        assertTrue(e.message!!.contains("CF-Access-Client-Secret"), "the (non secret) name helps the user")
        val e2 = assertFailsWith<IllegalArgumentException> {
            AgentConfig(hubUrl = "http://h", token = "tok", hubPublicKeys = key, hubHeaders = listOf("Bad Name" to "v"))
        }
        assertFalse(e2.message!!.contains("Bad Name"))
    }

    @Test fun toStringAndScrubNeverRevealTokenOrHeaderValues() {
        val c = AgentConfig(hubUrl = "https://user:pw12345@hub", token = "super-secret-token", hubPublicKeys = key,
            hubHeaders = listOf("CF-Access-Client-Secret" to "header-secret-value"))
        val text = c.toString()
        for (secret in listOf("super-secret-token", "header-secret-value", "pw12345")) assertFalse(text.contains(secret), text)
        assertTrue(text.contains("CF-Access-Client-Secret"))
        assertEquals("boom *** and ***", c.scrub("boom super-secret-token and header-secret-value"))
    }

    @Test fun malformedUrlMessageDoesNotEchoTheUrl() {
        val e = assertFailsWith<IllegalArgumentException> { AgentConfig.buildWebSocketUrl("http://user:secret-pw@ho st/") }
        assertFalse(e.message!!.contains("secret-pw"))
    }

    @Test fun isCleartextFlagsPlainHttpAndWs() {
        fun c(url: String?) = AgentConfig(hubUrl = url, token = "tok", hubPublicKeys = key, experimentalSshServer = if (url == null) SshServerConfig() else null)
        assertTrue(c("http://hub:8090").isCleartext)
        assertTrue(c("ws://hub").isCleartext)
        assertFalse(c("https://hub").isCleartext)
        assertFalse(c("wss://hub").isCleartext)
        assertFalse(c(null).isCleartext)
    }

    /** Regression: a bad PEM only blew up later inside runWindow(). */
    @Test fun caCertificatesAreValidatedUpFront() {
        val e = assertFailsWith<IllegalArgumentException> { AgentConfig(hubUrl = "https://h", token = "tok", hubPublicKeys = key, caCertificatesPem = "not a certificate") }
        assertTrue(e.message!!.contains("caCertificatesPem"))
        val pem = javaClass.getResource("/tls/test-hub.pem")!!.readText()
        AgentConfig(hubUrl = "https://h", token = "tok", hubPublicKeys = key, caCertificatesPem = pem)
    }
}
