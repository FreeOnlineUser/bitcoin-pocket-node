package com.pocketnode.rpc

import android.content.Context
import java.io.File

/**
 * Says whether our own bitcoind is running.
 *
 * RPC goes to 127.0.0.1:8332 with the node's password in every request. Any
 * app on the phone can listen on that port while bitcoind is stopped, and
 * would be handed the password by the first request that came along. bitcoind
 * exits if it can't bind the port, so while its process is alive the port is
 * its own. Nothing is sent when it isn't, or before this has been set up.
 *
 * This narrows the opening to the instant between a check and a send. It does
 * not prove who is listening; that would need the server to authenticate.
 */
object BitcoindGuard {
    /** Null until [install] runs, and then nothing is allowed out. */
    @Volatile
    var probe: (() -> Boolean)? = null

    @Volatile private var lastAlive = false
    @Volatile private var checkedAt = 0L

    /** Look for a bitcoind of ours in /proc: same uid, started on our data directory. */
    fun install(context: Context) {
        if (probe != null) return
        val dataDir = File(context.filesDir, "bitcoin").absolutePath
        probe = {
            File("/proc").listFiles()?.any { dir ->
                dir.name.toIntOrNull() != null && try {
                    val cmd = File(dir, "cmdline").readText().replace('\u0000', ' ')
                    cmd.contains("libbitcoind") && cmd.contains("-datadir=$dataDir")
                } catch (_: Exception) { false }
            } ?: false
        }
    }

    fun alive(): Boolean {
        val p = probe ?: return false
        val now = System.currentTimeMillis()
        // Polling loops call this many times a second, so a live answer is reused briefly
        if (lastAlive && now - checkedAt < 300) return true
        lastAlive = try { p() } catch (_: Exception) { false }
        checkedAt = now
        return lastAlive
    }
}
