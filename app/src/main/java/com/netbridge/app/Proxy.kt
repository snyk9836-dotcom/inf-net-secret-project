package com.netbridge.app

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import kotlin.concurrent.thread

/**
 * Loopback SOCKS5 + HTTP(CONNECT) proxy on 127.0.0.1:1080. Anything pointed at it (the in-app browser,
 * or any app/Wi-Fi proxy setting that supports a proxy) is tunnelled through the mesh.
 * NOTE: any app on this phone can reach a loopback port; run the mesh only while needed.
 */
class LocalProxy(private val node: MeshNode) {
    private var ss: ServerSocket? = null

    fun start() {
        val s = ServerSocket(MeshNode.PROXY_PORT, 50, InetAddress.getByName("127.0.0.1"))
        ss = s
        thread(name = "nb-proxy") {
            try { while (true) { val c = s.accept(); node.exec.execute { handle(c) } } } catch (_: Exception) {}
        }
    }

    fun stop() { try { ss?.close() } catch (_: Exception) {} }

    private fun handle(c: Socket) {
        try {
            c.soTimeout = 15_000
            val din = DataInputStream(c.getInputStream())
            val first = din.read()
            if (first == 5) socks(c, din) else if (first > 0) http(c, din, first) else c.close()
        } catch (_: Exception) { try { c.close() } catch (_: Exception) {} }
    }

    private fun reply(c: Socket, code: Int) {
        c.getOutputStream().write(byteArrayOf(5, code.toByte(), 0, 1, 0, 0, 0, 0, 0, 0)); c.getOutputStream().flush()
    }

    private fun socks(c: Socket, din: DataInputStream) {
        val nm = din.readUnsignedByte(); din.readFully(ByteArray(nm))
        c.getOutputStream().write(byteArrayOf(5, 0)); c.getOutputStream().flush()
        val h = ByteArray(4); din.readFully(h)
        if (h[1].toInt() != 1) { reply(c, 7); c.close(); return }
        val host = when (h[3].toInt()) {
            1 -> { val a = ByteArray(4); din.readFully(a); InetAddress.getByAddress(a).hostAddress!! }
            3 -> { val l = din.readUnsignedByte(); val a = ByteArray(l); din.readFully(a); String(a) }
            4 -> { val a = ByteArray(16); din.readFully(a); InetAddress.getByAddress(a).hostAddress!! }
            else -> { reply(c, 8); c.close(); return }
        }
        val port = din.readUnsignedShort()
        val end = node.openOutbound(host, port)
        if (end == null) { reply(c, 4); c.close(); return }
        reply(c, 0)
        c.soTimeout = 0
        bridge(c, end, null)
    }

    private fun http(c: Socket, din: DataInputStream, first: Int) {
        val buf = ByteArrayOutputStream()
        buf.write(first)
        var win = first
        while (win != 0x0D0A0D0A) {
            val b = din.read()
            if (b < 0) { c.close(); return }
            buf.write(b)
            win = (win shl 8) or b
            if (buf.size() > 32768) { c.close(); return }
        }
        val bytes = buf.toByteArray()
        val head = String(bytes, Charsets.ISO_8859_1)
        val parts = head.substringBefore("\r\n").split(" ")
        if (parts.size < 2) { c.close(); return }
        val out = c.getOutputStream()
        c.soTimeout = 0
        if (parts[0].equals("CONNECT", true)) {
            val hp = parts[1]
            val host = hp.substringBeforeLast(":").trim('[', ']')
            val port = hp.substringAfterLast(":").toIntOrNull() ?: 443
            val end = node.openOutbound(host, port)
            if (end == null) { out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n".toByteArray()); out.flush(); c.close(); return }
            out.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray()); out.flush()
            bridge(c, end, null)
        } else {
            val u = URI(parts[1])
            val host = u.host ?: head.lineSequence().firstOrNull { it.startsWith("Host:", true) }?.substringAfter(":")?.trim()?.substringBefore(":")
            if (host == null) { c.close(); return }
            val port = if (u.port > 0) u.port else 80
            val end = node.openOutbound(host, port)
            if (end == null) { out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n".toByteArray()); out.flush(); c.close(); return }
            bridge(c, end, bytes) // absolute-form request lines are valid for origin servers (RFC 7230 5.3.2)
        }
    }

    private fun bridge(c: Socket, remote: End, pre: ByteArray?) {
        val ce = SocketEnd(c)
        splice(ce, remote)
        remote.start()
        if (pre != null) remote.write(pre)
        ce.start()
    }
}
