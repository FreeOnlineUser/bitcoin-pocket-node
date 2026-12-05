package com.pocketnode.share

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShareClientPathTest {

    @Test
    fun acceptsChainstateFiles() {
        for (p in listOf(
            "chainstate/000123.ldb",
            "chainstate/MANIFEST-000004",
            "blocks/blk04321.dat",
            "blocks/index/000045.ldb",
            "indexes/blockfilter/basic/fltr00012.dat",
            "fee_estimates.dat",
        )) assertTrue(p, ShareClient.isAllowedSharePath(p))
    }

    @Test
    fun refusesEverythingElse() {
        for (p in listOf(
            "../lightning/mnemonic",
            "chainstate/../../lightning/mnemonic",
            "blocks/./blk00000.dat",
            "blocks//blk00000.dat",
            "bitcoin.conf",
            "settings.json",
            "/data/data/com.pocketnode/files/lightning/mnemonic",
            "..\\lightning\\mnemonic",
            "chainstate\\..\\..\\bitcoin.conf",
            "chainstate/x\u0000",
            "chainstatex/000123.ldb",
            "",
        )) assertFalse(p, ShareClient.isAllowedSharePath(p))
    }
}
