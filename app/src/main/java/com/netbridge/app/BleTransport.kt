package com.netbridge.app

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid

/**
 * Bluetooth LE discovery. Advertises "NetBridge node <id>, <hops> hops to internet" and scans for the
 * same. BLE carries no user traffic: it finds neighbours, shows gateway availability and RSSI, and
 * wakes the Wi-Fi transports to connect. Scanning is duty-cycled (8 s on, 30-120 s off) to save battery.
 */
@SuppressLint("MissingPermission")
class BleTransport(private val node: MeshNode) : Transport {
    override val name = "Bluetooth LE"
    override var status = "Idle"
    companion object { val UUID: ParcelUuid = ParcelUuid.fromString("6e657462-7269-4467-8e00-00000000b1e5") }

    private val handler = Handler(Looper.getMainLooper())
    private var adapter: BluetoothAdapter? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var scanner: BluetoothLeScanner? = null
    private var advertising = false
    private var scanning = false
    private var running = false
    private var connectable = false
    private var lastPayload = ByteArray(0)

    private fun payload() = Crypto.unhex(node.nodeId) + byteArrayOf(node.myHops(null).coerceAtMost(255).toByte())

    private val advCb = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) { advertising = true; status = "Advertising + scanning (duty-cycled)" }
        override fun onStartFailure(errorCode: Int) {
            advertising = false
            if (!connectable) { connectable = true; handler.post { startAdvert() } } else status = "Advertise failed ($errorCode)"
        }
    }

    private val scanCb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, r: ScanResult) {
            val d = r.scanRecord?.getServiceData(UUID) ?: return
            if (d.size < 5) return
            val id = Crypto.hex(d.copyOf(4))
            if (id == node.nodeId) return
            node.onHint(Hint(id, r.rssi, d[4].toInt() and 0xff, System.currentTimeMillis()))
        }
        override fun onScanFailed(errorCode: Int) { status = "Scan failed ($errorCode)" }
    }

    private val cycle = object : Runnable {
        override fun run() {
            if (!running) return
            if (scanning) { stopScan(); handler.postDelayed(this, if (node.links.isEmpty()) 30_000 else 120_000) }
            else { startScan(); handler.postDelayed(this, 8_000) }
        }
    }

    override fun start() {
        if (!node.hasBlePerms()) { status = "Permission needed"; return }
        adapter = node.ctx.getSystemService(BluetoothManager::class.java)?.adapter
        val a = adapter
        if (a == null) { status = "No Bluetooth"; return }
        if (!a.isEnabled) { status = "Bluetooth is off"; return }
        running = true
        startAdvert()
        handler.post(cycle)
    }

    private fun startAdvert() {
        val adv = advertiser ?: adapter?.bluetoothLeAdvertiser
        if (adv == null) { status = "BLE advertising unsupported (scan only)"; return }
        advertiser = adv
        val p = payload(); lastPayload = p
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_POWER)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .setConnectable(connectable).setTimeout(0).build()
        val data = AdvertiseData.Builder().setIncludeDeviceName(false).addServiceUuid(UUID).build()
        val resp = AdvertiseData.Builder().setIncludeDeviceName(false).addServiceData(UUID, p).build()
        try { adv.startAdvertising(settings, data, resp, advCb) } catch (e: Exception) { status = "Advertise error: ${e.message}" }
    }

    /** Re-advertise when our hop count to the internet changed. */
    fun refresh() {
        if (!running || !advertising) return
        if (!payload().contentEquals(lastPayload)) {
            try { advertiser?.stopAdvertising(advCb) } catch (_: Exception) {}
            advertising = false
            startAdvert()
        }
    }

    private fun startScan() {
        try {
            val sc = scanner ?: adapter?.bluetoothLeScanner ?: return
            scanner = sc
            sc.startScan(listOf(ScanFilter.Builder().setServiceUuid(UUID).build()),
                ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_POWER).build(), scanCb)
            scanning = true
        } catch (e: Exception) { status = "Scan error: ${e.message}" }
    }

    private fun stopScan() {
        try { scanner?.stopScan(scanCb) } catch (_: Exception) {}
        scanning = false
    }

    override fun stop() {
        running = false
        handler.removeCallbacksAndMessages(null)
        stopScan()
        try { advertiser?.stopAdvertising(advCb) } catch (_: Exception) {}
        advertising = false
        status = "Idle"
    }
}
