package com.pocketnode.share

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.coroutineContext

/**
 * HTTP client for downloading chainstate from a nearby ShareServer.
 * Used in the setup flow as an alternative to SSH-based chainstate copy.
 */
class ShareClient(private val context: Context) {

    companion object {
        private const val TAG = "ShareClient"

        /**
         * Paths the receiver accepts from a manifest. The manifest comes from the
         * sender, so it is checked here too: without this a hostile sender could
         * write bitcoin.conf or ../lightning/mnemonic on the receiving phone.
         */
        internal fun isAllowedSharePath(path: String): Boolean {
            val p = path.replace("\\", "/")
            if (p.isEmpty() || p.startsWith("/") || p.contains('\u0000')) return false
            if (p.split("/").any { it.isEmpty() || it == "." || it == ".." }) return false
            if (p == "fee_estimates.dat") return true
            return listOf("chainstate/", "blocks/", "indexes/").any { p.startsWith(it) }
        }

        private val SHA256_HEX = Regex("^[0-9a-f]{64}$")

        /** How long the sender may take to hash its files before the manifest arrives. */
        private const val MANIFEST_READ_TIMEOUT_MS = 31 * 60_000

        /** A full node's file list is about 300 KB. */
        private const val MAX_SIGNED_BODY = 8 * 1024 * 1024
        private const val MAX_INFO_BODY = 64 * 1024
        /** No single chainstate, block or filter file is near this size. */
        private const val MAX_FILE_BYTES = 1L shl 30
        private const val MAX_TOTAL_BYTES = 80L shl 30
        private const val MAX_FILES = 20_000

        /**
         * Read a response body signed with the share code. Returns null and says why
         * through [onError] if the signature is missing or wrong.
         */
        internal fun readSigned(conn: HttpURLConnection, code: String, onError: (String) -> Unit): ByteArray? {
            val body = try {
                conn.inputStream.use { ShareAuth.readCapped(it, MAX_SIGNED_BODY) }
            } catch (e: java.io.IOException) {
                onError("Error: the sender's reply was too large")
                return null
            }
            val mac = conn.getHeaderField(ShareAuth.MAC_HEADER)
            if (mac == null) {
                onError("Error: the other phone runs an older Pocket Node. Update it to share safely.")
                return null
            }
            if (!ShareAuth.verify(code, body, mac)) {
                onError("Error: the code doesn't match. Scan the QR on the phone you want to copy from.")
                return null
            }
            return body
        }
    }

    data class ShareInfo(
        val version: String,
        val chainHeight: Int,
        val hasFilters: Boolean,
        val activeTransfers: Int,
        val maxConcurrent: Int
    )

    data class DownloadState(
        val phase: String = "Connecting...",
        val currentFile: String = "",
        val fileProgress: Int = 0,       // 0-100 for current file
        val totalProgress: Int = 0,      // 0-100 overall
        val bytesDownloaded: Long = 0,
        val totalBytes: Long = 0,
        val filesCompleted: Int = 0,
        val totalFiles: Int = 0
    )

    private val _state = MutableStateFlow(DownloadState())
    val stateFlow: StateFlow<DownloadState> = _state

