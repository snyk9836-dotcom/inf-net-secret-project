package com.netbridge.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Network
import android.os.Build
import androidx.core.content.ContextCompat
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/** Frame types of the mesh protocol (all carried inside AES-GCM frames). */
object T {
    const val HELLO = 1; const val STATUS = 2; const val PING = 3; const val PONG = 4
    const val OPEN = 5; const val OPENED = 6; const val DATA = 7; const val CLOSE = 8
}

val EMPTY = ByteArray(0)

/** One side of a spliced byte pipe. Two Ends are spliced so data written into one emerges from the other. */
abstract class End {
    @Volatile var other: End? = null
    private val pre = ArrayList<ByteArray>()
    val closed = AtomicBoolean(false)
    abstract fun write(b: ByteArray)
    protected abstract fun doClose(notify: Boolean)
    open fun start() {}

    fun emit(b: ByteArray) {
        var o: End? = null
        synchronized(pre) { o = other; if (o == null) pre.add(b) }
        o?.write(b)
    }

    fun attach(o: End) {
        synchronized(pre) {
            other = o
            val l = ArrayList(pre); pre.clear()
            l.forEach { o.write(it) }
        }
        if (closed.get()) o.close(true)
    }

    fun close(notify: Boolean = true) {
        if (closed.compareAndSet(false, true)) { doClose(notify); other?.close(true) }
    }
}

fun splice(a: End, b: End) { a.attach(b); b.attach(a) }

class LinkEnd(val link: Link, val id: Int) : End() {
    override fun write(b: ByteArray) { link.send(T.DATA, id, b) }
    override fun doClose(notify: Boolean) {
        link.streams.remove(id)
        if (notify) link.send(T.CLOSE, id, EMPTY)
    }
}

class SocketEnd(private val sock: Socket) : End() {
    private val q = LinkedBlockingQueue<ByteArray>(512)
    private val poison = ByteArray(0)
    @Volatile private var started = false

    override fun start() {
        if (started) return
        started = true
        thread(name = "nb-w") {
            try {
                val out = sock.getOutputStream()
                while (true) { val b = q.take(); if (b === poison) break; out.write(b); out.flush() }
            } catch (_: Exception) { close(true) } finally { try { sock.close() } catch (_: Exception) {} }
        }
        thread(name = "nb-r") {
            val buf = ByteArray(16384)
            try {
                val ins = sock.getInputStream()
                while (true) { val n = ins.read(buf); if (n < 0) break; emit(buf.copyOf(n)) }
            } catch (_: Exception) {} finally { close(true) }
        }
    }

    override fun write(b: ByteArray) {
        if (closed.get()) return
        if (!q.offer(b, 5, TimeUnit.SECONDS)) close(true) // slow consumer: bounded memory instead of unbounded buffering
    }

    override fun doClose(notify: Boolean) {
        if (!started || !q.offer(poison)) try { sock.close() } catch (_: Exception) {}
    }
}

