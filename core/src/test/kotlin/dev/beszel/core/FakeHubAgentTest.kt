package dev.beszel.core

import dev.beszel.core.cbor.asMap
import dev.beszel.core.testutil.FakeHub
import dev.beszel.core.testutil.FakeStatsProvider
import dev.beszel.core.ws.HttpClients
import dev.beszel.core.testutil.FreezableProxy
import dev.beszel.core.testutil.HubScript
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Agent behaviour against a scripted fake hub (hermetic): protocol flow, reconnects, windows, failure modes, threads. */
class FakeHubAgentTest {
    private lateinit var hub: FakeHub
    private lateinit var dataDir: File
    private val fast = BackoffPolicy(initialMs = 100, maxMs = 400, multiplier = 2.0, jitter = 0.0, authFailureMinMs = 100)

    @BeforeEach fun setUp() { hub = FakeHub(); dataDir = Files.createTempDirectory("core-fake").toFile() }
    @AfterEach fun tearDown() { hub.close(); dataDir.deleteRecursively() }

    private fun cfg(
        url: String = hub.url, backoff: BackoffPolicy = fast, ping: Long = 0, headers: List<Pair<String, String>> = emptyList(),
        connectTimeout: Long = 3_000, verifyTimeout: Long = 3_000, key: String = hub.authorizedKey,
    ) = AgentConfig(
        hubUrl = url, token = hub.token, hubPublicKeys = key, dataDir = dataDir, backoff = backoff, pingIntervalMs = ping,
        hubHeaders = headers, connectTimeoutMs = connectTimeout, verifyTimeoutMs = verifyTimeout, systemName = "My Phone",
    )

