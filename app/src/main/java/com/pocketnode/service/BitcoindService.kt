package com.pocketnode.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.net.Uri
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import java.io.File
import com.pocketnode.MainActivity
import com.pocketnode.R
import com.pocketnode.network.NetworkMonitor
import com.pocketnode.rpc.BitcoinRpcClient
import com.pocketnode.power.PowerModeManager
import com.pocketnode.util.BinaryExtractor
import com.pocketnode.util.ConfigGenerator
import org.json.JSONArray
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import com.pocketnode.lightning.LightningService
import kotlinx.coroutines.flow.StateFlow

/**
 * Foreground service that manages the bitcoind process lifecycle.
 *
 * Android requires a foreground service with persistent notification
 * for any long-running background work. This service:
 *
 * 1. Extracts the bitcoind binary from assets (first run)
 * 2. Generates bitcoin.conf with random RPC credentials
 * 3. Starts bitcoind as a child process
 * 4. Monitors the process and restarts it, a few times, if Android kills it
 * 5. Gracefully shuts down via RPC on stop
 */
class BitcoindService : Service() {

    companion object {
        /** maxmempool written by ConfigGenerator; any other value is the user's own. */
        private const val GENERATED_MAXMEMPOOL = 50
        private val startLock = kotlinx.coroutines.sync.Mutex()
        private const val STOP_TIMEOUT_MS = 60_000L
        private const val TAG = "BitcoindService"
        private const val CHANNEL_ID = "bitcoind_channel"
        private const val NOTIFICATION_ID = 1
        private const val ALERT_CHANNEL_ID = "node_alerts"
        // Outside the ids already in use: 2 is SyncController's, and transaction
        // notifications take 1000 + (txid hash % 1000), anywhere from 1 to 1999.
        private const val KILL_HINT_NOTIFICATION_ID = 2001
        private const val GAVE_UP_NOTIFICATION_ID = 2002
        /** Set when the service gives up after repeated system kills; MainActivity starts the node on its next onStart. */
        @Volatile var startOnNextOpen = false
        private const val BACKGROUND_LIMITS_DOC =
            "https://github.com/FreeOnlineUser/bitcoin-pocket-node/blob/main/docs/BACKGROUND-LIMITS.md"

        // Accessible from UI for observation — using StateFlow so Compose recomposes
        private val _activeNetworkMonitor = MutableStateFlow<NetworkMonitor?>(null)
        val activeNetworkMonitorFlow: StateFlow<NetworkMonitor?> = _activeNetworkMonitor
        var activeNetworkMonitor: NetworkMonitor?
            get() = _activeNetworkMonitor.value
            private set(value) { _activeNetworkMonitor.value = value }

        private val _activeSyncController = MutableStateFlow<SyncController?>(null)
        val activeSyncControllerFlow: StateFlow<SyncController?> = _activeSyncController
        var activeSyncController: SyncController?
            get() = _activeSyncController.value
            private set(value) { _activeSyncController.value = value }

        private val _activeBatteryMonitor = MutableStateFlow<BatteryMonitor?>(null)
        val activeBatteryMonitorFlow: StateFlow<BatteryMonitor?> = _activeBatteryMonitor
        var activeBatteryMonitor: BatteryMonitor?
            get() = _activeBatteryMonitor.value
            private set(value) { _activeBatteryMonitor.value = value }

        private val _activePowerModeManager = MutableStateFlow<PowerModeManager?>(null)
        val activePowerModeManagerFlow: StateFlow<PowerModeManager?> = _activePowerModeManager

        /** Last known block height — used by share screen */
        var lastBlockHeight: Int = 0

        /** Whether bitcoind is currently running — observed by dashboard on launch */
        private val _isRunning = MutableStateFlow(false)
        val isRunningFlow: StateFlow<Boolean> = _isRunning

        /** Callback to restart bitcoind with different args (set by service instance) */
        var restartForBurstMode: (suspend (burstMode: Boolean) -> Unit)? = null

        /**
         * Curated .onion peers used to bootstrap Tor-only mode. Sampled from Bitcoin
         * Core's canonical fixed-seed list (contrib/seeds/nodes_main.txt). Passed as
         * -seednode when Tor is on so bitcoind has reachable onion peers to getaddr
         * from; without these it sits at 0 peers because onlynet=onion + dnsseed=0
         * leaves a clearnet-primed addrman with no usable addresses and the built-in
         * onion fixed-seeds never trigger (addrman looks "full"). Refresh occasionally
         * as nodes rot; even a few live ones repopulate addrman with fresh onion peers.
         */
        val TOR_ONION_SEEDS = listOf(
            "2boy2eupcrkymvf456swszxglxgckeoasshdasbgp4kt6jobovnmb5ad.onion:8333",
            "4ihjwclm44ggwsoe62fx2brb3fwfc5c3l4kcnjukv6hvlicjackhpmid.onion:8333",
            "5yqo4k3ilzbvygfzspslh3sye3d3h27ewbd736oj3qssoe3jgq7jrgqd.onion:8333",
            "a2awwh5yhapt7xlxti5jaycsntfcy6d5pi4hidqbaw5eyzncfyr6ljid.onion:8333",
            "cs24aeobszprs3ceb6epx23ptna2otehv2pwufuuikeihmfygvwuekad.onion:8333",
            "etircbgqsobng3ik6ayi6imfz445zjxccoieeccaxdmjqzh5zrx263yd.onion:8333",
            "h6biucjste2pqqexaotpox2ortlc66kxqvs2uh6zjzxcsakd2f7dngqd.onion:8333",
            "jtkcue6fq52tmfhavyggne3cuvxl4q5m4frwb3uahzk6sebnumvlnsyd.onion:8333",
            "lce6pre6ead7boqlapnmtvyhiaqezs5ljdckocxj5frfypeymvkewsid.onion:8333",
            "naliiaalxxb2xerzq44qk7vyl5emkj4mdax37xbfzvtwrxrgbnzc4pad.onion:8333",
            "p2yyfyqo5v25lw74665uejgtu5uiwajbt53op67lnj4egb5acq4bujqd.onion:8333",
            "rky7zz76yvft4ofwmkdsprm2b4tbqxygxxqbvh4s2erhrjelr5wgcryd.onion:8333",
            "svezmh24cgqujtbgvp77rbutwu5b5detv5zddah42i7hypwqu62cvzqd.onion:8333",
            "ugsrgkkhboxydoy4jv3zd2temr7z2vdhkajluipymyck3oldax7gv7ad.onion:8333",
            "wh3bulh3t5s6cg3zo4nxneja5ske2d322kktyuknzzox6lu2cc7jclqd.onion:8333",
            "y6ildbrwjr45rnzrv345mwpxoogp6xkeg4fnuqadk6guknjxdqrkfead.onion:8333",
        )
    }

