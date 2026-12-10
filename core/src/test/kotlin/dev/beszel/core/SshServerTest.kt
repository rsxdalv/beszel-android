package dev.beszel.core

import dev.beszel.core.cbor.CborReader
import dev.beszel.core.cbor.CborWriter
import dev.beszel.core.cbor.asMap
import dev.beszel.core.proto.Action
import dev.beszel.core.ssh.ChaCha20
import dev.beszel.core.ssh.ChaCha20Poly1305Ssh
import dev.beszel.core.testutil.FakeStatsProvider
import dev.beszel.core.testutil.TestKey
import dev.beszel.core.testutil.TestSshClient
import org.junit.jupiter.api.AfterEach
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Hermetic tests of the experimental SSH server, driven by an independent minimal test client. */
class SshServerTest {
    private val hubKey = TestKey.generate()
    private val dataDir: File = Files.createTempDirectory("beszel-ssh-test").toFile()
    private val agents = ArrayList<BeszelAgent>()
    private val clients = ArrayList<TestSshClient>()

    @AfterEach fun cleanUp() {
        clients.forEach { it.close() }
        agents.forEach { it.stop() }
        dataDir.deleteRecursively()
    }

    private fun start(ssh: SshServerConfig = SshServerConfig(port = 0, bindAddress = "127.0.0.1"), keys: String = hubKey.authorizedKeysLine()): Pair<BeszelAgent, Int> {
        val agent = BeszelAgent(
            AgentConfig(hubUrl = null, token = "", hubPublicKeys = keys, dataDir = dataDir, experimentalSshServer = ssh),
            FakeStatsProvider(),
        )
        agents += agent
        agent.start()
        val port = agent.status.ssh!!.also { assertTrue(it.listening, it.toString()) }.port
        return agent to port
    }

    private fun client(port: Int, version: String = "SSH-2.0-beszel_0.21.2") = TestSshClient("127.0.0.1", port, version).also { clients += it }.connect()

    private fun authed(port: Int, version: String = "SSH-2.0-beszel_0.21.2") = client(port, version).also { assertTrue(it.authenticate(hubKey)) }

    private fun request(action: Int, data: ((CborWriter) -> Unit)? = null): ByteArray = CborWriter().apply {
        mapHeader(if (data == null) 1 else 2); uint(0); uint(action.toLong()); if (data != null) { uint(1); data(this) }
    }.toByteArray()

    private fun getData(w: CborWriter) { w.mapHeader(2); w.uint(0); w.uint(60_000); w.uint(1); w.bool(true) }

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    // ------------------------------------------------------------------------------------------ cipher vectors

    @Test fun chacha20MatchesRfc8439() {
        val key = ByteArray(32) { it.toByte() }
        val block = ChaCha20.block(key, 1, hex("000000090000004a00000000"))
        assertEquals("10f1e7e4d13b5915500fdd1fa32071c4c7d1f4c733c068030422aa9ac3d46c4ed2826446079faa0914c2d705d98b02a2b5129cd1de164eb9cbd083e8a2503c4e", block.hex())
        val pt = "Ladies and Gentlemen of the class of '99: If I could offer you only one tip for the future, sunscreen would be it.".toByteArray()
        assertEquals(
            "6e2e359a2568f98041ba0728dd0d6981e97e7aec1d4360c20a27afccfd9fae0bf91b65c5524733ab8f593dabcd62b3571639d624e65152ab8f530c359f0861d807ca0dbf500d6a6156a38e088a22b65e52bc514d16ccf806818ce91ab77937365af90bbf74a35be6b40b8eedf2785e42874d",
            ChaCha20.xor(key, hex("000000000000004a00000000"), 1, pt).hex(),
        )
    }

