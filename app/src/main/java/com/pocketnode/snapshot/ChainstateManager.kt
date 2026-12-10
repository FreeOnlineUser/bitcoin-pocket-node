package com.pocketnode.snapshot

import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import java.io.File
import com.jcraft.jsch.Session
import com.pocketnode.rpc.BitcoinRpcClient
import com.pocketnode.service.BitcoindService
import com.pocketnode.ssh.SshUtils
import com.pocketnode.util.ConfigGenerator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
/**
 * Manages the "Fast sync from my node" flow via direct chainstate copy.
 *
 * Proven process (2026-02-16):
 * 1. Stop remote node briefly (for consistent LevelDB state)
 * 2. Archive: chainstate/ + blocks/index/ + blocks/xor.dat + tip blk/rev files
 * 3. Restart remote node
 * 4. Download archive via SFTP
 * 5. Deploy on phone: extract, create stub blk/rev files, set checklevel=0
 * 6. Start node — loads chainstate at tip, verifies last 6 blocks, syncs forward
 *
 * No AssumeUTXO. No background validation. No waiting.
 * Node starts at chain tip instantly with a fully-validated UTXO set.
 *
 * Also supports AssumeUTXO (loadtxoutset) for internet-downloaded snapshots.
 */
class ChainstateManager private constructor(private val context: Context) {

    companion object {
        private const val TAG = "ChainstateManager"
        private const val SFTP_USERNAME = "pocketnode"
        private const val ARCHIVE_NAME = "node-sync.tar"
        // AssumeUTXO height must match chainparams; Core 30 and later include 910000.
        private const val SNAPSHOT_HEIGHT = 910000
        // Expected block hash at height 910000 (from Bitcoin Core 30 chainparams)
        const val EXPECTED_BLOCK_HASH = "0000000000000000000108970acb9522ffd516eae17acddcb1bd16469194a821"

        @Volatile
        private var instance: ChainstateManager? = null

        fun getInstance(context: Context): ChainstateManager {
            return instance ?: synchronized(this) {
                instance ?: ChainstateManager(context.applicationContext).also { instance = it }
            }
        }

        /**
         * Read the block hash from a UTXO snapshot file header.
         * Format: "utxo" (4) + 0xff (1) + version u16 LE (2) + network magic (4) + block hash (32 bytes LE)
         * Returns hex string of block hash, or null on error.
         */
        fun readSnapshotBlockHash(file: File): String? {
            return try {
                val header = ByteArray(43)
                file.inputStream().use { it.read(header) }
                val hashBytes = header.sliceArray(11 until 43)
                hashBytes.reverse()
                hashBytes.joinToString("") { "%02x".format(it) }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to read snapshot header: ${e.message}")
                null
            }
        }
    }

    enum class Step {
        NOT_STARTED,
        STOPPING_REMOTE,
        ARCHIVING,
        DOWNLOADING,
        DEPLOYING,
        STARTING_NODE,
        COMPLETE,
        ERROR
    }

    data class ChainstateState(
        val step: Step = Step.NOT_STARTED,
        val progress: String = "",
        val downloadProgress: Float = 0f,
        val downloadedBytes: Long = 0,
        val totalBytes: Long = 0,
        val error: String? = null
    )

    private val _state = MutableStateFlow(ChainstateState())
    val state: StateFlow<ChainstateState> = _state.asStateFlow()

