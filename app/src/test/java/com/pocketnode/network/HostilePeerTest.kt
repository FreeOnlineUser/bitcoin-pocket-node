package com.pocketnode.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** Inputs a hostile peer can send in a few bytes. Each must be refused quickly. */
class HostilePeerTest {
    private fun hex(s: String) = s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun headersCountOfTwoBillionAllocatesNothing() {
        assertTrue(HeadersClient.parseHeaders(hex("fe ff ff ff 7f")).isEmpty())
        assertTrue(HeadersClient.parseHeaders(hex("ff ff ff ff ff ff ff ff 7f")).isEmpty())
        assertTrue(HeadersClient.parseHeaders(ByteArray(0)).isEmpty())
    }

    @Test
    fun headersMessageMustHoldWhatItClaims() {
        val two = byteArrayOf(2) + ByteArray(81) { 1 } + ByteArray(81) { 2 }
        assertEquals(2, HeadersClient.parseHeaders(two).size)
        // Claims two, holds one
        assertTrue(HeadersClient.parseHeaders(byteArrayOf(2) + ByteArray(81)).isEmpty())
        // More than the protocol allows
        assertTrue(HeadersClient.parseHeaders(hex("fd d1 07") + ByteArray(2001 * 81)).isEmpty())
    }

    @Test(timeout = 2000)
    fun txWithNegativeScriptLengthIsRefusedNotLooped() {
        // version, vinCount 2^31-1, one outpoint, scriptLen 0xffffffd3 (-45 as an Int)
        val tx = hex("01000000") + hex("fe ff ff ff 7f") + ByteArray(36) + hex("fe d3 ff ff ff")
        assertNull(SpvFetcher.parseTx(tx, 0))
    }

    @Test
    fun ordinaryTxStillParses() {
        // 1 input (empty script), 1 output of 5000 sats to a 22-byte script
        val tx = hex("01000000") + byteArrayOf(1) + ByteArray(36) + byteArrayOf(0) + hex("ffffffff") +
            byteArrayOf(1) + hex("8813000000000000") + byteArrayOf(22) + ByteArray(22) { 7 } + hex("00000000")
        val parsed = SpvFetcher.parseTx(tx, 0)
        assertNotNull(parsed)
        assertEquals(tx.size, parsed!!.end)
        assertEquals(5000L, parsed.outputs[0].valueSats)
    }

    @Test
    fun truncatedTxIsRefused() {
        val tx = hex("01000000") + byteArrayOf(1) + ByteArray(36) + byteArrayOf(0) + hex("ffffffff") +
            byteArrayOf(1) + hex("8813000000000000") + byteArrayOf(22) + ByteArray(5)
        assertNull(SpvFetcher.parseTx(tx, 0))
    }

    @Test
    fun readSizeRefusesMoreThanTheBytesLeft() {
        assertEquals(3 to 1, Wire.readSize(byteArrayOf(3, 0, 0, 0), 0))
        for (bad in listOf(hex("05 00"), hex("fe ff ff ff 7f"), hex("ff ff ff ff ff ff ff ff ff"), hex("fd"))) {
            try {
                Wire.readSize(bad, 0)
                throw AssertionError("accepted ${bad.size} bytes")
            } catch (_: IOException) {}
        }
    }

    @Test
    fun filterClaimingMoreElementsThanItHoldsNeverMatches() {
        val blockHash = ByteArray(32) { it.toByte() }
        val script = ByteArray(22) { 9 }
        // 2^64 / 784931 rounded up: n * M wraps to a tiny range that every script maps into
        val n = java.math.BigInteger.ONE.shiftLeft(64).divide(java.math.BigInteger.valueOf(784931)).add(java.math.BigInteger.ONE).toLong()
        val varint = byteArrayOf(0xff.toByte()) + ByteArray(8) { i -> (n ushr (8 * i)).toByte() }
        assertFalse(Bip158.matches(varint + ByteArray(8), blockHash, listOf(script)))
        assertFalse(Bip158.matches(hex("ff ff"), blockHash, listOf(script)))
    }
}