    /** Expected bytes produced by an independent construction (Python `cryptography`, OpenSSH's 64-bit counter layout). */
    @Test fun opensshChaChaPolyPacketMatchesIndependentImplementation() {
        val key = ByteArray(64) { it.toByte() }
        val body = hex("046465666768696a6b6c6d6e6f70717273747576777800000000")
        val expected = hex("9dd81a66c8ac867a45f7f059c2e22edea36c780ee36ac29b1cc0d2a1e790bf346267aa2da628585b507012b8112e")
        val cipher = ChaCha20Poly1305Ssh(key)
        val sealed = cipher.seal(5, body)
        assertContentEquals(expected, sealed)
        val encLen = sealed.copyOfRange(0, 4)
        assertEquals(body.size, cipher.decryptLength(5, encLen))
        assertContentEquals(body, cipher.open(5, encLen, sealed.copyOfRange(4, sealed.size - 16), sealed.copyOfRange(sealed.size - 16, sealed.size)))
        val bad = sealed.copyOf().also { it[10] = (it[10].toInt() xor 1).toByte() }
        assertFailsWith<java.io.IOException> { cipher.open(5, encLen, bad.copyOfRange(4, bad.size - 16), bad.copyOfRange(bad.size - 16, bad.size)) }
    }

    // ------------------------------------------------------------------------------------------------ protocol

    @Test fun identifiesAsBeszelAndServesGetDataLikeTheGoAgent() {
        val (agent, port) = start()
        val c = authed(port)
        assertEquals("SSH-2.0-beszel_0.21.2", c.serverVersion)
        val r = c.runShell(request(Action.GET_DATA, ::getData))
        assertEquals(0, r.exitStatus)
        val resp = CborReader.decode(r.stdout).asMap()!!
        assertEquals(setOf(1L), resp.keys, "AgentResponse with SystemData only (no id over SSH)")
        val data = resp[1L].asMap()!!
        assertEquals(1L, data[1L].asMap()!![20L], "ConnectionType SSH")
        assertEquals("Pixel-Test", data[4L].asMap()!![0L], "details requested")
        assertEquals(12.35, data[0L].asMap()!![0L])
        assertEquals(1, agent.status.dataRequestsServed)
        assertEquals(1, agent.status.ssh?.activeConnections)
    }

    @Test fun oneConnectionServesManySessionsLikeTheHubDoes() {
        val (agent, port) = start()
        val c = authed(port)
        repeat(3) { assertEquals(0, c.runShell(request(Action.GET_DATA, ::getData)).exitStatus) }
        assertEquals(setOf(4L), CborReader.decode(c.runShell(request(Action.GET_CONTAINER_LOGS)).stdout).asMap()!!.keys)
        assertEquals(3, agent.status.dataRequestsServed)
    }

    @Test fun checkFingerprintAndUnknownActionsAreAnsweredWithErrors() {
        val (_, port) = start()
        val c = authed(port)
        assertEquals("unsupported action", CborReader.decode(c.runShell(request(Action.CHECK_FINGERPRINT)).stdout).asMap()!![3L])
        assertEquals("unknown action: 99", CborReader.decode(c.runShell(request(99)).stdout).asMap()!![3L])
        assertEquals("unsupported operation", CborReader.decode(c.runShell(request(Action.GET_SYSTEMD_INFO)).stdout).asMap()!![3L])
    }

    @Test fun malformedOrTruncatedRequestFallsBackToTheOneShotPayload() {
        val (_, port) = start()
        val c = authed(port)
        for (garbage in listOf(byteArrayOf(0xff.toByte()), byteArrayOf(0xa2.toByte(), 0x00), "not cbor at all".toByteArray())) {
            val r = c.runShell(garbage)
            assertEquals(0, r.exitStatus)
            val bare = CborReader.decode(r.stdout).asMap()!!
            assertTrue(bare.containsKey(0L) && bare.containsKey(1L), "bare CombinedData {0: stats, 1: info}: ${bare.keys}")
        }
    }

