package com.pocketnode.snapshot

import com.pocketnode.share.ShareClient

/**
 * Checks on the names inside an archive copied from the home node.
 *
 * The archive is unpacked into the bitcoin data directory, and the node that
 * made it is not trusted to name its own destinations: a member called
 * ../lightning/keys_seed or bitcoin.conf must not be written.
 */
object ArchivePaths {
    /** No real chain needs this many block files (about 5,500 in late 2026). */
    const val MAX_BLOCK_FILE = 50_000

    private val BLOCK_FILE = Regex("^blocks/blk(\\d{5,6})\\.dat$")

    /**
     * The path to write a member to, relative to the data directory, or null to
     * refuse it. Accepts chainstate/, blocks/, indexes/ and fee_estimates.dat,
     * narrowed to [onlyUnder] when given.
     */
    fun safeMember(name: String, onlyUnder: String? = null): String? {
        var p = name.replace("\\", "/")
        while (p.startsWith("./")) p = p.substring(2)
        p = p.trimEnd('/')
        // A directory member arrives without its trailing slash, so check it as one
        if (!ShareClient.isAllowedSharePath(p) && !ShareClient.isAllowedSharePath("$p/x")) return null
        if (onlyUnder != null && p != onlyUnder && !p.startsWith("$onlyUnder/")) return null
        return p
    }

    /** The number in blocks/blkNNNNN.dat, or null for other names and absurd numbers. */
    fun blockFileNumber(member: String): Int? {
        val n = BLOCK_FILE.find(member)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        return if (n in 0..MAX_BLOCK_FILE) n else null
    }
}
