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

    /**
     * Why an archive must not be unpacked, or null when it is fine. Takes each
     * member as (name, isDirectory, isLink).
     */
    fun problemWith(members: Sequence<Triple<String, Boolean, Boolean>>): String? {
        val files = HashSet<String>()
        var count = 0
        for ((name, isDir, isLink) in members) {
            if (++count > MAX_MEMBERS) return "it holds too many files"
            val member = safeMember(name) ?: return "it holds an unexpected file (${name.take(60)})"
            if (isLink) return "it holds a link (${name.take(60)})"
            if (isDir) continue
            if (!files.add(member)) return "it lists a file twice (${name.take(60)})"
            if (member.startsWith("blocks/blk") && blockFileNumber(member) == null) {
                return "it holds a block file with an impossible number (${name.take(60)})"
            }
        }
        return incomplete(files)
    }

    /**
     * What a set of files is missing to be a node's databases, or null. Both
     * the chainstate and the block index are LevelDB folders, and LevelDB can't
     * open one without its CURRENT file and the MANIFEST that file names.
     * This catches an empty or token copy; it can't vouch for the contents.
     */
    fun incomplete(files: Set<String>): String? {
        for (db in listOf("chainstate", "blocks/index")) {
            if ("$db/CURRENT" !in files) return "it has no $db"
            if (files.none { it.startsWith("$db/MANIFEST-") }) return "its $db is incomplete"
        }
        return null
    }

    private const val MAX_MEMBERS = 100_000

    /** The number in blocks/blkNNNNN.dat, or null for other names and absurd numbers. */
    fun blockFileNumber(member: String): Int? {
        val n = BLOCK_FILE.find(member)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        return if (n in 0..MAX_BLOCK_FILE) n else null
    }
}
