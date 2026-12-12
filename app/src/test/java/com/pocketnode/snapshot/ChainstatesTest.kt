package com.pocketnode.snapshot

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class ChainstatesTest {

    @Test
    fun `background height comes from the chain without a snapshot hash`() {
        val reply = JSONObject(
            """
            {"headers": 979400, "chainstates": [
              {"blocks": 412345, "verificationprogress": 0.12, "validated": true},
              {"blocks": 979398, "verificationprogress": 0.99999,
               "snapshot_blockhash": "0000000000000000000108970acb9522ffd516eae17acddcb1bd16469194a821",
               "validated": false}
            ]}
            """
        )
        assertEquals(412345L, Chainstates.backgroundHeight(reply))
    }

    @Test
    fun `a node with one chainstate has no background validation`() {
        val reply = JSONObject(
            """{"headers": 979400, "chainstates": [{"blocks": 979400, "validated": true}]}"""
        )
        assertEquals(-1L, Chainstates.backgroundHeight(reply))
    }

    @Test
    fun `a snapshot chain on its own has no background validation`() {
        val reply = JSONObject(
            """
            {"headers": 979400, "chainstates": [
              {"blocks": 979400, "snapshot_blockhash": "00aa", "validated": true}
            ]}
            """
        )
        assertEquals(-1L, Chainstates.backgroundHeight(reply))
    }

    @Test
    fun `background chain that has not connected a block yet reads as unknown`() {
        val reply = JSONObject(
            """
            {"headers": 979400, "chainstates": [
              {},
              {"blocks": 910000, "snapshot_blockhash": "00aa", "validated": false}
            ]}
            """
        )
        assertEquals(-1L, Chainstates.backgroundHeight(reply))
    }

    @Test
    fun `missing or failed replies read as no background validation`() {
        assertEquals(-1L, Chainstates.backgroundHeight(null))
        assertEquals(-1L, Chainstates.backgroundHeight(JSONObject()))
        assertEquals(
            -1L,
            Chainstates.backgroundHeight(JSONObject().put("_rpc_error", true).put("code", -28))
        )
    }
}
