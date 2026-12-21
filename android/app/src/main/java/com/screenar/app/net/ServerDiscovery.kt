package com.screenar.app.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import java.net.Inet4Address
import java.net.InetAddress

data class DiscoveredHost(
    val name: String,
    val host: String,
    val port: Int
)

/**
 * Automatically discovers the ScreenAR macOS laptop server over local Wi-Fi / Hotspot
 * via Android NsdManager (Bonjour `_screenar._tcp`), preferring IPv4 from TXT `ip` or
 * resolved IPv4 addresses over IPv6 link-local addresses.
 */
class ServerDiscovery(
    context: Context,
    private val onHostFound: (DiscoveredHost) -> Unit
) {
    private val appContext = context.applicationContext
    private val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private var multicastLock: WifiManager.MulticastLock? = null
    private var listener: NsdManager.DiscoveryListener? = null
    @Volatile
    private var resolving = false

    fun start() {
        stop()
        try {
            val lock = wifiManager?.createMulticastLock("ScreenAR-NSD")
            lock?.setReferenceCounted(false)
            lock?.acquire()
            multicastLock = lock
        } catch (e: Exception) {
            Log.w(TAG, "MulticastLock acquire failed", e)
        }

        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                Log.i(TAG, "NSD discovery started for $regType")
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!serviceInfo.serviceType.contains("_screenar")) return
                if (resolving) return
                resolving = true
                @Suppress("DEPRECATION")
                nsdManager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                        resolving = false
                        Log.w(TAG, "NSD resolve failed: $errorCode")
                    }

                    override fun onServiceResolved(info: NsdServiceInfo) {
                        resolving = false
                        val txtIpBytes = info.attributes["ip"]
                        val txtIp = txtIpBytes?.let { String(it, Charsets.UTF_8).trim() }
                        val candidates = ArrayList<InetAddress>(4)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                            candidates.addAll(info.hostAddresses)
                        }
                        @Suppress("DEPRECATION")
                        info.host?.let { candidates.add(it) }

                        val bestHost = pickBestHostAddress(txtIp, candidates) ?: return
                        Log.i(TAG, "Discovered ScreenAR laptop: ${info.serviceName} @ $bestHost:${info.port}")
                        onHostFound(DiscoveredHost(info.serviceName, bestHost, info.port))
                    }
                })
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "NSD start failed: $errorCode")
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }
        listener = l
        try {
            nsdManager.discoverServices("_screenar._tcp.", NsdManager.PROTOCOL_DNS_SD, l)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to start NSD discovery", e)
        }
    }

    fun stop() {
        val l = listener
        listener = null
        if (l != null) {
            try {
                nsdManager.stopServiceDiscovery(l)
            } catch (_: Exception) {
            }
        }
        try {
            multicastLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        multicastLock = null
    }

    companion object {
        private const val TAG = "ScreenAR-NSD"

        /**
         * Selects the best reachable LAN address:
         * 1. Explicit non-loopback IPv4 advertised in Bonjour TXT `ip`
         * 2. First non-loopback, non-link-local IPv4 from resolved addresses
         * 3. Any non-loopback, non-link-local address
         * 4. Final fallback to first resolved address
         */
        internal fun pickBestHostAddress(txtIp: String?, addresses: List<InetAddress>): String? {
            if (!txtIp.isNullOrBlank() && isValidLanIpv4(txtIp)) {
                return txtIp
            }
            val ipv4 = addresses.firstOrNull { addr ->
                addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress
            }
            if (ipv4 != null) return ipv4.hostAddress

            val nonLinkLocal = addresses.firstOrNull { addr ->
                !addr.isLoopbackAddress && !addr.isLinkLocalAddress
            }
            if (nonLinkLocal != null) return nonLinkLocal.hostAddress

            return addresses.firstOrNull()?.hostAddress
        }

        private fun isValidLanIpv4(ip: String): Boolean {
            val parts = ip.split('.')
            if (parts.size != 4) return false
            if (ip == "127.0.0.1" || ip == "0.0.0.0") return false
            return parts.all { p -> p.toIntOrNull()?.let { it in 0..255 } == true }
        }
    }
}