    /**
     * Execute the full direct chainstate copy flow.
     *
     * Stops remote node → archives chainstate + blocks/index + xor.dat + tip blocks →
     * restarts remote → downloads via SFTP → deploys on phone → starts local node.
     */
    suspend fun copyChainstate(
        sshHost: String,
        sshPort: Int,
        sshUser: String,
        sshPassword: String,
        sftpUser: String,
        sftpPassword: String
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            val dataDir = context.filesDir.resolve("bitcoin")
            dataDir.mkdirs()
            val chainstateDir = dataDir.resolve("chainstate")
            val blocksDir = dataDir.resolve("blocks")
            val archiveFile = dataDir.resolve(ARCHIVE_NAME)

            // --- Early check: valid chainstate already exists? ---
            val chainstateSnapshotDir = dataDir.resolve("chainstate_snapshot")
            val hasAssumeUtxoBaggage = chainstateSnapshotDir.exists() &&
                    (chainstateSnapshotDir.listFiles()?.size ?: 0) > 2
            if (!hasAssumeUtxoBaggage && chainstateDir.exists() &&
                (chainstateDir.listFiles()?.size ?: 0) > 2) {
                _state.value = _state.value.copy(step = Step.STOPPING_REMOTE,
                    progress = "Checking existing chainstate...")

                ConfigGenerator.ensureConfig(context)
                if (!BitcoindService.isRunningFlow.value) {
                    startBitcoindService()
                }

                val quickCreds = ConfigGenerator.readCredentials(context)
                if (quickCreds != null) {
                    val quickRpc = BitcoinRpcClient(quickCreds.first, quickCreds.second)
                    for (attempt in 0 until 30) {
                        _state.value = _state.value.copy(
                            progress = "Verifying chainstate... (${30 - attempt}s)")
                        val check = quickRpc.call("getblockchaininfo",
                            connectTimeoutMs = 2_000, readTimeoutMs = 5_000)
                        if (check != null && !check.optBoolean("_rpc_error", false)) {
                            val blocks = check.optLong("blocks", 0)
                            if (blocks > 800_000) {
                                Log.i(TAG, "Existing chainstate valid at height $blocks — skipping")
                                tickThroughSteps("Chainstate already valid! Node running at height $blocks.")
                                return@withContext true
                            }
                        }
                        delay(2000)
                    }
                }
            }

            // Always rebuild fresh — never trust a stale archive
            val localArchiveValid = archiveFile.exists() && archiveFile.length() > 1_000_000_000

            if (!localArchiveValid) {
                // If no admin creds, check if archive already exists via SFTP
                if (sshUser.isNullOrEmpty()) {
                    val archiveAlreadyExists = try {
                        checkArchiveExists(sshHost, sshPort, sftpUser, sftpPassword)
                    } catch (_: Exception) { false }

                    if (!archiveAlreadyExists) {
                        _state.value = _state.value.copy(step = Step.ERROR,
                            error = "No archive found on node. Admin credentials required to create one.")
                        return@withContext false
                    }
                    // Archive exists, skip creation steps and tick through to download
                    Log.i(TAG, "Archive exists on node, skipping creation (no admin creds)")
                    _state.value = ChainstateState(step = Step.STOPPING_REMOTE,
                        progress = "Archive found on node ✓")
                    delay(300)
                    _state.value = _state.value.copy(step = Step.ARCHIVING,
                        progress = "Archive ready ✓")
                    delay(300)
                } else {

                // Delete any old remote archive first
                try {
                    val cleanSession = SshUtils.connectSsh(context, sshHost, sshPort, sshUser, sshPassword)
                    SshUtils.execSudo(cleanSession, sshPassword,
                        "rm -f /home/$SFTP_USERNAME/snapshots/$ARCHIVE_NAME 2>/dev/null")
                    cleanSession.disconnect()
                    Log.i(TAG, "Cleaned old remote archive")
                } catch (_: Exception) {}

                // --- Step 1: Find bitcoin data dir ---
                _state.value = ChainstateState(step = Step.STOPPING_REMOTE,
                    progress = "Connecting to remote node...")

                val setupSession = SshUtils.connectSsh(context, sshHost, sshPort, sshUser, sshPassword)

                // Save host info + admin username for watchtower detection (no password stored)
                context.getSharedPreferences("ssh_prefs", Context.MODE_PRIVATE).edit()
                    .putString("ssh_host", sshHost)
                    .putInt("ssh_port", sshPort)
                    .putString("ssh_admin_user", sshUser)
                    .apply()

                _state.value = _state.value.copy(progress = "Finding Bitcoin data directory...")

                val bitcoinDataDir = SshUtils.findBitcoinDataDir(setupSession, sshPassword)
                setupSession.disconnect()

                if (bitcoinDataDir.isEmpty()) {
                    _state.value = _state.value.copy(step = Step.ERROR,
                        error = "Could not find Bitcoin data directory on remote node")
                    return@withContext false
                }
                Log.i(TAG, "Bitcoin data dir: $bitcoinDataDir")

                // --- Step 2: Stop remote node, archive, restart ---
                _state.value = _state.value.copy(step = Step.STOPPING_REMOTE,
                    progress = "Stopping remote node for consistent snapshot...")

                val archiveSession = SshUtils.connectSsh(context, sshHost, sshPort, sshUser, sshPassword)

                // Detect if Docker
                val containerName = SshUtils.detectDockerContainer(archiveSession, sshPassword)

                // LevelDB (used by chainstate and block index) is not safe to copy while
                // the process holds it open -- partial writes produce a corrupted snapshot.
                // Stopping the node first guarantees a consistent on-disk state.
                if (containerName != null) {
                    _state.value = _state.value.copy(progress = "Stopping $containerName...")
                    SshUtils.execSudo(archiveSession, sshPassword, "docker stop $containerName")
                } else {
                    _state.value = _state.value.copy(progress = "Stopping bitcoind...")
                    SshUtils.execSudo(archiveSession, sshPassword, "bitcoin-cli stop 2>/dev/null || systemctl stop bitcoind 2>/dev/null || true")
                    delay(5000) // Give it time to shut down
                }

                // Check if donor has block filters (for Lightning support)
                val filterPath = "$bitcoinDataDir/indexes/blockfilter/basic"
                val hasFilters = SshUtils.execSudo(archiveSession, sshPassword,
                    "test -d '$filterPath/db' && ls '$filterPath'/fltr*.dat 2>/dev/null | head -1 | grep -q fltr && echo 'YES' || echo 'NO'")
                    .trim().lines().lastOrNull()?.trim() == "YES"
                if (hasFilters) {
                    Log.i(TAG, "Donor has block filters — including in archive for Lightning support")
                }
                // Save filter state so deploy step knows whether to configure filters
                context.getSharedPreferences("pocketnode_prefs", Context.MODE_PRIVATE)
                    .edit().putBoolean("archive_has_filters", hasFilters).apply()

                // Archive everything needed
                _state.value = _state.value.copy(step = Step.ARCHIVING,
                    progress = if (hasFilters) "Archiving chainstate + block index + block filters..."
                              else "Archiving chainstate + block index...")

                val destDir = "/home/$SFTP_USERNAME/snapshots"
                val archivePath = "$destDir/$ARCHIVE_NAME"

                // Find the last blk file number from the index
                val lastBlkNum = SshUtils.execSudo(archiveSession, sshPassword,
                    "ls -1 $bitcoinDataDir/blocks/blk*.dat 2>/dev/null | sort -V | tail -1 | grep -oP '\\d+' | tail -1"
                ).trim().lines().lastOrNull()?.trim() ?: ""

                val blkFile = if (lastBlkNum.isNotEmpty()) "blocks/blk$lastBlkNum.dat" else ""
                val revFile = if (lastBlkNum.isNotEmpty()) "blocks/rev$lastBlkNum.dat" else ""
                // xor.dat holds the obfuscation key used by Core 28+ to XOR block data on disk.
                // Without it, bitcoind can't read the tip blk/rev files we're copying.
                val xorFile = "blocks/xor.dat"

                // Build tar command with all required components
                val tarComponents = mutableListOf("chainstate/", "blocks/index/")
                if (lastBlkNum.isNotEmpty()) {
                    tarComponents.add(blkFile)
                    tarComponents.add(revFile)
                }
                // Include block filters if available (atomic copy with chainstate)
                if (hasFilters) {
                    tarComponents.add("indexes/blockfilter/basic/")
                }
                // xor.dat and fee_estimates.dat may or may not exist
                val tarCmd = buildString {
                    append(com.pocketnode.ssh.ShellSafe.preparePublishDir(archivePath)).append("; cd '$bitcoinDataDir' && ")
                    append("tar cf $archivePath ${tarComponents.joinToString(" ")} ")
                    // Include xor.dat and fee_estimates.dat if they exist (non-fatal if missing)
                    append("$xorFile fee_estimates.dat 2>/dev/null; ")
                    append("chown root:root $archivePath 2>/dev/null; ")
                    append("chmod 644 $archivePath 2>/dev/null; ")
                    append("ls -lh $archivePath")
                }

                // Monitor archive creation in parallel
                val monitorSession = SshUtils.connectSsh(context, sshHost, sshPort, sshUser, sshPassword)
                val monitorJob = CoroutineScope(Dispatchers.IO).launch {
                    // ~12 GB without filters, ~25 GB with filters
                    val expectedSize = if (hasFilters) 25_000_000_000L else 12_000_000_000L
                    while (true) {
                        delay(3_000)
                        try {
                            val sizeStr = SshUtils.execSudo(monitorSession, sshPassword,
                                "stat -c%s $archivePath 2>/dev/null || echo 0")
                                .trim().lines().lastOrNull()?.trim() ?: "0"
                            val size = sizeStr.toLongOrNull() ?: 0
                            if (size > 0) {
                                val pct = (size.toDouble() / expectedSize * 100).coerceAtMost(99.0)
                                val sizeGb = size / (1024.0 * 1024 * 1024)
                                _state.value = _state.value.copy(
                                    step = Step.ARCHIVING,
                                    progress = "Archiving: ${"%.1f".format(pct)}% (${"%.1f".format(sizeGb)} GB)",
                                    downloadProgress = (size.toFloat() / expectedSize).coerceAtMost(0.99f)
                                )
                            }
                        } catch (_: Exception) {}
                    }
                }

                val archiveResult = SshUtils.execSudo(archiveSession, sshPassword, tarCmd, timeoutMs = 600_000)
                Log.i(TAG, "Archive result: $archiveResult")

                monitorJob.cancel()
                try { monitorSession.disconnect() } catch (_: Exception) {}

                // Restart remote node immediately
                _state.value = _state.value.copy(progress = "Restarting remote node...")
                if (containerName != null) {
                    SshUtils.execSudo(archiveSession, sshPassword, "docker start $containerName")
                } else {
                    SshUtils.execSudo(archiveSession, sshPassword, "bitcoin-cli -daemon 2>/dev/null || systemctl start bitcoind 2>/dev/null || true")
                }

                archiveSession.disconnect()
                Log.i(TAG, "Remote node restarted")

                // Verify archive exists (try SFTP first, fall back to SSH ls)
                val archiveVerified = if (sftpUser.isNotEmpty() && sftpPassword.isNotEmpty()) {
                    try { checkArchiveExists(sshHost, sshPort, sftpUser, sftpPassword) } catch (_: Exception) { false }
                } else false
                if (!archiveVerified) {
                    // Fallback: check via admin SSH
                    val verifySession = SshUtils.connectSsh(context, sshHost, sshPort, sshUser!!, sshPassword)
                    val verifyResult = SshUtils.execSudo(verifySession, sshPassword,
                        "test -f /home/$SFTP_USERNAME/snapshots/$ARCHIVE_NAME && stat -c%s /home/$SFTP_USERNAME/snapshots/$ARCHIVE_NAME")
                        .trim().lines().lastOrNull()?.trim()
                    verifySession.disconnect()
                    val archiveSize = verifyResult?.toLongOrNull() ?: 0
                    if (archiveSize < 1_000_000_000) {
                        _state.value = _state.value.copy(step = Step.ERROR,
                            error = "Archive creation failed — file not found on remote node")
                        return@withContext false
                    }
                    Log.i(TAG, "Archive verified via SSH: $archiveSize bytes")
                }
                }
            } else if (localArchiveValid) {
                // Already downloaded — skip to deploy
                _state.value = ChainstateState(step = Step.STOPPING_REMOTE,
                    progress = "Archive found on node ✓")
                delay(300)
                _state.value = _state.value.copy(step = Step.ARCHIVING,
                    progress = "Archive ready ✓")
                delay(300)
                _state.value = _state.value.copy(step = Step.DOWNLOADING,
                    progress = "Already on phone (${"%.1f".format(archiveFile.length() / (1024.0 * 1024 * 1024))} GB) ✓")
                delay(500)
            }

            // --- Step 3: Download archive via SFTP ---
            if (!localArchiveValid) {
                _state.value = _state.value.copy(step = Step.DOWNLOADING,
                    progress = "Connecting to SFTP...")

                val downloader = SnapshotDownloader(context)
                val progressJob = CoroutineScope(Dispatchers.Default).launch {
                    downloader.progress.collect { dp ->
                        if (dp.totalBytes > 0) {
                            _state.value = _state.value.copy(
                                step = Step.DOWNLOADING,
                                progress = "Downloading: ${"%.1f".format(dp.bytesDownloaded / (1024.0 * 1024 * 1024))} / ${"%.1f".format(dp.totalBytes / (1024.0 * 1024 * 1024))} GB",
                                downloadProgress = dp.progressFraction,
                                downloadedBytes = dp.bytesDownloaded,
                                totalBytes = dp.totalBytes
                            )
                        }
                    }
                }

                // Use SFTP user if available, otherwise fall back to admin SSH creds
                val dlUser = if (sftpUser.isNotEmpty()) sftpUser else sshUser ?: ""
                val dlPass = if (sftpPassword.isNotEmpty()) sftpPassword else sshPassword
                val file = downloader.downloadSftp(
                    host = sshHost,
                    port = sshPort,
                    username = dlUser,
                    password = dlPass,
                    remotePath = "/snapshots/$ARCHIVE_NAME",
                    destinationFile = archiveFile
                )
                progressJob.cancel()

                if (file == null) {
                    _state.value = _state.value.copy(step = Step.ERROR,
                        error = "Failed to download archive from node")
                    return@withContext false
                }
            }

            // --- Step 4: Deploy on phone ---
            _state.value = _state.value.copy(step = Step.DEPLOYING,
                progress = "Stopping local node...")

            if (BitcoindService.isRunningFlow.value) {
                context.stopService(Intent(context, BitcoindService::class.java))
                for (w in 0 until 30) {
                    if (!BitcoindService.isRunningFlow.value) break
                    delay(1000)
                }
                delay(2000)
            }

            // Read through the archive once before anything local is deleted: every
            // member must be an expected file, and it must hold a chainstate and a
            // block index. A bad archive then costs nothing but the download.
            _state.value = _state.value.copy(progress = "Checking archive...")
            val problem = try {
                org.apache.commons.compress.archivers.tar.TarArchiveInputStream(
                    java.io.BufferedInputStream(archiveFile.inputStream(), 256 * 1024)
                ).use { tar ->
                    val names = generateSequence { tar.nextTarEntry }
                        .map { Triple(it.name, it.isDirectory, it.isSymbolicLink || it.isLink) }
                    ArchivePaths.problemWith(names)
                }
            } catch (e: Exception) {
                "it could not be read (${e.message})"
            }
            if (problem != null) {
                Log.e(TAG, "Archive refused: $problem")
                archiveFile.delete()
                _state.value = _state.value.copy(step = Step.ERROR,
                    error = "The archive from the node was refused: $problem. Your existing node data was not changed.")
                return@withContext false
            }

            // Clean ALL existing node data so the block index and chainstate are internally
            // consistent. Mixing old index entries with a new chainstate causes assertion failures.
            _state.value = _state.value.copy(progress = "Clearing old node data...")
            if (chainstateDir.exists()) {
                Log.i(TAG, "Deleting existing chainstate")
                chainstateDir.deleteRecursively()
            }
            if (chainstateSnapshotDir.exists()) {
                Log.i(TAG, "Deleting old chainstate_snapshot")
                chainstateSnapshotDir.deleteRecursively()
            }
            val blocksIndexDir = blocksDir.resolve("index")
            if (blocksIndexDir.exists()) {
                Log.i(TAG, "Deleting old blocks/index")
                blocksIndexDir.deleteRecursively()
            }
            // Delete old blk/rev files
            blocksDir.listFiles()?.filter {
                it.name.startsWith("blk") || it.name.startsWith("rev")
            }?.forEach { it.delete() }
            // Delete old block filter index (will be replaced by archive if available)
            val oldFilterDir = dataDir.resolve("indexes")
            if (oldFilterDir.exists()) {
                Log.i(TAG, "Deleting old indexes (block filters)")
                oldFilterDir.deleteRecursively()
            }
            // Delete old peers/banlist (fresh connections)
            dataDir.resolve("peers.dat").delete()
            dataDir.resolve("banlist.json").delete()
            // Keep fee_estimates.dat if present in archive (enables Lightning immediately)

            // Extract archive
            _state.value = _state.value.copy(progress = "Extracting archive...")
            var lastBlkFileNum = 0
            try {
                val tarInput = org.apache.commons.compress.archivers.tar.TarArchiveInputStream(
                    java.io.BufferedInputStream(archiveFile.inputStream(), 256 * 1024)
                )
                var entry = tarInput.nextTarEntry
                var fileCount = 0
                while (entry != null) {
                    val member = ArchivePaths.safeMember(entry.name)
                    if (member == null || entry.isSymbolicLink || entry.isLink) {
                        tarInput.close()
                        throw Exception("The archive from the node holds an unexpected file: ${entry.name.take(80)}")
                    }
                    val outFile = dataDir.resolve(member)
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        outFile.outputStream().use { out ->
                            tarInput.copyTo(out, 256 * 1024)
                        }
                        fileCount++
                        // Track the highest blk file number
                        val num = ArchivePaths.blockFileNumber(member)
                        if (num != null && num > lastBlkFileNum) lastBlkFileNum = num
                    }
                    if (fileCount % 50 == 0) {
                        _state.value = _state.value.copy(
                            progress = "Extracting: $fileCount files...")
                    }
                    entry = tarInput.nextTarEntry
                }
                tarInput.close()
                Log.i(TAG, "Extracted $fileCount files, last blk file: $lastBlkFileNum")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to extract archive", e)
                _state.value = _state.value.copy(step = Step.ERROR,
                    error = "Failed to extract archive: ${e.message}")
                return@withContext false
            }