    @Test fun hub012GetsTheBareCombinedDataWithoutSendingARequest() {
        val (agent, port) = start()
        val r = authed(port, "SSH-2.0-beszel_0.12.4").runShell(null)
        assertEquals(0, r.exitStatus)
        assertEquals(1L, CborReader.decode(r.stdout).asMap()!![1L].asMap()!![20L])
        assertEquals(1, agent.status.dataRequestsServed)
    }

    @Test fun hubBefore012WantsJsonWhichIsNotImplementedSoItGetsExitStatus1() {
        val (agent, port) = start()
        for (v in listOf("SSH-2.0-beszel_0.11.1", "SSH-2.0-OpenSSH_9.6")) {
            val r = authed(port, v).runShell(null)
            assertEquals(1, r.exitStatus, v); assertEquals(0, r.stdout.size)
        }
        assertEquals(0, agent.status.dataRequestsServed)
    }

    // -------------------------------------------------------------------------------------------- authorisation

    @Test fun onlyTheConfiguredHubKeyIsAccepted() {
        val (agent, port) = start()
        client(port).use { assertFalse(it.authenticate(TestKey.generate()), "unknown key") }
        client(port).use { assertFalse(it.authenticate(hubKey, signWith = TestKey.generate()), "hub key presented but signed by someone else") }
        client(port).use { assertFalse(it.authenticate(hubKey, probe = false, signWith = TestKey.generate())) }
        assertEquals(0, agent.status.ssh?.activeConnections)
        assertEquals(0, agent.status.dataRequestsServed)
        assertTrue(client(port).authenticate(hubKey), "the hub key still works afterwards")
    }

    @Test fun anyOfSeveralConfiguredKeysWorks() {
        val second = TestKey.generate()
        val (_, port) = start(keys = hubKey.authorizedKeysLine() + "\n# spare\n" + second.authorizedKeysLine())
        assertTrue(client(port).authenticate(second))
        assertTrue(client(port).authenticate(hubKey))
    }

    @Test fun noPtyNoExecNoForwardingNoUnknownChannels() {
        val (_, port) = start()
        val c = authed(port)
        assertNull(c.openChannel("direct-tcpip"), "port forwarding refused")
        assertNull(c.openChannel("x11"))
        val ch = c.openChannel()!!
        assertFalse(c.request(ch, "pty-req"), "no pty")
        assertFalse(c.request(ch, "exec"), "no exec")
        assertFalse(c.request(ch, "subsystem"))
        assertTrue(c.request(ch, "shell"))
        assertFalse(c.request(ch, "shell"), "second shell on the same channel")
    }

    @Test fun nonSshPeerIsDroppedAndTheServerKeepsServing() {
        val (_, port) = start()
        java.net.Socket("127.0.0.1", port).use { s ->
            s.soTimeout = 5_000
            s.getOutputStream().write("GET / HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray())
            val banner = s.getInputStream().readNBytes(15)
            assertEquals("SSH-2.0-beszel_", String(banner))
        }
        assertEquals(0, authed(port).runShell(request(Action.GET_DATA, ::getData)).exitStatus, "still serving")
    }

    // ----------------------------------------------------------------------------------------- limits/lifecycle

    @Test fun authenticatedConnectionLimitIsEnforced() {
        val (_, port) = start(SshServerConfig(port = 0, bindAddress = "127.0.0.1", maxConnections = 1))
        val first = authed(port)
        val second = client(port)
        assertFalse(second.authenticate(hubKey), "a second hub connection is refused after authenticating")
        assertEquals(0, first.runShell(request(Action.GET_DATA, ::getData)).exitStatus, "the first one is unaffected")
    }

    private fun rawSocket(port: Int) = java.net.Socket("127.0.0.1", port).also { it.soTimeout = 3_000 }

    /** A raw TCP peer from [from] (any 127/8 address works on Linux loopback), so tests can play several addresses. */
    private fun rawSocketFrom(from: String, port: Int) = java.net.Socket().also {
        it.bind(java.net.InetSocketAddress(from, 0)); it.connect(java.net.InetSocketAddress("127.0.0.1", port), 3_000); it.soTimeout = 3_000
    }

    /** True if the peer closed the connection within [ms] (EOF or reset), false if it stayed open. */
    private fun closedWithin(s: java.net.Socket, ms: Long): Boolean {
        s.soTimeout = 100
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            try { if (s.getInputStream().read() < 0) return true } catch (e: java.net.SocketTimeoutException) { } catch (e: java.io.IOException) { return true }
        }
        return false
    }

