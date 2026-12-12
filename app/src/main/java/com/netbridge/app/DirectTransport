package com.netbridge.app

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceInfo
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceRequest
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Wi-Fi Direct: DNS-SD service discovery ("_netbridge._tcp") then a P2P group. The group client dials the
 * group owner on the shared mesh port. Android shows a system "invitation" prompt on the receiving
 * phone the first time two devices connect; that consent step cannot be bypassed by apps.
 */
@SuppressLint("MissingPermission")
class DirectTransport(private val node: MeshNode) : Transport {
    override val name = "Wi-Fi Direct"
    override var status = "Idle"
    private val ctx get() = node.ctx
    private var mgr: WifiP2pManager? = null
    private var ch: WifiP2pManager.Channel? = null
    private var registered = false
    private val busy = AtomicBoolean(false)
    private val connecting = ConcurrentHashMap<String, Long>()

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                    val m = mgr ?: return
                    val chn = ch ?: return
                    m.requestConnectionInfo(chn) { info -> onConn(info) }
                }
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                    if (i.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1) != WifiP2pManager.WIFI_P2P_STATE_ENABLED) status = "Wi-Fi Direct off"
                }
            }
        }
    }

    private fun al(tag: String) = object : WifiP2pManager.ActionListener {
        override fun onSuccess() {}
        override fun onFailure(reason: Int) { Log.w("NetBridge", "p2p $tag failed: $reason") ; if (reason == WifiP2pManager.P2P_UNSUPPORTED) status = "Not supported" }
    }

    override fun start() {
        val m = ctx.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
        if (m == null || !ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)) { status = "Not supported by this device"; return }
        if (!node.hasWifiPerms()) { status = "Permission needed"; return }
        mgr = m
        ch = m.initialize(ctx, Looper.getMainLooper(), null)
        ContextCompat.registerReceiver(ctx, receiver, IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
        registered = true
        publish()
        status = "Discovering"
    }

    private fun publish() {
        val m = mgr ?: return
        val c = ch ?: return
        val info = WifiP2pDnsSdServiceInfo.newInstance("nb" + node.nodeId, "_netbridge._tcp", mapOf("id" to node.nodeId))
        m.clearLocalServices(c, null)
        m.addLocalService(c, info, al("addLocalService"))
        m.setDnsSdResponseListeners(c,
            WifiP2pManager.DnsSdServiceResponseListener { _, _, _ -> },
            WifiP2pManager.DnsSdTxtRecordListener { _, rec, dev -> onTxt(rec, dev) })
        m.clearServiceRequests(c, null)
        m.addServiceRequest(c, WifiP2pDnsSdServiceRequest.newInstance(), al("addServiceRequest"))
        m.discoverServices(c, al("discoverServices"))
    }

    private fun onTxt(rec: Map<String, String>, dev: WifiP2pDevice) {
        val id = rec["id"] ?: return
        if (id == node.nodeId || node.hasLink(id, name)) return
        if (node.nodeId < id) { // only the lower id dials, so both sides never invite each other at once
            val now = System.currentTimeMillis()
            val last = connecting[id]
            if (last != null && now - last < 60_000) return
            connecting[id] = now
            val m = mgr ?: return
            val c = ch ?: return
            val cfg = WifiP2pConfig().apply { deviceAddress = dev.deviceAddress; wps.setup = WpsInfo.PBC }
            status = "Inviting ${dev.deviceName}"
            m.connect(c, cfg, al("connect"))
        }
    }

    private fun onConn(info: WifiP2pInfo?) {
        if (info == null || !info.groupFormed) return
        if (info.isGroupOwner) { status = "Group owner, waiting for peers"; return }
        val host = info.groupOwnerAddress ?: return
        if (node.links.any { it.transport == name && it.initiator } || !busy.compareAndSet(false, true)) return
        node.exec.execute {
            try {
                repeat(6) {
                    try {
                        val s = Socket()
                        s.connect(InetSocketAddress(host, MeshNode.PORT), 3000)
                        node.attach(s, true, name, null)
                        status = "Connected to group owner"
                        return@execute
                    } catch (_: Exception) { Thread.sleep(1500) }
                }
                status = "Group joined but peer not reachable"
            } finally { busy.set(false) }
        }
    }

    override fun rescan() {
        if (mgr != null && node.links.none { it.transport == name }) publish()
    }

    override fun stop() {
        if (registered) { try { ctx.unregisterReceiver(receiver) } catch (_: Exception) {}; registered = false }
        val m = mgr; val c = ch
        if (m != null && c != null) {
            try { m.removeGroup(c, null); m.clearLocalServices(c, null); m.clearServiceRequests(c, null); m.stopPeerDiscovery(c, null) } catch (_: Exception) {}
            try { c.close() } catch (_: Exception) {}
        }
        mgr = null; ch = null
        status = "Idle"
    }
}