            // The block index references every blk/rev file by number. bitcoind aborts
            // if any referenced file is missing, so we create empty stubs for all of them.
            // On first startup with prune=2048, bitcoind prunes the stubs outside the
            // prune window. With ~5000 stubs this takes ~15 minutes on a Pixel.
            // TODO: strip old entries from the LevelDB block index instead of creating
            // stubs, so bitcoind doesn't need to prune thousands of empty files.
            _state.value = _state.value.copy(progress = "Creating block file stubs...")
            blocksDir.mkdirs()
            var stubCount = 0
            for (i in 0..lastBlkFileNum) {
                val blkName = "blk%05d.dat".format(i)
                val revName = "rev%05d.dat".format(i)
                val blkFile = blocksDir.resolve(blkName)
                val revFile = blocksDir.resolve(revName)
                // Don't overwrite the real tip files included in the archive
                if (!blkFile.exists()) {
                    blkFile.createNewFile()
                    stubCount++
                }
                if (!revFile.exists()) {
                    revFile.createNewFile()
                    stubCount++
                }
                if (stubCount % 1000 == 0) {
                    _state.value = _state.value.copy(
                        progress = "Creating stubs: $stubCount files...")
                }
            }
            Log.i(TAG, "Created $stubCount stub files (0 to $lastBlkFileNum)")

