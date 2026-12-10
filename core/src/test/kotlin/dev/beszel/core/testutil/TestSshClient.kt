package dev.beszel.core.testutil

import com.google.crypto.tink.subtle.Ed25519Sign
import com.google.crypto.tink.subtle.Ed25519Verify
import com.google.crypto.tink.subtle.X25519
import dev.beszel.core.crypto.HubPublicKey
import dev.beszel.core.crypto.SshWire
import dev.beszel.core.ssh.ChaCha20Poly1305Ssh
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** An ed25519 client key, as the hub has one. */
class TestKey(private val seed: ByteArray, val publicKey: ByteArray) {
    fun sign(data: ByteArray): ByteArray = Ed25519Sign(seed).sign(data)
    fun blob(): ByteArray = HubPublicKey(publicKey).sshBlob()
    fun authorizedKeysLine(): String = "ssh-ed25519 " + Base64.getEncoder().encodeToString(blob()) + " test-hub"

    companion object {
        fun generate(): TestKey = Ed25519Sign.KeyPair.newKeyPair().let { TestKey(it.privateKey, it.publicKey) }
    }
}

/**
 * A deliberately small SSH client for tests: only what a Beszel hub does (curve25519-sha256, ssh-ed25519,
 * chacha20-poly1305@openssh.com, publickey auth, session channel + shell). Written independently of the server's
 * connection code (it shares only the packet cipher, which has its own golden vectors from Python's `cryptography`).
 * It also verifies the server's host key signature, and can misbehave on purpose (pty, exec, direct-tcpip, bad key).
 *
 * [strictKex]: offer OpenSSH's strict key exchange (like the Go client since x/crypto 0.17); it is used when the server
 * offers it too, see [strictActive]. [localAddress] binds the client socket to a source address (e.g. 127.0.0.2) so
 * tests can play peers on different addresses. The `ignoreBefore*` flags inject an SSH_MSG_IGNORE at that point of the
 * key exchange, which strict mode forbids.
 */
