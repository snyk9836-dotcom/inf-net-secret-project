package com.netbridge.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import kotlin.random.Random

fun <T> weightedOrder(items: List<T>, w: (T) -> Double): List<T> {
    val pool = items.toMutableList()
    val out = ArrayList<T>()
    while (pool.isNotEmpty()) {
        val ws = pool.map { maxOf(w(it), 0.001) }
        var r = Random.nextDouble() * ws.sum()
        var idx = pool.size - 1
        for (i in ws.indices) { r -= ws[i]; if (r <= 0) { idx = i; break } }
        out.add(pool.removeAt(idx))
    }
    return out
}

/** One local network that can reach the internet (Wi-Fi, cellular, Bluetooth PAN, Ethernet, joined hotspot). */
class NetPath(val network: Network, @Volatile var caps: NetworkCapabilities) {
    @Volatile var latencyMs = -1L
    @Volatile var kbps = -1L
    @Volatile var lastLat = 0L
    @Volatile var lastSpeed = 0L
    val label: String
        get() = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) -> "Bluetooth PAN"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            else -> "Other"
        }
    val validated get() = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    val cellular get() = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
    val metered get() = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    fun weight(): Double = (if (kbps > 0) kbps else 2000).toDouble() / (1.0 + (if (latencyMs > 0) latencyMs else 100) / 100.0)
}

/**
 * Tracks every internet-capable network at once. Android normally exposes one "default" network, but
 * sockets can be bound to any specific Network, which is what makes flow-level multipath possible.
 * We also hold cellular and Bluetooth networks open with requestNetwork() so they are not torn down
 * while Wi-Fi is the default.
 */
class PathMonitor(ctx: Context, private val exec: ExecutorService, private val onChange: () -> Unit) {
    private val cm = ctx.getSystemService(ConnectivityManager::class.java)
    val paths = ConcurrentHashMap<Network, NetPath>()
    private val keepers = ArrayList<ConnectivityManager.NetworkCallback>()
    private var started = false

    private val listen = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { update(network, caps) }
        override fun onLost(network: Network) { remove(network) }
    }

    @Synchronized fun start() {
        if (started) return
        started = true
        try {
            cm.registerNetworkCallback(
                NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), listen)
        } catch (_: Exception) {}
        for (t in listOf(NetworkCapabilities.TRANSPORT_CELLULAR, NetworkCapabilities.TRANSPORT_BLUETOOTH)) {
            try {
                val cb = object : ConnectivityManager.NetworkCallback() {}
                cm.requestNetwork(NetworkRequest.Builder().addTransportType(t)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), cb)
                keepers.add(cb)
            } catch (_: Exception) {}
        }
    }

    @Synchronized fun stop() {
        if (!started) return
        started = false
        try { cm.unregisterNetworkCallback(listen) } catch (_: Exception) {}
        keepers.forEach { try { cm.unregisterNetworkCallback(it) } catch (_: Exception) {} }
        keepers.clear()
        paths.clear()
    }

    fun update(n: Network, c: NetworkCapabilities) {
        if (!c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
            c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) { remove(n); return }
        val p = paths.getOrPut(n) { NetPath(n, c) }
        p.caps = c
        if (p.validated && System.currentTimeMillis() - p.lastLat > 20_000) probe(p, p.kbps < 0)
        onChange()
    }

    fun remove(n: Network) { if (paths.remove(n) != null) onChange() }

    fun hasInternet() = paths.values.any { it.validated }

    fun ranked(excludeCellular: Boolean): List<NetPath> =
        weightedOrder(paths.values.filter { it.validated && !(excludeCellular && it.cellular) }) { it.weight() }

    fun probeAll(speed: Boolean) = paths.values.filter { it.validated }.forEach { probe(it, speed) }

    private fun probe(p: NetPath, speed: Boolean) {
        p.lastLat = System.currentTimeMillis()
        exec.execute {
            try {
                val t0 = System.nanoTime()
                val s = p.network.socketFactory.createSocket()
                s.connect(InetSocketAddress("1.1.1.1", 443), 4000)
                s.close()
                p.latencyMs = (System.nanoTime() - t0) / 1_000_000
            } catch (_: Exception) { p.latencyMs = -1 }
            if (speed) try {
                p.lastSpeed = System.currentTimeMillis()
                val c = p.network.openConnection(URL("https://speed.cloudflare.com/__down?bytes=250000")) as HttpURLConnection
                c.connectTimeout = 5000; c.readTimeout = 8000
                val t0 = System.nanoTime()
                var total = 0L
                c.inputStream.use { ins -> val b = ByteArray(16384); while (true) { val n = ins.read(b); if (n < 0) break; total += n } }
                val ms = maxOf((System.nanoTime() - t0) / 1_000_000, 1)
                p.kbps = total * 8 / ms
            } catch (_: Exception) {}
            onChange()
        }
    }
}
