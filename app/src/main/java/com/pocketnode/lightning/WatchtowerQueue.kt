package com.pocketnode.lightning

import java.io.File

/**
 * Justice data waiting to reach the watchtower.
 *
 * LDK hands each revoked state over once. If the tower can't be reached at that
 * moment the data must not be lost, or that state is never protected. Each
 * entry is written here before any network attempt and removed only when the
 * tower has accepted it.
 */
class WatchtowerQueue(private val dir: File) {

    class Entry(
        val channelId: String,
        val breachTxid: ByteArray,
        val sweepAddress: ByteArray,
        val revocationPubkey: ByteArray,
        val localDelayPubkey: ByteArray,
        val csvDelay: Long,
        val toLocalSig: ByteArray,
        val toRemotePubkey: ByteArray,
        val toRemoteSig: ByteArray,
    ) {
        val id: String get() = hex(breachTxid)
    }

    /** Save an entry. Written to a temp file first so a crash can't leave half of one. */
    fun put(e: Entry) {
        dir.mkdirs()
        val text = listOf(
            "channel=${e.channelId}",
            "breach=${hex(e.breachTxid)}",
            "sweep=${hex(e.sweepAddress)}",
            "revocation=${hex(e.revocationPubkey)}",
            "delay=${hex(e.localDelayPubkey)}",
            "csv=${e.csvDelay}",
            "localsig=${hex(e.toLocalSig)}",
            "remotepub=${hex(e.toRemotePubkey)}",
            "remotesig=${hex(e.toRemoteSig)}",
        ).joinToString("\n")
        val tmp = File(dir, "${e.id}.tmp")
        // Forced to disk before the rename, and the folder after it: a power cut
        // must not leave an entry that only existed in memory
        java.io.FileOutputStream(tmp).use { out ->
            out.write(text.toByteArray())
            out.fd.sync()
        }
        if (!tmp.renameTo(File(dir, "${e.id}.wtq"))) {
            tmp.delete()
            throw java.io.IOException("could not save watchtower entry ${e.id}")
        }
        try {
            java.nio.channels.FileChannel.open(dir.toPath(), java.nio.file.StandardOpenOption.READ).use { it.force(true) }
        } catch (_: Exception) {
            // Not every filesystem lets a folder be synced; the file itself already is
        }
    }

    /** Everything waiting, oldest first. A file that doesn't parse is left alone and skipped. */
    fun all(): List<Entry> {
        val files = dir.listFiles { f -> f.name.endsWith(".wtq") } ?: return emptyList()
        return files.sortedBy { it.lastModified() }.mapNotNull { read(it) }
    }

    fun remove(id: String) {
        File(dir, "$id.wtq").delete()
    }

    fun size(): Int = dir.listFiles { f -> f.name.endsWith(".wtq") }?.size ?: 0

    private fun read(file: File): Entry? = try {
        val m = file.readLines().mapNotNull { line ->
            val i = line.indexOf('=')
            if (i > 0) line.substring(0, i) to line.substring(i + 1) else null
        }.toMap()
        Entry(
            channelId = m.getValue("channel"),
            breachTxid = unhex(m.getValue("breach")),
            sweepAddress = unhex(m.getValue("sweep")),
            revocationPubkey = unhex(m.getValue("revocation")),
            localDelayPubkey = unhex(m.getValue("delay")),
            csvDelay = m.getValue("csv").toLong(),
            toLocalSig = unhex(m.getValue("localsig")),
            toRemotePubkey = unhex(m.getValue("remotepub")),
            toRemoteSig = unhex(m.getValue("remotesig")),
        )
    } catch (_: Exception) {
        null
    }

    companion object {
        private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
        private fun unhex(s: String): ByteArray {
            require(s.length % 2 == 0)
            return ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        }
    }
}
