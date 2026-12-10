package com.pocketnode.share

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShareAuthTest {

    @Test
    fun macMatchesThePythonRelay() {
        // hmac.new(b'ABCDEFGHJKLMNPQR', b'{"files":[]}', hashlib.sha256).hexdigest()
        val mac = ShareAuth.mac("ABCDEFGHJKLMNPQR", """{"files":[]}""".toByteArray())
        assertEquals("2dc730756b4ca067301551174f1f634275aae50e2b276ddcbfc9481f15738831", mac)
        assertEquals(
            "62f5d588fd39c2bbb6b72efa9c5e95a317903f4b2906cb4599c109cf9c25e0f1",
            ShareAuth.sha256("pocket".byteInputStream())
        )
    }

    @Test
    fun verifyRejectsAnyChange() {
        val code = ShareAuth.newCode()
        val body = """{"files":[{"path":"chainstate/000001.ldb","sha256":"aa"}]}""".toByteArray()
        val mac = ShareAuth.mac(code, body)
        assertTrue(ShareAuth.verify(code, body, mac))
        assertTrue(ShareAuth.verify(code, body, mac.uppercase()))
        assertFalse(ShareAuth.verify(code, body, null))
        assertFalse(ShareAuth.verify(ShareAuth.newCode(), body, mac))
        val tampered = body.copyOf().also { it[10] = 'x'.code.toByte() }
        assertFalse(ShareAuth.verify(code, tampered, mac))
    }

    @Test
    fun codesAreReadableAndNormalize() {
        val code = ShareAuth.newCode()
        assertEquals(16, code.length)
        assertEquals(code, ShareAuth.normalizeCode(ShareAuth.displayCode(code).lowercase()))
        assertEquals("ABCDEFGHJKLMNPQR", ShareAuth.normalizeCode(" abcd efgh-jklm npqr "))
        assertNull(ShareAuth.normalizeCode("ABCD"))
        assertNull(ShareAuth.normalizeCode("ABCDEFGHJKLMNPQ1")) // 1 is not base32
    }

    @Test
    fun parsesEveryQrShape() {
        val phone = ShareAuth.parseQr("http://192.168.1.20:8432/#k=ABCDEFGHJKLMNPQR", 8432)!!
        assertEquals("192.168.1.20", phone.host)
        assertEquals(8432, phone.port)
        assertEquals("ABCDEFGHJKLMNPQR", phone.code)

        val relay = ShareAuth.parseQr("""{"host":"abc.onion","port":8432,"key":"abcd-efgh-jklm-npqr"}""", 8432)!!
        assertEquals("abc.onion", relay.host)
        assertEquals("ABCDEFGHJKLMNPQR", relay.code)

        val old = ShareAuth.parseQr("http://192.168.1.20:8432", 8432)!!
        assertNull(old.code)
        assertEquals("10.0.0.5", ShareAuth.parseQr("10.0.0.5:8432", 8432)!!.host)
    }

    @Test
    fun peerLimitsKeepOnlyRejectionMinimums() {
        val rejected = "02" + "a".repeat(64)
        val accepted = "03" + "b".repeat(64)
        val floor = "02" + "c".repeat(64)
        val shared = PeerLimitsShare.shareable(
            mapOf(
                rejected to 20_000L, "${rejected}_floor" to false,
                accepted to 50_000L, "${accepted}_floor" to false, "${accepted}_ceiling" to true,
                floor to 30_000L, "${floor}_floor" to true,
                "cache_v2_cleared" to true,
                "min_$rejected" to 1L,
            )
        )
        assertEquals(
            mapOf(rejected to 20_000L, "${rejected}_floor" to false, floor to 30_000L, "${floor}_floor" to true),
            shared
        )
    }

    @Test
    fun readCappedStopsAtTheLimit() {
        val small = ByteArray(1000) { 1 }
        org.junit.Assert.assertArrayEquals(small, ShareAuth.readCapped(small.inputStream(), 1000))
        try {
            ShareAuth.readCapped(ByteArray(1001).inputStream(), 1000)
            throw AssertionError("read past the limit")
        } catch (_: java.io.IOException) {}
    }

    @Test
    fun hostsThatWouldChangeTheUrlAreRefused() {
        for (ok in listOf("10.0.1.29", "umbrel.local", "abcdefghijklmnop234567abcdefghijklmnop234567abcdefghijkl.onion")) {
            org.junit.Assert.assertTrue(ok, ShareAuth.validHost(ok))
        }
        for (bad in listOf("", "10.0.1.29/x", "evil.example/#", "a@b", "a:1@b", "host name", "a?b", "-a", "a.", "[::1]")) {
            org.junit.Assert.assertFalse(bad, ShareAuth.validHost(bad))
        }
        org.junit.Assert.assertNull(ShareAuth.parseQr("{\"host\":\"evil.example/x?\",\"port\":8432}", 8432))
        org.junit.Assert.assertNull(ShareAuth.parseQr("10.0.1.29:99999", 8432)?.takeIf { it.port == 99999 })
    }

    @Test
    fun importedPeerLimitsOnlyFillGapsWithSaneValues() {
        val a = "02" + "a".repeat(64); val b = "03" + "b".repeat(64); val c = "02" + "c".repeat(64)
        val got = PeerLimitsShare.importable(
            mapOf(a to 400000L, "${a}_floor" to true, b to Long.MAX_VALUE, c to 20000L, "junk" to 5L, "${c}_ceiling" to true),
            known = setOf(c))
        org.junit.Assert.assertEquals(mapOf<String, Any>(a to 400000L, "${a}_floor" to true), got)
    }

    @Test
    fun importedPeerLimitsAreBoundedInNumber() {
        val many = (0 until 5000).associate { ("02" + "%064x".format(it)) to 20000L as Any? }
        org.junit.Assert.assertEquals(PeerLimitsShare.MAX_IMPORTED, PeerLimitsShare.importable(many, emptySet()).size)
    }
}