            // Delete archive to free space
            archiveFile.delete()
            Log.i(TAG, "Deleted archive to free space")

            // Ensure bitcoin.conf has checklevel=0 for first boot
            _state.value = _state.value.copy(progress = "Configuring node...")
            ConfigGenerator.ensureConfig(context)
            val confFile = dataDir.resolve("bitcoin.conf")
            if (confFile.exists()) {
                var confText = confFile.readText()
                if (!confText.contains("checklevel=")) {
                    confText += "\nchecklevel=0\n"
                }
                // Add block filter config if filters were included in archive
                val archiveHadFilters = context.getSharedPreferences("pocketnode_prefs", Context.MODE_PRIVATE)
                    .getBoolean("archive_has_filters", false)
                val filtersExtracted = dataDir.resolve("indexes/blockfilter/basic/db").exists()
                if (archiveHadFilters && filtersExtracted) {
                    if (!confText.contains("blockfilterindex=")) {
                        confText += "\n# Lightning support (BIP 157/158 block filters)\nblockfilterindex=1\npeerblockfilters=1\n"
                        Log.i(TAG, "Added blockfilterindex=1 to bitcoin.conf (filters included in archive)")
                    }
                    // Enable listening on localhost so Lightning/Neutrino can connect
                    if (confText.contains("listen=0")) {
                        confText = confText.replace("listen=0", "listen=1")
                        if (!confText.contains("bind=")) {
                            confText = confText.replace("listen=1", "listen=1\nbind=127.0.0.1")
                        }
                    }
                }
                confFile.writeText(confText)
            }

