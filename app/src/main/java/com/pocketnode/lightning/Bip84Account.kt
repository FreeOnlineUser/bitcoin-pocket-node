package com.pocketnode.lightning

import java.math.BigInteger
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * The public key of the wallet's BIP84 account (m/84'/0'/0'), as an xpub.
 *
 * Finding the wallet's coins means handing bitcoind a descriptor to scan
 * for. An xpub is enough for that and can't spend, so the private keys stay
 * here and never go into an RPC request.
 *
 * Plain BigInteger arithmetic on secp256k1. It runs a handful of times per
 * scan, on the phone, so speed doesn't matter.
 */
object Bip84Account {
    private val P = BigInteger("FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEFFFFFC2F", 16)
    private val N = BigInteger("FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEBAAEDCE6AF48A03BBFD25E8CD0364141", 16)
    private val GX = BigInteger("79BE667EF9DCBBAC55A06295CE870B07029BFCDB2DCE28D959F2815B16F81798", 16)
    private val GY = BigInteger("483ADA7726A3C4655DA4FBFC0E1108A8FD17B448A68554199C47D08FFB10D4B8", 16)
    private const val HARDENED = 0x80000000.toInt()
    private val XPUB_VERSION = byteArrayOf(0x04, 0x88.toByte(), 0xB2.toByte(), 0x1E)

    private class Node(val key: BigInteger, val chainCode: ByteArray)

    /** The two descriptors (receive and change) to scan for, built from the BIP32 seed. */
    fun scanDescriptors(seed: ByteArray): List<String> {
        val xpub = accountXpub(seed)
        return listOf("wpkh($xpub/0/*)", "wpkh($xpub/1/*)")
    }

    /** xpub of m/84'/0'/0' for a BIP32 seed (the 64 bytes from a mnemonic, or a raw seed). */
    fun accountXpub(seed: ByteArray): String {
        val i = hmac("Bitcoin seed".toByteArray(), seed)
        var node = Node(BigInteger(1, i.copyOfRange(0, 32)), i.copyOfRange(32, 64))
        require(node.key.signum() > 0 && node.key < N) { "seed gives an invalid master key" }
        var parent = node
        for (index in intArrayOf(84 or HARDENED, 0 or HARDENED, 0 or HARDENED)) {
            parent = node
            node = hardenedChild(node, index)
        }
        val payload = ByteArray(78)
        XPUB_VERSION.copyInto(payload, 0)
        payload[4] = 3 // depth
        fingerprint(publicKey(parent.key)).copyInto(payload, 5)
        intBytes(0 or HARDENED).copyInto(payload, 9)
        node.chainCode.copyInto(payload, 13)
        publicKey(node.key).copyInto(payload, 45)
        return base58Check(payload)
    }

    private fun hardenedChild(parent: Node, index: Int): Node {
        val data = byteArrayOf(0) + to32(parent.key) + intBytes(index)
        val i = hmac(parent.chainCode, data)
        val il = BigInteger(1, i.copyOfRange(0, 32))
        val child = il.add(parent.key).mod(N)
        require(il < N && child.signum() != 0) { "invalid child key" }
        return Node(child, i.copyOfRange(32, 64))
    }

    /** Compressed public key for a private key: k * G. */
    internal fun publicKey(k: BigInteger): ByteArray {
        var rx: BigInteger? = null
        var ry: BigInteger? = null
        var ax = GX
        var ay = GY
        for (bit in 0 until k.bitLength()) {
            if (k.testBit(bit)) {
                if (rx == null) { rx = ax; ry = ay } else {
                    val (x, y) = add(rx, ry!!, ax, ay)
                    rx = x; ry = y
                }
            }
            val (dx, dy) = add(ax, ay, ax, ay)
            ax = dx; ay = dy
        }
        val prefix: Byte = if (ry!!.testBit(0)) 3 else 2
        return byteArrayOf(prefix) + to32(rx!!)
    }

    private fun add(x1: BigInteger, y1: BigInteger, x2: BigInteger, y2: BigInteger): Pair<BigInteger, BigInteger> {
        val slope = if (x1 == x2 && y1 == y2) {
            x1.multiply(x1).multiply(BigInteger.valueOf(3)).multiply(y1.shiftLeft(1).modInverse(P)).mod(P)
        } else {
            y2.subtract(y1).multiply(x2.subtract(x1).mod(P).modInverse(P)).mod(P)
        }
        val x3 = slope.multiply(slope).subtract(x1).subtract(x2).mod(P)
        val y3 = slope.multiply(x1.subtract(x3)).subtract(y1).mod(P)
        return x3 to y3
    }

    /** First four bytes of RIPEMD160(SHA256(pubkey)), as BIP32 defines a key's fingerprint. */
    private fun fingerprint(pubkey: ByteArray): ByteArray =
        Ripemd160.hash(MessageDigest.getInstance("SHA-256").digest(pubkey)).copyOfRange(0, 4)

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA512").apply { init(SecretKeySpec(key, "HmacSHA512")) }.doFinal(data)

    private fun to32(v: BigInteger): ByteArray {
        val raw = v.toByteArray()
        val out = ByteArray(32)
        val start = if (raw.size > 32) raw.size - 32 else 0
        System.arraycopy(raw, start, out, 32 - (raw.size - start), raw.size - start)
        return out
    }

    private fun intBytes(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())

    internal fun base58Check(payload: ByteArray): String {
        val sha = MessageDigest.getInstance("SHA-256")
        val data = payload + sha.digest(sha.digest(payload)).copyOfRange(0, 4)
        val alphabet = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
        var num = BigInteger(1, data)
        val base = BigInteger.valueOf(58)
        val sb = StringBuilder()
        while (num.signum() > 0) {
            val (q, r) = num.divideAndRemainder(base)
            sb.append(alphabet[r.toInt()])
            num = q
        }
        for (b in data) { if (b.toInt() == 0) sb.append('1') else break }
        return sb.reverse().toString()
    }
}