    private var bitcoindProcess: Process? = null
    private var notificationJob: Job? = null
    private var powerModeManager: PowerModeManager? = null
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var cachedBinaryPath: File? = null
    private var cachedDataDir: File? = null
    @Volatile private var isRestarting = false
    /** Set when the app itself stops bitcoind, so its exit is not taken for a kill. */
    @Volatile private var stopRequested = false
    private val processLock = Any()
    private var restartsInARow = 0

    // Network-aware sync control
    var networkMonitor: NetworkMonitor? = null
        private set
    var syncController: SyncController? = null
        private set
    var batteryMonitor: BatteryMonitor? = null
    var screenMonitor: ScreenMonitor? = null
        private set

    private val startClaimed = java.util.concurrent.atomic.AtomicBoolean(false)

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * Three Lightning starts in a row without a clean stop look like a crash loop, so
     * auto-start holds off. Installing an update also kills the app without a clean
     * stop, which the counter can't tell from a crash, so a new version starts the
     * count again. A manual start ignores the breaker.
     */
    private fun lightningBreakerTripped(): Boolean {
        val prefs = getSharedPreferences("pocketnode_prefs", MODE_PRIVATE)
        val versionCode = try {
            packageManager.getPackageInfo(packageName, 0).longVersionCode
        } catch (_: Exception) { -1L }
        if (prefs.getLong("lightning_crash_count_version", -1L) != versionCode) {
            prefs.edit().putInt("lightning_crash_count", 0)
                .putLong("lightning_crash_count_version", versionCode).apply()
        }
        return prefs.getInt("lightning_crash_count", 0) >= 3
    }

    override fun onCreate() {
        super.onCreate()
        com.pocketnode.rpc.BitcoindGuard.install(this)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, buildNotification(status = "Starting..."))
        // Keeps the on-chain price current in the background; waits for sync itself.
        com.pocketnode.oracle.OracleUpdater.start(this, serviceScope)
        serviceScope.launch {
            // Many screens start this service, and they can fire together (a version
            // switch plus the dashboard's auto-start, for one). startBitcoind runs for
            // the node's whole life, so hold the lock for that long: a repeat start on
            // this instance is a no-op, and a new instance waits until the previous
            // one's coroutine is gone (its scope is cancelled after stopBitcoind).
            // Only the first request on this instance goes for the lock: tryLock throws,
            // rather than returning false, when the same owner already holds it.
            if (!startClaimed.compareAndSet(false, true)) {
                Log.i(TAG, "Start requested while already starting/running, ignoring")
                return@launch
            }
            val owner = this@BitcoindService
            if (!startLock.tryLock(owner)) {
                Log.i(TAG, "Waiting for the previous service instance to stop bitcoind")
                startLock.lock(owner)
            }
            try { startBitcoind() } finally { startLock.unlock(owner) }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        _isRunning.value = false
        com.pocketnode.oracle.OracleUpdater.stop()
        notificationJob?.cancel()
        powerModeManager?.stop()
        _activePowerModeManager.value = null
        syncController?.stop()
        networkMonitor?.stop()
        batteryMonitor?.stop()
        screenMonitor?.stop()
        activeNetworkMonitor = null
        activeSyncController = null
        activeBatteryMonitor = null
        serviceScope.launch {
            stopBitcoind()
            serviceScope.cancel()
        }
        super.onDestroy()
    }