    private fun <T : Any> await(timeoutMs: Long = 5_000, what: String = "condition", f: () -> T?): T {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < end) { f()?.let { return it }; Thread.sleep(10) }
        throw AssertionError("timed out waiting for $what")
    }

    // ------------------------------------------------------------------------------------------- protocol flow

    @Test fun handshakeCarriesTokenVersionUserAgentAndCustomHeadersButNotReservedOnes() {
        val agent = BeszelAgent(cfg(headers = listOf("CF-Access-Client-Id" to "abc", "X-Token" to "evil", "x-beszel" to "9.9.9")), FakeStatsProvider())
        agent.start()
        try {
            await(what = "connect") { hub.upgradeRequests.firstOrNull() }
            val r = hub.upgradeRequests.first()
            assertEquals("/api/beszel/agent-connect", r.path)
            assertEquals(hub.token, r.getHeader("X-Token"))
            assertEquals("0.21.2", r.getHeader("X-Beszel"))
            assertEquals("abc", r.getHeader("CF-Access-Client-Id"))
            assertTrue(r.getHeader("User-Agent")!!.startsWith("Mozilla/5.0"))
            assertEquals("websocket", r.getHeader("Upgrade")!!.lowercase())
        } finally { agent.stop() }
    }

    @Test fun alwaysOnServesTheHubsRequestsAndReportsStatus() {
        val states = CopyOnWriteArrayList<ConnectionState>()
        val agent = BeszelAgent(cfg(), FakeStatsProvider(), AgentListener { s -> if (states.lastOrNull() != s.state) states += s.state })
        agent.start()
        try {
            await(what = "CONNECTED") { agent.status.takeIf { it.state == ConnectionState.CONNECTED } }
            val side = await(what = "connection") { hub.connections.firstOrNull() }
            await(what = "all answers") { if (agent.status.requestsServed >= 5) true else null }
            // fingerprint answer: {0: id 1, 2: {0: fingerprint}} (no sysinfo requested)
            val fp = side.awaitMessage { it[0L] == 1L }!!
            assertEquals(48, (fp[2L].asMap()!![0L] as String).length)
            assertNull(fp[2L].asMap()!![1L])
            // GetData answer carries CombinedData with details (first default-interval response)
            val data = side.awaitMessage { it[0L] == 100L }!![1L].asMap()!!
            assertEquals(2L, data[1L].asMap()!![20L], "connection type websocket")
            assertEquals("Pixel-Test", data[4L].asMap()!![0L])
            assertEquals(12.35, data[0L].asMap()!![0L])
            // side requests answered gracefully (same payloads the Go agent sends without the feature)
            assertEquals(emptyMap<Any?, Any?>(), side.awaitMessage { it[0L] == 200L }!![5L])
            assertTrue(side.awaitMessage { it[0L] == 201L }!!.containsKey(7L) && side.allReceived.first { it[0L] == 201L }[7L] == null)
            assertEquals(emptyMap<Any?, Any?>(), side.awaitMessage { it[0L] == 202L }!![7L])
            val st = agent.status
            assertEquals(1, st.dataRequestsServed); assertEquals(5, st.requestsServed)
            assertNotNull(st.lastDataServedAtMs); assertNotNull(st.connectedSinceMs); assertEquals(1, st.verifiedConnections)
            assertTrue(st.running)
        } finally { agent.stop() }
        // status callbacks are delivered asynchronously: wait for the final DISCONNECTED one
        val deadline = System.currentTimeMillis() + 5_000
        while (states.size < 5 && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertEquals(listOf(ConnectionState.DISCONNECTED, ConnectionState.CONNECTING, ConnectionState.VERIFYING, ConnectionState.CONNECTED, ConnectionState.DISCONNECTED), states.toList().take(5))
        assertFalse(agent.status.running)
    }

    @Test fun fingerprintAnswerCarriesSystemInfoWhenTheHubAsksForIt() {
        hub.script = { HubScript().apply { needSysInfo = true; dataRequests = 0 } }
        val agent = BeszelAgent(cfg(), FakeStatsProvider())
        agent.start()
        try {
            val side = await(what = "conn") { hub.connections.firstOrNull() }
            val fp = side.awaitMessage { it[0L] == 1L }!![2L].asMap()!!
            assertEquals("Pixel-Test", fp[1L]); assertEquals("45876", fp[2L]); assertEquals("My Phone", fp[3L])
        } finally { agent.stop() }
    }

    @Test fun persistedFingerprintIsStableAcrossAgentInstances() {
        fun fp(): String {
            val a = BeszelAgent(cfg(), FakeStatsProvider()); a.start()
            val side = await(what = "conn") { hub.connections.lastOrNull { it.awaitMessage(10) { m -> m[0L] == 1L } != null } }
            val v = side.allReceived.first { it[0L] == 1L }[2L].asMap()!![0L] as String
            a.stop(); return v
        }
        val first = fp()
        val second = fp()
        assertEquals(first, second)
        assertEquals(first, File(dataDir, "fingerprint").readText().trim())
    }

    // --------------------------------------------------------------------------------------------- failure modes

    @Test fun hubWithWrongKeySignatureIsNeverServedAndIsDisconnected() {
        hub.script = { HubScript().apply { signWithWrongKey = true; dataRequests = 1 } }
        val agent = BeszelAgent(cfg(backoff = BackoffPolicy(5_000, 5_000, 1.0, 0.0, 5_000)), FakeStatsProvider())
        agent.start()
        try {
            val side = await(what = "conn") { hub.connections.firstOrNull() }
            await(what = "closed by agent") { if (side.closedByPeer) true else null }
            assertEquals(1008, side.closeCode)
            assertNull(side.allReceived.firstOrNull { it[0L] == 1L }, "no fingerprint must be revealed to an unverified hub")
            assertNull(side.allReceived.firstOrNull { it.containsKey(1L) }, "no data must be sent")
            assertEquals(0, agent.status.dataRequestsServed)
            assertTrue(agent.status.lastError!!.contains("signature"))
        } finally { agent.stop() }
    }

    @Test fun requestBeforeVerificationIsNotAnsweredAndConnectionDropped() {
        hub.script = { HubScript().apply { requestDataBeforeVerification = true; sendChallenge = false } }
        val agent = BeszelAgent(cfg(backoff = BackoffPolicy(5_000, 5_000, 1.0, 0.0, 5_000)), FakeStatsProvider())
        agent.start()
        try {
            val side = await(what = "conn") { hub.connections.firstOrNull() }
            await(what = "closed by agent") { if (side.closedByPeer) true else null }
            assertEquals(0, side.allReceived.size)
            assertEquals(0, agent.status.requestsServed)
        } finally { agent.stop() }
    }

    @Test fun silentEndpointThatNeverChallengesIsDroppedAfterVerifyTimeout() {
        hub.script = { HubScript().apply { sendChallenge = false } }
        val r = BeszelAgent(cfg(verifyTimeout = 300), FakeStatsProvider()).runWindow(WindowOptions(maxDurationMs = 5_000))
        assertEquals(WindowEnd.CONNECT_FAILED, r.end, r.toString())
        assertTrue(r.error!!.contains("no challenge"))
        assertTrue(r.durationMs in 250..2_500, "was ${r.durationMs}")
    }

    @Test fun http401IsAuthFailureAndBackoffHonoursTheAuthFloor() {
        hub.script = { HubScript().apply { rejectWithStatus = 401 } }
        val agent = BeszelAgent(cfg(backoff = BackoffPolicy(50, 100, 2.0, 0.0, authFailureMinMs = 700)), FakeStatsProvider())
        agent.start()
        try {
            await(what = "2 attempts", timeoutMs = 5_000) { if (hub.connectionCount >= 2) true else null }
            val gap = hub.connectTimes[1] - hub.connectTimes[0]
            assertTrue(gap >= 650, "retry after auth failure came after only $gap ms")
            assertTrue(agent.status.lastError!!.contains("401"))
            assertEquals(0, agent.status.verifiedConnections)
        } finally { agent.stop() }
    }

    @Test fun hubRejectionTextAfterFingerprintIsReportedAsAuthFailure() {
        hub.script = { HubScript().apply { closeReasonAfterFingerprint = "fingerprint mismatch" } }
        val r = BeszelAgent(cfg(), FakeStatsProvider()).runWindow(WindowOptions(maxDurationMs = 5_000))
        assertEquals(WindowEnd.AUTH_FAILED, r.end, r.toString())
        assertTrue(r.error!!.contains("fingerprint mismatch"))
    }

    // ------------------------------------------------------------------------------------- reconnect / network loss

    @Test fun reconnectsForeverWithExponentialBackoff() {
        // the hub drops every connection shortly after verification
        hub.script = { HubScript().apply { closeAfterMs = 30; dataRequests = 1 } }
        val agent = BeszelAgent(cfg(backoff = BackoffPolicy(150, 600, 2.0, 0.0)), FakeStatsProvider())
        agent.start()
        try {
            await(timeoutMs = 30_000, what = "6 connections") { if (hub.connectionCount >= 6) true else null }
            val gaps = hub.connectTimes.zipWithNext { a, b -> b - a }.take(5)
            // expected delays after each drop: 150, 300, 600, 600, 600 (+ the ~30 ms the connection lived + connect overhead)
            val expected = listOf(150L, 300, 600, 600, 600)
            gaps.forEachIndexed { i, g ->
                assertTrue(g >= expected[i], "gap $i = $g ms, expected >= ${expected[i]}")
                assertTrue(g < expected[i] + 1_200, "gap $i = $g ms way above expected ${expected[i]}")
            }
            assertTrue(agent.status.verifiedConnections >= 5)
            assertTrue(agent.status.connectAttempts >= 6)
        } finally { agent.stop() }
    }

    @Test fun backoffResetsAfterAStableConnection() {
        // 1st connection dies instantly, 2nd lives long (> stable threshold is 20 s, too slow for a test) -> covered
        // by BackoffPolicy tests; here we only check that a successful serve resets nothing prematurely.
        hub.script = { n -> HubScript().apply { closeAfterMs = if (n < 2) 20 else null } }
        val agent = BeszelAgent(cfg(), FakeStatsProvider())
        agent.start()
        try {
            await(timeoutMs = 5_000, what = "3 connections, last stays") { if (hub.connectionCount >= 3) true else null }
            Thread.sleep(600)
            assertEquals(3, hub.connectionCount, "a healthy third connection must not be torn down")
            assertEquals(ConnectionState.CONNECTED, agent.status.state)
        } finally { agent.stop() }
    }

    @Test fun networkLossWithoutAnyFinOrRstIsDetectedByPingAndRecovers() {
        hub.script = { HubScript().apply { dataRequests = 1 } }
        FreezableProxy("127.0.0.1", hub.server.port).use { proxy ->
            val agent = BeszelAgent(
                cfg(url = "http://127.0.0.1:${proxy.port}", ping = 200, connectTimeout = 800, backoff = BackoffPolicy(100, 300, 2.0, 0.0)),
                FakeStatsProvider(),
            )
            agent.start()
            try {
                await(what = "CONNECTED") { agent.status.takeIf { it.state == ConnectionState.CONNECTED } }
                await(what = "first data request answered") { if (agent.status.dataRequestsServed >= 1) true else null } // else freezing could swallow it
                proxy.frozen = true // wifi disappears: sockets stay open, nothing flows
                await(timeoutMs = 5_000, what = "agent notices dead link") { agent.status.takeIf { it.state != ConnectionState.CONNECTED } }
                await(what = "error recorded") { agent.status.lastError }
                Thread.sleep(500) // a couple of failed reconnects while the network is gone
                assertTrue(agent.status.connectAttempts >= 2)
                proxy.dropAll(); proxy.frozen = false // network back
                await(timeoutMs = 8_000, what = "reconnected") { agent.status.takeIf { it.state == ConnectionState.CONNECTED && it.verifiedConnections >= 2 } }
                try { await(what = "data served on the new connection") { if (agent.status.dataRequestsServed >= 2) true else null } } catch (e: AssertionError) { throw AssertionError("${e.message}: ${agent.status}; connections=${hub.connectionCount}", e) }
            } finally { agent.stop() }
        }
    }

    @Test fun networkChangedSkipsTheBackoffWaitAndReconnectsAtOnce() {
        hub.script = { HubScript().apply { dataRequests = 1 } }
        val agent = BeszelAgent(cfg(backoff = BackoffPolicy(60_000, 60_000, 1.0, 0.0, 60_000)), FakeStatsProvider())
        agent.start()
        try {
            await(what = "connected") { agent.status.takeIf { it.state == ConnectionState.CONNECTED } }
            agent.networkChanged()
            await(timeoutMs = 3_000, what = "reconnect without waiting 60 s") { if (hub.connectionCount >= 2 && agent.status.verifiedConnections >= 2) true else null }
        } finally { agent.stop() }
    }

    // --------------------------------------------------------------------------------------------------- windows

    @Test fun windowServesOnceLingersAndDisconnectsCleanly() {
        val agent = BeszelAgent(cfg(), FakeStatsProvider())
        val r = agent.runWindow(WindowOptions(maxDurationMs = 10_000, lingerAfterLastRequestMs = 400, minDataRequests = 1))
        assertEquals(WindowEnd.SERVED, r.end, r.toString())
        assertEquals(1, r.dataRequestsServed); assertEquals(5, r.requestsServed) // fingerprint + data + 3 side requests
        assertTrue(r.durationMs in 400..4_000, "was ${r.durationMs}")
        val side = hub.connections.first()
        await(what = "hub saw a close") { if (side.closedByPeer) true else null }
        assertEquals(1000, side.closeCode, "graceful close")
        assertEquals(ConnectionState.DISCONNECTED, agent.status.state)
        assertFalse(agent.status.running)
        // can run another window afterwards
        assertEquals(WindowEnd.SERVED, agent.runWindow(WindowOptions(lingerAfterLastRequestMs = 0)).end)
    }

    @Test fun windowWaitsForSecondDataRequestWhenAsked() {
        hub.script = { HubScript().apply { dataRequests = 2; dataIntervalMs = 700 } }
        val r = BeszelAgent(cfg(), FakeStatsProvider()).runWindow(WindowOptions(maxDurationMs = 10_000, lingerAfterLastRequestMs = 100, minDataRequests = 2))
        assertEquals(WindowEnd.SERVED, r.end, r.toString())
        assertEquals(2, r.dataRequestsServed)
        assertTrue(r.durationMs >= 700)
    }

    @Test fun windowTimesOutWhenTheHubNeverAsks() {
        hub.script = { HubScript().apply { dataRequests = 0 } }
        val r = BeszelAgent(cfg(), FakeStatsProvider()).runWindow(WindowOptions(maxDurationMs = 800))
        assertEquals(WindowEnd.TIMEOUT, r.end, r.toString())
        assertEquals(0, r.dataRequestsServed); assertEquals(1, r.requestsServed) // only the fingerprint
        assertTrue(r.durationMs in 700..3_000)
    }

    @Test fun windowReportsConnectFailedWhenNothingListens() {
        val dead = FakeHub().also { it.close() }
        val r = BeszelAgent(cfg(url = dead.url), FakeStatsProvider()).runWindow(WindowOptions(maxDurationMs = 5_000))
        assertEquals(WindowEnd.CONNECT_FAILED, r.end, r.toString())
        assertNotNull(r.error)
    }

    @Test fun windowReportsAuthFailedOn401AndOnBadHubSignature() {
        hub.script = { HubScript().apply { rejectWithStatus = 401 } }
        assertEquals(WindowEnd.AUTH_FAILED, BeszelAgent(cfg(), FakeStatsProvider()).runWindow().end)
        hub.script = { HubScript().apply { signWithWrongKey = true } }
        assertEquals(WindowEnd.AUTH_FAILED, BeszelAgent(cfg(), FakeStatsProvider()).runWindow().end)
    }

    @Test fun windowReportsConnectionLostWhenHubDropsBeforeServing() {
        hub.script = { HubScript().apply { dataRequests = 1; dataIntervalMs = 0; closeAfterMs = 0; sendSideRequests = false } }
        val agent = BeszelAgent(cfg(), FakeStatsProvider())
        val r = agent.runWindow(WindowOptions(maxDurationMs = 5_000, minDataRequests = 3))
        assertEquals(WindowEnd.CONNECTION_LOST, r.end, r.toString())
    }

    @Test fun windowCanBeCancelledByStopFromAnotherThread() {
        hub.script = { HubScript().apply { dataRequests = 0 } }
        val agent = BeszelAgent(cfg(), FakeStatsProvider())
        thread { Thread.sleep(400); agent.stop() }
        val r = agent.runWindow(WindowOptions(maxDurationMs = 20_000))
        assertEquals(WindowEnd.CANCELLED, r.end, r.toString())
        assertTrue(r.durationMs < 5_000)
    }

    @Test fun windowAndAlwaysOnAreMutuallyExclusive() {
        val agent = BeszelAgent(cfg(), FakeStatsProvider())
        agent.start()
        try {
            assertFailsWith<IllegalStateException> { agent.runWindow() }
        } finally { agent.stop() }
        val gate = CountDownLatch(1)
        hub.script = { HubScript().apply { dataRequests = 0 } }
        val t = thread { gate.countDown(); agent.runWindow(WindowOptions(maxDurationMs = 1_500)) }
        gate.await(); Thread.sleep(300)
        assertFailsWith<IllegalStateException> { agent.start() }
        t.join()
    }

    @Test fun slowSamplingDoesNotBlockTheSocketAndStillAnswers() {
        val provider = FakeStatsProvider().apply { sampleDelayMs = 700 }
        val r = BeszelAgent(cfg(ping = 100), provider).runWindow(WindowOptions(maxDurationMs = 10_000, lingerAfterLastRequestMs = 100))
        assertEquals(WindowEnd.SERVED, r.end, r.toString())
    }

    @Test fun providerFailureYieldsErrorReplyAndKeepsConnectionAlive() {
        val provider = FakeStatsProvider().apply { failNext = true }
        val agent = BeszelAgent(cfg(), provider)
        agent.start()
        try {
            val side = await(what = "conn") { hub.connections.firstOrNull() }
            val err = side.awaitMessage { it[0L] == 100L }!!
            assertEquals("agent error: boom", err[3L])
            assertEquals(ConnectionState.CONNECTED, agent.status.state)
            assertEquals(0, agent.status.dataRequestsServed)
        } finally { agent.stop() }
    }

    // ---------------------------------------------------------------------------------------- lifecycle / threads

    @Test fun stopIsIdempotentPromptAndSafeFromTheListenerThread() {
        val stopped = CountDownLatch(1)
        lateinit var agent: BeszelAgent
        val stopOnConnect = java.util.concurrent.atomic.AtomicBoolean(true)
        agent = BeszelAgent(cfg(), FakeStatsProvider(), AgentListener { s ->
            if (s.state == ConnectionState.CONNECTED && stopOnConnect.getAndSet(false)) { agent.stop(); stopped.countDown() }
        })
        agent.start()
        assertTrue(stopped.await(5, TimeUnit.SECONDS))
        val t0 = System.nanoTime()
        agent.stop(); agent.stop()
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 2_000)
        assertFalse(agent.status.running)
        val connections = hub.connectionCount
        Thread.sleep(500)
        assertEquals(connections, hub.connectionCount, "no reconnect after stop()")
        // restartable
        agent.start(); await(what = "connected again") { agent.status.takeIf { it.state == ConnectionState.CONNECTED } }
        agent.stop()
    }

    @Test fun noThreadsLeakAfterManyStartStopAndWindowCycles() {
        fun ours() = Thread.getAllStackTraces().keys.filter { it.isAlive && it.name.startsWith("beszel-") }
        fun nonDaemonOurs() = Thread.getAllStackTraces().keys.filter { it.isAlive && !it.isDaemon && (it.name.startsWith("beszel-") || it.name.startsWith("OkHttp")) }.map { it.name }
        hub.script = { HubScript().apply { dataRequests = 1 } }
        repeat(5) {
            val a = BeszelAgent(cfg(), FakeStatsProvider())
            a.start(); await(what = "connected") { a.status.takeIf { s -> s.state == ConnectionState.CONNECTED } }; a.stop()
        }
        repeat(3) { assertEquals(WindowEnd.SERVED, BeszelAgent(cfg(), FakeStatsProvider()).runWindow(WindowOptions(lingerAfterLastRequestMs = 0)).end) }
        // also an agent that never managed to connect
        BeszelAgent(cfg(url = FakeHub().also { it.close() }.url), FakeStatsProvider()).runWindow(WindowOptions(maxDurationMs = 3_000))
        await(timeoutMs = 8_000, what = "beszel threads gone (left: ${ours().map { it.name }})") { if (ours().isEmpty()) true else null }
        assertEquals(emptyList<String>(), nonDaemonOurs(), "agent and OkHttp threads must never keep a JVM alive")
        // OkHttp's own shared TaskRunner threads are daemon and expire by themselves; report for the record
        println("remaining OkHttp threads: " + Thread.getAllStackTraces().keys.filter { it.name.startsWith("OkHttp") }.map { "${it.name} daemon=${it.isDaemon}" })
    }

    /** Regression: nothing limited the size of what an unverified peer could make the agent decode. */
    @Test fun oversizedMessageBeforeVerificationIsRejectedAtOnce() {
        hub.script = { HubScript().apply { oversizedFirstMessageBytes = 2 * 1024 * 1024 } }
        val t0 = System.nanoTime()
        val r = BeszelAgent(cfg(verifyTimeout = 20_000), FakeStatsProvider()).runWindow(WindowOptions(maxDurationMs = 10_000))
        assertEquals(WindowEnd.CONNECT_FAILED, r.end, r.toString())
        assertTrue(r.error!!.contains("limit"), r.error)
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 5_000, "must not wait for the 20 s verification timeout")
        assertEquals(0, r.requestsServed)
    }

    /** Regression: nothing limited the size of what an unverified peer could make the agent decode. */
    @Test fun oversizedMessageAfterVerificationIsAlsoRefused() {
        hub.script = { HubScript().apply { dataRequests = 0; sendSideRequests = false } }
        val agent = BeszelAgent(cfg(backoff = BackoffPolicy(60_000, 60_000, 1.0, 0.0, 60_000)), FakeStatsProvider())
        agent.start()
        try {
            await(what = "connected") { agent.status.takeIf { it.state == ConnectionState.CONNECTED } }
            hub.connections.first().sendRaw(ByteArray(5 * 1024 * 1024))
            await(15_000, what = "dropped") { agent.status.takeIf { it.state != ConnectionState.CONNECTED } } // 5 MiB over loopback can take a while on a loaded machine
            assertTrue(agent.status.lastError!!.contains("limit"), agent.status.lastError)
        } finally { agent.stop() }
    }

    /** Fake DNS for the cleartext tests: maps names to addresses, the real resolver is never asked. */
    private class FakeDns(private val map: Map<String, List<String>>) : okhttp3.Dns {
        override fun lookup(hostname: String) = map[hostname]?.map { java.net.InetAddress.getByName(it) } ?: throw java.net.UnknownHostException(hostname)
    }

    private fun agentWithDns(url: String, dns: okhttp3.Dns, allowPublic: Boolean = false) =
        BeszelAgent(cfg(url = url).copy(allowCleartextToPublicHosts = allowPublic), FakeStatsProvider()).also { a -> a.httpClientsFactory = { HttpClients(it, systemDns = dns) } }

    /** Security review, finding 1: the token never goes unencrypted to a host name that resolves to public addresses. */
    @Test fun cleartextHubNameResolvingToPublicAddressesGetsNoConnectionAndNoToken() {
        val url = "http://hub.example:${hub.server.port}"
        val r = agentWithDns(url, FakeDns(mapOf("hub.example" to listOf("203.0.113.5")))).runWindow(WindowOptions(maxDurationMs = 5_000))
        assertEquals(WindowEnd.CONNECT_FAILED, r.end, r.toString())
        assertTrue(r.error!!.contains("resolves only to public addresses") && r.error!!.contains("https"), r.error)
        assertFalse(r.error!!.contains("UnknownHost"), "the message is meant for the user: ${r.error}")
        assertEquals(0, hub.connectionCount)
    }

    @Test fun cleartextHubNameWithALocalAddressUsesOnlyThatAddress() {
        val url = "http://hub.lan:${hub.server.port}"
        // the public address comes first: without the filter OkHttp would try it first
        val r = agentWithDns(url, FakeDns(mapOf("hub.lan" to listOf("203.0.113.5", "127.0.0.1"))))
            .runWindow(WindowOptions(maxDurationMs = 10_000, lingerAfterLastRequestMs = 200))
        assertEquals(WindowEnd.SERVED, r.end, r.toString())
    }

    @Test fun explicitlyAllowedCleartextPublicHubIsNotFiltered() {
        val config = cfg().copy(allowCleartextToPublicHosts = true)
        val dns = FakeDns(emptyMap())
        val clients = HttpClients(config, systemDns = dns)
        try {
            assertTrue(clients.client.dns === dns, "no local-only filter")
            assertNull(clients.client.proxy, "the system proxy setting applies again")
        } finally { clients.shutdown() }
        val restricted = HttpClients(cfg(), systemDns = dns)
        try {
            assertTrue(restricted.client.dns is dev.beszel.core.ws.LocalNetworkOnlyDns)
            assertEquals(java.net.Proxy.NO_PROXY, restricted.client.proxy, "no proxy may carry a restricted cleartext connection elsewhere")
        } finally { restricted.shutdown() }
    }

    /**
     * Security review, finding 5: OkHttp 4 buffers a whole WebSocket message before the agent can check its size, so an
     * unverified peer announcing a 64 MiB frame used to be able to make the agent hold it all. Now the socket stops after 1 MiB.
     */
    @Test fun unverifiedPeerCannotMakeOkHttpBufferAHugeMessage() {
        java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { server ->
            var written = 0L
            var writeFailed = false
            val peer = thread(isDaemon = true) {
                server.accept().use { s ->
                    val input = s.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                    val key = generateSequence { input.readLine() }.takeWhile { it.isNotEmpty() }
                        .first { it.startsWith("Sec-WebSocket-Key:", ignoreCase = true) }.substringAfter(':').trim()
                    val accept = java.util.Base64.getEncoder().encodeToString(
                        java.security.MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()))
                    val out = s.getOutputStream()
                    out.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n".toByteArray())
                    val size = 64L shl 20
                    out.write(byteArrayOf(0x82.toByte(), 127) + ByteArray(8) { (size ushr (56 - 8 * it)).toByte() }) // FIN+binary, 64-bit length
                    val chunk = ByteArray(64 * 1024)
                    try { while (written < size) { out.write(chunk); written += chunk.size } } catch (e: java.io.IOException) { writeFailed = true }
                }
            }
            val r = BeszelAgent(cfg(url = "http://127.0.0.1:${server.localPort}", verifyTimeout = 20_000), FakeStatsProvider())
                .runWindow(WindowOptions(maxDurationMs = 15_000))
            peer.join(10_000)
            assertEquals(WindowEnd.CONNECT_FAILED, r.end, r.toString())
            assertTrue(r.error!!.contains("before proving its identity"), r.error)
            assertTrue(writeFailed, "the agent closed the connection")
            assertTrue(written < (16L shl 20), "peer got $written bytes in (1 MiB limit + socket buffers), not the announced 64 MiB")
        }
    }

    /** The limit is lifted once the hub is verified: a 2 MiB message (below the 4 MiB message limit) is read, not fatal. */
    @Test fun readLimitIsLiftedAfterVerification() {
        hub.script = { HubScript().apply { dataRequests = 0; sendSideRequests = false } }
        val agent = BeszelAgent(cfg(backoff = BackoffPolicy(60_000, 60_000, 1.0, 0.0, 60_000)), FakeStatsProvider())
        agent.start()
        try {
            await(what = "connected") { agent.status.takeIf { it.state == ConnectionState.CONNECTED } }
            val side = hub.connections.first()
            side.sendRaw(ByteArray(2 * 1024 * 1024)) // decodes to a bare 0: not a request, ignored
            side.sendRaw(FakeHub.hubRequest(dev.beszel.core.proto.Action.GET_DATA, 500L, data = { mapHeader(1); uint(0); uint(60_000) }))
            assertNotNull(side.awaitMessage(10_000) { it[0L] == 500L }, "still connected and serving after 2 MiB")
            assertEquals(ConnectionState.CONNECTED, agent.status.state)
            assertEquals(1, hub.connectionCount)
        } finally { agent.stop() }
    }

    /** Regression: OkHttp followed redirects and resent X-Token to the redirect target. */
    @Test fun redirectsAreNotFollowedAndTheTokenNeverReachesTheTarget() {
        FakeHub().use { target ->
            hub.script = { HubScript().apply { rejectWithStatus = 302 } }
            hub.redirectTo = "${target.url}/api/beszel/agent-connect"
            val r = BeszelAgent(cfg(), FakeStatsProvider()).runWindow(WindowOptions(maxDurationMs = 5_000))
            assertEquals(WindowEnd.CONNECT_FAILED, r.end, r.toString())
            assertTrue(r.error!!.contains("redirect"), r.error)
            assertEquals(1, hub.connectionCount)
            assertEquals(0, target.connectionCount, "redirect target must not be contacted")
            assertEquals(0, target.server.requestCount)
        }
    }

    private fun tlsContext(): javax.net.ssl.SSLSocketFactory {
        val ks = java.security.KeyStore.getInstance("PKCS12").apply { FakeHubAgentTest::class.java.getResourceAsStream("/tls/test-hub.p12")!!.use { load(it, "changeit".toCharArray()) } }
        val kmf = javax.net.ssl.KeyManagerFactory.getInstance("PKIX") /* SunX509 cannot pick an RSA-PSS scheme for TLS 1.3 */.apply { init(ks, "changeit".toCharArray()) }
        return javax.net.ssl.SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }.socketFactory
    }

    /** Covers the caCertificatesPem path (private CA hub over wss) which had no test. */
    @Test fun privateCaHubIsTrustedOnlyWhenItsCertificateIsConfigured() {
        FakeHub(tls = tlsContext()).use { tlsHub ->
            val pem = javaClass.getResource("/tls/test-hub.pem")!!.readText()
            fun config(ca: String?) = AgentConfig(hubUrl = tlsHub.url.replace("localhost", "127.0.0.1"), token = tlsHub.token, hubPublicKeys = tlsHub.authorizedKey,
                dataDir = dataDir, connectTimeoutMs = 3_000, caCertificatesPem = ca)
            assertFalse(config(pem).isCleartext)
            val ok = BeszelAgent(config(pem), FakeStatsProvider()).runWindow(WindowOptions(maxDurationMs = 10_000, lingerAfterLastRequestMs = 200))
            assertEquals(WindowEnd.SERVED, ok.end, ok.toString())
            val untrusted = BeszelAgent(config(null), FakeStatsProvider()).runWindow(WindowOptions(maxDurationMs = 10_000))
            assertEquals(WindowEnd.CONNECT_FAILED, untrusted.end, untrusted.toString())
            assertEquals(0, untrusted.requestsServed)
        }
    }

    /** Regression: an exception while building the HTTP stack left windowActive = true, wedging the agent forever. */
    @Test fun failureWhileSettingUpAWindowDoesNotWedgeTheAgent() {
        val agent = BeszelAgent(cfg(), FakeStatsProvider())
        agent.httpClientsFactory = { throw IllegalStateException("cannot build http stack") }
        val failed = agent.runWindow(WindowOptions(maxDurationMs = 3_000))
        assertEquals(WindowEnd.CONNECT_FAILED, failed.end)
        assertTrue(failed.error!!.contains("cannot build http stack"))
        agent.httpClientsFactory = ::HttpClients
        assertEquals(WindowEnd.SERVED, agent.runWindow(WindowOptions(maxDurationMs = 10_000, lingerAfterLastRequestMs = 200)).end, "a later window works")
        agent.start(); try { await(what = "start() works too") { agent.status.takeIf { it.state == ConnectionState.CONNECTED } } } finally { agent.stop() }
    }

    /** Regression: the port 0 of an ephemeral SSH listener was sent to the hub as the agent's SSH port. */
    @Test fun registrationReportsTheBoundSshPortNotZero() {
        hub.script = { HubScript().apply { needSysInfo = true; dataRequests = 0 } }
        val config = AgentConfig(hubUrl = hub.url, token = hub.token, hubPublicKeys = hub.authorizedKey, dataDir = dataDir, pingIntervalMs = 0,
            experimentalSshServer = SshServerConfig(port = 0, bindAddress = "127.0.0.1"))
        val agent = BeszelAgent(config, FakeStatsProvider())
        agent.start()
        try {
            val side = await(what = "conn") { hub.connections.firstOrNull() }
            val fp = side.awaitMessage { it[0L] == 1L }!![2L].asMap()!!
            val bound = agent.status.ssh!!.port
            assertTrue(bound > 0)
            assertEquals(bound.toString(), fp[2L])
        } finally { agent.stop() }
    }

    /** Regression: a configured User-Agent was added next to ours instead of replacing it. */
    @Test fun configuredUserAgentReplacesTheDefault() {
        val agent = BeszelAgent(cfg(headers = listOf("User-Agent" to "MyApp/1.0", "X-Extra" to "1")), FakeStatsProvider())
        agent.start()
        try {
            await(what = "connect") { hub.upgradeRequests.firstOrNull() }
            assertEquals(listOf("MyApp/1.0"), hub.upgradeRequests.first().headers.values("User-Agent"))
        } finally { agent.stop() }
    }
}