            // --- Step 5: Start node ---
            _state.value = _state.value.copy(step = Step.STARTING_NODE,
                progress = "Starting node...")

            startBitcoindService()

            // Wait for RPC
            val creds = ConfigGenerator.readCredentials(context)
            if (creds == null) {
                _state.value = _state.value.copy(step = Step.ERROR,
                    error = "No RPC credentials — try restarting the app")
                return@withContext false
            }
            val rpc = BitcoinRpcClient(creds.first, creds.second)
            var rpcReady = false
            val rpcDeadlineMs = 1200_000L // 20 minutes (pruning can take a while)
            val rpcStartTime = System.currentTimeMillis()
            while (System.currentTimeMillis() - rpcStartTime < rpcDeadlineMs) {
                val elapsedMs = System.currentTimeMillis() - rpcStartTime
                val remainingSec = ((rpcDeadlineMs - elapsedMs) / 1000).coerceAtLeast(0)
                try {
                    val info = rpc.call("getblockchaininfo",
                        connectTimeoutMs = 2_000, readTimeoutMs = 5_000)
                    if (info != null && !info.optBoolean("_rpc_error", false)) {
                        val blocks = info.optLong("blocks", 0)
                        val ibd = info.optBoolean("initialblockdownload", true)
                        Log.i(TAG, "Node ready! Height: $blocks, IBD: $ibd")
                        _state.value = _state.value.copy(
                            progress = "Node running at height $blocks ✓")
                        rpcReady = true
                        break
                    } else if (info != null && info.optInt("code") == -28) {
                        val msg = info.optString("message", "Loading...")
                        _state.value = _state.value.copy(
                            progress = "$msg (${remainingSec / 60}m ${remainingSec % 60}s remaining)")
                    }
                } catch (_: Exception) {}
                delay(3000)
            }

