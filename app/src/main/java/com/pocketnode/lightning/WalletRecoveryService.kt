package com.pocketnode.lightning

import android.content.Context
import android.util.Log
import com.pocketnode.rpc.BitcoinRpcClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Wallet recovery service using bitcoind's scantxoutset.
 *
 * After seed restore, LDK starts from the current chain tip and won't find
 * historical deposits. This service:
 * 1. Derives BIP84 descriptors from the seed
 * 2. Uses scantxoutset to find UTXOs in the live UTXO set (works on pruned nodes)
 * 3. Returns the minimum block height so LDK can set wallet_birthday_height
 * 4. Falls back to sweep if blocks are pruned
 */
class WalletRecoveryService(private val context: Context) {

    companion object {
        private const val TAG = "WalletRecovery"
        private const val STORAGE_DIR = "lightning"
        // Number of addresses to scan per keychain (receiving + change)
        private const val SCAN_RANGE = 100
    }

    data class FoundUtxo(
        val txid: String,
        val vout: Int,
        val amount: Long, // satoshis
        val height: Int,
        val scriptPubKey: String,
        val desc: String
    )

    data class RecoveryScanResult(
        val utxos: List<FoundUtxo>,
        val totalSats: Long,
        val minHeight: Int, // earliest block containing a UTXO
        val maxHeight: Int,
        val birthdayHeight: Int, // suggested birthday (minHeight - 10)
        val pruneHeight: Long, // bitcoind's prune height
        val canResync: Boolean // true if birthday > pruneHeight (blocks available)
    )

    /**
     * Scan the UTXO set for funds belonging to the given seed.
     * Uses bitcoind's scantxoutset which works on pruned nodes.
     *
     * @param seedBytes 32-byte seed (from keys_seed file)
     * @param rpc BitcoinRpcClient instance (sync version)
     * @return RecoveryScanResult with found UTXOs and recovery metadata
     */
    fun scanForFunds(seedBytes: ByteArray, rpc: BitcoinRpcClient): RecoveryScanResult? {
        try {
            // Derive BIP84 xpub descriptor from seed
            // Public keys only: the scan needs nothing that can spend
            val descriptors = Bip84Account.scanDescriptors(seedBytes)

            Log.i(TAG, "Scanning UTXO set with ${descriptors.size} descriptors, range 0-$SCAN_RANGE")

            // Build scantxoutset params
            val scanObjects = JSONArray()
            for (desc in descriptors) {
                val obj = JSONObject()
                obj.put("desc", desc)
                obj.put("range", SCAN_RANGE)
                scanObjects.put(obj)
            }

            val params = JSONArray()
            params.put("start")
            params.put(scanObjects)

            val result = rpc.callSync("scantxoutset", params, readTimeoutMs = 300_000)
            if (result == null || result.has("_rpc_error")) {
                val errMsg = result?.optString("message", "unknown") ?: "null response"
                Log.e(TAG, "scantxoutset failed: $errMsg")
                return null
            }

            val success = result.optBoolean("success", false)
            if (!success) {
                Log.e(TAG, "scantxoutset returned success=false")
                return null
            }

            val totalAmount = result.optDouble("total_amount", 0.0)
            val unspents = result.optJSONArray("unspents") ?: JSONArray()

            val utxos = mutableListOf<FoundUtxo>()
            for (i in 0 until unspents.length()) {
                val u = unspents.getJSONObject(i)
                utxos.add(FoundUtxo(
                    txid = u.getString("txid"),
                    vout = u.getInt("vout"),
                    amount = (u.getDouble("amount") * 100_000_000).toLong(),
                    height = u.getInt("height"),
                    scriptPubKey = u.getString("scriptPubKey"),
                    desc = u.optString("desc", "")
                ))
            }

            val totalSats = (totalAmount * 100_000_000).toLong()
            Log.i(TAG, "Found ${utxos.size} UTXOs totaling $totalSats sats")

            if (utxos.isEmpty()) {
                return RecoveryScanResult(
                    utxos = emptyList(),
                    totalSats = 0,
                    minHeight = 0,
                    maxHeight = 0,
                    birthdayHeight = 0,
                    pruneHeight = 0,
                    canResync = false
                )
            }

            val minHeight = utxos.minOf { it.height }
            val maxHeight = utxos.maxOf { it.height }
            val birthdayHeight = maxOf(minHeight - 10, 0)

            // Check prune height
            val chainInfo = rpc.getBlockchainInfoSync()
            val pruneHeight = chainInfo?.optLong("pruneheight", 0) ?: 0

            val canResync = birthdayHeight >= pruneHeight

            Log.i(TAG, "Recovery scan: minHeight=$minHeight, birthday=$birthdayHeight, " +
                    "pruneHeight=$pruneHeight, canResync=$canResync")

            return RecoveryScanResult(
                utxos = utxos,
                totalSats = totalSats,
                minHeight = minHeight,
                maxHeight = maxHeight,
                birthdayHeight = birthdayHeight,
                pruneHeight = pruneHeight,
                canResync = canResync
            )

        } catch (e: Exception) {
            Log.e(TAG, "Recovery scan failed: ${e.message}", e)
            return null
        }
    }

    /**
     * Read the seed bytes from the storage directory.
     */
    fun readSeed(): ByteArray? {
        val seedFile = File(context.filesDir, "$STORAGE_DIR/keys_seed")
        if (!seedFile.exists()) return null
        return try {
            seedFile.readBytes().also {
                require(it.size == 32) { "keys_seed must be 32 bytes, got ${it.size}" }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read seed: ${e.message}")
            null
        }
    }

    /**
     * Read seed from backup directory (after chain state reset).
     */
    fun readBackupSeed(): ByteArray? {
        val seedFile = File(context.filesDir, "${STORAGE_DIR}_backup/keys_seed")
        if (!seedFile.exists()) return null
        return try {
            seedFile.readBytes().also {
                require(it.size == 32) { "keys_seed must be 32 bytes, got ${it.size}" }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read backup seed: ${e.message}")
            null
        }
    }

    /**
     * Derive BIP84 descriptors from a BIP39 mnemonic for scantxoutset.
     * Uses standard PBKDF2 seed derivation, no LDK address index consumed.
     */
    fun descriptorsFromMnemonic(mnemonic: String): List<String> {
        // BIP39: PBKDF2(mnemonic, "mnemonic", 2048, SHA512) -> 64-byte seed
        val seed = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA512")
            .generateSecret(javax.crypto.spec.PBEKeySpec(
                mnemonic.toCharArray(), "mnemonic".toByteArray(), 2048, 512
            )).encoded
        return Bip84Account.scanDescriptors(seed)
    }

    /**
     * Base58Check encoding.
     */
    private fun base58CheckEncode(payload: ByteArray): String {
        val checksum = doubleSha256(payload)
        val data = payload + checksum.copyOfRange(0, 4)

        val alphabet = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"

        // Convert to base58
        var num = java.math.BigInteger(1, data)
        val base = java.math.BigInteger.valueOf(58)
        val sb = StringBuilder()
        while (num > java.math.BigInteger.ZERO) {
            val (quotient, remainder) = num.divideAndRemainder(base)
            sb.append(alphabet[remainder.toInt()])
            num = quotient
        }

        // Add leading '1' for each leading zero byte
        for (b in data) {
            if (b.toInt() == 0) sb.append('1') else break
        }

        return sb.reverse().toString()
    }

    private fun doubleSha256(data: ByteArray): ByteArray {
        val sha = MessageDigest.getInstance("SHA-256")
        return sha.digest(sha.digest(data))
    }
}
