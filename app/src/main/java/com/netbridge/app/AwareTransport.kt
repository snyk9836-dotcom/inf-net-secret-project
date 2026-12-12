package com.netbridge.app

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.aware.AttachCallback
import android.net.wifi.aware.DiscoverySessionCallback
import android.net.wifi.aware.PeerHandle
import android.net.wifi.aware.PublishConfig
import android.net.wifi.aware.PublishDiscoverySession
import android.net.wifi.aware.SubscribeConfig
import android.net.wifi.aware.SubscribeDiscoverySession
import android.net.wifi.aware.WifiAwareManager
import android.net.wifi.aware.WifiAwareNetworkInfo
import android.net.wifi.aware.WifiAwareNetworkSpecifier
import android.net.wifi.aware.WifiAwareSession
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Wi-Fi Aware (NAN): infrastructure-free discovery plus an encrypted peer-to-peer IPv6 data path.
 * Every node publishes and subscribes to "netbridge". The node with the lower id initiates the data
 * path (subscriber = initiator, publisher = responder with a server port), which avoids duplicate links.
 * Requires hardware + driver support (feature android.hardware.wifi.aware); not present on many phones.
 */
@SuppressLint("MissingPermission")
class AwareTransport(private val node: MeshNode) : Transport {
    override val name = "Wi-Fi Aware"
    override var status = "Idle"
    private val SERVICE = "netbridge"
    private val ctx get() = node.ctx
    private val handler = Handler(Looper.getMainLooper())
    private var session: WifiAwareSession? = null
    private var pub: PublishDiscoverySession? = null
    private var sub: SubscribeDiscoverySession? = null
    private var cm: ConnectivityManager? = null
    private var registered = false
    private val callbacks = CopyOnWriteArrayList<ConnectivityManager.NetworkCallback>()

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val m = ctx.getSystemService(Context.WIFI_AWARE_SERVICE) as? WifiAwareManager
            if (m != null && m.isAvailable) { if (session == null) attach() } else { closeSessions(); status = "Unavailable (Wi-Fi off or radio busy)" }
        }
    }

    override fun start() {
        if (!ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_AWARE)) { status = "Not supported by this device"; return }
        if (!node.hasWifiPerms()) { status = "Permission needed"; return }
        cm = ctx.getSystemService(ConnectivityManager::class.java)
        ContextCompat.registerReceiver(ctx, stateReceiver, IntentFilter(WifiAwareManager.ACTION_WIFI_AWARE_STATE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
        registered = true
        attach()
    }

    private fun attach() {
        val m = ctx.getSystemService(Context.WIFI_AWARE_SERVICE) as? WifiAwareManager ?: run { status = "Not supported"; return }
        if (!m.isAvailable) { status = "Unavailable (Wi-Fi off or radio busy)"; return }
        m.attach(object : AttachCallback() {
            override fun onAttached(s: WifiAwareSession) { session = s; discover(s) }
            override fun onAttachFailed() { status = "Attach failed" }
        }, handler)
    }

    private fun discover(s: WifiAwareSession) {
        status = "Discovering"
        s.publish(PublishConfig.Builder().setServiceName(SERVICE).setServiceSpecificInfo(node.nodeId.toByteArray()).build(),
            object : DiscoverySessionCallback() {
                override fun onPublishStarted(session: PublishDiscoverySession) { pub = session }
                override fun onMessageReceived(peerHandle: PeerHandle, message: ByteArray) {
                    // A lower-id subscriber asked us to be the responder.
                    if (String(message) != node.nodeId) respond(peerHandle)
                }
            }, handler)
        s.subscribe(SubscribeConfig.Builder().setServiceName(SERVICE).build(), object : DiscoverySessionCallback() {
            override fun onSubscribeStarted(session: SubscribeDiscoverySession) { sub = session }
            override fun onServiceDiscovered(peerHandle: PeerHandle, serviceSpecificInfo: ByteArray?, matchFilter: List<ByteArray>?) {
                val pid = serviceSpecificInfo?.let { String(it) } ?: return
                if (pid == node.nodeId || node.hasLink(pid, name)) return
                if (node.nodeId < pid) {
                    sub?.sendMessage(peerHandle, 1, node.nodeId.toByteArray())
                    initiate(peerHandle)
                }
            }
        }, handler)
    }

    private fun respond(peer: PeerHandle) {
        val p = pub ?: return
        val spec = WifiAwareNetworkSpecifier.Builder(p, peer).setPskPassphrase(node.awarePass).setPort(MeshNode.PORT).build()
        request(spec, false)
    }

    private fun initiate(peer: PeerHandle) {
        val s = sub ?: return
        val spec = WifiAwareNetworkSpecifier.Builder(s, peer).setPskPassphrase(node.awarePass).build()
        request(spec, true)
    }

    private fun request(spec: WifiAwareNetworkSpecifier, initiator: Boolean) {
        val c = cm ?: return
        val req = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI_AWARE).setNetworkSpecifier(spec).build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            @Volatile var done = false
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                if (!initiator || done) return
                val ti = caps.transportInfo as? WifiAwareNetworkInfo ?: return
                val addr = ti.peerIpv6Addr ?: return
                val port = ti.port
                if (port <= 0) return
                done = true
                node.exec.execute {
                    try {
                        val s = network.socketFactory.createSocket(addr, port)
                        node.attach(s, true, name, network)
                        status = "Link up"
                    } catch (e: Exception) { status = "Data path connect failed"; release(this) }
                }
            }
            override fun onUnavailable() { release(this) }
            override fun onLost(network: Network) { release(this) }
        }
        callbacks.add(cb)
        try { c.requestNetwork(req, cb, 30_000) } catch (e: Exception) { status = "Request failed: ${e.message}"; callbacks.remove(cb) }
    }

    private fun release(cb: ConnectivityManager.NetworkCallback) {
        callbacks.remove(cb)
        try { cm?.unregisterNetworkCallback(cb) } catch (_: Exception) {}
    }

    private fun closeSessions() {
        try { pub?.close() } catch (_: Exception) {}
        try { sub?.close() } catch (_: Exception) {}
        try { session?.close() } catch (_: Exception) {}
        pub = null; sub = null; session = null
    }

    override fun onLinkClosed(l: Link) {
        if (l.transport == name && node.links.none { it.transport == name }) callbacks.toList().forEach { release(it) }
    }

    /** Re-run discovery so a dropped peer is found and reconnected. */
    override fun rescan() {
        if (session == null || node.links.any { it.transport == name }) return
        val s = session ?: return
        try { pub?.close() } catch (_: Exception) {}
        try { sub?.close() } catch (_: Exception) {}
        discover(s)
    }

    override fun stop() {
        if (registered) { try { ctx.unregisterReceiver(stateReceiver) } catch (_: Exception) {}; registered = false }
        callbacks.toList().forEach { release(it) }
        closeSessions()
        status = "Idle"
    }
}