    private suspend fun startBitcoind() {
        try {
            // Step 0: Initialize TorManager and start proxy if Tor was enabled
            // Must happen before bitcoind starts so -proxy flag is set correctly
            val torManager = com.pocketnode.tor.TorManager.getInstance(this)
            if (torManager.isEnabled()) {
                Log.i(TAG, "Tor was enabled — starting SOCKS proxy before bitcoind")
                torManager.start()
                // Wait up to 30s for Tor to bootstrap
                var waited = 0
                while (com.pocketnode.tor.TorManager.statusFlow.value != com.pocketnode.tor.TorManager.TorStatus.RUNNING && waited < 30000) {
                    delay(500)
                    waited += 500
                }
                if (com.pocketnode.tor.TorManager.statusFlow.value == com.pocketnode.tor.TorManager.TorStatus.RUNNING) {
                    Log.i(TAG, "Tor proxy ready")
                } else {
                    Log.w(TAG, "Tor proxy not up after 30s; bitcoind still starts onion-only and waits for it")
                }
            }

            // Step 1: Extract binary
            val binaryPath = BinaryExtractor.extractIfNeeded(this)
            Log.i(TAG, "Binary at: $binaryPath")

            // Step 2: Generate config
            val dataDir = ConfigGenerator.ensureConfig(this)
            Log.i(TAG, "Data dir: $dataDir")

            // Migrate maxconnections from 4 to 8
            val confFile = dataDir.resolve("bitcoin.conf")
            if (confFile.exists()) {
                val content = confFile.readText()
                if (content.contains("maxconnections=4")) {
                    confFile.writeText(content.replace("maxconnections=4", "maxconnections=8"))
                    Log.i(TAG, "Migrated maxconnections from 4 to 8")
                }
            }

            // Step 2.5: Detect orphan bitcoind from a previous app crash or service restart.
            // Android may kill our service without killing the child process, leaving
            // bitcoind running with a held lock file but no managing service.
            val lockFile = dataDir.resolve(".lock")
            // A previous instance may still be shutting down (RPC already closed, chainstate
            // flushing). Starting now would fail on the datadir lock, so let it finish.
            if (findBitcoindPids().isNotEmpty()) {
                val creds = ConfigGenerator.readCredentials(this@BitcoindService)
                val answering = creds != null && try {
                    BitcoinRpcClient(creds.first, creds.second).getBlockchainInfo() != null
                } catch (_: Exception) { false }
                if (!answering) {
                    Log.i(TAG, "Previous bitcoind still shutting down, waiting for it to exit")
                    updateNotification("Waiting for previous node to stop...")
                    if (!waitForBitcoindExit(STOP_TIMEOUT_MS)) {
                        Log.w(TAG, "Previous bitcoind did not exit in ${STOP_TIMEOUT_MS / 1000}s")
                    }
                }
            }
            if (lockFile.exists()) {
                // RPC check distinguishes a live orphan from a stale lock file left after a crash
                val creds = ConfigGenerator.readCredentials(this@BitcoindService)
                if (creds != null) {
                    val testRpc = BitcoinRpcClient(creds.first, creds.second)
                    try {
                        val info = testRpc.getBlockchainInfo()
                        if (info != null) {
                            Log.i(TAG, "bitcoind already running (lock file present, RPC responding) — attaching")
                            _isRunning.value = true
                            getSharedPreferences("pocketnode_prefs", MODE_PRIVATE)
                                .edit().putBoolean("node_was_running", true).apply()
                            updateNotification("Running (attached)")

                            // Start network monitoring and sync control (singleton)
                            val monitor = NetworkMonitor.getInstance(this@BitcoindService)
                            monitor.start()
                            networkMonitor = monitor
                            activeNetworkMonitor = monitor
                            val controller = SyncController(this@BitcoindService, monitor, testRpc)
                            controller.start()
                            syncController = controller
                            activeSyncController = controller
                            val bm = BatteryMonitor(this@BitcoindService)
                            bm.start()
                            batteryMonitor = bm
                            activeBatteryMonitor = bm
                            val sm = ScreenMonitor(this@BitcoindService)
                            sm.start()
                            screenMonitor = sm
                            startNotificationUpdater(testRpc)
                            val pmm = PowerModeManager.getInstance(this@BitcoindService)
                            pmm.reloadFromPrefs() // Re-read saved mode in case statics are stale
                            pmm.setMode(PowerModeManager.modeFlow.value, serviceScope)
                            pmm.setRpc(testRpc)
                            pmm.startAutoIfEnabled(monitor.networkState, bm.state, serviceScope)
                            powerModeManager = pmm
                            _activePowerModeManager.value = pmm
                            // Wire up restart callback
                            restartForBurstMode = { burstMode -> restartForMode(burstMode) }
                            // Cache paths for restart
                            cachedBinaryPath = binaryPath
                            cachedDataDir = dataDir
                            // Stop LDK on screen lock in Low/Away mode (no channels = safe to pause)
                            serviceScope.launch {
                                sm.isLockedFlow.collect { locked ->
                                    val mode = PowerModeManager.modeFlow.value
                                    if (mode == PowerModeManager.Mode.MAX) return@collect
                                    val ls = LightningService.getInstance(this@BitcoindService)
                                    if (locked) {
                                        val channels = try {
                                            ls.listChannels().size
                                        } catch (_: Exception) { 1 }  // assume channels on error
                                        if (channels == 0) {
                                            val running = LightningService.stateFlow.value.status ==
                                                LightningService.LightningState.Status.RUNNING
                                            if (running) {
                                                Log.i(TAG, "Screen locked, no channels: pausing LDK")
                                                ls.stop()
                                            }
                                        }
                                    } else {
                                        // Screen unlocked: restart LDK if it was running before
                                        val shouldRun = getSharedPreferences("pocketnode_prefs", android.content.Context.MODE_PRIVATE)
                                            .getBoolean("lightning_was_running", false)
                                        val running = LightningService.stateFlow.value.status ==
                                            LightningService.LightningState.Status.RUNNING
                                        if (shouldRun && !running && !lightningBreakerTripped()) {
                                            val rpcPrefs = getSharedPreferences("pocketnode_prefs", android.content.Context.MODE_PRIVATE)
                                            val rpcUser2 = rpcPrefs.getString("rpc_user", "pocketnode") ?: "pocketnode"
                                            val rpcPass2 = rpcPrefs.getString("rpc_password", "") ?: ""
                                            if (rpcPass2.isNotEmpty()) {
                                                Log.i(TAG, "Screen unlocked: resuming LDK")
                                                ls.start(rpcUser2, rpcPass2)
                                            }
                                        }
                                    }
                                }
                            }
                            Log.i(TAG, "Attached to existing bitcoind, network control started")

                            // Stay alive — poll until bitcoind stops responding.
                            // Tolerate transient RPC misses (bitcoind busy flushing
                            // during IBD, a momentary timeout, brief unresponsiveness
                            // under load): require 3 consecutive failures (~30s) before
                            // declaring it stopped. A single hiccup used to flip the
                            // status to "Stopped" while the process was alive and still
                            // holding its peers (peer badge froze at last-good count).
                            var misses = 0
                            while (_isRunning.value) {
                                delay(10_000)
                                if (isRestarting) continue  // Don't break during intentional restart
                                val ok = try {
                                    val check = testRpc.getBlockchainInfo()
                                    check != null && !check.has("_rpc_error")
                                } catch (_: Exception) {
                                    if (isRestarting) continue
                                    false
                                }
                                if (ok) {
                                    misses = 0
                                } else if (++misses >= 3) {
                                    Log.w(TAG, "Existing bitcoind unresponsive ${misses}x — marking stopped")
                                    break
                                } else {
                                    Log.w(TAG, "Existing bitcoind RPC miss ($misses/3), still treating as alive")
                                }
                            }
                            _isRunning.value = false
                            updateNotification("Stopped")
                            return
                        }
                    } catch (_: Exception) {
                        Log.d(TAG, "Lock file exists but RPC not responding — stale lock, proceeding with start")
                    }
                }
            }

            // Step 3: Start the process
            cachedBinaryPath = binaryPath
            cachedDataDir = dataDir
            // Reload saved mode before reading the flow: the static defaults to LOW,
            // so a fresh process would otherwise launch bitcoind with burst args
            // even when the saved mode is Max.
            PowerModeManager.getInstance(this@BitcoindService).reloadFromPrefs()
            val isBurstMode = PowerModeManager.modeFlow.value != PowerModeManager.Mode.MAX
            val process = startBitcoindProcess(binaryPath, dataDir, isBurstMode)
            bitcoindProcess = process

            _isRunning.value = true
            getSharedPreferences("pocketnode_prefs", MODE_PRIVATE)
                .edit().putBoolean("node_was_running", true).apply()
            updateNotification("Running")
            Log.i(TAG, "bitcoind started (pid available on API 33+)")

            // Start network-aware sync control
            val creds = ConfigGenerator.readCredentials(this@BitcoindService)
            if (creds != null) {
                val rpc = BitcoinRpcClient(creds.first, creds.second)
                val monitor = NetworkMonitor.getInstance(this@BitcoindService)
                monitor.start()
                networkMonitor = monitor
                activeNetworkMonitor = monitor

                val controller = SyncController(this@BitcoindService, monitor, rpc)
                controller.start()
                syncController = controller
                activeSyncController = controller
                val bm = BatteryMonitor(this@BitcoindService)
                bm.start()
                batteryMonitor = bm
                activeBatteryMonitor = bm
                startNotificationUpdater(rpc)
                val pmm = PowerModeManager.getInstance(this@BitcoindService)
                pmm.reloadFromPrefs() // Re-read saved mode in case statics are stale
                pmm.setMode(PowerModeManager.modeFlow.value, serviceScope)
                pmm.setRpc(rpc)
                pmm.startAutoIfEnabled(monitor.networkState, bm.state, serviceScope)
                powerModeManager = pmm
                _activePowerModeManager.value = pmm

                // Wire up restart callback so PMM can restart bitcoind on mode change
                restartForBurstMode = { burstMode -> restartForMode(burstMode) }

                // Clear any block-index invalidity inherited from a stricter
                // previously-active binary (see reconsiderInheritedInvalidBlocks).
                serviceScope.launch(Dispatchers.IO) { reconsiderInheritedInvalidBlocks(rpc) }

                Log.i(TAG, "Network-aware sync control started")
            }

            // Log stdout/stderr in background
            serviceScope.launch {
                try {
                    process.inputStream.bufferedReader().useLines { lines ->
                        lines.forEach { line -> Log.d(TAG, "bitcoind: $line") }
                    }
                } catch (_: java.io.InterruptedIOException) {
                    Log.d(TAG, "Log reader interrupted (process stopped)")
                } catch (_: java.io.IOException) {
                    Log.d(TAG, "Log reader closed")
                }
            }

            superviseBitcoind(process)
        } catch (e: CancellationException) {
            throw e  // the service is being destroyed: no "Error" notification
        } catch (e: Exception) {
            _isRunning.value = false
            Log.e(TAG, "Failed to start bitcoind", e)
            updateNotification("Error: ${e.message}")
        }
    }

