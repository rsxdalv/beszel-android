package dev.beszel.agent.runtime

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import dev.beszel.core.PeerFilter
import java.net.InetAddress

/**
 * Which peers the experimental SSH listener answers when the user has not allowed "any network": a peer on a local
 * network or VPN ([PeerFilter.LOCAL_NETWORKS]), and never a connection that arrived over mobile data. That second check
 * matters because carriers often put subscribers behind carrier-grade NAT in 100.64/10 or 10/8, so another subscriber
 * can look like a "local" peer.
 *
 * A connection counts as mobile data only when its local address belongs to a cellular network that is not a VPN (a
 * VPN's capabilities also list the transport underneath it). Addresses Android does not attribute to any network, such
 * as hotspot, USB tethering or loopback interfaces, are local links and are not refused for that reason. Neither is
 * an address whose lookup fails.
 */
class AndroidPeerFilter(private val connectivity: ConnectivityManager?) : PeerFilter {

    override fun accept(local: InetAddress, remote: InetAddress): Boolean =
        PeerFilter.isLocalNetworkAddress(remote) && !arrivedOverMobileData(local)

    fun arrivedOverMobileData(local: InetAddress): Boolean {
        val cm = connectivity ?: return false
        if (local.isLoopbackAddress) return false
        return try {
            @Suppress("DEPRECATION") // allNetworks is the only way to see every network (incl. VPNs) on API 26
            cm.allNetworks.any { n ->
                val owns = cm.getLinkProperties(n)?.linkAddresses?.any { it.address == local } == true
                val caps = if (owns) cm.getNetworkCapabilities(n) else null
                caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            }
        } catch (_: RuntimeException) {
            false // SecurityException etc.: rely on the address check alone
        }
    }

    override fun toString() = "local networks and VPNs, not mobile data"
}
