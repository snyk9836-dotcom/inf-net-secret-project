package com.netbridge.app

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.Socket
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

object Crypto {
    private val rnd = SecureRandom()
    fun random(n: Int) = ByteArray(n).also { rnd.nextBytes(it) }
    fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    fun unhex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    /** Mesh passphrase -> 256-bit pre-shared key (PBKDF2-HMAC-SHA256). */
    fun derivePsk(pass: String): ByteArray {
        val f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        return f.generateSecret(PBEKeySpec(pass.toCharArray(), "netbridge-mesh-v1".toByteArray(), 60000, 256)).encoded
    }

    fun hmac(key: ByteArray, data: ByteArray): ByteArray {
        val m = Mac.getInstance("HmacSHA256")
        m.init(SecretKeySpec(key, "HmacSHA256"))
        return m.doFinal(data)
    }

    fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, len: Int): ByteArray {
        val prk = hmac(salt, ikm)
        var t = ByteArray(0)
        val out = ByteArrayOutputStream()
        var i = 1
        while (out.size() < len) {
            t = hmac(prk, t + info + byteArrayOf(i.toByte()))
            out.write(t)
            i++
        }
        return out.toByteArray().copyOf(len)
    }
}

class Frame(val type: Int, val id: Int, val data: ByteArray)

/**
 * Authenticated, encrypted channel over any TCP socket.
 *  - Ephemeral ECDH (secp256r1) gives forward secrecy.
 *  - The PBKDF2-derived mesh key is mixed into HKDF as salt, so only holders of the mesh
 *    passphrase derive matching keys (peer authentication). A wrong passphrase makes the
 *    first AES-GCM frame fail its tag check and the link is dropped.
 *  - Frames are AES-256-GCM with per-direction keys and strictly increasing counters (replay-safe).
 */
class SecureChannel(private val sock: Socket, private val psk: ByteArray, private val initiator: Boolean) {
    private val din = DataInputStream(BufferedInputStream(sock.getInputStream(), 32768))
    private val dout = DataOutputStream(BufferedOutputStream(sock.getOutputStream(), 32768))
    private lateinit var sendKey: SecretKeySpec
    private lateinit var recvKey: SecretKeySpec
    private var sendCtr = 0L
    private var recvCtr = 0L

    companion object {
        private const val MAGIC = 0x4E423031 // "NB01"
        private const val MAX = 1 shl 17
    }

    fun handshake() {
        sock.soTimeout = 10_000
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"))
        val kp = kpg.generateKeyPair()
        val myPub = kp.public.encoded
        val myNonce = Crypto.random(16)
        dout.writeInt(MAGIC); dout.writeShort(myPub.size); dout.write(myPub); dout.write(myNonce); dout.flush()

        if (din.readInt() != MAGIC) throw IOException("not a NetBridge peer")
        val n = din.readUnsignedShort()
        if (n !in 60..200) throw IOException("bad key size")
        val peerPub = ByteArray(n); din.readFully(peerPub)
        val peerNonce = ByteArray(16); din.readFully(peerNonce)

        val pk = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(peerPub))
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(kp.private); ka.doPhase(pk, true)
        val secret = ka.generateSecret()

        val pubI = if (initiator) myPub else peerPub
        val pubR = if (initiator) peerPub else myPub
        val nI = if (initiator) myNonce else peerNonce
        val nR = if (initiator) peerNonce else myNonce
        val info = "nb1".toByteArray() + pubI + pubR + nI + nR
        val okm = Crypto.hkdf(secret, psk, info, 64)
        val k1 = SecretKeySpec(okm.copyOfRange(0, 32), "AES")
        val k2 = SecretKeySpec(okm.copyOfRange(32, 64), "AES")
        sendKey = if (initiator) k1 else k2
        recvKey = if (initiator) k2 else k1
        sock.soTimeout = 0
    }

    private fun nonce(c: Long): ByteArray {
        val b = ByteArray(12)
        for (i in 0 until 8) b[11 - i] = (c ushr (8 * i)).toByte()
        return b
    }

    @Synchronized
    fun write(type: Int, id: Int, payload: ByteArray) {
        val pt = ByteArray(5 + payload.size)
        pt[0] = type.toByte()
        pt[1] = (id ushr 24).toByte(); pt[2] = (id ushr 16).toByte(); pt[3] = (id ushr 8).toByte(); pt[4] = id.toByte()
        System.arraycopy(payload, 0, pt, 5, payload.size)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, sendKey, GCMParameterSpec(128, nonce(sendCtr++)))
        val ct = c.doFinal(pt)
        dout.writeInt(ct.size); dout.write(ct); dout.flush()
    }

    fun read(): Frame {
        val len = din.readInt()
        if (len < 21 || len > MAX) throw IOException("bad frame length")
        val ct = ByteArray(len); din.readFully(ct)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, recvKey, GCMParameterSpec(128, nonce(recvCtr++)))
        val pt = c.doFinal(ct) // throws on tampering / wrong passphrase
        val id = ((pt[1].toInt() and 0xff) shl 24) or ((pt[2].toInt() and 0xff) shl 16) or
            ((pt[3].toInt() and 0xff) shl 8) or (pt[4].toInt() and 0xff)
        return Frame(pt[0].toInt() and 0xff, id, pt.copyOfRange(5, pt.size))
    }
}