    /**
     * Build args and start the bitcoind process.
     * burstMode=true adds -blocksonly and -maxconnections=3 for Low/Away modes.
     */
    private fun startBitcoindProcess(binaryPath: File, dataDir: File, burstMode: Boolean): Process {
        val nativeLibDir = applicationInfo.nativeLibraryDir

        val args = mutableListOf(
            binaryPath.absolutePath,
            "-datadir=${dataDir.absolutePath}",
            "-conf=${dataDir.resolve("bitcoin.conf").absolutePath}"
        )


        // Tor: route all P2P through SOCKS proxy when enabled
        if (com.pocketnode.tor.TorManager.enabledFlow.value) {
            args.add("-proxy=127.0.0.1:${com.pocketnode.tor.TorManager.SOCKS_PORT}")
            args.add("-onlynet=onion")
            args.add("-dnsseed=0")
            // Bootstrap onion peers: without this, onlynet=onion + dnsseed=0 over a
            // clearnet-primed addrman yields 0 peers forever (see TOR_ONION_SEEDS).
            for (seed in TOR_ONION_SEEDS) args.add("-seednode=$seed")
            Log.i(TAG, "Tor on: seeding ${TOR_ONION_SEEDS.size} onion peers")
        }

        // Low/Away mode: suppress mempool relay, limit peers, cap upload.
        // Inbound is already loopback-only via bind=127.0.0.1 in bitcoin.conf
        // (-listen=0 would fatally conflict with that bind line), so
        // -maxuploadtarget just caps what outbound peers can pull (MiB/24h).
        if (burstMode) {
            args.add("-blocksonly=1")
            args.add("-maxconnections=3")
            args.add("-maxuploadtarget=50")
            Log.i(TAG, "Burst mode: -blocksonly=1 -maxconnections=3 -maxuploadtarget=50")
        } else {
            args.add("-maxconnections=8")
            maxMempoolForDevice(dataDir)?.let { mb ->
                args.add("-maxmempool=$mb")
                Log.i(TAG, "Max mode: -maxmempool=$mb")
            }
        }

        val pb = ProcessBuilder(args)
        pb.directory(dataDir)
        pb.environment()["LD_LIBRARY_PATH"] = nativeLibDir
        pb.redirectErrorStream(true)

        val process = pb.start()
        Log.i(TAG, "bitcoind started (burstMode=$burstMode)")
        return process
    }

