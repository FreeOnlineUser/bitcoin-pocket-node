# Building bitcoind for Android (ARM64)

The app bundles one bitcoind per maintained Bitcoin Core major version, as
`libbitcoind_v30.so`, `libbitcoind_v31.so` and `libbitcoind_v32.so` (Android only
extracts files named `lib*.so`). Each is the upstream release tag plus one small
patch, cross-compiled with the Android NDK.

The recipe is in `scripts/native/` and runs in Docker:

```bash
scripts/native/build.sh bitcoind-30.4 bitcoind-31.2 bitcoind-32.1
```

[NATIVE-LIBS.md](NATIVE-LIBS.md) lists the source commit and SHA-256 of each
library and explains how to check them. This page explains why the build looks
the way it does.

## The patch

`scripts/native/fdsan.py` adds a few lines to the top of `AppInit()` in
`src/bitcoind.cpp` that set Android's fdsan error level to 0. Without it bitcoind
is aborted at start on GrapheneOS. Nothing else in Bitcoin Core is changed: no
consensus, policy or network code.

## Dependencies

Bitcoin Core's `depends/` system does not cross-compile for Android, so the two
dependencies the daemon needs are built directly (`scripts/native/build-deps.sh`):

- Boost 1.81.0, headers only. Core 30 and later find Boost with
  `find_package(Boost CONFIG)`, so the script writes a minimal `BoostConfig.cmake`.
- libevent 2.1.12, static, without OpenSSL.

Both are downloaded as release tarballs and checked against a SHA-256.

## CMake flags

- `ANDROID_ABI=arm64-v8a`, `ANDROID_PLATFORM=android-24`, `ANDROID_STL=c++_shared`.
  The shared STL is why the app also ships `libc++_shared.so`, copied from the NDK.
- `ENABLE_WALLET=OFF`. The app's wallet is LDK and BDK, not bitcoind's.
- `ENABLE_IPC=OFF` (Core 30 and later) turns off the Cap'n Proto multiprocess code.
- `ENABLE_EXTERNAL_SIGNER=OFF` (Core 31 and later).
- `BUILD_CLI`, `BUILD_TX`, `BUILD_UTIL`, `BUILD_GUI`, tests, bench, fuzz, ZMQ and
  USDT are all off. Only the daemon is built.
- `CMAKE_HAVE_LIBC_PTHREAD=1`, `CMAKE_USE_PTHREADS_INIT=1`, `THREADS_FOUND=TRUE`
  work around CMake's FindThreads failing in an Android cross-compile.

The result is stripped with the NDK's `llvm-strip`.

## Adding a Core version

1. Add a line to the `case` in `scripts/native/build-bitcoind.sh` with the version,
   the commit the release tag points to (`git ls-remote https://github.com/bitcoin/bitcoin.git 'refs/tags/vX.Y^{}'`)
   and the library name.
2. Run `scripts/native/build.sh bitcoind-X.Y` twice and check both runs give the
   same SHA-256.
3. Copy `scripts/native/out/libbitcoind_vNN.so` to `app/src/main/jniLibs/arm64-v8a/`
   and update the table in NATIVE-LIBS.md.

The app keeps one build per maintained Core major and never moves a user to
another major by itself; see [VERSION-SELECTION.md](VERSION-SELECTION.md).

## History

- Until v0.36 the app shipped builds from two forks that carried BIP-110 code
  (a Core 29.3 port and Knots 29.3). The Core port was not dormant as believed: it
  required blocks in a height range to signal a version bit, rejected mainnet
  block 961,640 and stopped following the chain. Since v0.37 only upstream release
  tags are built, with the fdsan patch.
- Core 29 builds (v0.37 to v0.38) also carried the mainnet assumeutxo entry for
  height 910,000, copied from Core 30.0. Core 29 was removed when it reached end
  of life; 30 and later have that entry upstream.
- Before the Docker recipe the libraries were built on macOS with the same NDK
  release and flags. Those builds embedded paths of the build machine, so nobody
  else could reproduce their hashes.
