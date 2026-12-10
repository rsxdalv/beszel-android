package dev.beszel.core

import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class PeerFilterTest {
    private fun ip(s: String) = InetAddress.getByName(s) // literals only: no DNS lookup

    @Test fun localNetworksAndVpnRangesAreLocal() {
        for (a in listOf(
            "127.0.0.1", "10.1.2.3", "172.16.0.1", "172.31.255.255", "192.168.1.10", // loopback, RFC 1918
            "100.64.0.1", "100.101.102.103", "100.127.255.255", // CGNAT / Tailscale
            "169.254.10.1", "::1", "fe80::1", // link-local
            "fd7a:115c:a1e0::1", "fc00::1", // unique-local (Tailscale IPv6, WireGuard setups)
            "::ffff:192.168.1.10", // IPv4-mapped, as a dual-stack socket may report it
        )) assertTrue(PeerFilter.isLocalNetworkAddress(ip(a)), a)
    }

    @Test fun publicAddressesAreNotLocal() {
        for (a in listOf(
            "8.8.8.8", "1.1.1.1", "11.0.0.1", "172.15.255.255", "172.32.0.1", "192.169.0.1",
            "100.63.255.255", "100.128.0.1", // just outside 100.64/10
            "2001:4860:4860::8888", "2a00:1450::1", "fe00::1", "::ffff:8.8.8.8",
        )) assertFalse(PeerFilter.isLocalNetworkAddress(ip(a)), a)
    }

    @Test fun filtersDecideOnTheRemoteAddress() {
        val local = ip("192.168.1.2")
        assertTrue(PeerFilter.LOCAL_NETWORKS.accept(local, ip("192.168.1.10")))
        assertFalse(PeerFilter.LOCAL_NETWORKS.accept(local, ip("203.0.113.7")))
        assertTrue(PeerFilter.ANY.accept(local, ip("203.0.113.7")))
        assertEquals("LOCAL_NETWORKS", PeerFilter.LOCAL_NETWORKS.toString())
    }

    /** One host owns a whole IPv6 /64, so pending-connection limits count the /64, not single addresses. */
    @Test fun addressKeyGroupsIpv6By64() {
        assertEquals(PeerFilter.addressKey(ip("2001:db8:1:2::1")), PeerFilter.addressKey(ip("2001:db8:1:2:ffff::9")))
        assertNotEquals(PeerFilter.addressKey(ip("2001:db8:1:2::1")), PeerFilter.addressKey(ip("2001:db8:1:3::1")))
        assertEquals("192.168.1.10", PeerFilter.addressKey(ip("192.168.1.10")))
        assertNotEquals(PeerFilter.addressKey(ip("10.0.0.1")), PeerFilter.addressKey(ip("10.0.0.2")))
    }
}