            if (!rpcReady) {
                _state.value = _state.value.copy(step = Step.ERROR,
                    error = "Node didn't respond after 20 min — check debug.log")
                return@withContext false
            }

            // Mark node as running for auto-start
            context.getSharedPreferences("pocketnode_prefs", Context.MODE_PRIVATE)
                .edit().putBoolean("node_was_running", true).apply()

            val filtersDeployed = dataDir.resolve("indexes/blockfilter/basic/db").exists()

            // Auto-detect and configure watchtower if LND is on the home node
            var watchtowerMsg = ""
            try {
                _state.value = _state.value.copy(progress = "Checking for Lightning watchtower...")
                val wtSession = SshUtils.connectSsh(context, sshHost, sshPort, sshUser, sshPassword)
                val wtManager = com.pocketnode.service.WatchtowerManager(context)
                val wtResult = wtManager.autoSetup(wtSession, sshPassword)
                wtSession.disconnect()
                watchtowerMsg = when (wtResult) {
                    com.pocketnode.service.WatchtowerManager.SetupResult.SUCCESS ->
                        " Watchtower configured! 🛡️"
                    else -> "" // Silent if no LND found
                }
                Log.i(TAG, "Watchtower auto-setup result: $wtResult")
            } catch (e: Exception) {
                Log.w(TAG, "Watchtower auto-setup skipped", e)
            }

