package dev.beszel.core.ssh

import com.google.crypto.tink.subtle.Ed25519Sign
import com.google.crypto.tink.subtle.X25519
import dev.beszel.core.AgentLogger
import dev.beszel.core.crypto.HubPublicKey
import dev.beszel.core.crypto.SshWire
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.Socket
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** What a hub's `session.Shell()` sees: stdin/stdout of one channel plus the exit status. */
internal interface ShellSession {
    /** The hub's SSH identification string without CR LF, e.g. `SSH-2.0-beszel_0.21.2`. */
    val clientVersion: String

    /**
     * Blocks until [isComplete] accepts the bytes received so far (it is never called with an empty array), stdin hit
     * EOF, the channel closed or [timeoutMs] passed. Returns everything received.
     */
    fun readStdin(timeoutMs: Long, isComplete: (ByteArray) -> Boolean): ByteArray

    /** Writes to stdout, honouring the peer's window; throws [IOException] once the channel is gone. */
    fun write(data: ByteArray)

    /** Sets the status sent in `exit-status` when the handler returns (default 1 if never called). */
    fun exit(status: Int)
}

/** ed25519 host key; the hub ignores it (InsecureIgnoreHostKey) but SSH needs one. Persisted as a 32 byte seed. */
internal class SshHostKey private constructor(private val seed: ByteArray, val publicKey: ByteArray) {
    fun blob(): ByteArray = SshWire.blob { string(HubPublicKey.ALGO); string(publicKey) }
    fun sign(data: ByteArray): ByteArray = Ed25519Sign(seed).sign(data)

