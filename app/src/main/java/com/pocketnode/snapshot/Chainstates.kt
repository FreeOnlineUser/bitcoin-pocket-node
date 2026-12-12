package com.pocketnode.snapshot

import org.json.JSONObject

/**
 * Reads bitcoind's `getchainstates` reply.
 *
 * After `loadtxoutset` a node has two chainstates. The one loaded from the
 * snapshot is the active chain, and `getblockchaininfo` describes it. The
 * other is the original chain, validating every block from genesis in the
 * background. Its height only shows up here.
 */
object Chainstates {

    /**
     * Height of the background chain while a snapshot chain is also present,
     * or -1 when there is no background validation to show (no snapshot, the
     * validation has finished, or the reply could not be read).
     */
    fun backgroundHeight(reply: JSONObject?): Long {
        val list = reply?.optJSONArray("chainstates") ?: return -1
        var background = -1L
        var snapshotSeen = false
        for (i in 0 until list.length()) {
            val cs = list.optJSONObject(i) ?: continue
            if (cs.has("snapshot_blockhash")) {
                snapshotSeen = true
            } else {
                background = cs.optLong("blocks", -1)
            }
        }
        return if (snapshotSeen) background else -1
    }
}