            val finalMessage = if (filtersDeployed)
                "Node running at chain tip — Lightning ready! ⚡$watchtowerMsg"
            else
                "Node running at chain tip — no background validation needed!$watchtowerMsg"
            _state.value = _state.value.copy(step = Step.COMPLETE,
                progress = finalMessage)
            true

        } catch (e: Exception) {
            Log.e(TAG, "Chainstate copy failed", e)
            _state.value = _state.value.copy(step = Step.ERROR,
                error = e.message ?: "Failed")
            false
        }
    }

    /**
     * Check if the sync archive exists on the remote node via SFTP.
     */
    suspend fun checkArchiveExists(host: String, port: Int, user: String, password: String): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val session = SshUtils.connectSsh(context, host, port, user, password)
                val channel = session.openChannel("sftp") as com.jcraft.jsch.ChannelSftp
                channel.connect(10_000)
                val attrs = channel.stat("/snapshots/$ARCHIVE_NAME")
                val exists = attrs.size > 1_000_000_000
                channel.disconnect()
                session.disconnect()
                exists
            } catch (_: Exception) {
                false
            }
        }

    fun reset() {
        _state.value = ChainstateState()
    }

    // --- Private helpers ---

    private fun startBitcoindService() {
        val intent = Intent(context, BitcoindService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent)
        } else {
            context.startService(intent)
        }
    }

    private suspend fun tickThroughSteps(finalMessage: String) {
        _state.value = _state.value.copy(step = Step.STOPPING_REMOTE, progress = "Already synced ✓")
        delay(300)
        _state.value = _state.value.copy(step = Step.ARCHIVING, progress = "Already synced ✓")
        delay(300)
        _state.value = _state.value.copy(step = Step.DOWNLOADING, progress = "Already on device ✓")
        delay(300)
        _state.value = _state.value.copy(step = Step.DEPLOYING, progress = "Chainstate current ✓")
        delay(300)
        _state.value = _state.value.copy(step = Step.STARTING_NODE, progress = "Node running ✓")
        delay(300)
        context.getSharedPreferences("pocketnode_prefs", Context.MODE_PRIVATE)
            .edit().putBoolean("node_was_running", true).apply()
        _state.value = _state.value.copy(step = Step.COMPLETE, progress = finalMessage)
    }

}
