package com.netbridge.app

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress

/**
 * Wi-Fi hotspot support, within what Android allows apps to do:
 *  - HOST: LocalOnlyHotspot gives NetBridge peers a private Wi-Fi link to this phone. It has no internet
 *    of its own and apps cannot turn it into a normal tethering hotspot; internet reaches peers through
 *    the NetBridge relay protocol instead. (Normal tethering must be enabled by the user in system settings.)
 *  - JOIN: connect to any hotspot with WifiNetworkSpecifier (system asks the user to approve). If the other
 *    phone runs NetBridge we also open a mesh link; if it is a plain tethering phone, its internet simply
 *    becomes another multipath path. No NetBridge needed on that phone.
 */
@SuppressLint("MissingPermission")
class HotspotTransport(private val node: MeshNode) : Transport {
    override val name = "Wi-Fi Hotspot"
    override var status = "Idle · host or join a hotspot"
    private val ctx get() = node.ctx
    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null
    private var joinCb: ConnectivityManager.NetworkCallback? = null
    private var lastJoin = 0L
    @Volatile var hosted: String? = null

    private val cm get() = ctx.getSystemService(ConnectivityManager::class.java)
    private val wifi get() = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager

    override fun start() {
        val ssid = node.prefs.getString("hs_ssid", null)
        if (ssid != null) join(ssid, node.prefs.getString("hs_pass", "") ?: "", false)
    }

    fun toggleHost() { if (reservation != null) stopHost() else startHost() }

    @Suppress("DEPRECATION")
    fun startHost() {
        if (!node.hasWifiPerms()) { status = "Permission needed"; return }
        try {
            wifi.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(r: WifiManager.LocalOnlyHotspotReservation) {
                    reservation = r
                    val ssid: String?; val pass: String?
                    if (Build.VERSION.SDK_INT >= 30) { val c = r.softApConfiguration; ssid = c.ssid; pass = c.passphrase }
                    else { val c = r.wifiConfiguration; ssid = c?.SSID?.trim('"'); pass = c?.preSharedKey?.trim('"') }
                    hosted = "WIFI:T:WPA;S:$ssid;P:$pass;;"
                    status = "Hosting \"$ssid\" · password: $pass"
                }
                override fun onStopped() { reservation = null; hosted = null; status = "Hotspot stopped" }
                override fun onFailed(reason: Int) { reservation = null; status = "Cannot host (reason $reason). Is location on and Wi-Fi enabled?" }
            }, Handler(Looper.getMainLooper()))
        } catch (e: Exception) { status = "Cannot host: ${e.message}" }
    }

    fun stopHost() { try { reservation?.close() } catch (_: Exception) {}; reservation = null; hosted = null; status = "Hotspot stopped" }

    fun join(ssid: String, pass: String, save: Boolean) {
        if (!node.hasWifiPerms()) { status = "Permission needed"; return }
        leave()
        lastJoin = System.currentTimeMillis()
        if (save) node.prefs.edit().putString("hs_ssid", ssid).putString("hs_pass", pass).apply()
        val b = WifiNetworkSpecifier.Builder().setSsid(ssid)
        if (pass.isNotEmpty()) b.setWpa2Passphrase(pass)
        val req = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).setNetworkSpecifier(b.build()).build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { status = "Joined \"$ssid\""; node.exec.execute { meshConnect(network, ssid) } }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { node.paths.update(network, caps) }
            override fun onLost(network: Network) { status = "Hotspot lost · will retry"; node.paths.remove(network) }
            override fun onUnavailable() { status = "Join failed or declined" }
        }
        joinCb = cb
        status = "Joining \"$ssid\" (approve the system prompt)…"
        try { cm.requestNetwork(req, cb) } catch (e: Exception) { status = "Join error: ${e.message}" }
    }

    private fun gateway(n: Network): InetAddress? {
        val lp = cm.getLinkProperties(n) ?: return null
        lp.routes.firstOrNull { it.hasGateway() && it.gateway is Inet4Address }?.gateway?.let { return it }
        val a = lp.linkAddresses.firstOrNull { it.address is Inet4Address }?.address?.address ?: return null
        a[3] = 1
        return InetAddress.getByAddress(a)
    }

    private fun meshConnect(n: Network, ssid: String) {
        val gw = gateway(n) ?: run { status = "Joined \"$ssid\" (gateway unknown)"; return }
        repeat(2) {
            try {
                val s = n.socketFactory.createSocket()
                s.connect(InetSocketAddress(gw, MeshNode.PORT), 3000)
                node.attach(s, true, name, n)
                status = "Mesh link to ${gw.hostAddress} via \"$ssid\""
                return
            } catch (_: Exception) { Thread.sleep(2000) }
        }
        status = "Joined \"$ssid\" · plain hotspot, used as an internet path"
    }

    private fun leave() { joinCb?.let { try { cm.unregisterNetworkCallback(it) } catch (_: Exception) {} }; joinCb = null }

    override fun rescan() {
        val ssid = node.prefs.getString("hs_ssid", null) ?: return
        if (System.currentTimeMillis() - lastJoin < 90_000) return
        if (node.links.any { it.transport == name }) return
        join(ssid, node.prefs.getString("hs_pass", "") ?: "", false)
    }

    override fun stop() { leave(); stopHost(); status = "Idle · host or join a hotspot" }
}

/**
 * Bluetooth PAN / tethering. Android exposes no public API for apps to enable Bluetooth tethering or to
 * connect a PAN profile (BluetoothPan is hidden API), so NetBridge does not pretend to. Instead it
 * (1) deep-links to the system screens, and (2) detects a Bluetooth network the moment the OS brings it up
 * and uses it as an internet path like any other.
 */
class PanTransport(private val node: MeshNode) : Transport {
    override val name = "Bluetooth PAN"
    override val status: String
        get() {
            val bt = node.ctx.getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter
            return when {
                bt == null -> "No Bluetooth"
                !bt.isEnabled -> "Bluetooth is off"
                else -> {
                    val p = node.paths.paths.values.firstOrNull { it.caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) }
                    if (p != null) "PAN internet path active${if (p.validated) "" else " (not validated)"}"
                    else "No PAN link · pair, then enable Bluetooth tethering on the sharing phone (system settings)"
                }
            }
        }
    override fun start() {}
    override fun stop() {}
}
