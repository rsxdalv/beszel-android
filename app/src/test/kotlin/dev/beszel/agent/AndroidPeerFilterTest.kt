package dev.beszel.agent

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import dev.beszel.agent.runtime.AndroidPeerFilter
import dev.beszel.agent.testutil.app
import dev.beszel.core.PeerFilter
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowNetworkInfo
import java.net.InetAddress

/** Security review, finding 3: the SSH listener answers local networks and VPNs, never mobile data, unless allowed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidPeerFilterTest {
    private lateinit var cm: ConnectivityManager
    private lateinit var filter: AndroidPeerFilter

    private fun ip(s: String) = InetAddress.getByName(s)

    /** LinkAddress(InetAddress, int) is hidden API; the framework class Robolectric runs has it. */
    private fun linkAddress(a: String, prefix: Int): LinkAddress =
        LinkAddress::class.java.getConstructor(InetAddress::class.java, Int::class.javaPrimitiveType).newInstance(ip(a), prefix)

    private fun addNetwork(id: Int, address: String, vararg transports: Int) {
        val n = ShadowNetwork.newInstance(id)
        val shadow = shadowOf(cm)
        shadow.addNetwork(n, ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED, ConnectivityManager.TYPE_WIFI, 0, true, NetworkInfo.State.CONNECTED))
        shadow.setNetworkCapabilities(n, ShadowNetworkCapabilities.newInstance().also { c -> transports.forEach { shadowOf(c).addTransportType(it) } })
        shadow.setLinkProperties(n, LinkProperties().apply { setLinkAddresses(listOf(linkAddress(address, 24))) })
    }

    @Before fun setUp() {
        cm = app().getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        shadowOf(cm).clearAllNetworks()
        addNetwork(101, "192.168.1.5", NetworkCapabilities.TRANSPORT_WIFI)
        addNetwork(102, "100.70.1.2", NetworkCapabilities.TRANSPORT_CELLULAR) // carrier-grade NAT address
        addNetwork(103, "100.101.1.1", NetworkCapabilities.TRANSPORT_VPN, NetworkCapabilities.TRANSPORT_CELLULAR) // e.g. Tailscale over mobile data
        filter = AndroidPeerFilter(cm)
    }

    @Test fun lanPeerOverWifiIsAccepted() {
        assertTrue(filter.accept(ip("192.168.1.5"), ip("192.168.1.10")))
    }

    @Test fun anotherSubscriberBehindCarrierNatIsRefusedAlthoughItsAddressLooksLocal() {
        assertTrue("the address alone would pass", PeerFilter.LOCAL_NETWORKS.accept(ip("100.70.1.2"), ip("100.70.9.9")))
        assertTrue(filter.arrivedOverMobileData(ip("100.70.1.2")))
        assertFalse(filter.accept(ip("100.70.1.2"), ip("100.70.9.9")))
    }

    @Test fun vpnRunningOverMobileDataIsAccepted() {
        assertFalse(filter.arrivedOverMobileData(ip("100.101.1.1")))
        assertTrue(filter.accept(ip("100.101.1.1"), ip("100.101.2.2")))
    }

    @Test fun publicPeersAreRefusedEvenOnWifi() {
        assertFalse(filter.accept(ip("192.168.1.5"), ip("203.0.113.9")))
        assertFalse(filter.accept(ip("2a00:1450::5"), ip("2001:db8::1")))
    }

    @Test fun addressesOfNoKnownNetworkLikeAHotspotAreLocalLinks() {
        assertTrue(filter.accept(ip("192.168.43.1"), ip("192.168.43.20")))
        assertTrue(filter.accept(ip("127.0.0.1"), ip("127.0.0.1")))
    }

    @Test fun withoutConnectivityManagerOnlyTheAddressCheckApplies() {
        val bare = AndroidPeerFilter(null)
        assertTrue(bare.accept(ip("10.0.0.2"), ip("10.0.0.3")))
        assertFalse(bare.accept(ip("10.0.0.2"), ip("8.8.8.8")))
    }
}
