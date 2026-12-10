package com.pocketnode.lightning

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

class Bip84AccountTest {
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    private fun seedOf(mnemonic: String): ByteArray =
        SecretKeyFactory.getInstance("PBKDF2WithHmacSHA512")
            .generateSecret(PBEKeySpec(mnemonic.toCharArray(), "mnemonic".toByteArray(), 2048, 512)).encoded

    private val abandon = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"

    @Test
    fun ripemd160PublishedVectors() {
        assertEquals("9c1185a5c5e9fc54612808977ee8f548b2258d31", hex(Ripemd160.hash(ByteArray(0))))
        assertEquals("8eb208f7e05d987a9b044a8e98c6b087f15a0bfc", hex(Ripemd160.hash("abc".toByteArray())))
        assertEquals("5d0689ef49d2fae572b881b123a85ffa21595f36", hex(Ripemd160.hash("message digest".toByteArray())))
        assertEquals(
            "b0e20b6e3116640286ed3a87a5713079b21f5189",
            hex(Ripemd160.hash("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789".toByteArray())))
    }

    @Test
    fun publicKeyOfOneIsTheGenerator() {
        assertEquals(
            "0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798",
            hex(Bip84Account.publicKey(BigInteger.ONE)))
        // 2G, a second known point
        assertEquals(
            "02c6047f9441ed7d6d3045406e95c07cd85c778e4b8cef3ca7abac09b95c709ee5",
            hex(Bip84Account.publicKey(BigInteger.TWO)))
    }

    @Test
    fun bip84SpecAccountKey() {
        // BIP84's own test vector gives this account key as a zpub; the same key
        // with xpub version bytes is what bitcoind takes in a descriptor.
        val xpub = Bip84Account.accountXpub(seedOf(abandon))
        assertEquals(
            "xpub6CatWdiZiodmUeTDp8LT5or8nmbKNcuyvz7WyksVFkKB4RHwCD3XyuvPEbvqAQY3rAPshWcMLoP2fMFMKHPJ4ZeZXYVUhLv1VMrjPC7PW6V",
            xpub)
    }

    @Test
    fun descriptorsCarryNoPrivateKey() {
        val descs = Bip84Account.scanDescriptors(seedOf(abandon))
        assertEquals(2, descs.size)
        assertTrue(descs[0].startsWith("wpkh(xpub") && descs[0].endsWith("/0/*)"))
        assertTrue(descs[1].startsWith("wpkh(xpub") && descs[1].endsWith("/1/*)"))
        assertFalse(descs.any { it.contains("xprv") })
    }
}
