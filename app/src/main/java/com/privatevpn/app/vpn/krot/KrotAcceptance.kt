package com.privatevpn.app.vpn.krot

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import java.net.Inet4Address
import java.net.Proxy
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/** During admission the application UID is routed into the VPN and the KRot socket is protected.
 * Explicit binding and fresh HTTPS connections prevent an old physical socket from proving readiness.
 */
internal object KrotAcceptance {
    fun verify(
        manager: ConnectivityManager,
        local: String,
        expected: String,
        phase: (KrotPhase) -> Unit,
        cancelled: () -> Boolean
    ) {
        phase(KrotPhase.NETWORK)
        val deadline = SystemClock.elapsedRealtime() + 6_000
        while (!cancelled() && SystemClock.elapsedRealtime() < deadline) {
            val network = manager.activeNetwork
            if (network == null || manager.getNetworkCapabilities(network)
                    ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true ||
                manager.getLinkProperties(network)?.linkAddresses?.none { it.address.hostAddress == local } != false
            ) {
                Thread.sleep(100)
                continue
            }
            phase(KrotPhase.DNS)
            check(network.getAllByName("www.cloudflare.com").any { it is Inet4Address }) { "KRot DNS failed" }
            phase(KrotPhase.HTTPS)
            val connection = network.openConnection(URL("https://www.cloudflare.com/cdn-cgi/trace"), Proxy.NO_PROXY)
                as HttpsURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.connectTimeout = 8_000
                connection.readTimeout = 8_000
                connection.setRequestProperty("Connection", "close")
                check(connection.responseCode == 200) { "KRot HTTPS failed" }
                val address = connection.inputStream.bufferedReader().useLines { lines ->
                    lines.take(64).firstOrNull { it.startsWith("ip=") }?.substringAfter("ip=")?.trim()
                }
                phase(KrotPhase.EXIT)
                check(!address.isNullOrBlank() && (expected.isBlank() || address == expected)) {
                    "Unexpected KRot exit"
                }
                return
            } finally {
                connection.disconnect()
            }
        }
        error("KRot VPN network unavailable")
    }
}