/** An authenticated encrypted connection to one neighbouring NetBridge node over one transport. */
class Link(
    val node: MeshNode, private val ch: SecureChannel, private val sock: Socket,
    val initiator: Boolean, val transport: String, val network: Network?
) {
    @Volatile var peerId = ""
    @Volatile var peerName = ""
    @Volatile var peerHops = 255
    @Volatile var rttMs = -1L
    @Volatile var lastRx = System.currentTimeMillis()
    @Volatile var curKbps = 0L
    @Volatile var ewmaKbps = 0.0
    @Volatile var lastDenied = false
    val alive = AtomicBoolean(true)
    val streams = ConcurrentHashMap<Int, LinkEnd>()
    val pending = ConcurrentHashMap<Int, CompletableFuture<Int>>()
    val bytesIn = AtomicLong()
    val bytesOut = AtomicLong()
    var lastTotal = 0L
    private val ids = AtomicInteger(if (initiator) 1 else 2)
    fun nextId() = ids.getAndAdd(2)

    /** Rough starting expectation per transport; replaced by measured throughput once traffic flows. */
    val priorKbps: Long
        get() = when (transport) {
            "Wi-Fi Direct", "Wi-Fi Hotspot" -> 15000
            "Wi-Fi Aware" -> 8000
            "Bluetooth PAN" -> 1000
            else -> 5000
        }

    fun score(): Double {
        val kbps = maxOf(priorKbps.toDouble(), ewmaKbps)
        return kbps / (1.0 + maxOf(rttMs, 0L) / 100.0) / (peerHops + 1)
    }

    fun send(type: Int, id: Int, data: ByteArray) {
        if (!alive.get()) return
        try { ch.write(type, id, data); bytesOut.addAndGet(data.size + 5L) } catch (_: Exception) { close() }
    }

    fun run() {
        try {
            while (alive.get()) {
                val f = ch.read()
                lastRx = System.currentTimeMillis()
                bytesIn.addAndGet(f.data.size + 5L)
                when (f.type) {
                    T.DATA -> streams[f.id]?.emit(f.data)
                    T.CLOSE -> streams.remove(f.id)?.close(false)
                    T.OPENED -> pending.remove(f.id)?.complete(f.data.firstOrNull()?.toInt() ?: 0)
                    T.OPEN -> node.exec.execute { node.handleOpen(this, f.id, f.data) }
                    T.PING -> send(T.PONG, 0, f.data)
                    T.PONG -> if (f.data.size == 8) rttMs = System.currentTimeMillis() - ByteBuffer.wrap(f.data).long
                    T.STATUS -> peerHops = (f.data.firstOrNull()?.toInt() ?: -1) and 0xff
                }
            }
        } catch (_: Exception) {
        } finally { close() }
    }

    fun close() {
        if (!alive.compareAndSet(true, false)) return
        try { sock.close() } catch (_: Exception) {}
        pending.values.forEach { it.complete(0) }
        pending.clear()
        streams.values.toList().forEach { it.close(false) }
        streams.clear()
        node.onLinkClosed(this)
    }
}

interface Transport {
    val name: String
    val status: String
    fun start()
    fun stop()
    fun rescan() {}
    fun onLinkClosed(l: Link) {}
}

class Row(val title: String, val sub: String)
class Hint(val id: String, val rssi: Int, val hops: Int, val seen: Long)
class Snapshot(
    val running: Boolean, val headline: String, val role: String, val stats: String,
    val peers: List<Row>, val paths: List<Row>, val nearby: List<Row>, val transports: List<Row>,
    val pending: List<Pair<String, String>>
)

object Mesh {
    @Volatile private var node: MeshNode? = null
    fun get(ctx: Context): MeshNode = node ?: synchronized(this) { node ?: MeshNode(ctx.applicationContext).also { node = it } }
}

fun fmtKbps(k: Long) = if (k >= 1000) "%.1f Mbps".format(k / 1000.0) else "$k kbps"

class MeshNode(val ctx: Context) {
    companion object {
        const val PORT = 48555
        const val PROXY_PORT = 1080
        fun requiredPermissions(): Array<String> = when {
            Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_ADVERTISE,
                Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.NEARBY_WIFI_DEVICES, Manifest.permission.POST_NOTIFICATIONS)
            Build.VERSION.SDK_INT >= 31 -> arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_ADVERTISE,
                Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.ACCESS_FINE_LOCATION)
            else -> arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    val prefs = ctx.getSharedPreferences("netbridge", Context.MODE_PRIVATE)
    val nodeId: String = prefs.getString("id", null) ?: Crypto.hex(Crypto.random(4)).also { prefs.edit().putString("id", it).apply() }
    val name: String get() = Build.MODEL ?: "Android"
    val exec: ExecutorService = Executors.newCachedThreadPool()
    private var sched: ScheduledExecutorService? = null
    val links = CopyOnWriteArrayList<Link>()
    val nearby = ConcurrentHashMap<String, Hint>()
    val pending = ConcurrentHashMap<String, String>()
    @Volatile var psk = ByteArray(0)
    @Volatile var awarePass = ""
    @Volatile var running = false
    private var server: ServerSocket? = null
    private var proxy: LocalProxy? = null
    private var ticks = 0
    private var lastRescan = 0L

    val paths = PathMonitor(ctx, exec) { }
    val ble = BleTransport(this)
    val aware = AwareTransport(this)
    val direct = DirectTransport(this)
    val hotspot = HotspotTransport(this)
    val pan = PanTransport(this)
    val transports: List<Transport> = listOf(ble, aware, direct, hotspot, pan)

