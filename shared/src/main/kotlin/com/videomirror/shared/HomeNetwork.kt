package com.videomirror.shared

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Socket

/** The home Wi-Fi (or network cable), even on a phone that would rather use mobile data. */
class HomeNetwork(context: Context) {
    private val app = context.applicationContext
    private val manager = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    @Suppress("DEPRECATION") // The replacement only reports changes, and this needs the state right now.
    private fun current(): Network? = manager.allNetworks.firstOrNull { n ->
        val c = manager.getNetworkCapabilities(n)
        c != null && !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
    }

    val isThere: Boolean get() = current() != null

    /** This device's address on the home network. */
    fun address(): String? = current()?.let(manager::getLinkProperties)?.linkAddresses
        ?.map { it.address }?.filterIsInstance<Inet4Address>()?.firstOrNull { !it.isLinkLocalAddress }?.hostAddress

    fun socket(): Socket = Socket().also { s -> tie { it.bindSocket(s) } }

    fun tie(s: DatagramSocket) = tie { it.bindSocket(s) }

    private fun tie(bind: (Network) -> Unit) {
        // If this fails, the socket still works through the default network.
        try { current()?.let(bind) } catch (_: java.io.IOException) { }
    }

    /** Calls [changed] on the main thread when the Wi-Fi comes, goes or changes. Close the result to stop. */
    fun watch(changed: () -> Unit): AutoCloseable {
        val main = Handler(Looper.getMainLooper())
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { main.post(changed) }
            override fun onLost(network: Network) { main.post(changed) }
            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) { main.post(changed) }
        }
        val request = NetworkRequest.Builder().removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI).addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET).build()
        manager.registerNetworkCallback(request, callback)
        return AutoCloseable { manager.unregisterNetworkCallback(callback) }
    }
}

/** Lets the TV hear phones that ask the whole network whether there's a TV. Some Wi-Fi chips skip such messages otherwise. */
class OpenEar(context: Context) {
    private val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val lock = wifi.createMulticastLock("videomirror:find").apply { setReferenceCounted(false) }

    var on: Boolean
        get() = lock.isHeld
        set(value) { if (value) lock.acquire() else if (lock.isHeld) lock.release() }
}

/** Keeps the Wi-Fi radio from napping between packets, which would make the picture stutter. */
class WifiBoost(context: Context) {
    private val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager

    @Suppress("DEPRECATION")
    private val lock = wifi.createWifiLock(
        if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF,
        "videomirror:stream",
    ).apply { setReferenceCounted(false) }

    var on: Boolean
        get() = lock.isHeld
        set(value) { if (value) lock.acquire() else if (lock.isHeld) lock.release() }
}
