package com.pocketnode.snapshot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ArchivePathsTest {
    @Test
    fun acceptsWhatTheNodeArchiveReallyHolds() {
        assertEquals("chainstate/000123.ldb", ArchivePaths.safeMember("chainstate/000123.ldb"))
        assertEquals("chainstate", ArchivePaths.safeMember("chainstate/"))
        assertEquals("blocks/index/CURRENT", ArchivePaths.safeMember("./blocks/index/CURRENT"))
        assertEquals("blocks/xor.dat", ArchivePaths.safeMember("blocks/xor.dat"))
        assertEquals("fee_estimates.dat", ArchivePaths.safeMember("fee_estimates.dat"))
    }

    @Test
    fun refusesNamesThatLeaveTheDataDirectoryOrTouchConfig() {
        assertNull(ArchivePaths.safeMember("../ssh_known_hosts"))
        assertNull(ArchivePaths.safeMember("../../shared_prefs/watchtower_prefs.xml"))
        assertNull(ArchivePaths.safeMember("chainstate/../../lightning/keys_seed"))
        assertNull(ArchivePaths.safeMember("/data/data/com.pocketnode/files/lightning/keys_seed"))
        assertNull(ArchivePaths.safeMember("bitcoin.conf"))
        assertNull(ArchivePaths.safeMember("./bitcoin.conf"))
        assertNull(ArchivePaths.safeMember("chainstate\\..\\..\\x"))
        assertNull(ArchivePaths.safeMember(""))
    }

    @Test
    fun filterArchiveMayOnlyHoldFilters() {
        val dir = "indexes/blockfilter/basic"
        assertEquals("$dir/fltr00001.dat", ArchivePaths.safeMember("$dir/fltr00001.dat", dir))
        assertEquals(dir, ArchivePaths.safeMember("$dir/", dir))
        assertNull(ArchivePaths.safeMember("chainstate/CURRENT", dir))
        assertNull(ArchivePaths.safeMember("indexes/blockfilter/basicx/a", dir))
        assertNull(ArchivePaths.safeMember("indexes/txindex/a", dir))
    }

    @Test
    fun blockFileNumberIsAnchoredAndCapped() {
        assertEquals(5432, ArchivePaths.blockFileNumber("blocks/blk05432.dat"))
        assertNull(ArchivePaths.blockFileNumber("blocks/blk2147483647.dat"))
        assertNull(ArchivePaths.blockFileNumber("blocks/blk999999.dat"))
        assertNull(ArchivePaths.blockFileNumber("chainstate/blk00001.dat"))
        assertNull(ArchivePaths.blockFileNumber("blocks/xblk00001.dat.bak"))
        assertNull(ArchivePaths.blockFileNumber("blocks/rev00001.dat"))
    }

    private fun m(name: String, dir: Boolean = false, link: Boolean = false) = Triple(name, dir, link)

    @Test
    fun aGoodArchivePassesTheCheck() {
        assertNull(ArchivePaths.problemWith(sequenceOf(
            m("chainstate/", dir = true), m("chainstate/CURRENT"), m("blocks/index/000003.ldb"),
            m("blocks/blk05432.dat"), m("blocks/rev05432.dat"), m("blocks/xor.dat"), m("fee_estimates.dat"))))
    }

    @Test
    fun badArchivesAreNamedBeforeAnythingIsUnpacked() {
        val good = listOf(m("chainstate/CURRENT"), m("blocks/index/000003.ldb"))
        org.junit.Assert.assertNotNull(ArchivePaths.problemWith((good + m("../lightning/keys_seed")).asSequence()))
        org.junit.Assert.assertNotNull(ArchivePaths.problemWith((good + m("bitcoin.conf")).asSequence()))
        org.junit.Assert.assertNotNull(ArchivePaths.problemWith((good + m("chainstate/x", link = true)).asSequence()))
        org.junit.Assert.assertNotNull(ArchivePaths.problemWith((good + m("blocks/blk2147483647.dat")).asSequence()))
        org.junit.Assert.assertNotNull(ArchivePaths.problemWith(sequenceOf(m("blocks/index/000003.ldb"))))
        org.junit.Assert.assertNotNull(ArchivePaths.problemWith(sequenceOf(m("chainstate/CURRENT"))))
        org.junit.Assert.assertNotNull(ArchivePaths.problemWith(emptySequence()))
    }
}
