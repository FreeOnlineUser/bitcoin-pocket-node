package com.pocketnode.lightning

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class WatchtowerQueueTest {
    private fun entry(seed: Int) = WatchtowerQueue.Entry(
        channelId = "chan$seed",
        breachTxid = ByteArray(32) { (it + seed).toByte() },
        sweepAddress = ByteArray(22) { seed.toByte() },
        revocationPubkey = ByteArray(33) { 2 },
        localDelayPubkey = ByteArray(33) { 3 },
        csvDelay = 144L + seed,
        toLocalSig = ByteArray(64) { 4 },
        toRemotePubkey = ByteArray(0),
        toRemoteSig = ByteArray(0),
    )

    @Test
    fun entriesSurviveARestartAndLeaveOnlyWhenRemoved() {
        val dir = Files.createTempDirectory("wtq").toFile()
        try {
            val q = WatchtowerQueue(dir)
            q.put(entry(1)); q.put(entry(2))

            // A new instance, as after the app restarts
            val again = WatchtowerQueue(dir)
            val all = again.all()
            assertEquals(2, all.size)
            val one = all.first { it.channelId == "chan1" }
            assertArrayEquals(entry(1).breachTxid, one.breachTxid)
            assertArrayEquals(entry(1).toLocalSig, one.toLocalSig)
            assertEquals(145L, one.csvDelay)
            assertEquals(0, one.toRemotePubkey.size)

            again.remove(one.id)
            assertEquals(1, WatchtowerQueue(dir).size())
            assertEquals("chan2", WatchtowerQueue(dir).all().single().channelId)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun sameBreachIsStoredOnceAndADamagedFileIsSkippedNotDeleted() {
        val dir = Files.createTempDirectory("wtq").toFile()
        try {
            val q = WatchtowerQueue(dir)
            q.put(entry(1)); q.put(entry(1))
            assertEquals(1, q.size())

            val bad = File(dir, "ff.wtq").apply { writeText("garbage") }
            assertEquals(1, q.all().size)
            assertTrue(bad.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun emptyQueueWithoutADirectory() {
        val q = WatchtowerQueue(File("/nonexistent/wtq"))
        assertEquals(0, q.size())
        assertTrue(q.all().isEmpty())
    }
}
