package com.pocketnode.lightning

import android.content.Context
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Credentials for the local LNDHub server.
 *
 * The server listens on 127.0.0.1, which every app on the phone can reach, and
 * a web page in the phone's browser can post to it as well. So each install
 * gets its own random login, password and tokens, and every wallet route needs
 * the access token.
 */
class LndHubAuth(
    val login: String,
    val password: String,
    val accessToken: String,
    val refreshToken: String,
) {
    /** True when /auth was given this install's login and password, or its refresh token. */
    fun loginOk(login: String?, password: String?, refresh: String?): Boolean {
        if (!refresh.isNullOrEmpty()) return same(refresh, refreshToken)
        if (login.isNullOrEmpty() || password.isNullOrEmpty()) return false
        // Evaluate both so timing doesn't say which one was wrong
        val l = same(login, this.login)
        val p = same(password, this.password)
        return l && p
    }

    /** True when the Authorization header carries this install's access token. */
    fun bearerOk(authorization: String?): Boolean {
        val value = authorization?.trim() ?: return false
        if (!value.startsWith("Bearer ", ignoreCase = true)) return false
        return same(value.substring(7).trim(), accessToken)
    }

    val url: String get() = "lndhub://$login:$password@http://127.0.0.1:${LndHubServer.PORT}"

    companion object {
        /** Bodies are small JSON objects; an invoice is under 2 KB. */
        const val MAX_BODY = 16 * 1024
        const val MAX_HEADER_LINE = 8 * 1024
        const val MAX_HEADERS = 64

        /** A browser page names itself in Origin; wallet apps don't send one. */
        fun fromBrowser(headers: Map<String, String>): Boolean =
            headers.containsKey("origin") || headers.containsKey("sec-fetch-site")

        private fun same(a: String, b: String): Boolean =
            MessageDigest.isEqual(a.toByteArray(), b.toByteArray())

        private fun token(bytes: Int): String {
            val raw = ByteArray(bytes).also { SecureRandom().nextBytes(it) }
            return raw.joinToString("") { "%02x".format(it) }
        }

        fun generate() = LndHubAuth("pn" + token(6), token(20), token(32), token(32))

        fun load(context: Context): LndHubAuth {
            val prefs = context.getSharedPreferences("lndhub_auth", Context.MODE_PRIVATE)
            val login = prefs.getString("login", null)
            val password = prefs.getString("password", null)
            val access = prefs.getString("access", null)
            val refresh = prefs.getString("refresh", null)
            if (login != null && password != null && access != null && refresh != null) {
                return LndHubAuth(login, password, access, refresh)
            }
            val fresh = generate()
            prefs.edit()
                .putString("login", fresh.login)
                .putString("password", fresh.password)
                .putString("access", fresh.accessToken)
                .putString("refresh", fresh.refreshToken)
                .apply()
            return fresh
        }
    }
}