    /**
     * Mempool size (MB) for Max mode, from the phone's RAM: 300 (Core's default) at
     * 8 GB and up, 150 at 6 GB, otherwise the 50 in our generated bitcoin.conf.
     * A bigger mempool means better fee estimates and fewer missing transactions
     * when compact blocks arrive. Returns null to leave bitcoin.conf in charge,
     * including when the user has set their own maxmempool there.
     */
    private fun maxMempoolForDevice(dataDir: File): Int? {
        val confValue = try {
            dataDir.resolve("bitcoin.conf").readLines()
                .firstOrNull { it.trim().startsWith("maxmempool=") }
                ?.substringAfter("=")?.trim()?.toIntOrNull()
        } catch (_: Exception) { null }
        if (confValue != null && confValue != GENERATED_MAXMEMPOOL) return null

        val mem = android.app.ActivityManager.MemoryInfo()
        (getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager).getMemoryInfo(mem)
        // totalMem reads a little under the marketed size (12 GB shows as ~11.2 GiB).
        val gib = mem.totalMem / (1024.0 * 1024 * 1024)
        return when {
            gib >= 7.0 -> 300
            gib >= 5.0 -> 150
            else -> null
        }
    }

    /**
     * Restart bitcoind with different args for a mode change (Max <-> Low/Away).
     * Stops the current process via RPC, waits for exit, starts with new args.
     */
    suspend fun restartForMode(burstMode: Boolean) {
        val binaryPath = cachedBinaryPath ?: return
        val dataDir = cachedDataDir ?: return

        Log.i(TAG, "Restarting bitcoind for ${if (burstMode) "burst" else "max"} mode")
        updateNotification("Restarting...")
        isRestarting = true

        // Stop current process
        stopBitcoind()
        isRestarting = false

        // Start with new args
        val process = synchronized(processLock) {
            stopRequested = false
            startBitcoindProcess(binaryPath, dataDir, burstMode).also { bitcoindProcess = it }
        }
        _isRunning.value = true
        updateNotification("Running")
        // The supervisor of the previous process has returned; watch this one.
        serviceScope.launch { superviseBitcoind(process) }

        // Re-establish RPC connection for PowerModeManager
        val creds = ConfigGenerator.readCredentials(this@BitcoindService)
        if (creds != null) {
            // Wait for RPC to be ready (up to 10s)
            val rpc = BitcoinRpcClient(creds.first, creds.second)
            var ready = false
            for (i in 1..20) {
                try {
                    if (rpc.getBlockchainInfo() != null) {
                        ready = true
                        break
                    }
                } catch (_: Exception) {}
                delay(500)
            }
            if (ready) {
                powerModeManager?.setRpc(rpc)
                Log.i(TAG, "RPC reconnected after restart")
            } else {
                Log.w(TAG, "RPC not ready after restart")
            }
        }

        // Log stdout in background
        serviceScope.launch {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line -> Log.d(TAG, "bitcoind: $line") }
                }
            } catch (_: java.io.InterruptedIOException) {}
            catch (_: java.io.IOException) {}
        }
    }

    /**
     * Clear block-index "invalid" flags inherited from a previously-active
     * binary with stricter consensus rules.
     *
     * The BLOCK_FAILED flag lives in the datadir's block index, not in the
     * binary. If a stricter build (e.g. a BIP-110 / UASF reduced-data Knots
     * build) marks a mainnet block invalid, then the active binary is later
     * swapped for a non-enforcing one (e.g. Core v30), the new binary inherits
     * the verdict and refuses to sync past that block even though it would
     * accept the block under its own rules. reconsiderblock clears the flag
     * (block + ancestors + descendants) so sync resumes.
     *
     * A stricter binary can mark MANY blocks invalid (e.g. a mandatory-signaling
     * UASF rejects every non-signaling block), and those flags only surface as
     * blockers progressively, as the node downloads up to each one during
     * catch-up. So this runs for the service lifetime as a periodic healer, not
     * a one-shot: it keeps sweeping getchaintips for "invalid" branches and
     * clearing them. It does NOT stop when the chain first looks synced —
     * blocks==headers is true transiently during catch-up (in the lull after
     * consuming the known headers, before the next batch carrying the next
     * poisoned block arrives), so exiting there would strand a later blocker.
     * Instead it announces "synced" once and drops to a slow heartbeat sweep,
     * which also self-heals any future occurrence (e.g. another binary swap).
     * Safe on a clean index: getchaintips reports no invalid branches, nothing
     * is cleared, and the heartbeat stays quiet.
     */
    private suspend fun reconsiderInheritedInvalidBlocks(rpc: BitcoinRpcClient) {
        // Wait for RPC to finish warmup. During warmup the daemon returns
        // error -28, which call() surfaces as a NON-null {"_rpc_error":true}
        // object — so checking for non-null isn't enough, we must confirm a
        // real (non-error) result before issuing the sweep.
        var ready = false
        for (i in 1..60) {
            val info = rpc.getBlockchainInfo()
            if (info != null && !info.optBoolean("_rpc_error", false)) { ready = true; break }
            delay(1_000)
        }
        if (!ready) {
            Log.w(TAG, "reconsider: RPC not ready after 60s, skipping invalid-block sweep")
            return
        }

        var totalCleared = 0
        var announcedSynced = false
        while (currentCoroutineContext().isActive) {
            val info = rpc.getBlockchainInfo()
            if (info == null || info.optBoolean("_rpc_error", false)) { delay(10_000); continue }
            val blocks = info.optLong("blocks", 0)
            val headers = info.optLong("headers", 0)
            val ibd = info.optBoolean("initialblockdownload", true)

            var clearedThisPass = 0
            try {
                val result = rpc.call("getchaintips")
                val tips = if (result != null && !result.optBoolean("_rpc_error", false))
                    result.optJSONArray("value") else null
                if (tips != null) {
                    for (i in 0 until tips.length()) {
                        val tip = tips.getJSONObject(i)
                        if (tip.optString("status") == "invalid") {
                            val hash = tip.optString("hash")
                            val height = tip.optLong("height")
                            Log.w(TAG, "reconsider: invalid branch tip at $height ($hash) — clearing")
                            try {
                                rpc.call("reconsiderblock", JSONArray().apply { put(hash) })
                                clearedThisPass++
                                totalCleared++
                            } catch (e: Exception) {
                                Log.e(TAG, "reconsider: reconsiderblock failed for $hash: ${e.message}")
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "reconsider: getchaintips sweep failed: ${e.message}")
            }

            if (clearedThisPass > 0) {
                announcedSynced = false  // a new blocker appeared; not done
                Log.i(TAG, "reconsider: cleared $clearedThisPass invalid branch(es) (total $totalCleared), resuming sync")
                delay(8_000)  // let it reconnect/advance, then re-check soon
            } else {
                if (!ibd && blocks >= headers - 1 && !announcedSynced) {
                    announcedSynced = true
                    Log.i(TAG, "reconsider: chain synced ($blocks/$headers), $totalCleared invalid branch(es) cleared total")
                }
                // Slow heartbeat once synced; faster while still catching up so a
                // freshly-surfaced blocker is cleared promptly.
                delay(if (announcedSynced) 120_000 else 20_000)
            }
        }
    }

    /**
     * Waits for [first] to exit. When the app stopped or replaced it, returns. When it was
     * killed by the system (SIGKILL: Android 12+'s phantom process killer, or low memory),
     * records it, tells the user once how to avoid it, and starts bitcoind again after
     * 30 s, 2 min, 8 min; after three kills in a row the node stays stopped until the user
     * restarts it. Any other exit is logged and left alone, as before.
     */
    private suspend fun superviseBitcoind(first: Process) {
        var process = first
        var startedAt = SystemClock.elapsedRealtime()
        while (true) {
            val exitCode = withContext(Dispatchers.IO) { process.waitFor() }
            if (stopRequested || bitcoindProcess !== process) {
                Log.i(TAG, "bitcoind stopped or replaced by the app (exit: $exitCode)")
                return
            }
            _isRunning.value = false
            val uptimeMs = SystemClock.elapsedRealtime() - startedAt
            val reason = BitcoindExit.describe(exitCode)
            Log.w(TAG, "bitcoind exited unexpectedly: $reason after ${uptimeMs / 1000}s")
            if (!BitcoindExit.killedBySystem(exitCode)) {
                updateNotification("Stopped (exit: $exitCode)")
                return
            }
            recordKill()
            showKillHintOnce()
            restartsInARow = BitcoindExit.restartsSoFar(restartsInARow, uptimeMs)
            val wait = BitcoindExit.restartDelayMs(restartsInARow)
            if (wait == null) {
                Log.w(TAG, "bitcoind killed ${restartsInARow + 1} times in a row, not restarting")
                notifyAlert(
                    GAVE_UP_NOTIFICATION_ID, "Node stopped",
                    "Android stopped the node ${restartsInARow + 1} times in a row. Open Pocket Node to start it again.",
                    Intent(this, MainActivity::class.java)
                )
                // A start request is ignored while this instance is alive, so end it:
                // the next start from the app gets a fresh service.
                startOnNextOpen = true
                stopSelf()
                return
            }
            restartsInARow++
            updateNotification("Killed by Android, restarting in ${wait / 1000}s")
            delay(wait)
            val binaryPath = cachedBinaryPath ?: return
            val dataDir = cachedDataDir ?: return
            val burstMode = PowerModeManager.modeFlow.value != PowerModeManager.Mode.MAX
            process = try {
                synchronized(processLock) {
                    if (stopRequested || bitcoindProcess !== process) return
                    startBitcoindProcess(binaryPath, dataDir, burstMode).also { bitcoindProcess = it }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to restart bitcoind", e)
                updateNotification("Error: ${e.message}")
                return
            }
            startedAt = SystemClock.elapsedRealtime()
            Log.i(TAG, "bitcoind restarted after a kill ($restartsInARow/${BitcoindExit.MAX_RESTARTS})")
            _isRunning.value = true
            updateNotification("Running")
            ConfigGenerator.readCredentials(this)?.let { creds ->
                val rpc = BitcoinRpcClient(creds.first, creds.second)
                startNotificationUpdater(rpc)
                if (burstMode) serviceScope.launch {
                    // Low/Away keep the network off between bursts; a fresh bitcoind has it on
                    for (i in 1..60) {
                        val info = try { rpc.getBlockchainInfo() } catch (_: Exception) { null }
                        if (info != null && !info.has("_rpc_error")) {
                            powerModeManager?.onBitcoindRestarted()
                            break
                        }
                        delay(2000)
                    }
                }
            }
            val restarted = process
            serviceScope.launch {
                try {
                    restarted.inputStream.bufferedReader().useLines { lines ->
                        lines.forEach { line -> Log.d(TAG, "bitcoind: $line") }
                    }
                } catch (_: java.io.IOException) {}
            }
        }
    }

    /** Count and time of system kills, for the user and for bug reports. */
    private fun recordKill() {
        val prefs = getSharedPreferences("pocketnode_prefs", MODE_PRIVATE)
        prefs.edit()
            .putInt("bitcoind_kill_count", prefs.getInt("bitcoind_kill_count", 0) + 1)
            .putLong("bitcoind_last_kill_time", System.currentTimeMillis())
            .apply()
    }

    /**
     * One notification explaining the kill. Without the battery exemption it opens
     * Android's battery optimization list, where the user can pick Pocket Node (no
     * special permission needed); with it, it opens the background limits document.
     * Shown once for each of the two cases.
     */
    private fun showKillHintOnce() {
        val exempt = getSystemService(PowerManager::class.java)
            ?.isIgnoringBatteryOptimizations(packageName) == true
        val key = if (exempt) "kill_hint_shown_exempt" else "kill_hint_shown"
        val prefs = getSharedPreferences("pocketnode_prefs", MODE_PRIVATE)
        if (prefs.getBoolean(key, false)) return
        prefs.edit().putBoolean(key, true).apply()

        val text = if (exempt) {
            "Android stopped the node in the background. Tap for what else can keep it running."
        } else {
            "Android stopped the node in the background. Tap, then set Pocket Node to " +
                "\"Not optimized\" (or \"Unrestricted\") so it can keep running."
        }
        val intent = if (exempt) {
            Intent(Intent.ACTION_VIEW, Uri.parse(BACKGROUND_LIMITS_DOC))
        } else {
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        }
        notifyAlert(KILL_HINT_NOTIFICATION_ID, "Node stopped by Android", text, intent)
    }

    private fun notifyAlert(id: Int, title: String, text: String, intent: Intent) {
        val pendingIntent = PendingIntent.getActivity(
            this, id, intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = Notification.Builder(this, ALERT_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(id, notification)
    }

    private suspend fun stopBitcoind() {
        // Only ever wait on (or kill) the processes that exist now. A new service
        // instance may start a fresh bitcoind while this one is still waiting.
        val targets = synchronized(processLock) {
            stopRequested = true
            findBitcoindPids().toSet()
        }
        try {
            // Try graceful RPC shutdown first
            val creds = ConfigGenerator.readCredentials(this)
            if (creds != null) {
                val rpc = BitcoinRpcClient(creds.first, creds.second)
                rpc.stop()
                Log.i(TAG, "Sent RPC stop command")
            }
        } catch (e: Exception) {
            Log.w(TAG, "RPC stop failed, force killing", e)
        }

        // Wait for the process itself, not our handle to it: after an app restart
        // we attach to a running bitcoind and bitcoindProcess is null. Flushing the
        // chainstate on a phone can take well over 15s.
        if (!waitForBitcoindExit(STOP_TIMEOUT_MS, targets)) {
            bitcoindProcess?.destroyForcibly()
            findBitcoindPids().filter { it in targets }.forEach { android.os.Process.sendSignal(it, 9) }
            Log.w(TAG, "Force killed bitcoind after ${STOP_TIMEOUT_MS / 1000}s")
            waitForBitcoindExit(5_000, targets)
        }
        bitcoindProcess = null
    }

    /** PIDs of bitcoind processes running on our datadir (they run as our uid). */
    private fun findBitcoindPids(): List<Int> {
        val dataDir = File(filesDir, "bitcoin").absolutePath
        return File("/proc").listFiles()?.mapNotNull { dir ->
            val pid = dir.name.toIntOrNull() ?: return@mapNotNull null
            val cmd = try { File(dir, "cmdline").readText().replace('\u0000', ' ') } catch (_: Exception) { return@mapNotNull null }
            if (cmd.contains("libbitcoind") && cmd.contains("-datadir=$dataDir")) pid else null
        } ?: emptyList()
    }

    /**
     * True once bitcoind has exited, false if still running after [timeoutMs].
     * With [only], waits just for those PIDs; otherwise for any bitcoind on our datadir.
     */
    private suspend fun waitForBitcoindExit(timeoutMs: Long, only: Set<Int>? = null): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val pids = findBitcoindPids().let { all -> if (only == null) all else all.filter { it in only } }
            val alive = (only == null && bitcoindProcess?.isAlive == true) || pids.isNotEmpty()
            if (!alive) return true
            if (System.currentTimeMillis() > deadline) return false
            delay(500)
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_description)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
        manager.createNotificationChannel(
            NotificationChannel(ALERT_CHANNEL_ID, "Node alerts", NotificationManager.IMPORTANCE_DEFAULT)
                .apply { description = "Why the node stopped and what to do about it" }
        )
    }

    /**
     * Starts a coroutine that polls RPC every 30s and updates the
     * foreground notification with live node stats.
     */
    private var electrumAutoStartedInService = false

    private fun startNotificationUpdater(rpc: BitcoinRpcClient) {
        notificationJob?.cancel()
        electrumAutoStartedInService = false
        notificationJob = serviceScope.launch {
            while (isActive && _isRunning.value) {
                try {
                    val info = rpc.getBlockchainInfo()
                    if (info != null && !info.has("_rpc_error")) {
                        val height = info.optLong("blocks", 0)
                        lastBlockHeight = height.toInt()
                        getSharedPreferences("pocketnode_prefs", MODE_PRIVATE)
                            .edit().putInt("last_chain_height", lastBlockHeight).apply()
                        val headers = info.optLong("headers", 0)
                        val progress = info.optDouble("verificationprogress", 0.0)
                        val peers = rpc.getPeerCount()
                        val synced = progress > 0.9999

                        // Auto-start BWT when synced (if it was previously running)
                        if (synced && !electrumAutoStartedInService) {
                            val prefs = getSharedPreferences("pocketnode_prefs", MODE_PRIVATE)
                            if (prefs.getBoolean("electrum_was_running", true)) {
                                electrumAutoStartedInService = true
                                // BWT (Bitcoin Wallet Tracker) needs a synced node to index wallet history.
                                // Re-launch it automatically so the user's wallet is ready without manual action.
                                val bwt = ElectrumService(this@BitcoindService)
                                bwt.start(saveState = false)
                                Log.i(TAG, "Auto-started BWT from service (node synced)")
                            }
                            // Auto-start Lightning when synced (if enabled and was previously running)
                            val ldkEnabled = prefs.getBoolean("ldk_lightning_enabled", true)
                            if (ldkEnabled && prefs.getBoolean("lightning_was_running", false)) {
                                val crashCount = prefs.getInt("lightning_crash_count", 0)
                                if (lightningBreakerTripped()) {
                                    // lightning_was_running stays set, so a new version (which
                                    // resets the count) or a manual start brings Lightning back.
                                    Log.e(TAG, "Lightning crash circuit breaker: $crashCount consecutive crashes. Not auto-restarting until a manual start or an update.")
                                } else {
                                    val rpcUser = prefs.getString("rpc_user", "pocketnode") ?: "pocketnode"
                                    val rpcPass = prefs.getString("rpc_password", "") ?: ""
                                    if (rpcPass.isNotEmpty()) {
                                        Thread {
                                            try {
                                                com.pocketnode.lightning.LightningService.getInstance(this@BitcoindService).start(rpcUser, rpcPass)
                                                Log.i(TAG, "Auto-started Lightning from service (node synced, crash count: $crashCount)")
                                            } catch (e: Exception) {
                                                Log.e(TAG, "Failed to auto-start Lightning: ${e.message}")
                                            }
                                        }.start()
                                    }
                                }
                            }
                        }

                        // Read cached oracle price
                        val oraclePrefs = getSharedPreferences("oracle_cache", MODE_PRIVATE)
                        val oraclePrice = oraclePrefs.getInt("price", -1)

                        val currentMode = PowerModeManager.modeFlow.value
                        val modeLabel = "${currentMode.emoji} ${currentMode.notificationLabel}"
                        val torActive = com.pocketnode.tor.TorManager.enabledFlow.value &&
                                com.pocketnode.tor.TorManager.statusFlow.value == com.pocketnode.tor.TorManager.TorStatus.RUNNING
                        val torPrefix = if (torActive) "🧅 " else ""
                        val title = when {
                            synced -> "$torPrefix$modeLabel"
                            else -> "${torPrefix}⏳ Syncing"
                        }

                        val sb = StringBuilder()
                        sb.append("Block ${"%,d".format(height)}")
                        if (!synced) {
                            sb.append(" / ${"%,d".format(headers)}")
                            sb.append(" · ${"%.1f".format(progress * 100)}%")
                        }
                        sb.append(" · $peers peer${if (peers != 1) "s" else ""}")
                        if (oraclePrice > 0) {
                            sb.append(" · \$${"%,d".format(oraclePrice)}")
                        }
                        if (currentMode == PowerModeManager.Mode.AWAY) {
                            val nextBurst = PowerModeManager.nextBurstFlow.value
                            if (nextBurst > 0) {
                                val mins = ((nextBurst - System.currentTimeMillis()) / 60_000).coerceAtLeast(0)
                                sb.append(" · next sync ${mins}min")
                            }
                        }

                        updateNotification(title, sb.toString())
                    }
                } catch (e: Exception) {
                    Log.d(TAG, "Notification updater: ${e.message}")
                }
                // Poll faster while waiting for sync, then relax to 30s once synced
                delay(if (electrumAutoStartedInService) 30_000 else 5_000)
            }
        }
    }

    private fun buildNotification(title: String = "₿ Pocket Node", status: String): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(status)
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .build()
    }

    private fun updateNotification(status: String) {
        updateNotification("₿ Pocket Node", status)
    }

    private fun updateNotification(title: String, status: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(title, status))
    }
}