    /** Regression: only a per-read timeout existed, so a peer dripping one byte per second held a slot forever. */
    @Test fun slowDripPeerIsCutOffByTheAbsoluteLoginDeadline() {
        val (_, port) = start(SshServerConfig(port = 0, bindAddress = "127.0.0.1", loginTimeoutMs = 1_000))
        rawSocket(port).use { s ->
            val out = s.getOutputStream()
            val t0 = System.currentTimeMillis()
            out.write("SSH-2.0-drip".toByteArray())
            var closedAt = -1L
            while (System.currentTimeMillis() - t0 < 5_000 && closedAt < 0) {
                try { out.write('x'.code); out.flush() } catch (e: java.io.IOException) { closedAt = System.currentTimeMillis() - t0; break }
                if (closedWithin(s, 250)) closedAt = System.currentTimeMillis() - t0
            }
            assertTrue(closedAt in 0..3_000, "closed after $closedAt ms; the 1 s login deadline must not be extendable by dripping")
        }
    }

    /**
     * Regression (security review, finding 2): two idle connections filled the whole pre-auth budget for 30 s at a time, so
     * anyone who could reach the port kept the hub out by reconnecting. Now one address holds at most 2 of 8 pending slots.
     */
    @Test fun idleConnectionsFromOneAddressCannotLockTheHubOut() {
        val (agent, port) = start() // default limits
        val idle = (1..6).map { rawSocketFrom("127.0.0.2", port) }
        Thread.sleep(200)
        idle.drop(2).forEach { assertTrue(closedWithin(it, 2_000), "an address gets no more than 2 pending slots") }
        idle.take(2).forEach { assertFalse(closedWithin(it, 200), "the first two are still pending") }
        assertEquals(0, authed(port).runShell(request(Action.GET_DATA, ::getData)).exitStatus, "the hub (another address) gets in")
        assertEquals(1, agent.status.ssh?.activeConnections)
        idle.forEach { it.close() }
    }

    @Test fun aFullPendingBudgetMakesRoomForANewAddressByDroppingTheOldestOfTheBiggestHolder() {
        val (_, port) = start(SshServerConfig(port = 0, bindAddress = "127.0.0.1", maxUnauthenticated = 2, maxUnauthenticatedPerAddress = 2))
        val oldest = rawSocketFrom("127.0.0.2", port); Thread.sleep(100)
        val newer = rawSocketFrom("127.0.0.2", port); Thread.sleep(100)
        assertEquals(0, authed(port).runShell(request(Action.GET_DATA, ::getData)).exitStatus, "the hub gets a slot although the budget was full")
        assertTrue(closedWithin(oldest, 2_000), "the oldest pending connection of the address holding the most slots was dropped")
        assertFalse(closedWithin(newer, 200), "only one was dropped")
        oldest.close(); newer.close()
    }

    @Test fun pendingPeersOnEqualFootingDoNotKnockEachOtherOut() {
        val (_, port) = start(SshServerConfig(port = 0, bindAddress = "127.0.0.1", maxUnauthenticated = 2, maxUnauthenticatedPerAddress = 2))
        val a = rawSocketFrom("127.0.0.2", port); val b = rawSocketFrom("127.0.0.3", port)
        Thread.sleep(200)
        rawSocketFrom("127.0.0.3", port).use { assertTrue(closedWithin(it, 2_000), "an address already holding as many slots as anyone is turned away") }
        assertFalse(closedWithin(a, 200)); assertFalse(closedWithin(b, 200))
        a.close(); b.close()
    }

