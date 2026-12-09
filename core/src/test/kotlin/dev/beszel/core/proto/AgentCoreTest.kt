package dev.beszel.core.proto

import dev.beszel.core.AgentConfig
import dev.beszel.core.cbor.CborReader
import dev.beszel.core.cbor.CborWriter
import dev.beszel.core.testutil.FakeStatsProvider
import dev.beszel.core.wire.ConnectionType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AgentCoreTest {
    private val key = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIE4IhJFgyX2mQthiaylj/e4hu2kwZ3I78cADcSIvEr94"
    private val cfg = AgentConfig(hubUrl = "http://hub:8090", token = "t", hubPublicKeys = key)
    private var now = 0L
    private val provider = FakeStatsProvider(clock = { now })
    private val core = AgentCore(cfg, provider, nanoTime = { now * 1_000_000 })

    private fun req(action: Int, data: Any? = null) = HubRequest(action, data, 1L)
    private fun opts(cacheMs: Long, details: Boolean = false): Map<Any?, Any?> = mapOf(0L to cacheMs, 1L to details)

    @Test fun getDataReturnsStatsWithRequestedConnectionType() {
        val r = core.handle(req(Action.GET_DATA, opts(60000)), ConnectionType.WEBSOCKET)
        val data = assertIs<Reply.Data>(r).data
        assertEquals(ConnectionType.WEBSOCKET, data.info.connectionType)
        val ssh = assertIs<Reply.Data>(core.handle(req(Action.GET_DATA, opts(1000)), ConnectionType.SSH)).data
        assertEquals(ConnectionType.SSH, ssh.info.connectionType)
    }

    @Test fun cacheServesRepeatRequestsWithinHalfTheCacheTimeWithoutResampling() {
        core.handle(req(Action.GET_DATA, opts(60000)), ConnectionType.WEBSOCKET)
        assertEquals(1, provider.samples.get())
        now += 29_000
        core.handle(req(Action.GET_DATA, opts(60000)), ConnectionType.WEBSOCKET)
        assertEquals(1, provider.samples.get(), "within 30 s: cached")
        now += 2_000
        core.handle(req(Action.GET_DATA, opts(60000)), ConnectionType.WEBSOCKET)
        assertEquals(2, provider.samples.get(), "past half of CacheTimeMs: fresh sample")
        // different interval has its own cache entry
        core.handle(req(Action.GET_DATA, opts(1000)), ConnectionType.WEBSOCKET)
        assertEquals(3, provider.samples.get())
    }

    @Test fun cacheTimeZeroAlwaysSamples() {
        repeat(3) { core.handle(req(Action.GET_DATA, opts(0)), ConnectionType.WEBSOCKET) }
        assertEquals(3, provider.samples.get())
    }

    @Test fun detailsOnFirstDefaultIntervalResponseAndWhenRequestedButNotForRealtime() {
        fun details(r: Reply) = assertIs<Reply.Data>(r).data.details
        // realtime request never carries details (like the Go agent)
        assertNull(details(core.handle(req(Action.GET_DATA, opts(1000, details = true)), ConnectionType.WEBSOCKET)))
        // first default-interval response carries them even if not requested ...
        assertNotNull(details(core.handle(req(Action.GET_DATA, opts(60000)), ConnectionType.WEBSOCKET)))
        // ... then only on request
        now += 100_000
        assertNull(details(core.handle(req(Action.GET_DATA, opts(60000)), ConnectionType.WEBSOCKET)))
        now += 100_000
        val d = details(core.handle(req(Action.GET_DATA, opts(60000, details = true)), ConnectionType.WEBSOCKET))
        assertEquals("Pixel-Test", d!!.hostname)
        // the cached copy does not leak details/transport into later responses
        assertNull(details(core.handle(req(Action.GET_DATA, opts(60000)), ConnectionType.SSH)))
    }

    @Test fun sampleFailureBecomesErrorReplyNotException() {
        provider.failNext = true
        val r = core.handle(req(Action.GET_DATA, opts(60000)), ConnectionType.WEBSOCKET)
        assertTrue(assertIs<Reply.Error>(r).message.contains("boom"))
        // and the next one works
        assertIs<Reply.Data>(core.handle(req(Action.GET_DATA, opts(60000)), ConnectionType.WEBSOCKET))
    }

    @Test fun garbageOptionsAreToleratedLikeTheGoAgent() {
        // Go: `_ = cbor.Unmarshal(...)` -> zero options -> CacheTimeMs 0
        assertIs<Reply.Data>(core.handle(req(Action.GET_DATA, "nonsense"), ConnectionType.WEBSOCKET))
        assertIs<Reply.Data>(core.handle(req(Action.GET_DATA, null), ConnectionType.WEBSOCKET))
    }

    @Test fun actionsAPhoneCannotServeGetGracefulAnswers() {
        assertEquals("", assertIs<Reply.Text>(core.handle(req(Action.GET_CONTAINER_LOGS, mapOf(0L to "abc")), 2)).text)
        assertEquals("", assertIs<Reply.Text>(core.handle(req(Action.GET_CONTAINER_INFO, mapOf(0L to "abc")), 2)).text)
        assertIs<Reply.SmartEmpty>(core.handle(req(Action.GET_SMART_DATA), 2))
        val zfs = assertIs<Reply.Generic>(core.handle(req(Action.GET_ZFS_DATA, mapOf(0L to true)), 2))
        assertNull(CborReader.decode(zfs.encoded))
        val pkg = assertIs<Reply.Generic>(core.handle(req(Action.GET_PACKAGE_UPDATES), 2))
        assertEquals(mapOf<Any?, Any?>(3L to emptyList<Any?>()), CborReader.decode(pkg.encoded))
        assertEquals("unsupported operation", assertIs<Reply.Error>(core.handle(req(Action.GET_SYSTEMD_INFO, mapOf(0L to "x")), 2)).message)
        assertEquals("unsupported operation", assertIs<Reply.Error>(core.handle(req(Action.GET_SYSTEMD_LOGS, mapOf(0L to "x")), 2)).message)
        assertTrue(assertIs<Reply.Error>(core.handle(req(99), 2)).message.contains("unknown action: 99"))
        assertEquals(0, provider.samples.get(), "none of these touch the sensors")
    }

    @Test fun networkMonitorSyncSucceedsOnlyWhenNothingNeedsProbing() {
        fun sync(action: Long, configs: List<Any?> = emptyList()) =
            core.handle(req(Action.SYNC_NETWORK_MONITORS, mapOf<Any?, Any?>(0L to action) + if (configs.isEmpty()) emptyMap() else mapOf(2L to configs)), 2)
        val empty = assertIs<Reply.Generic>(sync(0))
        assertEquals(emptyMap<Any?, Any?>(), CborReader.decode(empty.encoded))
        assertIs<Reply.Generic>(sync(2)) // delete
        assertTrue(assertIs<Reply.Error>(sync(0, listOf(mapOf(0L to "id", 1L to "1.1.1.1", 2L to "icmp", 4L to 60L)))).message.contains("not supported"))
        assertIs<Reply.Error>(sync(1)) // upsert
        assertIs<Reply.Error>(core.handle(req(Action.SYNC_NETWORK_MONITORS, "bad"), 2))
    }

    @Test fun replyEncodingForAllReplyTypesIsValidCbor() {
        val replies = listOf(
            core.handle(req(Action.GET_DATA, opts(60000)), 2), core.handle(req(Action.GET_SMART_DATA), 2),
            core.handle(req(Action.GET_CONTAINER_LOGS), 2), core.handle(req(99), 2), core.handle(req(Action.GET_ZFS_DATA), 2),
        )
        for (r in replies) for (id in listOf<Long?>(5L, null)) for (wrap in listOf(true, false)) {
            CborReader.decode(ReplyEncoder.encode(r, id, wrap)) // must not throw
        }
        assertNotNull(CborWriter())
    }

    @Test fun providerFailureNeverLeaksTheTokenToTheHubOrTheLog() {
        val secret = "tok-very-secret-123"
        val logged = ArrayList<String>()
        val config = AgentConfig(hubUrl = "http://hub:8090", token = secret, hubPublicKeys = key,
            logger = dev.beszel.core.AgentLogger { _, m, e -> logged += m; var t = e; while (t != null) { logged += t.message.orEmpty(); t = t.cause } })
        val failing = object : dev.beszel.core.StatsProvider {
            override fun deviceInfo() = provider.deviceInfo()
            override fun sample(): dev.beszel.core.DeviceSnapshot = throw IllegalStateException("upstream said: bad token $secret", RuntimeException("cause $secret"))
        }
        val reply = AgentCore(config, failing).handle(req(Action.GET_DATA, opts(60000)), ConnectionType.WEBSOCKET)
        val message = assertIs<Reply.Error>(reply).message
        assertTrue(message.contains("bad token ***"), message)
        assertTrue(logged.isNotEmpty())
        assertTrue(logged.none { it.contains(secret) }, logged.toString())
    }
}