    var sharing: Boolean
        get() = prefs.getBoolean("share", false)
        set(v) { prefs.edit().putBoolean("share", v).apply() }
    var shareCellular: Boolean
        get() = prefs.getBoolean("cell", true)
        set(v) { prefs.edit().putBoolean("cell", v).apply() }
    var autoApprove: Boolean
        get() = prefs.getBoolean("auto", false)
        set(v) { prefs.edit().putBoolean("auto", v).apply() }

    fun hasPerm(p: String) = ContextCompat.checkSelfPermission(ctx, p) == PackageManager.PERMISSION_GRANTED
    fun hasBlePerms() = if (Build.VERSION.SDK_INT >= 31)
        hasPerm(Manifest.permission.BLUETOOTH_SCAN) && hasPerm(Manifest.permission.BLUETOOTH_ADVERTISE) && hasPerm(Manifest.permission.BLUETOOTH_CONNECT)
    else hasPerm(Manifest.permission.ACCESS_FINE_LOCATION)
    fun hasWifiPerms() = if (Build.VERSION.SDK_INT >= 33) hasPerm(Manifest.permission.NEARBY_WIFI_DEVICES)
    else hasPerm(Manifest.permission.ACCESS_FINE_LOCATION)

    // ---------------------------------------------------------------- lifecycle
    fun start() {
        if (running) return
        running = true
        exec.execute {
            try {
                psk = Crypto.derivePsk(prefs.getString("pass", "") ?: "")
                awarePass = Crypto.hex(psk.copyOf(16))
                paths.start()
                startServer()
                proxy = LocalProxy(this).also { try { it.start() } catch (_: Exception) {} }
                transports.forEach { try { it.start() } catch (e: Exception) { /* status shown in UI */ } }
                sched = Executors.newSingleThreadScheduledExecutor().also { it.scheduleWithFixedDelay({ safeTick() }, 5, 5, TimeUnit.SECONDS) }
            } catch (_: Exception) {}
        }
    }

    fun stop() {
        if (!running) return
        running = false
        sched?.shutdownNow(); sched = null
        transports.forEach { try { it.stop() } catch (_: Exception) {} }
        links.toList().forEach { it.close() }
        try { server?.close() } catch (_: Exception) {}
        proxy?.stop()
        paths.stop()
        nearby.clear(); pending.clear()
    }

    private fun startServer() {
        val s = ServerSocket()
        s.reuseAddress = true
        s.bind(InetSocketAddress(PORT))
        server = s
        thread(name = "nb-accept") {
            try { while (true) { val c = s.accept(); attach(c, false, classify(c.localAddress), null) } } catch (_: Exception) {}
        }
    }

    private fun classify(a: InetAddress): String {
        val n = try { NetworkInterface.getByInetAddress(a)?.name ?: "" } catch (_: Exception) { "" }
        return when {
            n.startsWith("aware") -> "Wi-Fi Aware"
            n.startsWith("p2p") -> "Wi-Fi Direct"
            n.startsWith("bt") || n.startsWith("bnep") -> "Bluetooth PAN"
            n.startsWith("ap") || n.startsWith("swlan") -> "Wi-Fi Hotspot"
            n.startsWith("wlan") -> "Wi-Fi LAN"
            else -> "LAN"
        }
    }

    fun hasLink(peerId: String, transport: String) = links.any { it.peerId == peerId && it.transport == transport && it.alive.get() }

    /** Runs the encrypted handshake on a fresh socket and, if the peer shares the mesh passphrase, serves the link. */
    fun attach(sock: Socket, initiator: Boolean, transport: String, network: Network?) {
        exec.execute {
            var link: Link? = null
            try {
                sock.tcpNoDelay = true
                val ch = SecureChannel(sock, psk, initiator)
                ch.handshake()
                ch.write(T.HELLO, 0, "$nodeId\n$name".toByteArray())
                sock.soTimeout = 10_000
                val h = ch.read()
                sock.soTimeout = 0
                if (h.type != T.HELLO) throw IOException("expected HELLO")
                val parts = String(h.data).split("\n")
                val pid = parts[0]
                if (pid == nodeId || hasLink(pid, transport)) { sock.close(); return@execute }
                link = Link(this, ch, sock, initiator, transport, network)
                link.peerId = pid
                link.peerName = parts.getOrElse(1) { pid }
                links.add(link)
                link.send(T.STATUS, 0, byteArrayOf(myHops(link).toByte()))
                link.run()
            } catch (_: Exception) {
                try { sock.close() } catch (_: Exception) {}
            }
        }
    }

