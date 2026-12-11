# Building ldk-node for Android (ARM64)

`libldk_node.so` is the Lightning node and the on-chain wallet. It is built from a
fork of ldk-node, <https://github.com/FreeOnlineUser/ldk-node>, branch
`watchtower-bridge-v2`. The recipe is in `scripts/native/` and runs in Docker:

```bash
scripts/native/build.sh ldk-node
```

[NATIVE-LIBS.md](NATIVE-LIBS.md) gives the exact commit and SHA-256 and explains
how to check them. The build is `cargo build --locked --profile release-smaller
--features uniffi --target aarch64-linux-android`, with the `Cargo.lock` committed
on the branch. The library is not stripped.

## What the fork adds to upstream ldk-node

- **Watchtower bridge**: exports justice data so the app can hand it to an LND tower
- **Tor**: `set_tor_proxy()` routes peer connections and HTTP calls through a SOCKS proxy
- **Cooperative close feerate**: `close_channel_with_target_feerate()` for anchor channels
- **PeerDetails.supportsAnchors**: exposed from the peer's init features
- **Wallet birthday** and a restore of the on-chain wallet from the blocks that hold its coins
- **Send-all estimate**: `estimate_send_all_amount()`

The branch sits on upstream commit `804f00f`; `git log 804f00f..watchtower-bridge-v2`
on the fork lists every commit.

## Kotlin bindings

The app talks to the library through UniFFI. The generated bindings are committed
at `app/src/main/java/org/lightningdevkit/ldknode/ldk_node.kt` and loaded through
JNA; there is no AAR. To regenerate them from a built library, in a checkout of
the fork at the same commit:

```bash
cargo run --manifest-path bindings/uniffi-bindgen/Cargo.toml generate \
  bindings/ldk_node.udl --language kotlin --out-dir /tmp/ldk-bindgen \
  --lib-file /path/to/libldk_node.so
cp /tmp/ldk-bindgen/org/lightningdevkit/ldknode/ldk_node.kt \
  app/src/main/java/org/lightningdevkit/ldknode/ldk_node.kt
```

The output for the bundled library is byte for byte the committed file, which is a
second way to check that the bindings and the library belong together.

When changing the fork, check before shipping that the exported `uniffi_*` symbols
are the ones expected (`llvm-nm -D --defined-only libldk_node.so`) and that the
diff of `ldk_node.kt` contains only the intended API change.

## Key types in the bindings

| Rust type | Kotlin type | Notes |
|-----------|-------------|-------|
| `SocketAddress` | `String` | Typedef, pass as `"127.0.0.1:9050"` |
| `PublicKey` | `String` | Hex-encoded 33-byte pubkey |
| `NodeId` | `String` | Same as PublicKey |
| `NetworkGraph` | `NetworkGraph` (class) | Has `.node(nodeId)` for alias lookup |
| `PeerDetails` | `PeerDetails` (data class) | nodeId, address, isConnected, supportsAnchors, isPersisted |

## Troubleshooting

### "no FFI symbols" / unresolved references in Kotlin
The library was built without `--features uniffi`.

### Checksum mismatch at runtime
The library and the Kotlin bindings are out of sync. Regenerate the bindings from
the same commit the library was built from. The UniFFI checksums are compiled into
both sides.

### MutexGuard not Send across await
When adding async code in `connection.rs` or similar, copy values out of a Mutex
into locals before an `.await`. A MutexGuard cannot be held across a yield point.

### "WalletKeysManager" vs "KeysManager"
ldk-node's `KeysManager` is a type alias for `WalletKeysManager`, not
`lightning::sign::KeysManager`. Use `crate::types::KeysManager` in ldk-node code.
