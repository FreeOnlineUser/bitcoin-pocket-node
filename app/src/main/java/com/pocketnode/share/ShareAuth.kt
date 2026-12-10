package com.pocketnode.share

import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * The one-time code that ties a receiver to the phone it scanned.
 *
 * The sharing phone shows a fresh code in its QR (and as text for manual entry).
 * It signs the manifest with HMAC-SHA256 keyed by that code, and the manifest
 * lists a SHA-256 for every file. The receiver never sends the code, so someone
 * on the same network who answers in place of the sender cannot produce a
 * manifest the receiver will accept, and cannot swap a file in transit.
 *
 * The relay does the same in Python (pocket-node-relay, share_auth.py): keep the
 * two in step.
 */
object ShareAuth {
    const val MAC_HEADER = "X-Pocket-Mac"
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
    const val CODE_LENGTH = 16 // 80 bits

    private val random = SecureRandom()

    fun newCode(): String = buildString {
        repeat(CODE_LENGTH) { append(ALPHABET[random.nextInt(ALPHABET.length)]) }
    }

    /** Uppercase, drop spaces and dashes. Returns null if it can't be a code. */
    fun normalizeCode(input: String?): String? {
        if (input == null) return null
        val c = input.uppercase().filter { it.isLetterOrDigit() }
        if (c.length != CODE_LENGTH || c.any { it !in ALPHABET }) return null
        return c
    }

    /** ABCD-EFGH-JKLM-NPQR, easier to read off a screen. */
    fun displayCode(code: String): String = code.chunked(4).joinToString("-")

    fun mac(code: String, body: ByteArray): String {
        val m = Mac.getInstance("HmacSHA256")
        m.init(SecretKeySpec(code.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return m.doFinal(body).toHex()
    }

    fun verify(code: String, body: ByteArray, macHex: String?): Boolean {
        if (macHex == null) return false
        val expected = mac(code, body).toByteArray(Charsets.US_ASCII)
        return MessageDigest.isEqual(expected, macHex.trim().lowercase().toByteArray(Charsets.US_ASCII))
    }

    /**
     * Read a whole response, refusing one longer than [max]. The length a server
     * declares is not trusted, so the bytes are counted as they arrive.
     */
    fun readCapped(input: InputStream, max: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (out.size() + n > max) throw java.io.IOException("response larger than $max bytes")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    fun sha256(file: File): String = file.inputStream().use { sha256(it) }

    fun sha256(input: InputStream): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(1 shl 16)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
        }
        return md.digest().toHex()
    }

    /**
     * Pull host, port and code out of whatever the QR held: the relay's JSON
     * {"host","port","key"}, the phone's http://ip:8432/#k=CODE, or host:port.
     */
    data class Target(val host: String, val port: Int, val code: String?)

    private val HOST = Regex("^[A-Za-z0-9]([A-Za-z0-9.-]{0,253}[A-Za-z0-9])?$")

    /** True for a plain host name or IPv4 address: nothing that could change the URL it is put into. */
    fun validHost(host: String): Boolean = HOST.matches(host)

    private fun target(host: String, port: Int, code: String?): Target? =
        if (validHost(host) && port in 1..65535) Target(host, port, code) else null

    fun parseQr(data: String, defaultPort: Int): Target? {
        val s = data.trim()
        try {
            val json = org.json.JSONObject(s)
            val host = json.getString("host")
            return target(host, json.optInt("port", defaultPort), normalizeCode(json.optString("key", "")))
        } catch (_: Exception) {}
        if (s.startsWith("http://") || s.startsWith("https://")) {
            return try {
                val uri = java.net.URI(s)
                val host = uri.host ?: return null
                val code = uri.rawFragment
                    ?.split("&")
                    ?.firstOrNull { it.startsWith("k=") }
                    ?.removePrefix("k=")
                target(host, if (uri.port > 0) uri.port else defaultPort, normalizeCode(code))
            } catch (_: Exception) { null }
        }
        val parts = s.split(":")
        if (parts.size >= 2 && parts[0].isNotBlank()) {
            return target(parts[0], parts[1].toIntOrNull() ?: defaultPort, null)
        }
        return null
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