    /**
     * Fetch server info. Returns null on error.
     */
    suspend fun getInfo(host: String, port: Int = ShareServer.PORT): ShareInfo? = withContext(Dispatchers.IO) {
        // The host goes straight into a URL, so it must be nothing but a host
        if (!ShareAuth.validHost(host)) return@withContext null
        try {
            val conn = com.pocketnode.tor.TorAwareHttp.openRouted("http://$host:$port/info")
            conn.connectTimeout = 5_000
            conn.readTimeout = if (host.endsWith(".onion")) 30_000 else 5_000
            if (conn.responseCode != 200) return@withContext null

            val json = JSONObject(String(conn.inputStream.use { ShareAuth.readCapped(it, MAX_INFO_BODY) }, Charsets.UTF_8))
            ShareInfo(
                version = json.getString("version"),
                chainHeight = json.getInt("chainHeight"),
                hasFilters = json.getBoolean("hasFilters"),
                activeTransfers = json.getInt("activeTransfers"),
                maxConcurrent = json.getInt("maxConcurrent")
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed to get info from $host: ${e.message}")
            null
        }
    }

    /**
     * Fetch and merge peer channel minimums from the share server.
     * Merges with local data (keeps the larger value if both exist).
     */
    suspend fun fetchPeerLimits(host: String, port: Int = ShareServer.PORT, code: String): Int = withContext(Dispatchers.IO) {
        if (!ShareAuth.validHost(host)) return@withContext 0
        try {
            val conn = com.pocketnode.tor.TorAwareHttp.openRouted("http://$host:$port/peer-limits")
            conn.connectTimeout = 5_000
            conn.readTimeout = if (host.endsWith(".onion")) 30_000 else 5_000
            if (conn.responseCode != 200) return@withContext 0

            val body = readSigned(conn, code) { Log.w(TAG, "Ignoring peer limits from $host: $it") }
                ?: return@withContext 0
            val raw = JSONObject(String(body, Charsets.UTF_8))
            val json = JSONObject(PeerLimitsShare.shareable(raw.keys().asSequence().associateWith { raw.get(it) }))
            val prefs = context.getSharedPreferences("peer_channel_limits", Context.MODE_PRIVATE)
            val editor = prefs.edit()
            var merged = 0
            // A sender's limits are hints from someone else. They only fill gaps:
            // they never replace what this phone learned itself, a single value can't
            // be absurd, and one share can't add an unbounded number of entries.
            val accepted = PeerLimitsShare.importable(
                json.keys().asSequence().associateWith { json.get(it) }, prefs.all.keys)
            for ((key, value) in accepted) {
                when (value) {
                    is Long -> editor.putLong(key, value)
                    is Boolean -> editor.putBoolean(key, value)
                }
                merged++
            }
            editor.apply()
            Log.i(TAG, "Merged $merged peer limits from $host")
            merged
        } catch (e: Exception) {
            Log.w(TAG, "Failed to fetch peer limits from $host: ${e.message}")
            0
        }
    }

    /**
     * Download all chainstate files from the share server.
     * Stops bitcoind is assumed to already be stopped (fresh install).
     */
    suspend fun downloadChainstate(
        host: String,
        port: Int = ShareServer.PORT,
        code: String,
        includeFilters: Boolean = true
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            if (!ShareAuth.validHost(host)) {
                _state.value = DownloadState(phase = "Error: that address is not valid")
                return@withContext false
            }
            _state.value = DownloadState(phase = "Waiting for the other phone to check its files...")

            // Get manifest (the sender hashes every file first, which can take a few minutes)
            val manifestConn = com.pocketnode.tor.TorAwareHttp.openRouted("http://$host:$port/manifest")
            manifestConn.connectTimeout = 10_000
            manifestConn.readTimeout = MANIFEST_READ_TIMEOUT_MS
            if (manifestConn.responseCode != 200) {
                val error = try {
                    String((manifestConn.errorStream ?: manifestConn.inputStream)
                        .use { ShareAuth.readCapped(it, 2048) }, Charsets.UTF_8).take(200)
                } catch (_: Exception) { "the sender is not ready" }
                _state.value = _state.value.copy(phase = "Error: $error")
                return@withContext false
            }

            val manifestBody = readSigned(manifestConn, code) { _state.value = DownloadState(phase = it) }
                ?: return@withContext false
            val manifest = JSONObject(String(manifestBody, Charsets.UTF_8))
            val files = manifest.getJSONArray("files")
            val totalSize = manifest.getLong("totalSize")

            // Filter out block filters if not wanted
            data class FileEntry(val path: String, val size: Long, val lastModified: Long, val sha256: String)
            val downloadList = mutableListOf<FileEntry>()
            if (files.length() > MAX_FILES) {
                _state.value = DownloadState(phase = "Error: the sender's file list is too long")
                return@withContext false
            }
            for (i in 0 until files.length()) {
                val file = files.getJSONObject(i)
                val path = file.getString("path")
                val size = file.getLong("size")
                val modified = file.optLong("lastModified", 0)
                val sha256 = file.optString("sha256", "").lowercase()
                if (!includeFilters && path.startsWith("indexes/")) continue
                if (!isAllowedSharePath(path)) {
                    Log.e(TAG, "Refusing manifest entry outside the allowed directories: $path")
                    _state.value = DownloadState(phase = "Error: the sender offered an unexpected file")
                    return@withContext false
                }
                if (!SHA256_HEX.matches(sha256)) {
                    Log.e(TAG, "Manifest entry without a hash: $path")
                    _state.value = DownloadState(phase = "Error: the sender's file list is incomplete")
                    return@withContext false
                }
                if (size < 0 || size > MAX_FILE_BYTES) {
                    Log.e(TAG, "Manifest entry with an impossible size: $path ($size)")
                    _state.value = DownloadState(phase = "Error: the sender's file list is not valid")
                    return@withContext false
                }
                downloadList.add(FileEntry(path, size, modified, sha256))
            }

            val filteredTotal = downloadList.sumOf { it.size }
            // Checked before anything local is deleted: an empty or oversized list
            // would otherwise wipe the chainstate and leave nothing in its place
            val listed = downloadList.map { it.path }
            val names = listed.toSet()
            val missing = com.pocketnode.snapshot.ArchivePaths.incomplete(names)
            if (names.size != listed.size || missing != null || filteredTotal > MAX_TOTAL_BYTES ||
                downloadList.any { it.path.endsWith("/CURRENT") && it.size == 0L }) {
                Log.e(TAG, "Refusing file list: ${missing ?: "duplicate, empty or oversized entries"}")
                _state.value = DownloadState(phase = "Error: the sender's file list is not valid")
                return@withContext false
            }
            var bytesDownloaded = 0L

            // Announce session to sender for progress tracking
            try {
                val sessionConn = com.pocketnode.tor.TorAwareHttp.openRouted("http://$host:$port/start-session")
                sessionConn.requestMethod = "POST"
                sessionConn.doOutput = true
                sessionConn.setRequestProperty("Content-Type", "application/json")
                sessionConn.connectTimeout = 5_000
                sessionConn.readTimeout = 5_000
                sessionConn.outputStream.use { it.write("""{"totalFiles":${downloadList.size}}""".toByteArray()) }
                sessionConn.responseCode // trigger the request
                sessionConn.disconnect()
                Log.i(TAG, "Announced session: ${downloadList.size} files")
            } catch (e: Exception) {
                Log.w(TAG, "Could not announce session: ${e.message}")
                // Non-fatal, sender just won't show progress
            }

            _state.value = DownloadState(
                phase = "Downloading ${downloadList.size} files...",
                totalFiles = downloadList.size,
                totalBytes = filteredTotal
            )

            val bitcoinDir = File(context.filesDir, "bitcoin")

            // Always clean consistency-critical dirs before download
            // Chainstate + block index must come as a matched set
            for (criticalDir in listOf("chainstate", "blocks/index")) {
                val dir = File(bitcoinDir, criticalDir)
                if (dir.exists()) {
                    dir.deleteRecursively()
                    Log.i(TAG, "Cleaned $criticalDir (consistency-critical)")
                }
            }

            for ((index, entry) in downloadList.withIndex()) {
                if (!coroutineContext.isActive) return@withContext false

                val path = entry.path
                val size = entry.size
                val targetFile = File(bitcoinDir, path)
                // Second check on the resolved file: it must stay inside bitcoinDir
                if (!targetFile.canonicalPath.startsWith(bitcoinDir.canonicalPath + File.separator)) {
                    Log.e(TAG, "Refusing path that resolves outside bitcoinDir: $path")
                    return@withContext false
                }
                targetFile.parentFile?.mkdirs()

                // Resume support: skip a file we already hold with the right hash
                // Always re-download chainstate (small, must be consistent with blocks)
                val isChainstate = path.startsWith("chainstate/")
                if (!isChainstate && targetFile.exists() && targetFile.length() == size &&
                    ShareAuth.sha256(targetFile) == entry.sha256) {
                    bytesDownloaded += size
                    _state.value = _state.value.copy(
                        filesCompleted = index + 1,
                        bytesDownloaded = bytesDownloaded
                    )
                    continue
                }

                _state.value = _state.value.copy(
                    currentFile = path,
                    fileProgress = 0,
                    filesCompleted = index
                )

                // Download file
                val fileConn = com.pocketnode.tor.TorAwareHttp.openRouted("http://$host:$port/file/$path")
                fileConn.connectTimeout = 10_000
                fileConn.readTimeout = if (host.endsWith(".onion")) 120_000 else 60_000

                if (fileConn.responseCode != 200) {
                    Log.e(TAG, "Failed to download $path: HTTP ${fileConn.responseCode}")
                    _state.value = _state.value.copy(phase = "Error downloading $path")
                    return@withContext false
                }

                val digest = java.security.MessageDigest.getInstance("SHA-256")
                try {
                    fileConn.inputStream.use { input ->
                        java.security.DigestOutputStream(targetFile.outputStream(), digest).use { output ->
                            val buffer = ByteArray(65536)
                            var fileDownloaded = 0L
                            var read: Int
                            while (input.read(buffer).also { read = it } != -1) {
                                if (!coroutineContext.isActive) {
                                    targetFile.delete()
                                    return@withContext false
                                }
                                // The signed list fixes the size; more than that is not the file
                                if (fileDownloaded + read > size) throw java.io.IOException("$path is longer than the sender listed")
                                output.write(buffer, 0, read)
                                fileDownloaded += read
                                bytesDownloaded += read

                                // Update progress
                                val filePercent = if (size > 0) ((fileDownloaded * 100) / size).toInt() else 100
                                val totalPercent = if (filteredTotal > 0) ((bytesDownloaded * 100) / filteredTotal).toInt() else 0
                                _state.value = _state.value.copy(
                                    fileProgress = filePercent,
                                    totalProgress = totalPercent,
                                    bytesDownloaded = bytesDownloaded
                                )
                            }
                        }
                    }
                } catch (e: Exception) {
                    // Delete partial file so resume doesn't skip a corrupt file
                    try { targetFile.delete() } catch (_: Exception) {}
                    throw e
                }

                val got = digest.digest().joinToString("") { "%02x".format(it) }
                if (got != entry.sha256) {
                    targetFile.delete()
                    Log.e(TAG, "Hash mismatch on $path: expected ${entry.sha256}, got $got")
                    _state.value = _state.value.copy(phase = "Error: $path arrived damaged or altered. Try again.")
                    return@withContext false
                }
            }

            _state.value = _state.value.copy(
                phase = "Download complete",
                totalProgress = 100,
                filesCompleted = downloadList.size
            )

            Log.i(TAG, "Chainstate download complete: ${downloadList.size} files, $bytesDownloaded bytes")

            // Notify sender that download is complete
            try {
                val completeConn = com.pocketnode.tor.TorAwareHttp.openRouted("http://$host:$port/complete")
                completeConn.requestMethod = "POST"
                completeConn.doOutput = true
                completeConn.connectTimeout = 5_000
                completeConn.outputStream.use { it.write("{}".toByteArray()) }
                completeConn.responseCode
                completeConn.disconnect()
            } catch (_: Exception) {}

            true
        } catch (e: Exception) {
            Log.e(TAG, "Download failed: ${e.message}", e)
            _state.value = _state.value.copy(phase = "Error: ${e.message}")
            false
        }
    }
}
