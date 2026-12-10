package com.pocketnode.rpc

/**
 * Says whether our own bitcoind is running.
 *
 * RPC goes to 127.0.0.1:8332 with the node's password in every request. Any
 * app on the phone can listen on that port while bitcoind is stopped, and
 * would be handed the password by the first request that came along. bitcoind
 * exits if it can't bind the port, so while its process is alive the port is
 * its own. Nothing is sent when it isn't.
 */
object BitcoindGuard {
    /** Set by BitcoindService. Until then nothing is known, so calls are allowed. */
    @Volatile
    var probe: (() -> Boolean)? = null

    @Volatile private var lastAlive = false
    @Volatile private var checkedAt = 0L

    fun alive(): Boolean {
        val p = probe ?: return true
        val now = System.currentTimeMillis()
        // A live answer is trusted for a moment; a dead one is always rechecked
        if (lastAlive && now - checkedAt < 2_000) return true
        lastAlive = try { p() } catch (_: Exception) { false }
        checkedAt = now
        return lastAlive
    }
}