    fun onLinkClosed(l: Link) {
        links.remove(l)
        transports.forEach { try { it.onLinkClosed(l) } catch (_: Exception) {} }
        if (running) sched?.let { s -> try { s.schedule({ rescanAll() }, 3, TimeUnit.SECONDS) } catch (_: Exception) {} }
    }

    fun onHint(h: Hint) {
        val isNew = nearby.put(h.id, h) == null
        if (isNew && links.isEmpty()) rescanAll()
    }

    fun rescanAll() {
        val now = System.currentTimeMillis()
        if (!running || now - lastRescan < 10_000) return
        lastRescan = now
        transports.forEach { try { it.rescan() } catch (_: Exception) {} }
    }

    private fun safeTick() { try { tick() } catch (_: Exception) {} }

    private fun tick() {
        ticks++
        val now = System.currentTimeMillis()
        for (l in links) {
            if (now - l.lastRx > 25_000) { l.close(); continue }
            l.send(T.PING, 0, ByteBuffer.allocate(8).putLong(now).array())
            l.send(T.STATUS, 0, byteArrayOf(myHops(l).toByte()))
            val total = l.bytesIn.get() + l.bytesOut.get()
            val d = total - l.lastTotal; l.lastTotal = total
            l.curKbps = d * 8 / 1000 / 5
            if (d > 2000) l.ewmaKbps = if (l.ewmaKbps == 0.0) l.curKbps.toDouble() else 0.6 * l.ewmaKbps + 0.4 * l.curKbps
        }
        nearby.entries.removeIf { now - it.value.seen > 120_000 }
        if (ticks % 12 == 0) paths.probeAll(ticks % 180 == 0)
        if (ticks % 6 == 0 && links.isEmpty()) rescanAll()
        ble.refresh()
    }

    // ---------------------------------------------------------------- routing
    fun canShare() = sharing && paths.hasInternet()

    /** Hops to the nearest internet exit as seen from here, ignoring [exclude] (split horizon). 255 = none. */
    fun myHops(exclude: Link?): Int {
        if (canShare()) return 0
        val best = links.filter { it !== exclude && it.alive.get() && it.peerHops < 8 }.minOfOrNull { it.peerHops } ?: return 255
        return best + 1
    }

    /** Upstream candidates, best first: nearest gateway tier, ordered by weighted-random on speed/latency (multipath). */
    fun pickLinks(exclude: Link?): List<Link> {
        val c = links.filter { it !== exclude && it.alive.get() && it.peerHops < 8 }
        val min = c.minOfOrNull { it.peerHops } ?: return emptyList()
        return weightedOrder(c.filter { it.peerHops <= min + 1 }) { it.score() }
    }

    private fun approve(l: Link): Boolean {
        val allowed = prefs.getStringSet("allowed", emptySet()) ?: emptySet()
        if (autoApprove || allowed.contains(l.peerId)) return true
        pending[l.peerId] = l.peerName
        return false
    }

    fun allow(id: String) {
        val s = HashSet(prefs.getStringSet("allowed", emptySet()) ?: emptySet()); s.add(id)
        prefs.edit().putStringSet("allowed", s).apply(); pending.remove(id)
    }
    fun deny(id: String) { pending.remove(id) }

    /** Exit to the real internet over our own networks, spreading flows across Wi-Fi / cellular / PAN. */
    fun connectLocal(host: String, port: Int, forPeer: Boolean): End? {
        for (p in paths.ranked(forPeer && !shareCellular)) {
            try {
                val addrs = p.network.getAllByName(host).take(3)
                for (a in addrs) {
                    val s = p.network.socketFactory.createSocket()
                    try {
                        s.connect(InetSocketAddress(a, port), 8000)
                        s.tcpNoDelay = true
                        return SocketEnd(s)
                    } catch (_: Exception) { try { s.close() } catch (_: Exception) {} }
                }
            } catch (_: Exception) {}
        }
        return null
    }

    fun openVia(l: Link, host: String, port: Int, ttl: Int): End? {
        val id = l.nextId()
        val fut = CompletableFuture<Int>()
        l.pending[id] = fut
        val end = LinkEnd(l, id)
        l.streams[id] = end
        val hb = host.toByteArray()
        l.send(T.OPEN, id, ByteBuffer.allocate(3 + hb.size).put(ttl.toByte()).putShort(port.toShort()).put(hb).array())
        val code = try { fut.get(12, TimeUnit.SECONDS) } catch (_: Exception) { 0 }
        l.pending.remove(id)
        l.lastDenied = code == 2
        if (code == 1) return end
        end.close(false)
        return null
    }