    companion object {
        const val FILE_NAME = "ssh_host_key"

        fun loadOrCreate(dir: File?, log: AgentLogger = AgentLogger.NONE): SshHostKey {
            val file = dir?.let { File(it, FILE_NAME) }
            val existing = try { file?.takeIf { it.isFile }?.readBytes() } catch (e: IOException) { null }
            if (existing != null && existing.size == 32) return fromSeed(existing)
            if (file != null && file.exists()) log.log(AgentLogger.Level.WARN, "ssh host key file is unreadable or corrupt (${existing?.size ?: "?"} bytes); generating a new one", null)
            val kp = Ed25519Sign.KeyPair.newKeyPair()
            val key = SshHostKey(kp.privateKey, kp.publicKey)
            if (file != null) try { writePrivate(file, kp.privateKey) } catch (e: IOException) {
                log.log(AgentLogger.Level.WARN, "cannot persist the ssh host key, using an ephemeral one: ${e.message}", null) // the hub does not check it
            }
            return key
        }

        /** Owner-only from the first byte: temp file created with 0600, then renamed over the target. */
        private fun writePrivate(file: File, data: ByteArray) {
            val dir = (file.absoluteFile.parentFile ?: throw IOException("no parent directory")).also { it.mkdirs() }.toPath()
            val perms = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
            val tmp = try { Files.createTempFile(dir, FILE_NAME, ".tmp", perms) } catch (e: UnsupportedOperationException) {
                Files.createTempFile(dir, FILE_NAME, ".tmp").also { t -> t.toFile().let { f -> f.setReadable(false, false); f.setReadable(true, true); f.setWritable(false, false); f.setWritable(true, true) } }
            }
            try {
                Files.write(tmp, data)
                try { Files.move(tmp, file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
                catch (e: AtomicMoveNotSupportedException) { Files.move(tmp, file.toPath(), StandardCopyOption.REPLACE_EXISTING) }
            } finally { Files.deleteIfExists(tmp) }
        }

        fun fromSeed(seed: ByteArray) = SshHostKey(seed, Ed25519Sign.KeyPair.newKeyPairFromSeed(seed).publicKey)
    }
}

/**
 * One accepted TCP connection: the server side of the SSH transport (RFC 4253), `publickey` user authentication
 * (RFC 4252) restricted to [authorizedKeys], and the minimal part of the connection protocol (RFC 4254) a Beszel hub
 * uses: `session` channels with a `shell` request. Everything else (pty, exec, env, port forwarding, subsystems, ...)
 * is refused. Exactly the algorithms the hub is configured with are offered: `curve25519-sha256`, `ssh-ed25519`,
 * `chacha20-poly1305@openssh.com` (an AEAD cipher, so the MAC name list is irrelevant but still sent).
 *
 * Strict key exchange (OpenSSH `kex-strict-s-v00@openssh.com`, the Terrapin / CVE-2023-48795 countermeasure) is offered
 * and used whenever the client offers `kex-strict-c-v00@openssh.com` (OpenSSH >= 9.6, Go x/crypto >= 0.17): the client's
 * KEXINIT must be its first packet, nothing but the key exchange messages may arrive before NEWKEYS, and each direction's
 * sequence number restarts at 0 after its NEWKEYS. Re-keying is not supported, so a connection is closed before either
 * direction sends [maxPacketsPerKey] packets under one key (the 32-bit sequence number, and with it the cipher nonce,
 * would otherwise repeat).
 *
 * [run] blocks on the calling thread until the connection ends; [close] may be called from any thread.
 */
internal class SshServerConnection(
    private val socket: Socket,
    private val hostKey: SshHostKey,
    private val authorizedKeys: List<HubPublicKey>,
    private val serverVersion: String,
    private val idleTimeoutMs: Long,
    private val loginTimeoutMs: Long,
    private val log: AgentLogger,
    private val threadFactory: (String, Runnable) -> Thread,
    private val handler: (ShellSession) -> Unit,
    /** Called once the hub key authenticated; returning false (too many connections) ends the connection. */
    private val onAuthenticated: () -> Boolean,
    /** Packets per direction under one key before the connection is closed; well below the 2^32 sequence wrap. Tests lower it. */
    private val maxPacketsPerKey: Long = MAX_PACKETS_PER_KEY,
) {
    private val input = BufferedInputStream(socket.getInputStream(), 8192)
    private val output = BufferedOutputStream(socket.getOutputStream(), 8192)
    private val random = SecureRandom()
    private val writeLock = Any()
    private var recvSeq = 0L
    private var sendSeq = 0L
    private var recvCipher: ChaCha20Poly1305Ssh? = null
    private var sendCipher: ChaCha20Poly1305Ssh? = null
    /** Packets received / sent under the current keys, for the no-rekey wrap guard. */
    private var recvUnderKey = 0L
    private var sendUnderKey = 0L
    /** Both sides offered strict key exchange (decided from the client's KEXINIT). */
    private var strictKex = false
    private lateinit var clientVersion: String
    private lateinit var sessionId: ByteArray
    private val channels = HashMap<Long, Channel>()
    private val handlerThreads = ArrayList<Thread>()
    private var nextChannel = 0L
    /** Absolute deadline for handshake + authentication, counted from accept; a slow-drip peer cannot extend it. */
    private val loginDeadlineNanos = System.nanoTime() + loginTimeoutMs * 1_000_000
    @Volatile var authenticated = false; private set
    @Volatile private var closed = false
    /** Guards the authenticated/evicted decision so an eviction can never hit a connection at the moment it authenticates. */
    private val authLock = Any()
    private var evicted = false

    fun close() {
        closed = true
        try { socket.close() } catch (e: IOException) { /* already gone */ }
    }

    /** Closes this connection to free its pending slot, unless it has already authenticated (then returns false). */
    fun evictIfUnauthenticated(): Boolean = synchronized(authLock) {
        if (authenticated) false else { evicted = true; close(); true }
    }

    /** Runs the connection to its end. Never throws; the reason it ended is logged. */
    fun run() {
        try {
            handshake()
            authenticate()
            connectionLoop()
        } catch (e: Exception) {
            if (!closed) log.log(AgentLogger.Level.DEBUG, "ssh connection from ${socket.remoteSocketAddress} ended: ${e.message}", e)
        } finally {
            close()
            val threads: List<Thread>
            synchronized(channels) { channels.values.forEach { it.abort() }; threads = handlerThreads.toList() }
            threads.forEach { if (it !== Thread.currentThread()) it.join(2_000) }
        }
    }

    // ----------------------------------------------------------------------------------------------- packet layer

    /** Before authentication every blocking read may only wait for what is left of the login deadline. */
    private fun armReadTimeout() {
        if (authenticated) return
        val leftMs = (loginDeadlineNanos - System.nanoTime()) / 1_000_000
        if (leftMs <= 0) throw java.net.SocketTimeoutException("login timeout")
        socket.soTimeout = leftMs.toInt()
    }

    private fun readFully(n: Int): ByteArray {
        val b = ByteArray(n)
        var off = 0
        while (off < n) {
            armReadTimeout()
            val r = input.read(b, off, n - off)
            if (r < 0) throw IOException("connection closed by peer")
            off += r
        }
        return b
    }

    private fun readLine(): String {
        val sb = ByteArrayOutputStream()
        while (true) {
            armReadTimeout()
            val c = input.read()
            if (c < 0) throw IOException("connection closed before identification string")
            if (c == '\n'.code) break
            sb.write(c)
            if (sb.size() > MAX_VERSION_LINE) throw IOException("identification string too long")
        }
        return sb.toString("UTF-8").trimEnd('\r')
    }

    /** Next transport/user/connection message payload, skipping IGNORE/DEBUG; DISCONNECT ends the connection. */
    private fun readMessage(): ByteArray {
        while (true) {
            val p = readPacket()
            if (p.isEmpty()) throw IOException("empty SSH packet")
            when (p[0].toInt() and 0xff) {
                MSG_IGNORE, MSG_DEBUG -> continue
                MSG_DISCONNECT -> throw IOException("client disconnected")
                else -> return p
            }
        }
    }

    private fun readPacket(): ByteArray {
        val c = recvCipher
        val body: ByteArray
        if (c != null && recvUnderKey >= maxPacketsPerKey) throw IOException("packet limit for one key reached and re-keying is not supported")
        if (c == null) {
            val len = SshWire.Reader(readFully(4)).uint32()
            if (len < 5 || len > MAX_PACKET) throw IOException("bad SSH packet length $len")
            body = readFully(len.toInt())
        } else {
            val encLen = readFully(4)
            val len = c.decryptLength(recvSeq, encLen)
            if (len < 1 || len > MAX_PACKET) throw IOException("bad SSH packet length $len")
            val enc = readFully(len)
            val tag = readFully(ChaCha20Poly1305Ssh.TAG_SIZE)
            body = c.open(recvSeq, encLen, enc, tag)
        }
        val seq = recvSeq
        recvSeq = (recvSeq + 1) and 0xffffffffL
        if (c != null) recvUnderKey++
        val pad = body[0].toInt() and 0xff
        if (pad < 4 || pad > body.size - 1) throw IOException("bad SSH padding")
        lastReceivedSeq = seq
        return body.copyOfRange(1, body.size - pad)
    }

    private var lastReceivedSeq = 0L

    private fun send(payload: ByteArray) {
        synchronized(writeLock) {
            val c = sendCipher
            if (c != null && sendUnderKey >= maxPacketsPerKey) {
                close() // nothing more may be sealed under this key; the reader thread ends with the socket
                throw IOException("packet limit for one key reached and re-keying is not supported")
            }
            var pad = 8 - ((1 + payload.size + (if (c == null) 4 else 0)) % 8)
            if (pad < 4) pad += 8
            val padding = ByteArray(pad).also { random.nextBytes(it) }
            val body = ByteArray(1 + payload.size + pad)
            body[0] = pad.toByte()
            System.arraycopy(payload, 0, body, 1, payload.size)
            System.arraycopy(padding, 0, body, 1 + payload.size, pad)
            val wire = if (c == null) SshWire.blob { uint32(body.size.toLong()); raw(body) } else c.seal(sendSeq, body)
            output.write(wire); output.flush()
            sendSeq = (sendSeq + 1) and 0xffffffffL
            if (c != null) sendUnderKey++
        }
    }

    private fun send(type: Int, body: SshWire.Writer.() -> Unit = {}) = send(SshWire.blob { byte(type); body() })

    private fun disconnect(reason: Int, text: String): Nothing {
        try { send(MSG_DISCONNECT) { uint32(reason.toLong()); string(text); string("") } } catch (e: IOException) { /* best effort */ }
        throw IOException("disconnecting: $text")
    }

    // --------------------------------------------------------------------------------------- key exchange

    private fun handshake() {
        socket.tcpNoDelay = true
        output.write("$serverVersion\r\n".toByteArray(Charsets.US_ASCII)); output.flush()
        var line = readLine()
        var banners = 0
        while (!line.startsWith("SSH-")) { if (++banners > 16) throw IOException("no SSH identification string"); line = readLine() }
        if (!line.startsWith("SSH-2.0-") && !line.startsWith("SSH-1.99-")) throw IOException("unsupported SSH protocol version '${line.take(40)}'")
        clientVersion = line

        val cookie = ByteArray(16).also { random.nextBytes(it) }
        val ourInit = SshWire.blob {
            byte(MSG_KEXINIT); raw(cookie)
            nameList(listOf(KEX, KEX_STRICT_SERVER)); nameList(listOf(HubPublicKey.ALGO))
            nameList(listOf(CIPHER)); nameList(listOf(CIPHER))
            nameList(listOf(MAC)); nameList(listOf(MAC))
            nameList(listOf("none")); nameList(listOf("none"))
            nameList(emptyList()); nameList(emptyList())
            bool(false); uint32(0)
        }
        send(ourInit)
        val theirInit = readMessage()
        if (theirInit[0].toInt() != MSG_KEXINIT) disconnect(DISCONNECT_PROTOCOL_ERROR, "expected KEXINIT")
        val r = SshWire.Reader(theirInit, 1)
        r.bytes(16)
        val lists = List(10) { r.nameList() }
        val firstKexPacketFollows = r.bool()
        fun offers(i: Int, name: String) = name in lists[i]
        strictKex = offers(0, KEX_STRICT_CLIENT)
        // Strict KEX: the KEXINIT must be the very first packet (an IGNORE in front of it is how Terrapin shifts sequence numbers).
        if (strictKex && lastReceivedSeq != 0L) disconnect(DISCONNECT_PROTOCOL_ERROR, "strict KEX: KEXINIT was not the first packet")
        if (!offers(0, KEX) || !offers(1, HubPublicKey.ALGO) || !offers(2, CIPHER) || !offers(3, CIPHER) || !offers(6, "none") || !offers(7, "none"))
            disconnect(DISCONNECT_KEY_EXCHANGE_FAILED, "no matching algorithms (need $KEX, ${HubPublicKey.ALGO}, $CIPHER)")
        if (firstKexPacketFollows) disconnect(DISCONNECT_KEY_EXCHANGE_FAILED, "kex guess not supported")

        val init = readKexMessage()
        if (init[0].toInt() != MSG_KEX_ECDH_INIT) disconnect(DISCONNECT_PROTOCOL_ERROR, "expected KEX_ECDH_INIT")
        val clientEphemeral = SshWire.Reader(init, 1).string()
        if (clientEphemeral.size != 32) disconnect(DISCONNECT_KEY_EXCHANGE_FAILED, "bad curve25519 public value")
        val priv = X25519.generatePrivateKey()
        val serverEphemeral = X25519.publicFromPrivate(priv)
        val shared = try { X25519.computeSharedSecret(priv, clientEphemeral) } catch (e: java.security.GeneralSecurityException) {
            disconnect(DISCONNECT_KEY_EXCHANGE_FAILED, "invalid curve25519 public value")
        }
        if (shared.all { it.toInt() == 0 }) disconnect(DISCONNECT_KEY_EXCHANGE_FAILED, "invalid curve25519 public value")

        val hostBlob = hostKey.blob()
        val sha = MessageDigest.getInstance("SHA-256")
        val exchangeHash = sha.digest(SshWire.blob {
            string(clientVersion); string(serverVersion); string(theirInit); string(ourInit)
            string(hostBlob); string(clientEphemeral); string(serverEphemeral); mpint(shared)
        })
        sessionId = exchangeHash
        val signature = SshWire.blob { string(HubPublicKey.ALGO); string(hostKey.sign(exchangeHash)) }
        send(MSG_KEX_ECDH_REPLY) { string(hostBlob); string(serverEphemeral); string(signature) }

        val k = SshWire.blob { mpint(shared) }
        fun derive(letter: Char): ByteArray {
            var key = sha.digest(k + exchangeHash + byteArrayOf(letter.code.toByte()) + sessionId)
            while (key.size < 64) key += sha.digest(k + exchangeHash + key)
            return key.copyOf(64)
        }
        val clientToServer = derive('C'); val serverToClient = derive('D')
        synchronized(writeLock) {
            send(MSG_NEWKEYS)
            sendCipher = ChaCha20Poly1305Ssh(serverToClient) // our NEWKEYS was the last plain packet we send
            if (strictKex) sendSeq = 0 // otherwise seq numbers continue
        }
        val newKeys = readKexMessage()
        if (newKeys[0].toInt() != MSG_NEWKEYS) disconnect(DISCONNECT_PROTOCOL_ERROR, "expected NEWKEYS")
        recvCipher = ChaCha20Poly1305Ssh(clientToServer)
        if (strictKex) recvSeq = 0
    }

    /**
     * A message during the initial key exchange (after KEXINIT). In strict mode every packet counts, IGNORE and DEBUG
     * included, so the caller's type check rejects anything but the expected key exchange message.
     */
    private fun readKexMessage(): ByteArray {
        if (!strictKex) return readMessage()
        val p = readPacket()
        if (p.isEmpty()) throw IOException("empty SSH packet")
        if ((p[0].toInt() and 0xff) == MSG_DISCONNECT) throw IOException("client disconnected")
        return p
    }

    // ----------------------------------------------------------------------------------- user authentication

    private fun authenticate() {
        val req = readMessage()
        if (req[0].toInt() != MSG_SERVICE_REQUEST) disconnect(DISCONNECT_PROTOCOL_ERROR, "expected SERVICE_REQUEST")
        val service = SshWire.Reader(req, 1).text()
        if (service != "ssh-userauth") disconnect(DISCONNECT_SERVICE_NOT_AVAILABLE, "unknown service")
        send(MSG_SERVICE_ACCEPT) { string(service) }

        var failures = 0
        while (true) {
            val m = readMessage()
            if (m[0].toInt() != MSG_USERAUTH_REQUEST) disconnect(DISCONNECT_PROTOCOL_ERROR, "expected USERAUTH_REQUEST")
            val r = SshWire.Reader(m, 1)
            val user = r.text(); val svc = r.text(); val method = r.text()
            if (svc != "ssh-connection") disconnect(DISCONNECT_SERVICE_NOT_AVAILABLE, "unknown service")
            if (method == "publickey") {
                val hasSignature = r.bool(); val algo = r.text(); val blob = r.string()
                val key = authorizedKeys.firstOrNull { it.sshBlob().contentEquals(blob) }
                if (algo == HubPublicKey.ALGO && key != null) {
                    if (!hasSignature) {
                        // a key query is not a success: it counts toward the cap, or a client could probe forever
                        if (++failures > MAX_AUTH_FAILURES) disconnect(DISCONNECT_NO_MORE_AUTH_METHODS, "too many authentication attempts")
                        send(MSG_USERAUTH_PK_OK) { string(algo); string(blob) }; continue
                    }
                    val sig = SshWire.Reader(r.string())
                    val sigAlgo = sig.text(); val raw = sig.string()
                    val signed = SshWire.blob {
                        string(sessionId); byte(MSG_USERAUTH_REQUEST); string(user); string(svc); string("publickey")
                        bool(true); string(algo); string(blob)
                    }
                    if (sigAlgo == HubPublicKey.ALGO && key.verify(raw, signed)) {
                        synchronized(authLock) {
                            if (evicted) throw IOException("evicted while authenticating")
                            authenticated = true // counted before the client can observe the success
                        }
                        socket.soTimeout = idleTimeoutMs.toInt()
                        if (!onAuthenticated()) { authenticated = false; disconnect(DISCONNECT_TOO_MANY_CONNECTIONS, "too many connections") }
                        send(MSG_USERAUTH_SUCCESS)
                        return
                    }
                }
                log.log(AgentLogger.Level.WARN, "ssh: rejected public key from ${socket.remoteSocketAddress}", null)
            }
            if (++failures > MAX_AUTH_FAILURES) disconnect(DISCONNECT_NO_MORE_AUTH_METHODS, "too many authentication failures")
            send(MSG_USERAUTH_FAILURE) { nameList(listOf("publickey")); bool(false) }
        }
    }

    // --------------------------------------------------------------------------------- connection protocol

    private inner class Channel(val local: Long, val remote: Long, window: Long, val maxPacket: Int) : ShellSession {
        override val clientVersion: String get() = this@SshServerConnection.clientVersion
        private val lock = ReentrantLock()
        private val changed = lock.newCondition()
        private var remoteWindow = window
        private val stdin = ByteArrayOutputStream()
        private var eof = false
        private var gone = false
        private var localWindow = LOCAL_WINDOW
        private var closeSent = false
        private var exitStatus = 1
        var shellStarted = false

        fun receive(data: ByteArray) = lock.withLock {
            if (data.size > localWindow) throw IOException("channel window exceeded")
            localWindow -= data.size
            stdin.write(data)
            changed.signalAll()
        }
        fun peerEof() = lock.withLock { eof = true; changed.signalAll() }
        fun addWindow(n: Long) = lock.withLock { remoteWindow = minOf(remoteWindow + n, 0xffffffffL); changed.signalAll() }
        fun abort() = lock.withLock { gone = true; eof = true; changed.signalAll() }

        override fun readStdin(timeoutMs: Long, isComplete: (ByteArray) -> Boolean): ByteArray = lock.withLock {
            var left = timeoutMs * 1_000_000
            var result: ByteArray? = null
            while (result == null) {
                val cur = stdin.toByteArray()
                if ((cur.isNotEmpty() && isComplete(cur)) || eof || gone || left <= 0) result = cur
                else left = changed.awaitNanos(left)
            }
            result
        }

        override fun write(data: ByteArray) {
            var off = 0
            while (off < data.size) {
                val n = lock.withLock {
                    var left = idleTimeoutMs * 1_000_000
                    while (remoteWindow <= 0 && !gone) {
                        if (left <= 0) throw IOException("peer window closed")
                        left = changed.awaitNanos(left)
                    }
                    if (gone) throw IOException("channel closed")
                    val chunk = minOf(data.size - off, maxPacket, remoteWindow.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                    remoteWindow -= chunk
                    chunk
                }
                send(MSG_CHANNEL_DATA) { uint32(remote); string(data.copyOfRange(off, off + n)) }
                off += n
            }
        }

        override fun exit(status: Int) { exitStatus = status }

        /** exit-status, EOF and CLOSE: what gliderlabs' `Exit` + handler return do. */
        fun finish() {
            if (lock.withLock { gone }) return
            send(MSG_CHANNEL_REQUEST) { uint32(remote); string("exit-status"); bool(false); uint32(exitStatus.toLong()) }
            send(MSG_CHANNEL_EOF) { uint32(remote) }
            sendClose()
        }

        fun sendClose() {
            if (lock.withLock { closeSent.also { closeSent = true } }) return
            send(MSG_CHANNEL_CLOSE) { uint32(remote) }
        }
    }

    private fun connectionLoop() {
        while (true) {
            val m = readMessage()
            val r = SshWire.Reader(m, 1)
            when (m[0].toInt() and 0xff) {
                MSG_GLOBAL_REQUEST -> { r.text(); if (r.bool()) send(MSG_REQUEST_FAILURE) }
                MSG_CHANNEL_OPEN -> openChannel(r)
                MSG_CHANNEL_REQUEST -> channelRequest(r)
                MSG_CHANNEL_DATA -> channel(r.uint32())?.receive(r.string())
                MSG_CHANNEL_WINDOW_ADJUST -> channel(r.uint32())?.addWindow(r.uint32())
                MSG_CHANNEL_EOF -> channel(r.uint32())?.peerEof()
                MSG_CHANNEL_CLOSE -> {
                    val ch = channel(r.uint32()) ?: continue
                    ch.abort()
                    ch.sendClose()
                    synchronized(channels) { channels.remove(ch.local) }
                }
                MSG_CHANNEL_EXTENDED_DATA -> { /* stderr from the hub: not used, dropped */ }
                MSG_CHANNEL_SUCCESS, MSG_CHANNEL_FAILURE -> { }
                MSG_SERVICE_REQUEST, MSG_USERAUTH_REQUEST -> disconnect(DISCONNECT_PROTOCOL_ERROR, "unexpected message")
                else -> send(MSG_UNIMPLEMENTED) { uint32(lastReceivedSeq) }
            }
        }
    }

    private fun channel(id: Long): Channel? = synchronized(channels) { channels[id] }

    private fun openChannel(r: SshWire.Reader) {
        val type = r.text(); val remote = r.uint32(); val window = r.uint32(); val maxPacket = r.uint32()
        val ch: Channel?
        synchronized(channels) {
            ch = if (type == "session" && channels.size < MAX_CHANNELS) Channel(nextChannel++, remote, window, minOf(maxPacket, MAX_DATA_CHUNK.toLong()).toInt().coerceAtLeast(1)) else null
            if (ch != null) channels[ch.local] = ch
        }
        if (ch == null) {
            val reason = if (type == "session") 4L else 3L // resource shortage / unknown channel type (so no direct-tcpip, no forwarding)
            send(MSG_CHANNEL_OPEN_FAILURE) { uint32(remote); uint32(reason); string("channel type not allowed"); string("") }
            return
        }
        send(MSG_CHANNEL_OPEN_CONFIRMATION) { uint32(remote); uint32(ch.local); uint32(LOCAL_WINDOW); uint32(MAX_DATA_CHUNK.toLong()) }
    }

    private fun channelRequest(r: SshWire.Reader) {
        val ch = channel(r.uint32()) ?: return
        val type = r.text(); val wantReply = r.bool()
        val accept = type == "shell" && !ch.shellStarted
        if (wantReply) send(if (accept) MSG_CHANNEL_SUCCESS else MSG_CHANNEL_FAILURE) { uint32(ch.remote) }
        if (!accept) return
        ch.shellStarted = true
        val t = threadFactory("beszel-ssh-session", Runnable {
            try { handler(ch) } catch (e: Exception) { log.log(AgentLogger.Level.WARN, "ssh session handler failed", e); ch.exit(1) }
            try { ch.finish() } catch (e: IOException) { /* connection already gone */ }
        })
        synchronized(channels) { handlerThreads.removeAll { !it.isAlive }; handlerThreads.add(t) }
        t.start()
    }

    companion object {
        const val KEX = "curve25519-sha256"
        /** Pseudo-algorithms of OpenSSH's strict key exchange (PROTOCOL, "strict key exchange extension"). */
        const val KEX_STRICT_SERVER = "kex-strict-s-v00@openssh.com"
        const val KEX_STRICT_CLIENT = "kex-strict-c-v00@openssh.com"
        /** 2^31: half the sequence space, so neither direction comes near a repeated nonce. */
        const val MAX_PACKETS_PER_KEY = 1L shl 31
        const val CIPHER = "chacha20-poly1305@openssh.com"
        const val MAC = "hmac-sha2-256-etm@openssh.com"
        private const val MAX_PACKET = 256 * 1024
        private const val MAX_VERSION_LINE = 255
        private const val MAX_AUTH_FAILURES = 6
        private const val MAX_CHANNELS = 8
        private const val LOCAL_WINDOW = 1L shl 20
        private const val MAX_DATA_CHUNK = 32 * 1024

        private const val MSG_DISCONNECT = 1; private const val MSG_IGNORE = 2; private const val MSG_UNIMPLEMENTED = 3
        private const val MSG_DEBUG = 4; private const val MSG_SERVICE_REQUEST = 5; private const val MSG_SERVICE_ACCEPT = 6
        private const val MSG_KEXINIT = 20; private const val MSG_NEWKEYS = 21
        private const val MSG_KEX_ECDH_INIT = 30; private const val MSG_KEX_ECDH_REPLY = 31
        private const val MSG_USERAUTH_REQUEST = 50; private const val MSG_USERAUTH_FAILURE = 51
        private const val MSG_USERAUTH_SUCCESS = 52; private const val MSG_USERAUTH_PK_OK = 60
        private const val MSG_GLOBAL_REQUEST = 80; private const val MSG_REQUEST_FAILURE = 82
        private const val MSG_CHANNEL_OPEN = 90; private const val MSG_CHANNEL_OPEN_CONFIRMATION = 91
        private const val MSG_CHANNEL_OPEN_FAILURE = 92; private const val MSG_CHANNEL_WINDOW_ADJUST = 93
        private const val MSG_CHANNEL_DATA = 94; private const val MSG_CHANNEL_EXTENDED_DATA = 95
        private const val MSG_CHANNEL_EOF = 96; private const val MSG_CHANNEL_CLOSE = 97
        private const val MSG_CHANNEL_REQUEST = 98; private const val MSG_CHANNEL_SUCCESS = 99; private const val MSG_CHANNEL_FAILURE = 100

        private const val DISCONNECT_PROTOCOL_ERROR = 2; private const val DISCONNECT_KEY_EXCHANGE_FAILED = 3
        private const val DISCONNECT_TOO_MANY_CONNECTIONS = 12; private const val DISCONNECT_SERVICE_NOT_AVAILABLE = 7; private const val DISCONNECT_NO_MORE_AUTH_METHODS = 14
    }
}
