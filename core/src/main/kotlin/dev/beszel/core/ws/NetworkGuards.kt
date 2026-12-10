package dev.beszel.core.ws

import dev.beszel.core.PeerFilter
import okhttp3.Dns
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.UnknownHostException
import javax.net.SocketFactory

/** Thrown when a cleartext hub's host name has no local-network address; its message is shown to the user as is. */
internal class CleartextRefusedException(message: String) : UnknownHostException(message)

/**
 * DNS for an unencrypted (`http`/`ws`) hub: only local-network/VPN addresses ([PeerFilter.isLocalNetworkAddress]) are
 * returned, so OkHttp can only connect to those. That also defeats DNS rebinding, since the filtered list is exactly what
 * gets dialled.
 */
internal class LocalNetworkOnlyDns(private val delegate: Dns = Dns.SYSTEM) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val all = delegate.lookup(hostname)
        val local = all.filter { PeerFilter.isLocalNetworkAddress(it) }
        if (local.isEmpty()) {
            throw CleartextRefusedException(
                "$hostname resolves only to public addresses (${all.take(3).joinToString { it.hostAddress ?: "?" }}); " +
                    "refusing to send the token unencrypted over the internet. Use https, or explicitly allow unencrypted public hubs",
            )
        }
        return local
    }
}

/**
 * Bounds what a not-yet-verified hub can make OkHttp hold in memory. OkHttp 4 buffers a whole WebSocket message before
 * the agent sees it and has no size option, so the limit sits under it: each socket may deliver at most [limitBytes]
 * bytes (HTTP upgrade response, TLS records and the challenge are a few KiB) until [liftLatest] is called once the hub's
 * signature checked out. Past the limit the socket is closed and the read fails.
 *
 * One HTTP client serves one connection at a time (the supervisor loop or one window), so "the latest socket" is the
 * current connection's socket. Where a TLS implementation reads the socket's file descriptor directly (Conscrypt on
 * Android), TLS traffic is not counted; there the peer is the certificate-authenticated hub anyway. Cleartext, the case a
 * network attacker can actually exploit, is always counted.
 */
internal class ReadLimitedSocketFactory(private val limitBytes: Long) : SocketFactory() {
    @Volatile private var latest: LimitedSocket? = null

    /** Removes the limit from the most recently created socket (call after the hub proved its identity). */
    fun liftLatest() { latest?.lift() }

    override fun createSocket(): Socket = LimitedSocket(limitBytes).also { latest = it }
    override fun createSocket(host: String, port: Int): Socket = createSocket().apply { connect(InetSocketAddress(host, port)) }
    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        createSocket().apply { bind(InetSocketAddress(localHost, localPort)); connect(InetSocketAddress(host, port)) }
    override fun createSocket(host: InetAddress, port: Int): Socket = createSocket().apply { connect(InetSocketAddress(host, port)) }
    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        createSocket().apply { bind(InetSocketAddress(localAddress, localPort)); connect(InetSocketAddress(address, port)) }
}

internal class LimitedSocket(limitBytes: Long) : Socket() {
    @Volatile private var remaining = limitBytes
    @Volatile private var lifted = false
    private var wrapped: InputStream? = null
    private val limit = limitBytes

    fun lift() { lifted = true }

    @Synchronized
    override fun getInputStream(): InputStream = wrapped ?: Counting(super.getInputStream()).also { wrapped = it }

    private inner class Counting(input: InputStream) : FilterInputStream(input) {
        private fun account(n: Int) {
            if (n <= 0 || lifted) return
            remaining -= n
            if (remaining < 0) {
                try { this@LimitedSocket.close() } catch (e: IOException) { }
                throw IOException("hub sent more than $limit bytes before proving its identity (limit before verification)")
            }
        }
        override fun read(): Int = super.read().also { if (it >= 0) account(1) }
        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { account(it) }
        override fun skip(n: Long): Long = super.skip(n).also { account(it.toInt()) }
    }
}