    /** Called by the local proxy for this phone's own traffic. */
    fun openOutbound(host: String, port: Int): End? {
        if (paths.hasInternet()) connectLocal(host, port, false)?.let { return it }
        for (l in pickLinks(null)) openVia(l, host, port, 8)?.let { return it }
        return null
    }

    /** A peer asked us to open a stream: exit locally if we're a permitted gateway, otherwise relay one hop closer. */
    fun handleOpen(link: Link, id: Int, data: ByteArray) {
        try {
            val bb = ByteBuffer.wrap(data)
            val ttl = bb.get().toInt() and 0xff
            val port = bb.short.toInt() and 0xffff
            val host = String(data, 3, data.size - 3)
            if (!approve(link)) { link.send(T.OPENED, id, byteArrayOf(2)); return }
            var remote: End? = null
            if (canShare()) remote = connectLocal(host, port, true)
            if (remote == null && ttl > 1) {
                for (l in pickLinks(link)) { remote = openVia(l, host, port, ttl - 1); if (remote != null) break }
            }
            if (remote == null) { link.send(T.OPENED, id, byteArrayOf(0)); return }
            val le = LinkEnd(link, id)
            link.streams[id] = le
            splice(le, remote)
            remote.start()
            link.send(T.OPENED, id, byteArrayOf(1))
        } catch (_: Exception) { link.send(T.OPENED, id, byteArrayOf(0)) }
    }

    // ---------------------------------------------------------------- UI snapshot
    fun snapshot(): Snapshot {
        val ls = links.filter { it.alive.get() }
        val internet = running && paths.hasInternet()
        val gwHops = ls.filter { it.peerHops < 8 }.minOfOrNull { it.peerHops }
        val headline = when {
            !running -> "Mesh stopped"
            internet && sharing -> "Gateway · ${ls.size} link(s)"
            internet -> "Online · ${ls.size} link(s)"
            gwHops != null -> "Connected via mesh"
            ls.isNotEmpty() -> "Linked, no gateway yet"
            else -> "Searching for devices…"
        }
        val role = when {
            !running -> "Start the mesh to discover nearby devices."
            internet && sharing -> "Sharing this phone's internet (approved peers only)"
            internet -> "Using own connection · sharing is off"
            gwHops != null -> "Internet via ${gwHops + 1} hop(s) through the mesh"
            else -> "No internet path found yet"
        }
        val kbps = ls.sumOf { it.curKbps }
        val rtt = ls.map { it.rttMs }.filter { it > 0 }.minOrNull() ?: paths.paths.values.map { it.latencyMs }.filter { it > 0 }.minOrNull()
        val stats = if (!running) "" else "Throughput ${fmtKbps(kbps)} · latency ${rtt?.let { "$it ms" } ?: "–"} · proxy 127.0.0.1:$PROXY_PORT"
        val peers = ls.map {
            val hop = when { it.peerHops == 0 -> "is a gateway"; it.peerHops < 8 -> "gateway ${it.peerHops + 1} hops away"; else -> "no gateway" }
            Row("${it.peerName} (${it.peerId})",
                "${it.transport} · RTT ${if (it.rttMs >= 0) "${it.rttMs} ms" else "–"} · ${fmtKbps(it.curKbps)} · $hop · ${it.streams.size} streams")
        }
        val pr = paths.paths.values.sortedByDescending { it.weight() }.map {
            Row("${it.label}${if (it.metered) " (metered)" else ""}",
                "${if (it.validated) "internet OK" else "no validated internet"} · latency ${if (it.latencyMs > 0) "${it.latencyMs} ms" else "–"} · ${if (it.kbps > 0) fmtKbps(it.kbps) else "speed not measured yet"}")
        }
        val nb = nearby.values.sortedByDescending { it.rssi }.map {
            Row(it.id, "RSSI ${it.rssi} dBm · ${if (it.hops < 8) "internet ${it.hops} hop(s) away" else "no gateway"}")
        }
        val tr = transports.map { Row(it.name, if (running) it.status else "Stopped") }
        return Snapshot(running, headline, role, stats, peers, pr, nb, tr, pending.entries.map { it.key to it.value })
    }
}
