# Native libraries

The APK carries native code that the Kotlin source does not show. This page lists
every native library in it, what it is built from, and how to rebuild it and get
the same file.

## Libraries built for this app

They live in `app/src/main/jniLibs/arm64-v8a/` and are committed as binaries.

| File | What it is | Source | Commit |
|------|------------|--------|--------|
| `libbitcoind_v30.so` | Bitcoin Core 30.4 daemon | [bitcoin/bitcoin](https://github.com/bitcoin/bitcoin) tag `v30.4` + `fdsan.py` | `5cd4411542f3fd9c2f6e42af5c52c1a2b21506f6` |
| `libbitcoind_v31.so` | Bitcoin Core 31.2 daemon | bitcoin/bitcoin tag `v31.2` + `fdsan.py` | `241537a697561d1748909744069f1382aa15827f` |
| `libbitcoind_v32.so` | Bitcoin Core 32.1 daemon | bitcoin/bitcoin tag `v32.1` + `fdsan.py` | `f0de87f040621468b956f01f526a43a010310501` |
| `libldk_node.so` | Lightning node and wallet. Holds the keys. | [FreeOnlineUser/ldk-node](https://github.com/FreeOnlineUser/ldk-node), branch `watchtower-bridge-v2` | `0128c3cb16a162c3cc98a0d105aadaab6ead42bd` |
| `libldk_watchtower_client.so` | Watchtower client and Tor (Arti 0.49) | [FreeOnlineUser/ldk-watchtower-client](https://github.com/FreeOnlineUser/ldk-watchtower-client), branch `main` | `e6282e2231fdde83877adfdebfdc9c4e9973b258` |
| `libc++_shared.so` | C++ runtime bitcoind links to | Android NDK r27c (27.2.12479018), copied unchanged | |

SHA-256 of each file:

```
f1ab5a67932c0afbf327fe75d856026cd28231d849976c6b76c4fadb602494d5  libbitcoind_v30.so
ac776138c58195fe89f8995642c9dc39887170d68bbf7d13db1732106ca5ff42  libbitcoind_v31.so
37adcc03aaded11b041ac4058032c431b559583f320548208411a90c87a1a38a  libbitcoind_v32.so
eed87f97db07e12246be238b3c0a5bca9264a236e0eea95034aaa052bd1caf9b  libldk_node.so
75bcd80bb1adba81c9f8124ddb1a1e6f636a9af5cac42fd83e68aaab5c3ea391  libldk_watchtower_client.so
f9992c4ba6b7c5a716e3a202fceb1ce029d6a2b0605838ac6b3219f489dd7970  libc++_shared.so
```

The same list is in `scripts/native/SHA256SUMS`, and a unit test
(`NativeLibsTest`) fails if a bundled file does not match it.

## Rebuilding them

```bash
scripts/native/build.sh
```

This needs Docker on an x86_64 machine and nothing else. It builds a toolchain
image, builds each library in a fresh container from the commit in the table,
writes the results to `scripts/native/out/`, and prints for each one whether it is
the same as the bundled file. Name targets to build only some:
`scripts/native/build.sh ldk-node wtclient`.

A full run takes about 45 minutes on a six-core desktop from 2018. The image is
about 5 GB.

What the recipe pins:

| Input | Version | Pinned by |
|-------|---------|-----------|
| Base image | Debian 12 (bookworm) slim | image digest |
| Android NDK | r27c (27.2.12479018): clang, lld, libc++, llvm-strip | SHA-256 of the download |
| Rust | 1.95.0, target `aarch64-linux-android` | version; rustup-init by SHA-256 |
| Boost | 1.81.0, headers | SHA-256 of the tarball |
| libevent | 2.1.12 | SHA-256 of the tarball |
| Bitcoin Core | release tags | commit hash, checked after the clone |
| ldk-node fork, watchtower client | fixed commits | commit hash; crates by the committed `Cargo.lock` (`cargo build --locked`) |

The Debian packages (git, cmake, make, python3, gcc) are not pinned beyond the
base image. They drive the build or compile Rust build scripts that run on the
build machine; none of them compiles code that ends up in a library.

Source and dependency paths are fixed inside the container (`/src`, `/opt/cargo`,
`/opt/android-deps`). Some of those paths end up inside the libraries, in panic
and assertion messages, so a build outside the container, with other paths, gives
a different file even from the same source.

Two full runs of the recipe gave identical files for all six libraries.

## What the scripts are

- `Dockerfile`: the toolchain image.
- `build-deps.sh`: Boost headers and libevent, run while the image is built.
- `build-bitcoind.sh VERSION`: clones the tag, checks the commit, applies
  `fdsan.py`, builds and strips the daemon.
- `fdsan.py`: the only change to Bitcoin Core. See [cross-compile-android.md](cross-compile-android.md).
- `build-rust.sh ldk-node|wtclient`: fetches the commit and runs `cargo build --locked`.
- `build.sh`: runs the above in Docker and compares the output with `jniLibs`.

## Libraries that come from dependencies

Two more native libraries are in the APK. They are not in this repository; Gradle
takes them from published Maven artifacts.

| File | From |
|------|------|
| `libjnidispatch.so` | `net.java.dev.jna:jna:5.12.0` (JNA, used to call the two Rust libraries) |
| `libimage_processing_util_jni.so` | AndroidX CameraX (QR scanning) |

## When a library changes

1. Change the commit in `build-rust.sh` or `build-bitcoind.sh`.
2. Run `scripts/native/build.sh` for that target twice; both runs must give the
   same SHA-256.
3. Copy the file from `scripts/native/out/` to `app/src/main/jniLibs/arm64-v8a/`,
   update `scripts/native/SHA256SUMS` and the table above, and commit them together.
4. For `libldk_node.so`, regenerate the Kotlin bindings from the new library
   ([ldk-node-android-build.md](ldk-node-android-build.md)).