    /** Security review, finding 3: refused peers get no SSH byte at all, and the user can see that someone was refused. */
    @Test fun peersThePeerFilterRefusesAreClosedBeforeAnySshAndCounted() {
        val (agent, port) = start(SshServerConfig(port = 0, bindAddress = "127.0.0.1", peerFilter = PeerFilter { _, remote -> remote.hostAddress != "127.0.0.2" }))
        rawSocketFrom("127.0.0.2", port).use { s -> assertEquals(-1, s.getInputStream().read(), "closed without the SSH banner") }
        val ssh = agent.status.ssh!!
        assertEquals(1, ssh.refusedPeers); assertEquals("127.0.0.2", ssh.lastRefusedPeer)
        assertEquals(0, authed(port).runShell(request(Action.GET_DATA, ::getData)).exitStatus, "an accepted peer is served")
    }

    /** Every other test here connects over loopback with the default filter, which is what proves loopback is accepted. */
    @Test fun theDefaultPeerFilterAllowsLocalNetworksOnly() {
        assertEquals(PeerFilter.LOCAL_NETWORKS, SshServerConfig().peerFilter)
        assertEquals(0, start().second.let { authed(it) }.runShell(request(Action.GET_DATA, ::getData)).exitStatus)
    }

    /** Regression: pre-auth peers shared the one connection budget with the hub. */
    @Test fun unauthenticatedPeersHaveTheirOwnSmallBudget() {
        val (agent, port) = start(SshServerConfig(port = 0, bindAddress = "127.0.0.1", maxConnections = 1, maxUnauthenticated = 2))
        val hub = authed(port)
        val idle1 = rawSocket(port); val idle2 = rawSocket(port)
        Thread.sleep(200) // let the server register both
        rawSocket(port).use { third -> assertTrue(closedWithin(third, 2_000), "third pre-auth peer is turned away") }
        assertEquals(0, hub.runShell(request(Action.GET_DATA, ::getData)).exitStatus, "authenticated hub session is not starved")
        assertEquals(1, agent.status.ssh?.activeConnections)
        idle1.close(); idle2.close()
    }

    /** Regression: PK_OK replies were not counted, so a peer could query keys forever. */
    @Test fun keyQueriesCountTowardTheAuthenticationFailureCap() {
        val (_, port) = start()
        val c = client(port)
        c.serviceRequest()
        var hungUpAt = -1
        for (i in 1..20) if (c.probeKey(hubKey) == -1) { hungUpAt = i; break }
        assertTrue(hungUpAt in 1..10, "server hung up after $hungUpAt key queries")
    }

    /** Regression: any accept() IOException (EMFILE...) ended the accept loop for good; a constructor failure killed the thread. */
    @Test fun acceptLoopSurvivesTransientErrorsAndBrokenSockets() {
        val flaky = object : ServerSocket() {
            @Volatile var failures = 2
            @Volatile var poison = 1
            override fun accept(): java.net.Socket {
                if (failures > 0) { failures--; throw java.io.IOException("Too many open files") }
                if (poison > 0) { poison--; return object : java.net.Socket() { override fun getInputStream(): java.io.InputStream = throw java.io.IOException("boom") } }
                return super.accept()
            }
        }
        val config = AgentConfig(hubUrl = null, token = "", hubPublicKeys = hubKey.authorizedKeysLine(), dataDir = dataDir,
            experimentalSshServer = SshServerConfig(port = 0, bindAddress = "127.0.0.1"))
        val server = dev.beszel.core.ssh.SshAgentServer(config, config.experimentalSshServer!!, dev.beszel.core.proto.AgentCore(config, FakeStatsProvider(), onGetDataServed = {}),
            object : dev.beszel.core.ssh.SshAgentServer.Host { override fun onStatus(s: SshStatus) {}; override fun onRequestServed(action: Int) {} }) { flaky }
        server.start()
        try {
            val c = TestSshClient("127.0.0.1", server.boundPort).also { clients += it }.connect()
            assertTrue(c.authenticate(hubKey))
            assertEquals(0, c.runShell(request(Action.GET_DATA, ::getData)).exitStatus)
        } finally { server.stop() }
    }

