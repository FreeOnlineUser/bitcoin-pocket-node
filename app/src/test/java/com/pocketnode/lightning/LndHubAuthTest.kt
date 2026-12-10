package com.pocketnode.lightning

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LndHubAuthTest {
    private val auth = LndHubAuth("pnabc", "secretpw", "access123", "refresh456")

    @Test
    fun loginNeedsThisInstallsPassword() {
        assertTrue(auth.loginOk("pnabc", "secretpw", ""))
        assertFalse(auth.loginOk("pnabc", "wrong", ""))
        assertFalse(auth.loginOk("pocketnode", "pocketnode", ""))
        assertFalse(auth.loginOk("", "", ""))
        assertFalse(auth.loginOk(null, null, null))
    }

    @Test
    fun refreshTokenWorksOnItsOwn() {
        assertTrue(auth.loginOk("", "", "refresh456"))
        assertFalse(auth.loginOk("pnabc", "secretpw", "wrong"))
        assertFalse(auth.loginOk("", "", "access123"))
    }

    @Test
    fun walletRoutesNeedTheAccessToken() {
        assertTrue(auth.bearerOk("Bearer access123"))
        assertTrue(auth.bearerOk("bearer access123"))
        assertFalse(auth.bearerOk(null))
        assertFalse(auth.bearerOk(""))
        assertFalse(auth.bearerOk("Bearer pocketnode_access"))
        assertFalse(auth.bearerOk("Bearer refresh456"))
        assertFalse(auth.bearerOk("access123"))
    }

    @Test
    fun browserRequestsAreRecognised() {
        assertTrue(LndHubAuth.fromBrowser(mapOf("origin" to "https://evil.example")))
        assertTrue(LndHubAuth.fromBrowser(mapOf("origin" to "null")))
        assertTrue(LndHubAuth.fromBrowser(mapOf("sec-fetch-site" to "cross-site")))
        assertFalse(LndHubAuth.fromBrowser(mapOf("authorization" to "Bearer x", "content-type" to "application/json")))
    }

    @Test
    fun generatedCredentialsAreUniqueAndLong() {
        val a = LndHubAuth.generate()
        val b = LndHubAuth.generate()
        assertNotEquals(a.password, b.password)
        assertNotEquals(a.accessToken, b.accessToken)
        assertTrue(a.password.length >= 40 && a.accessToken.length >= 64)
        assertTrue(a.url.startsWith("lndhub://${a.login}:${a.password}@http://127.0.0.1:"))
    }
}
