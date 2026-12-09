package dev.beszel.core.testutil

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList

/**
 * TCP forwarder that can be "frozen": while frozen it keeps all sockets open but forwards no bytes in either direction,
 * which is what a vanished network (wifi dropped without RST/FIN) looks like to the endpoints.
 */
class FreezableProxy(private val targetHost: String, private val targetPort: Int) : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    @Volatile var frozen = false
    private val sockets = CopyOnWriteArrayList<Socket>()
    val port: Int get() = server.localPort
    @Volatile private var closed = false
    private val acceptThread = Thread({
        while (!closed) {
            val c = try { server.accept() } catch (e: Exception) { break }
            sockets += c
            val up = try { Socket(targetHost, targetPort) } catch (e: Exception) { c.close(); continue }
            sockets += up
            pump(c, up); pump(up, c)
        }
    }, "freezable-proxy-accept").apply { isDaemon = true; start() }

    private fun pump(from: Socket, to: Socket) {
        Thread({
            val buf = ByteArray(8192)
            try {
                val ins = from.getInputStream(); val out = to.getOutputStream()
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    while (frozen && !closed) Thread.sleep(10)
                    if (closed) break
                    out.write(buf, 0, n); out.flush()
                }
            } catch (e: Exception) { }
            try { to.close() } catch (e: Exception) { }
        }, "freezable-proxy-pump").apply { isDaemon = true; start() }
    }

    /** Hard-closes every proxied connection (RST-like from the agent's point of view). */
    fun dropAll() { sockets.forEach { try { it.close() } catch (e: Exception) { } }; sockets.clear() }

    override fun close() { closed = true; frozen = false; try { server.close() } catch (e: Exception) { }; dropAll() }
}