    @Test fun idleConnectionsAreClosed() {
        val (agent, port) = start(SshServerConfig(port = 0, bindAddress = "127.0.0.1", idleTimeoutMs = 700))
        val c = authed(port)
        assertEquals(1, agent.status.ssh?.activeConnections)
        assertTrue(c.isClosedByServer(), "server hangs up after the idle timeout")
        val deadline = System.currentTimeMillis() + 3_000
        while (agent.status.ssh?.activeConnections != 0 && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertEquals(0, agent.status.ssh?.activeConnections)
    }

    @Test fun hostKeyIsPersistedInDataDir() {
        val (a1, p1) = start()
        val k1 = client(p1).hostKeyBlob
        a1.stop()
        val (_, p2) = start()
        assertContentEquals(k1, client(p2).hostKeyBlob)
        assertEquals(32L, File(dataDir, "ssh_host_key").length())
    }

    @Test fun bindFailureIsReportedNotThrown() {
        ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { busy ->
            val agent = BeszelAgent(
                AgentConfig(hubUrl = null, token = "", hubPublicKeys = hubKey.authorizedKeysLine(),
                    experimentalSshServer = SshServerConfig(port = busy.localPort, bindAddress = "127.0.0.1")), FakeStatsProvider())
            agents += agent
            agent.start()
            val ssh = agent.status.ssh!!
            assertFalse(ssh.listening); assertNotNull(ssh.lastError)
        }
    }

    @Test fun stopClosesConnectionsAndLeavesNoThreads() {
        fun ours() = Thread.getAllStackTraces().keys.filter { it.isAlive && it.name.startsWith("beszel-ssh") }.map { it.name }
        repeat(3) {
            val (agent, port) = start()
            val c = authed(port)
            c.runShell(request(Action.GET_DATA, ::getData))
            val open = c.openChannel()!!; c.request(open, "shell") // a session blocked waiting for stdin
            agent.stop()
            assertTrue(c.isClosedByServer())
            assertFalse(agent.status.running)
        }
        val deadline = System.currentTimeMillis() + 5_000
        while (ours().isNotEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(50)
        assertEquals(emptyList<String>(), ours())
    }

    @Test fun sshOnlyModeRequiresTheExperimentalFlag() {
        assertFailsWith<IllegalArgumentException> { AgentConfig(hubUrl = null, token = "", hubPublicKeys = hubKey.authorizedKeysLine()) }
    }

    /** Regression: a corrupt host key file was replaced silently; the file was created world-readable before chmod. */
    @Test fun corruptHostKeyIsReplacedWithALogLineAndStaysOwnerOnly() {
        val keyFile = File(dataDir, "ssh_host_key")
        keyFile.writeBytes(ByteArray(5))
        val logged = ArrayList<String>()
        val config = AgentConfig(hubUrl = null, token = "", hubPublicKeys = hubKey.authorizedKeysLine(), dataDir = dataDir,
            experimentalSshServer = SshServerConfig(port = 0, bindAddress = "127.0.0.1"), logger = AgentLogger { _, m, _ -> logged += m })
        val agent = BeszelAgent(config, FakeStatsProvider()); agents += agent
        agent.start()
        assertTrue(logged.any { it.contains("corrupt") }, logged.toString())
        assertEquals(32L, keyFile.length())
        assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(keyFile.toPath())))
        assertEquals(listOf("ssh_host_key"), dataDir.list()!!.filter { it.startsWith("ssh_host_key") }, "no temp file left behind")
    }

