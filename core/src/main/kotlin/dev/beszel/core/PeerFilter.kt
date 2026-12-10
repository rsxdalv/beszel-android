package dev.beszel.core

import java.net.Inet6Address
import java.net.InetAddress

/**
 * Decides whether the experimental SSH server talks to a peer at all. It runs on the accepted socket before a single SSH
 * byte is exchanged, so a refused peer never reaches the hand-written SSH code. Called on the accept thread: keep it fast.
 */
fun interface PeerFilter {
    /** [local] is this device's address the connection arrived on, [remote] the peer's address. */
    fun accept(local: InetAddress, remote: InetAddress): Boolean

    companion object {
        /**
         * Default: only peers on a local network or VPN may connect: loopback, RFC 1918 (10/8, 172.16/12, 192.168/16),
         * 100.64/10 (CGNAT, also Tailscale's range), IPv4/IPv6 link-local and IPv6 unique-local fc00::/7 (Tailscale,
         * WireGuard setups). Public addresses, i.e. anyone on the internet reaching a phone with a global IPv6 address
         * or a forwarded port, are refused.
         *
         * 100.64/10 is also what many carriers hand out behind carrier-grade NAT, where other subscribers may be able to
         * reach the phone; an Android caller should additionally refuse connections arriving on a cellular network.
         */
        @JvmField
        val LOCAL_NETWORKS: PeerFilter = named("LOCAL_NETWORKS") { _, remote -> isLocalNetworkAddress(remote) }

        /** Accept every peer (the hub authenticates with its key either way). Only for a hub that reaches the device over the internet. */
        @JvmField
        val ANY: PeerFilter = named("ANY") { _, _ -> true }

        /** See [LOCAL_NETWORKS] for the ranges. */
        fun isLocalNetworkAddress(a: InetAddress): Boolean {
            if (a.isLoopbackAddress || a.isLinkLocalAddress || a.isSiteLocalAddress) return true
            val b = a.address
            return when (b.size) {
                4 -> (b[0].toInt() and 0xff) == 100 && (b[1].toInt() and 0xc0) == 64 // 100.64.0.0/10
                16 -> (b[0].toInt() and 0xfe) == 0xfc // fc00::/7
                else -> false
            }
        }

        /**
         * The unit the SSH server limits pending connections by: an IPv4 address, or the /64 prefix of an IPv6 address
         * (one host usually owns a whole /64 and can pick any address in it, so counting single IPv6 addresses would let
         * it take every slot).
         */
        internal fun addressKey(a: InetAddress): String =
            if (a is Inet6Address) a.address.copyOf(8).joinToString("") { "%02x".format(it.toInt() and 0xff) } + "::/64"
            else a.hostAddress ?: a.toString()

        private fun named(name: String, f: (InetAddress, InetAddress) -> Boolean): PeerFilter = object : PeerFilter {
            override fun accept(local: InetAddress, remote: InetAddress) = f(local, remote)
            override fun toString() = name
        }
    }
}