class TestSshClient(
    host: String,
    port: Int,
    private val clientVersion: String = "SSH-2.0-beszel_0.21.2",
    timeoutMs: Int = 5_000,
    private val strictKex: Boolean = true,
    localAddress: String? = null,
    private val ignoreBeforeKexInit: Boolean = false,
    private val ignoreBeforeEcdhInit: Boolean = false,
) : Closeable {
    private val socket = Socket().apply {
        if (localAddress != null) bind(java.net.InetSocketAddress(localAddress, 0))
        connect(java.net.InetSocketAddress(host, port), timeoutMs)
        soTimeout = timeoutMs; tcpNoDelay = true
    }
    private val input = socket.getInputStream().buffered()
    private val output = socket.getOutputStream().buffered()
    private val random = SecureRandom()
    private var seqIn = 0L
    private var seqOut = 0L
    private var cipherIn: ChaCha20Poly1305Ssh? = null
    private var cipherOut: ChaCha20Poly1305Ssh? = null
    private lateinit var sessionId: ByteArray
    lateinit var serverVersion: String
    lateinit var hostKeyBlob: ByteArray
    private var nextChannel = 0L
    /** The server listed `kex-strict-s-v00@openssh.com` in its KEXINIT. */
    var serverOfferedStrict = false; private set
    /** Strict key exchange is in effect (both sides offered it). */
    var strictActive = false; private set

    class SessionResult(val stdout: ByteArray, val exitStatus: Int?)

    private fun readFully(n: Int): ByteArray {
        val b = ByteArray(n); var off = 0
        while (off < n) { val r = input.read(b, off, n - off); if (r < 0) throw IOException("EOF"); off += r }
        return b
    }

    private fun readLine(): String {
        val sb = ByteArrayOutputStream()
        while (true) { val c = input.read(); if (c < 0) throw IOException("EOF"); if (c == '\n'.code) break; sb.write(c) }
        return sb.toString("UTF-8").trimEnd('\r')
    }

    private fun readPacket(): ByteArray {
        val c = cipherIn
        // A desynchronised sequence number decrypts the length to garbage: fail cleanly instead of allocating gigabytes.
        fun checked(len: Long): Int = if (len in 1..MAX_PACKET) len.toInt() else throw IOException("bad packet length $len (sequence numbers out of step?)")
        val body = if (c == null) readFully(checked(SshWire.Reader(readFully(4)).uint32()))
        else {
            val encLen = readFully(4); val len = checked(c.decryptLength(seqIn, encLen).toLong())
            val enc = readFully(len); c.open(seqIn, encLen, enc, readFully(16))
        }
        seqIn++
        return body.copyOfRange(1, body.size - (body[0].toInt() and 0xff))
    }

    /** Next message other than IGNORE/DEBUG. Throws IOException at EOF or when the server disconnects. */
    fun readMessage(): ByteArray {
        while (true) {
            val p = readPacket()
            when (p[0].toInt()) { 2, 4 -> continue; 1 -> throw IOException("server disconnected: " + SshWire.Reader(p, 5).text()); else -> return p }
        }
    }

    fun send(payload: ByteArray) {
        val c = cipherOut
        var pad = 8 - ((1 + payload.size + (if (c == null) 4 else 0)) % 8)
        if (pad < 4) pad += 8
        val body = byteArrayOf(pad.toByte()) + payload + ByteArray(pad)
        output.write(if (c == null) SshWire.blob { uint32(body.size.toLong()); raw(body) } else c.seal(seqOut, body)); output.flush()
        seqOut++
    }

    fun send(type: Int, body: SshWire.Writer.() -> Unit = {}) = send(SshWire.blob { byte(type); body() })

    /** Sends [type]... and returns the next message type (or -1 on EOF/disconnect). */
    fun nextType(): Int = try { readMessage()[0].toInt() } catch (e: IOException) { -1 }

    fun connect(): TestSshClient {
        output.write("$clientVersion\r\n".toByteArray()); output.flush()
        serverVersion = readLine()
        val kex = listOf("curve25519-sha256", "ext-info-c") + (if (strictKex) listOf("kex-strict-c-v00@openssh.com") else emptyList())
        val myInit = SshWire.blob {
            byte(20); raw(ByteArray(16).also { random.nextBytes(it) })
            nameList(kex); nameList(listOf("ssh-ed25519"))
            nameList(listOf("chacha20-poly1305@openssh.com")); nameList(listOf("chacha20-poly1305@openssh.com"))
            nameList(listOf("hmac-sha2-256-etm@openssh.com")); nameList(listOf("hmac-sha2-256-etm@openssh.com"))
            nameList(listOf("none")); nameList(listOf("none")); nameList(emptyList()); nameList(emptyList()); bool(false); uint32(0)
        }
        if (ignoreBeforeKexInit) send(2) { string("") }
        send(myInit)
        val theirInit = readMessage()
        check(theirInit[0].toInt() == 20) { "expected KEXINIT" }
        serverOfferedStrict = "kex-strict-s-v00@openssh.com" in SshWire.Reader(theirInit, 17).nameList()
        strictActive = strictKex && serverOfferedStrict
        val priv = X25519.generatePrivateKey(); val pub = X25519.publicFromPrivate(priv)
        if (ignoreBeforeEcdhInit) send(2) { string("") }
        send(30) { string(pub) }
        val reply = SshWire.Reader(readMessage(), 1)
        hostKeyBlob = reply.string(); val serverPub = reply.string(); val sigBlob = SshWire.Reader(reply.string())
        val shared = X25519.computeSharedSecret(priv, serverPub)
        val h = MessageDigest.getInstance("SHA-256").digest(SshWire.blob {
            string(clientVersion); string(serverVersion); string(myInit); string(theirInit)
            string(hostKeyBlob); string(pub); string(serverPub); mpint(shared)
        })
        sessionId = h
        val hk = SshWire.Reader(hostKeyBlob); check(hk.text() == "ssh-ed25519")
        check(sigBlob.text() == "ssh-ed25519")
        Ed25519Verify(hk.string()).verify(sigBlob.string(), h) // throws if the server's host key signature is wrong
        val sha = MessageDigest.getInstance("SHA-256")
        val k = SshWire.blob { mpint(shared) }
        fun derive(letter: Char): ByteArray {
            var key = sha.digest(k + h + byteArrayOf(letter.code.toByte()) + sessionId)
            while (key.size < 64) key += sha.digest(k + h + key)
            return key.copyOf(64)
        }
        check(readMessage()[0].toInt() == 21) { "expected NEWKEYS" }
        send(21)
        cipherOut = ChaCha20Poly1305Ssh(derive('C')); cipherIn = ChaCha20Poly1305Ssh(derive('D'))
        if (strictActive) { seqIn = 0; seqOut = 0 } // strict KEX: both directions restart after NEWKEYS
        return this
    }

    /**
     * Public key authentication like the Go client: "none", a probe without signature, then the signed request.
     * Returns true on USERAUTH_SUCCESS; false when the server answers FAILURE or hangs up.
     * [signWith] lets a test present one key but sign with another.
     */
    fun authenticate(key: TestKey, signWith: TestKey = key, user: String = "u", probe: Boolean = true): Boolean {
        send(5) { string("ssh-userauth") }
        check(readMessage()[0].toInt() == 6)
        send(50) { string(user); string("ssh-connection"); string("none") }
        if (nextType() != 51) return false
        if (probe) {
            send(50) { string(user); string("ssh-connection"); string("publickey"); bool(false); string("ssh-ed25519"); string(key.blob()) }
            if (nextType() != 60) return false
        }
        val signed = SshWire.blob {
            string(sessionId); byte(50); string(user); string("ssh-connection"); string("publickey"); bool(true); string("ssh-ed25519"); string(key.blob())
        }
        val sig = SshWire.blob { string("ssh-ed25519"); string(signWith.sign(signed)) }
        send(50) { string(user); string("ssh-connection"); string("publickey"); bool(true); string("ssh-ed25519"); string(key.blob()); string(sig) }
        return nextType() == 52
    }

    fun serviceRequest() { send(5) { string("ssh-userauth") }; check(readMessage()[0].toInt() == 6) }

    /** One unsigned public key query; returns the reply message type (60 = PK_OK, 51 = FAILURE, -1 = hung up). */
    fun probeKey(key: TestKey, user: String = "u"): Int {
        return try {
            send(50) { string(user); string("ssh-connection"); string("publickey"); bool(false); string("ssh-ed25519"); string(key.blob()) }
            nextType()
        } catch (e: IOException) { -1 }
    }

    /** Opens a session channel; returns the server's channel id, or null if it refused. */
    fun openChannel(type: String = "session"): Long? {
        val mine = nextChannel++
        send(90) { string(type); uint32(mine); uint32(2_097_152); uint32(32_768) }
        val m = readMessage()
        return if (m[0].toInt() == 91) SshWire.Reader(m, 5).uint32() else null
    }

    /** Sends a channel request and returns true for CHANNEL_SUCCESS. */
    fun request(channel: Long, type: String): Boolean {
        send(98) { uint32(channel); string(type); bool(true) }
        return nextType() == 99
    }

    fun sendStdin(channel: Long, data: ByteArray, eof: Boolean = true) {
        if (data.isNotEmpty()) send(94) { uint32(channel); string(data) }
        if (eof) send(96) { uint32(channel) }
    }

    /** Reads stdout and the exit status until the server closes the channel. */
    fun readUntilClosed(channel: Long): SessionResult {
        val out = ByteArrayOutputStream(); var status: Int? = null
        while (true) {
            val m = readMessage(); val r = SshWire.Reader(m, 1)
            when (m[0].toInt()) {
                94 -> { r.uint32(); out.write(r.string()) }
                98 -> { r.uint32(); if (r.text() == "exit-status") { r.bool(); status = r.uint32().toInt() } }
                97 -> { send(97) { uint32(channel) }; return SessionResult(out.toByteArray(), status) }
            }
        }
    }

    /** One hub-style round trip: new session, shell, stdin, wait for stdout + exit status. */
    fun runShell(channelStdin: ByteArray?): SessionResult {
        val ch = openChannel() ?: throw IOException("channel refused")
        check(request(ch, "shell")) { "shell refused" }
        if (channelStdin != null) sendStdin(ch, channelStdin)
        return readUntilClosed(ch)
    }

    /** True once the server has closed the connection (EOF/reset within the timeout). */
    fun isClosedByServer(): Boolean = try { readMessage(); false } catch (e: java.net.SocketTimeoutException) { false } catch (e: IOException) { true }

    override fun close() { try { socket.close() } catch (e: IOException) { } }

    private companion object { const val MAX_PACKET = 256L * 1024 }
}
