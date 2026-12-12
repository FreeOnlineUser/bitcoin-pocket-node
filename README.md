# Bitcoin Pocket Node

**Bitcoin node in your pocket in under an hour.**

Turn any Android phone into a fully-validating Bitcoin full node. No server dependency, no ongoing tethering. Your phone becomes a sovereign Bitcoin node.

📖 **[Project overview and how chainstate copy works](https://freeonlineuser.github.io/bitcoin-pocket-node/)**

## ✅ Proven

- **Two proven bootstrap paths:** sync from home node (under 1 hour) or download from internet (3-6 hours, on-chain only)
- **Phone-to-phone and relay sharing:** scan a QR code, get a full node. Resume on failure. Works over WiFi or LAN
- **Every maintained Bitcoin Core version:** Core 30.4 (default), 31.2 and 32.1. One-tap switching, same chainstate
- **No thermal load:** phone shows no sign of load or overheat during normal operation
- ~13 GB total disk (11 GB chainstate + 2 GB pruned blocks). Optional: +13 GB for block filter index (Neutrino wallets only, not needed for Lightning)
- **Pure Kotlin Electrum server** with wallet tracking: balance, transactions, UTXOs all served from your own pruned node
- **Built-in Lightning wallet** powered by LDK: send, receive, BOLT12 offers, open/close channels, peer browser, QR codes
- **LNDHub API** for external Lightning wallets (BlueWallet)
- **P2P port** exposed on localhost:8333 for Neutrino-compatible wallets
- **Proactive prune recovery** re-downloads missed blocks on startup when node was offline
- **Full Tor integration** with one-tap toggle: routes bitcoind P2P, Lightning peers, and all HTTP calls through embedded Arti SOCKS proxy. Your ISP sees only Tor traffic. No Orbot needed.
- **Channel safety**: WAL checkpoint after every state change, Static Channel Backup (SCB) for recovery, circuit breaker for crash loops
- **Power modes**: Max (continuous), Low (15 min bursts), Away (60 min bursts) with auto-detect based on WiFi/cellular/battery
- **Channel probe scanner**: discover which Lightning nodes accept small channels before committing funds
- **Relay sharing**: pull chainstate from any Pocket Node over LAN, resume on failure, session progress tracking
- **Cooperative close fix**: configurable fee floor prevents force-closes over minor fee disagreements
- **Detailed balance view**: on-chain spendable, fee reserve, lightning, pending close, all accounted for

## Screenshots

*Running on a Pixel 7 Pro with GrapheneOS*

**First run**

<table>
<tr>
<td align="center" width="33%"><strong>Setup screen</strong></td>
<td align="center" width="33%"><strong>Setup checklist</strong></td>
<td align="center" width="33%"><strong>Version picker</strong></td>
</tr>
<tr>
<td><img src="docs/images/00-source-picker.jpg" width="200" alt="Choose snapshot source"></td>
<td><img src="docs/images/01-checklist.jpg" width="200" alt="Setup checklist all green"></td>
<td><img src="docs/images/11-version-picker.png" width="200" alt="Choose Bitcoin implementation"></td>
</tr>
</table>

**Node + On-chain wallet**

<table>
<tr>
<td align="center" width="25%"><strong>Node dashboard</strong></td>
<td align="center" width="25%"><strong>Electrum server</strong></td>
<td align="center" width="25%"><strong>BlueWallet connected</strong></td>
<td align="center" width="25%"><strong>BlueWallet wallet</strong></td>
</tr>
<tr>
<td><img src="docs/images/02-node-dashboard.jpg" width="200" alt="Node dashboard fully synced"></td>
<td><img src="docs/images/03-electrum-server.jpg" width="200" alt="Electrum server running with tracked wallets"></td>
<td><img src="docs/images/04-bluewallet-connected.jpg" width="200" alt="BlueWallet connected to localhost"></td>
<td><img src="docs/images/04-bluewallet-wallet.jpg" width="200" alt="BlueWallet wallet view"></td>
</tr>
</table>

**Lightning Wallet**

<table>
<tr>
<td align="center" width="25%"><strong>Dashboard</strong></td>
<td align="center" width="25%"><strong>Lightning wallet</strong></td>
<td align="center" width="25%"><strong>Watchtower + Seed</strong></td>
<td align="center" width="25%"><strong>Peer browser</strong></td>
</tr>
<tr>
<td><img src="docs/images/dashboard-home.png" width="200" alt="Dashboard with power modes"></td>
<td><img src="docs/images/lightning-wallet.png" width="200" alt="Lightning send/receive"></td>
<td><img src="docs/images/lightning-watchtower.png" width="200" alt="Watchtower active"></td>
<td><img src="docs/images/peer-browser.png" width="200" alt="Browse Lightning peers"></td>
</tr>
</table>

## How It Works

Three bootstrap paths. Pick whichever suits your situation:

### 📱 Path 1: Copy from a Trusted Pocket Node or Relay (under 1 hour)
1. Someone sharing the freedom opens Share, which shows a QR code
2. You scan it (or enter the IP manually)
3. Chainstate transfers directly over WiFi or LAN. Resume on failure.
4. **Full node with Lightning.** No home node needed. Zero accounts, zero servers.

### ⚡ Path 2: Sync from Your Home Node (under 1 hour)
1. App connects to your home node (Umbrel, Start9, any Bitcoin node) via SSH
2. Briefly stops bitcoind, archives chainstate + block index
3. Downloads the archive (~11 GB), extracts, starts bitcoind
4. **Full node at chain tip.** Optionally includes block filters for Neutrino wallets.

### 🔒 Path 3: Download from Internet (AssumeUTXO) (3-6 hours)
1. Download a UTXO snapshot (~9 GB) from utxo.download
2. App loads it via `loadtxoutset` (cryptographically verified by Bitcoin Core)
3. Phone syncs forward from the snapshot height (~30 min to load, 2-5 hours to reach tip)
4. Background validation confirms everything independently from genesis

> **Note:** Lightning (LDK) works immediately on all paths. Block filter indexes (~13 GB) are optional and only needed for Neutrino wallet connections (Zeus).

See [Direct Chainstate Copy](docs/direct-chainstate-copy.md) for a detailed comparison.

## Version Selection

One build of each Bitcoin Core major version still maintained upstream, with one-tap switching. They differ only in relay / OP_RETURN policy. Your choice is never changed for you; a version only leaves the app when Bitcoin Core stops maintaining it, and the release notes say so first.

| Implementation | Size | Policy |
|---|---|---|
| **Bitcoin Core 30.4** (default) | 8.5 MB | Permissive: larger OP_RETURN data allowed |
| **Bitcoin Core 31.2** | 10 MB | Permissive: larger OP_RETURN data allowed |
| **Bitcoin Core 32.1** | 10 MB | Permissive: larger OP_RETURN data allowed |

All share the same chainstate format. Switch without re-syncing. Tap "Change" on the dashboard, confirm, and the node restarts with the new binary.

See [Version Selection Design](docs/VERSION-SELECTION.md) for details.

## Features

- **Three Bitcoin Core versions** with one-tap switching: Core 30.4 (default), 31.2 and 32.1
- **Two proven bootstrap paths:** home node or internet download (phone-to-phone built, untested)
- **Pure Kotlin Electrum server** purpose-built for pruned nodes: the only Electrum server that works with `prune=2048`. Balances from the UTXO set, transaction history persisted forever (survives pruning), unsolicited notifications push new transactions to BlueWallet in real time
- **Built-in Lightning node** powered by LDK (send, receive, channels, peer browser, seed backup/restore with automatic fund recovery)
- **LNDHub API** on localhost:3000 for external wallet connectivity (BlueWallet)
- **P2P port** exposed on localhost:8333 for Neutrino-compatible wallets
- **Wallet birthday recovery:** automatic fund discovery on seed restore via UTXO scan with live progress, instant restore for wallets with saved birthday
- **Home node watchtower** with automatic channel protection via LDK-to-LND bridge over Tor
- **Full Tor privacy** with one toggle: bitcoind peers, Lightning peers (with stream isolation), HTTP API calls, and watchtower all route through embedded Arti SOCKS proxy. 🧅 indicators on all screens when active
- **BOLT12 support:** send to offers, create reusable offers, variable-amount offers
- **QR codes:** generate on receive, scan with camera on send (CameraX + ZXing, no Google Play)
- **Sovereign price discovery** using UTXOracle (BTC/USD from on-chain data, no exchange APIs). The Kotlin port is [tested against the original Python](docs/UTXORACLE-PARITY.md)
- **Mempool viewer** with fee estimates, projected blocks, and transaction search
- **Wallet tracking** with history recovery from mempool.space, transaction hex caching, and gap limit discovery
- **BlueWallet integration** tested: balance display, transaction history, pull-to-refresh all working on pruned node
- **Snapshot validation** checks block hash before loading, auto-redownloads if wrong
- **Non-blocking snapshot load** with progress tracking
- **Network-aware sync** with automatic power mode detection
- **VPN-aware networking:** Detects actual connection type behind VPN (cellular vs WiFi)
- **Data budgets** for WiFi and cellular
- **Power modes:** Max Data, Low Data, Away Mode with burst sync for mobile efficiency
- **Auto data mode:** detects WiFi/cellular and charging state, adjusts automatically
- **Auto-start on boot**
- **Secure node pairing** with restricted SFTP account (no access to your bitcoin data)
- **Setup checklist** with auto-detection of completed steps
- **Live dashboard** showing block height, sync progress, peers, mempool, disk usage
- **Partial mempool** (50 MB) with persistence across restarts (survives nightly reboot)
- **Embedded Tor** (Arti 0.39.0) with one-tap toggle: routes bitcoind P2P, Lightning peers (stream-isolated), HTTP API calls, and watchtower through SOCKS proxy. No Orbot dependency. Persists across force-kill. 🧅 indicators on notification, badges, peer browser, and connected peers dialog

## Snapshot Sources

### From Your Node (LAN)

#### Direct Chainstate Copy (fastest)
The app connects to your home node via SSH, briefly stops bitcoind, and copies:
- `chainstate/` (the UTXO set, ~11 GB)
- `blocks/index/` (block metadata, ~2 GB)
- `blocks/xor.dat` (block file obfuscation key)
- Tip block/rev files (latest block data)

Total transfer ~13 GB over LAN (~5 min). Node operational in under an hour including setup.

#### AssumeUTXO Snapshot
1. Generates a UTXO snapshot using `dumptxoutset rollback`
2. Downloads via SFTP over LAN (~5 min for 9 GB)
3. Loads via `loadtxoutset`

The app tries saved `pocketnode` SFTP credentials first. If a snapshot already exists on the server, no admin credentials are needed.

### From Internet
Download from `https://utxo.download/mainnet-910000-utxos.dat` (9 GB) by default, or any URL you enter. Same `loadtxoutset` flow, just a different download source. The snapshot is cryptographically verified against the block hash compiled into Bitcoin Core before loading.

**Note:** Lightning (LDK) works immediately on this path. Block filters (~13 GB) are optional and only needed for Neutrino wallet connections (Zeus).

## Architecture

```
┌───────────────────────────────────────────────────────┐
│                Android App (Kotlin)                   │
│                                                       │
│  ┌──────────┐  ┌───────────┐  ┌───────────┐          │
│  │Chainstate│  │  Network  │  │   Sync    │          │
│  │ Manager  │  │  Monitor  │  │ Controller│          │
│  └────┬─────┘  └─────┬─────┘  └─────┬─────┘          │
│       │              │              │                 │
│  ┌────┴──────────────┴──────────────┴──────────────┐  │
│  │  bitcoind (ARM64), user selects:                │  │
│  │  Core 30.4 (default) | 31.2 | 32.1             │  │
│  │  Foreground service, local RPC                  │  │
│  │  Tor mode: -proxy=127.0.0.1:9050 -onlynet=onion│  │
│  └────────────────┬────────────────────────────────┘  │
│                   │ RPC                               │
│      ┌────────────┼────────────┐                      │
│      │            │            │                      │
│  ┌───┴──────┐ ┌───┴──────┐ ┌──┴───────────┐          │
│  │ Electrum │ │ ldk-node │ │   UTXOracle  │          │
│  │  :50001  │ │(in-proc) │ │  price feed  │          │
│  └───┬──────┘ └───┬──────┘ └──────────────┘          │
│      │            │                                   │
│      │     ┌──────┴───────┐   ┌────────────────────┐  │
│      │     │  LNDHub API  │   │  Embedded Arti 🧅  │  │
│      │     │   :3000      │   │  SOCKS :9050       │  │
│      │     └──────┬───────┘   │  All traffic when  │  │
│      │            │           │  Tor enabled        │  │
│      │            │           └────────────────────┘  │
└──────┼────────────┼───────────────────────────────────┘
       │            │
  BlueWallet    BlueWallet
  (on-chain)    (Lightning)
```

## Security Model

### Node Pairing (SSH Setup)
When you pair with your home node, the app creates a restricted `pocketnode` user:

- **SFTP-only.** Cannot run commands, no shell access
- **Chroot jailed.** Can only see `/home/pocketnode/`, nothing else
- **Zero data access.** Cannot read your bitcoin data directory, wallet, configs, or logs
- **Root-owned copy scripts** bridge the gap, copying only snapshot files to the SFTP location

Admin SSH credentials are **never saved** (username is saved for pre-fill convenience). Always prompted, used once, discarded.

You can view the pocketnode credentials and **fully remove access** from the app at any time.

### Snapshot Verification
- Snapshots are verified against block hashes **compiled into the Bitcoin Core binary**
- The app also validates the snapshot file header before attempting to load
- A tampered or wrong-height snapshot is rejected before any data is used
- Background IBD independently validates everything from genesis (AssumeUTXO path)

### Android Security
- `network_security_config.xml` allows cleartext HTTP to `127.0.0.1` (local RPC) and `.onion` domains (Tor provides encryption)
- bitcoind runs as `libbitcoind.so` in `jniLibs/` for GrapheneOS W^X compliance
- No internet-facing ports. RPC and Electrum server are both localhost only
- When Tor enabled, all outbound connections route through embedded Arti SOCKS proxy with stream isolation

### Verifying a Release
Each GitHub release comes with a `SHA256SUMS` file next to the APK. After downloading both into the same folder:

```bash
sha256sum -c SHA256SUMS          # Linux
shasum -a 256 -c SHA256SUMS      # macOS
```

The release notes also give the SHA-256 of the signing certificate; `apksigner verify --print-certs` on the APK must
show the same value. Maintainers create the file with `./scripts/release-checksums.sh <apk>` before uploading.

## Lightning Support

Built-in Lightning wallet powered by [LDK](https://lightningdevkit.org/) (ldk-node 0.7.0). Runs in-process, connects to your local bitcoind via RPC. No external apps needed.

### How It Works
1. Start your Bitcoin node and wait for sync
2. Open the Lightning wallet from the dashboard
3. Fund your on-chain wallet (receive bitcoin to the displayed address)
4. Browse peers (Most Connected, Largest, or search) and open a channel
5. Send and receive Lightning payments

### Architecture

```
bitcoind ← RPC → ldk-node (in-process)
                    │
            ┌───────┴────────┐
            │                │
      Built-in UI      LNDHub API (:3000)
      (send/receive/        │
       channels)       External wallets
                       (BlueWallet)
```

**Why LDK?** Earlier versions used Zeus with embedded LND, which required BIP 157/158 block filters and had a NODE_NETWORK service bit limitation with pruned nodes. LDK connects via RPC directly, so pruned nodes work natively. No service bit checks, no cross-app restrictions, no duplicate sync engine.

### External Wallet Support

The app runs an LNDHub-compatible API server on localhost:3000. Connect BlueWallet in LNDHub mode to use your Lightning node from another app on the same phone.

### Peer Discovery

Built-in peer browser using mempool.space API. Browse nodes by:
- **Most Connected:** highest channel count
- **Largest:** biggest total capacity
- **Search:** find nodes by name or pubkey

## Target Platform

- **OS:** Android 7+ (tested on GrapheneOS, EMUI, Samsung OneUI)
- **Hardware:** Any ARM64 device (tested on Pixel, Samsung, Huawei)
- **Default:** Bitcoin Core 30.4, the oldest major still maintained upstream
- **Also bundled:** Bitcoin Core 31.2 and 32.1 (user selects from dashboard)
- Core 29 left the app when it reached end of life with Core 32.1 (October 2026); a saved 29 choice moves to 30.4
- **AssumeUTXO heights:** 840k (upstream) + 880k, 910k (910k backported from Core 30; Core 30 and 31 carry it natively, 31 also has 935k)

## Building

### Prerequisites
- macOS or Linux build machine
- Android SDK + NDK r27
- JDK 17
- Bitcoin Core 30.4, 31.2 and 32.1 sources (stock tags, plus the Android fdsan patch)

### Build the native libraries
The repository carries the built libraries in `app/src/main/jniLibs/arm64-v8a/`, so the app builds without this step.
To rebuild them from source and compare hashes, run `scripts/native/build.sh` (needs Docker on x86_64). See
[docs/NATIVE-LIBS.md](docs/NATIVE-LIBS.md) for what each library is built from, and
[docs/cross-compile-android.md](docs/cross-compile-android.md) and
[docs/ldk-node-android-build.md](docs/ldk-node-android-build.md) for the details of the bitcoind and ldk-node builds.

### Build the Android app
```bash
export ANDROID_HOME=/path/to/android-sdk
export JAVA_HOME=/path/to/jdk-17
./gradlew assembleDebug
```

### Install
```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## App Structure

```
app/src/main/java/com/pocketnode/
├── service/
│   ├── BitcoindService.kt      # Foreground service managing bitcoind
│   ├── ElectrumService.kt      # Electrum server lifecycle management
│   ├── SyncController.kt       # Network-aware sync pause/resume
│   ├── BatteryMonitor.kt       # Battery level monitoring
│   ├── BootReceiver.kt         # Auto-start on device boot
│   └── WatchtowerManager.kt    # Watchtower service lifecycle
├── lightning/
│   ├── LightningService.kt     # ldk-node singleton wrapper (start/stop, state)
│   ├── PaymentManager.kt       # Send payments, routing fee budget, retry logic
│   ├── PaymentTracker.kt       # Live route tracking, hop display, attempt history
│   ├── ChannelManager.kt       # Channel open/close operations
│   ├── OnchainWallet.kt        # On-chain send/sweep, address management
│   ├── RecoveryManager.kt      # Seed backup/restore, recovery scan, chain state
│   ├── NodeDirectory.kt        # Peer directory and node info
│   ├── LndHubServer.kt         # LNDHub-compatible API server (:3000)
│   ├── WatchtowerBridge.kt     # LDK-to-LND watchtower push via Brontide
│   ├── WatchtowerNative.kt     # JNA bindings to native Rust watchtower client
│   ├── WalletRecoveryService.kt # Background wallet recovery
│   └── Bip39.kt                # Pure Kotlin BIP39 (mnemonic <-> entropy)
├── electrum/
│   ├── ElectrumServer.kt       # Electrum protocol TCP server
│   ├── ElectrumMethods.kt      # RPC method handlers (pruned-node tx fallbacks)
│   ├── AddressIndex.kt         # Descriptor wallet, UTXO cache, tx hex cache
│   ├── HistoryRecovery.kt      # mempool.space history recovery with gap limit
│   └── SubscriptionManager.kt  # Address/header subscription notifications
├── mempool/
│   ├── MempoolService.kt       # Local mempool monitoring
│   ├── GbtGenerator.kt         # Block template generation
│   ├── GbtResult.kt            # Block template result types
│   ├── MempoolEntry.kt         # Mempool transaction entry
│   ├── ProjectedBlockInfo.kt   # Projected block fee info
│   ├── ThreadAcceleration.kt   # CPFP/RBF acceleration detection
│   └── ThreadTransaction.kt    # Transaction thread grouping
├── power/
│   └── PowerModeManager.kt     # Max/Low/Away modes, burst sync, network holds
├── network/
│   └── NetworkMonitor.kt       # WiFi/cellular/VPN detection + data tracking
├── snapshot/
│   ├── ChainstateManager.kt    # AssumeUTXO snapshot flow
│   ├── SnapshotManager.kt      # Snapshot state management
│   ├── BlockFilterManager.kt   # Lightning block filter copy/remove
│   ├── NodeSetupManager.kt     # SSH setup + teardown
│   ├── NodeConnectionManager.kt # Remote node connection management
│   └── SnapshotDownloader.kt   # SFTP download with progress
├── share/
│   ├── ShareServer.kt          # Phone-to-phone chainstate sharing (server)
│   └── ShareClient.kt          # Phone-to-phone chainstate sharing (client)
├── ssh/
│   └── SshUtils.kt             # Shared SSH/SFTP utilities
├── rpc/
│   └── BitcoinRpcClient.kt     # Local bitcoind JSON-RPC
├── notification/
│   └── TransactionNotificationManager.kt # Transaction push notifications
├── tor/
│   ├── TorManager.kt           # Arti lifecycle, SOCKS proxy, persistent preference
│   └── TorAwareHttp.kt         # Routes OkHttp through SOCKS, .onion URL mapping
├── storage/
│   └── WatchListManager.kt     # Address watch list persistence
├── ui/
│   ├── PocketNodeApp.kt        # Navigation + top-level routing
│   ├── NodeStatusScreen.kt     # Main dashboard
│   ├── LightningScreen.kt      # Lightning management (channels, watchtower)
│   ├── SetupChecklistScreen.kt # Config mode setup wizard
│   ├── SnapshotSourceScreen.kt # Source picker
│   ├── SnapshotProgressScreen.kt # Snapshot load progress
│   ├── ChainstateCopyScreen.kt # Chainstate copy progress (4-step flow)
│   ├── ConnectWalletScreen.kt  # RPC / Electrum / LNDHub connection guide
│   ├── BlockFilterUpgradeScreen.kt # Lightning block filter management
│   ├── WatchtowerScreen.kt     # Home node watchtower setup
│   ├── DataUsageScreen.kt      # Data usage breakdown
│   ├── NetworkSettingsScreen.kt # Cellular/WiFi budgets
│   ├── NodeAccessScreen.kt     # View/remove node access
│   ├── NodeConnectionScreen.kt # Remote node connection setup
│   ├── NodeSetupScreen.kt      # Initial node setup
│   ├── NearbyNodeScreen.kt     # Discover nearby nodes
│   ├── ShareScreen.kt          # Phone-to-phone sharing UI
│   ├── InternetDownloadScreen.kt # HTTPS snapshot download
│   ├── PowerModeSelector.kt    # Three-segment power mode toggle + burst banner
│   ├── lightning/
│   │   ├── LightningPayScreen.kt   # Lightning Pay home (send/receive)
│   │   ├── SendPaymentScreen.kt    # Pay BOLT11/BOLT12, route tree display
│   │   ├── SendOnchainScreen.kt    # On-chain send/sweep
│   │   ├── ReceivePaymentScreen.kt # Generate invoices
│   │   ├── PaymentHistoryScreen.kt # Payment list
│   │   ├── OpenChannelScreen.kt    # Open channel to peer
│   │   ├── PeerBrowserScreen.kt    # Browse/search Lightning peers
│   │   ├── SeedBackupScreen.kt     # BIP39 seed view and restore
│   │   ├── QrCode.kt              # QR code generation (ZXing)
│   │   └── QrScannerScreen.kt     # Camera QR scanner (CameraX + ZXing)
│   ├── mempool/
│   │   ├── MempoolScreen.kt            # Mempool viewer
│   │   ├── MempoolViewModel.kt         # Mempool state management
│   │   ├── FeeEstimatePanel.kt         # Fee rate visualization
│   │   ├── TransactionSearchScreen.kt  # Transaction lookup
│   │   └── TransactionSearchViewModel.kt # Search state management
│   └── components/
│       ├── NetworkStatusBar.kt      # Sync status banner
│       ├── FairTradeCard.kt         # Fair trade info display
│       ├── OracleCard.kt            # UTXOracle price display
│       └── AdminCredentialsDialog.kt # SSH creds prompt
├── oracle/
│   └── UTXOracle.kt            # Sovereign price discovery from on-chain data
└── util/
    ├── ConfigGenerator.kt      # Mobile-optimized bitcoin.conf
    ├── BinaryExtractor.kt      # Version selection, 2 bundled bitcoind binaries
    ├── UpdateChecker.kt         # GitHub release update checker
    └── SetupChecker.kt         # Auto-detect completed setup steps
```

## Documentation

- [Build Guide](docs/build-android-arm64.md)
- [Native Libraries: sources, hashes, rebuilding](docs/NATIVE-LIBS.md)
- [Cross-Compile Guide](docs/cross-compile-android.md)
- [ldk-node Android Build](docs/ldk-node-android-build.md)
- [Tor Integration](docs/tor-integration.md)
- [Chainparams Patch](docs/chainparams-patch.md)
- [Direct Chainstate Copy](docs/direct-chainstate-copy.md)
- [Snapshot Testing](docs/snapshot-testing.md)
- [Umbrel Integration](docs/umbrel-integration.md)
- [Block Filter Design](docs/BLOCK-FILTER-DESIGN.md)
- [Block Index Consistency](docs/BLOCK-INDEX-CONSISTENCY.md)
- [Version Selection Design](docs/VERSION-SELECTION.md)
- [BIP 110 Research](docs/BIP110-RESEARCH.md)
- [LDK Research](docs/LDK-RESEARCH.md)
- [Watchtower Mesh Design](docs/WATCHTOWER-MESH.md)
- [LDK-to-LND Watchtower Bridge](docs/LDK-WATCHTOWER-BRIDGE.md)
- [Desktop Port Design](docs/DESKTOP-PORT.md)
- [Power Modes Design](docs/POWER-MODES.md)
- [Background Limits](docs/BACKGROUND-LIMITS.md): when Android kills the node, and what to do
- [Pruned Node Risk Analysis](docs/PRUNED-NODE-RISK-ANALYSIS.md)
- [LDK Upstream Contribution](docs/LDK-UPSTREAM-CONTRIBUTION.md)
- [LDK Anchor Downgrade Bug](docs/LDK-ANCHOR-DOWNGRADE-BUG.md)
- [Ark Integration Plan](docs/ARK-INTEGRATION.md)
- [Built-in Tor Design](docs/BUILT-IN-TOR.md)
- [iOS Port Feasibility](docs/IOS-PORT.md)
- [Phone-to-Phone Sharing](docs/PHONE-TO-PHONE.md)
- [Measuring a Node on a Phone](docs/MEASURING.md)
- [Contributing](CONTRIBUTING.md)

## Roadmap

- **LDK upstream contribution:** improving the watchtower API in rust-lightning ChannelMonitor ([#813](https://github.com/lightningdevkit/ldk-node/issues/813)). Retention-list foundation pushed to the rust-lightning Forgejo, awaiting review.
- **Upstream PRs:** corepc [#533](https://git.rust-bitcoin.org/rust-bitcoin/corepc/pulls/533) (bitreq SOCKS5 — **merged**), rust-lightning [#4453](https://git.rust-bitcoin.org/lightningdevkit/rust-lightning/pulls/4453) (watchtower justice-tx API — active on Forgejo), ldk-node [#822](https://github.com/lightningdevkit/ldk-node/pull/822) (wallet birthday — superseded by upstream [#884](https://github.com/lightningdevkit/ldk-node/pull/884))
- **Desktop port:** Same app on Linux, macOS, Windows via Compose Multiplatform. See [design doc](docs/DESKTOP-PORT.md)
- **iOS port:** Burst sync + watchtower + in-process LDK make iOS viable. See [feasibility analysis](docs/IOS-PORT.md)

## Tested On

| Device | SoC | OS | Result |
|--------|-----|----|--------|
| Pixel 9 | Tensor G4 | GrapheneOS | ✅ Full stack: chainstate copy, LDK Lightning, all features verified |
| Samsung Galaxy Z Fold | Snapdragon | Android | ✅ Dual-pane foldable layout working, IBD syncing |
| Huawei Mate 20 Lite | Kirin 710 | EMUI | ✅ Clean install, IBD syncing from genesis |
| Pixel 9 | Tensor G4 | GrapheneOS | ✅ Lightning send/receive verified, 7-day uptime confirmed by independent tester |

## Known Issues

- The bitcoind binaries are 4 KB page aligned. Devices that use 16 KB pages are untested.
- The AssumeUTXO (snapshot download) path has not been run end to end on Core 30 and later.

## License

MIT
