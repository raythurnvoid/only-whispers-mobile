package com.raythurnvoid.onlywhispers

import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.net.RouteInfo
import computer.iroh.EndpointAddr
import computer.iroh.EndpointTicket
import computer.iroh.SecretKey
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.net.InetAddress

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TailscaleTest {
    private val saved = "192.0.2.5:42158"
    private val nearby = "192.0.2.6:42158"
    private val remote = "100.72.1.1:42160"

    private fun laptop(): PairedLaptop {
        val address = EndpointAddr(SecretKey.generate().public(), null, listOf(saved))
        val old = JSONObject().put("name", "Studio").put("ticket", EndpointTicket.fromAddr(address).toString())
        return PairedLaptop.fromJson(old, true)
    }

    @Test
    fun oldAndNewPairsKeepTheSameIdentityAndSelection() {
        val old = laptop()
        assertTrue(old.selected)
        assertNull(old.tailscale)
        val updated = old.copy(nickname = "Office", tailscale = remote)
        val again = PairedLaptop.fromJson(updated.toJson(), false)
        assertEquals(old.id, again.id)
        assertEquals(updated, again)
        assertEquals(listOf(saved), again.address.directAddresses())
        val other = laptop()
        assertEquals(remote, old.current(listOf(other, again)).tailscale)
        assertThrows(UnknownPhoneException::class.java) { old.current(listOf(other)) }
        for (bad in listOf(null, "host:42158", "100.128.1.1:42158", "100.64.256.1:42158",
            "100.64.01.1:42158", "100.72.1.1:42159", remote + ":42158", "100.63.0.1:42158")) {
            assertNull(PairedLaptop.fromJson(updated.toJson().put("tailscale", bad), true).tailscale)
        }
    }

    @Test
    fun requireVpnAddressAndMatchingRoute() {
        val context = RuntimeEnvironment.getApplication()
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val network = manager.activeNetwork!!
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(manager).setNetworkCapabilities(network, caps)
        val link = LinkProperties()
        fun check(expected: Boolean) {
            shadowOf(manager).setLinkProperties(network, link)
            assertEquals(expected, Tailscale.available(context, remote))
        }
        val route = RouteInfo::class.java.getConstructor(IpPrefix::class.java, InetAddress::class.java,
            String::class.java, Int::class.javaPrimitiveType)
        fun add(subnet: String, type: Int = RouteInfo.RTN_UNICAST) {
            val prefix = IpPrefix::class.java.getConstructor(String::class.java).newInstance(subnet)
            link.addRoute(route.newInstance(prefix, null, null, type))
        }
        add("0.0.0.0/0")
        val address = LinkAddress::class.java.getConstructor(String::class.java)
        link.setLinkAddresses(listOf(address.newInstance("100.72.1.2/32")))
        check(false)
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        shadowOf(manager).setNetworkCapabilities(network, caps)
        add("100.72.1.9/32")
        check(false)
        add("100.64.0.0/10")
        check(true)
        add("100.72.1.1/32", RouteInfo.RTN_THROW)
        check(false)
    }

    @Test
    fun useNearbyThenSavedThenVpnOnlyBeforeOpeningAStream() = runBlocking {
        val target = laptop().copy(tailscale = remote)
        val tried = mutableListOf<String>()
        suspend fun run(success: String, vpn: Boolean = true, pairing: Boolean = false): List<String> {
            tried.clear()
            try {
                Laptop.tryRoutes(listOf(target), { mapOf(target.id to nearby) }, pairing, { vpn }) { computer, addr, _, _ ->
                    assertEquals(target.id, computer.id)
                    assertEquals(target.id, addr.id().toString())
                    assertNull(addr.relayUrl())
                    val path = addr.directAddresses().single()
                    tried += path
                    if (path == success) true else null
                }
            } catch (_: NoAnswerException) {
                assertFalse(success in tried)
            }
            return tried
        }
        assertEquals(listOf(nearby), run(nearby))
        assertEquals(listOf(nearby, saved), run(saved))
        assertEquals(listOf(nearby, saved, remote), run(remote))
        assertEquals(listOf(nearby, saved), run(remote, vpn = false))
        assertEquals(listOf(nearby, saved), run(remote, pairing = true))
        assertEquals(listOf(nearby, saved, remote), run("unreachable"))
    }

    @Test
    fun preferredVpnBeatsAnotherNearbyComputerWithoutMovingEither() = runBlocking {
        val preferred = laptop().copy(name = "Studio", tailscale = remote)
        val other = laptop().copy(name = "Office", selected = false)
        val savedOrder = listOf(other, preferred)
        val tried = mutableListOf<String>()
        val winner = Laptop.tryRoutes(savedOrder, { ids ->
            assertEquals(preferred.id, ids.first())
            mapOf(other.id to nearby)
        }, false, { true }) { computer, addr, _, _ ->
            val path = addr.directAddresses().single()
            tried += path
            computer.takeUnless { path == saved }
        }
        assertEquals("preferred VPN wins before nearby fallback", preferred, winner)
        assertEquals(listOf(saved, remote), tried)
        assertEquals(listOf(other, preferred), savedOrder)
    }

    @Test
    fun unavailablePreferredUsesTheOtherAnswerOnceOrReportsOffline() = runBlocking {
        val preferred = laptop().copy(tailscale = remote)
        val other = laptop().copy(selected = false)
        val candidates = listOf(preferred, other)
        var elapsed = 0L
        val winner = Laptop.tryRoutes(candidates, {
            elapsed += 1_000
            mapOf(other.id to nearby)
        }, false, { true }) { computer, addr, limit, _ ->
            if (computer == preferred) {
                elapsed += limit
                null
            } else {
                assertEquals(nearby, addr.directAddresses().single())
                computer
            }
        }
        assertEquals(other, winner)
        assertEquals("one discovery, saved direct and VPN", 12_000L, elapsed)
        assertTrue(preferred.selected)
        assertFalse(other.selected)
        val tried = mutableListOf<PairedLaptop>()
        assertThrows(NoAnswerException::class.java) {
            runBlocking {
                Laptop.tryRoutes<Boolean>(candidates, { emptyMap() }, false, { true }) { computer, _, _, _ ->
                    tried += computer
                    null
                }
            }
        }
        assertEquals(listOf(preferred, preferred, other), tried)
    }

    @Test
    fun earlyDiscoveryCanMissTheOnlyWorkingComputer() = runBlocking {
        val first = laptop()
        val other = laptop().copy(selected = false)
        val winner = Laptop.tryRoutes(listOf(first, other), { mapOf(it.first() to nearby) }, false, { false }) { computer, addr, _, _ ->
            computer.takeIf { it == other && addr.directAddresses().single() == nearby }
        }
        assertEquals(other, winner)
    }

    @Test
    fun awayFromHomeOnlyTheChosenComputerGetsTheAction() = runBlocking {
        val target = laptop().copy(tailscale = remote)
        val other = laptop().copy(tailscale = "100.72.1.7:42158")
        val tried = mutableListOf<String>()
        val connected = Laptop.tryRoutes(listOf(target), { emptyMap() }, false, { true }) { computer, addr, _, _ ->
            assertNotEquals(other.id, computer.id)
            val path = addr.directAddresses().single()
            tried += path
            if (path == remote) computer else null
        }
        assertEquals(target, connected)
        assertEquals(listOf(saved, remote), tried)
    }
}
