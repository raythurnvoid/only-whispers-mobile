package com.raythurnvoid.onlywhispers

import android.content.Context
import android.net.ConnectivityManager
import android.net.InetAddresses
import android.net.NetworkCapabilities
import android.net.RouteInfo
import android.os.Build

// Other networks use this range too. Only try a saved route on a VPN that
// carries it. The laptop checks its own Tailscale adapter and the phone key.
internal object Tailscale {
    private val address = Regex("""100\.(?:6[4-9]|[7-9][0-9]|1[01][0-9]|12[0-7])(?:\.(?:0|[1-9][0-9]?|1[0-9]{2}|2[0-4][0-9]|25[0-5])){2}""")
    private val port = Regex("42158|4216[0-7]")

    fun shared(ip: String) = address.matches(ip)

    fun endpoint(value: Any?): String? = (value as? String)?.takeIf {
        shared(it.substringBefore(':')) && port.matches(it.substringAfter(':'))
    }

    fun available(context: Context, endpoint: String): Boolean {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val network = manager.activeNetwork ?: return false
        val vpn = manager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        if (vpn != true) return false
        val link = manager.getLinkProperties(network) ?: return false
        val target = InetAddresses.parseNumericAddress(endpoint.substringBefore(':'))
        return link.linkAddresses.any { it.address != target && shared(it.address.hostAddress.orEmpty()) } &&
            link.routes.filter { it.matches(target) }.maxByOrNull { it.destination.prefixLength }?.let {
                (Build.VERSION.SDK_INT < 33 || it.type == RouteInfo.RTN_UNICAST) && it.destination.prefixLength >= 10
            } == true
    }
}