    // ------------------------------------------------------------------------------------- strict key exchange

    /** Security review, finding 4 (Terrapin, CVE-2023-48795): strict KEX is offered, and used with a client that offers it. */
    @Test fun strictKexIsOfferedAndUsedWhenTheClientOffersIt() {
        val (_, port) = start()
        val c = client(port)
        assertTrue(c.serverOfferedStrict, "server lists kex-strict-s-v00@openssh.com")
        assertTrue(c.strictActive)
        assertTrue(c.authenticate(hubKey), "sequence numbers restarted at 0 on both sides, or the first encrypted packet would fail its MAC")
        repeat(2) { assertEquals(0, c.runShell(request(Action.GET_DATA, ::getData)).exitStatus) }
    }

    @Test fun clientsWithoutStrictKexStillWork() {
        val (_, port) = start()
        val c = TestSshClient("127.0.0.1", port, strictKex = false).also { clients += it }.connect()
        assertFalse(c.strictActive)
        assertTrue(c.authenticate(hubKey))
        assertEquals(0, c.runShell(request(Action.GET_DATA, ::getData)).exitStatus)
    }

    /** Terrapin's trick is an extra packet before NEWKEYS that shifts the sequence numbers; strict mode refuses any. */
    @Test fun strictKexRefusesExtraPacketsDuringTheKeyExchange() {
        val (_, port) = start()
        for ((beforeKexInit, beforeEcdhInit) in listOf(true to false, false to true)) {
            val what = if (beforeKexInit) "IGNORE before KEXINIT" else "IGNORE before KEX_ECDH_INIT"
            val strict = TestSshClient("127.0.0.1", port, strictKex = true, ignoreBeforeKexInit = beforeKexInit, ignoreBeforeEcdhInit = beforeEcdhInit).also { clients += it }
            assertFailsWith<java.io.IOException>("strict: $what must end the connection") { strict.connect() }
            // Without strict KEX an IGNORE there is legal (RFC 4253 section 11.2) and the connection works as before.
            val lax = TestSshClient("127.0.0.1", port, strictKex = false, ignoreBeforeKexInit = beforeKexInit, ignoreBeforeEcdhInit = beforeEcdhInit).also { clients += it }.connect()
            assertTrue(lax.authenticate(hubKey), "non-strict: $what is tolerated")
        }
    }

    /** No re-keying: the connection must end before the 32-bit sequence number (the cipher nonce) could repeat. */
    @Test fun connectionEndsWhenThePacketLimitForOneKeyIsReached() {
        val config = AgentConfig(hubUrl = null, token = "", hubPublicKeys = hubKey.authorizedKeysLine(), dataDir = dataDir,
            experimentalSshServer = SshServerConfig(port = 0, bindAddress = "127.0.0.1"))
        val server = dev.beszel.core.ssh.SshAgentServer(config, config.experimentalSshServer!!, dev.beszel.core.proto.AgentCore(config, FakeStatsProvider(), onGetDataServed = {}),
            object : dev.beszel.core.ssh.SshAgentServer.Host { override fun onStatus(s: SshStatus) {}; override fun onRequestServed(action: Int) {} },
            maxPacketsPerKey = 40)
        server.start()
        try {
            val c = TestSshClient("127.0.0.1", server.boundPort).also { clients += it }.connect()
            assertTrue(c.authenticate(hubKey))
            var served = 0
            val ended = (1..30).firstOrNull {
                try { if (c.runShell(request(Action.GET_DATA, ::getData)).exitStatus == 0) served++; false } catch (e: Exception) { true }
            }
            assertNotNull(ended, "the server must hang up; 30 sessions are far more than 40 packets per direction")
            assertTrue(served in 1..10, "served $served sessions before the limit")
        } finally { server.stop() }
    }
}
