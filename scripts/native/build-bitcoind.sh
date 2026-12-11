#!/bin/bash
# Builds one bundled bitcoind inside the build image and writes it to /out.
#   build-bitcoind.sh 30.4 | 31.2 | 32.1
# The source is the upstream release tag plus fdsan.py, nothing else.
set -euo pipefail

VERSION="${1:?usage: build-bitcoind.sh 30.4|31.2|32.1}"
EXTRA=""
case "$VERSION" in
  30.4) COMMIT=5cd4411542f3fd9c2f6e42af5c52c1a2b21506f6; LIB=libbitcoind_v30.so ;;
  31.2) COMMIT=241537a697561d1748909744069f1382aa15827f; LIB=libbitcoind_v31.so; EXTRA="-DENABLE_EXTERNAL_SIGNER=OFF" ;;
  32.1) COMMIT=f0de87f040621468b956f01f526a43a010310501; LIB=libbitcoind_v32.so; EXTRA="-DENABLE_EXTERNAL_SIGNER=OFF" ;;
  *) echo "no recipe for Bitcoin Core $VERSION" >&2; exit 2 ;;
esac

RECIPE="$(cd "$(dirname "$0")" && pwd)"
DEPS=/opt/android-deps
SRC=/src/bitcoin
STRIP="$ANDROID_NDK_ROOT/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip"

mkdir -p /src
git clone -q --depth 1 --branch "v$VERSION" https://github.com/bitcoin/bitcoin.git "$SRC"
cd "$SRC"
HEAD="$(git rev-parse HEAD)"
if [ "$HEAD" != "$COMMIT" ]; then
  echo "tag v$VERSION is at $HEAD, expected $COMMIT" >&2
  exit 1
fi
python3 "$RECIPE/fdsan.py" src/bitcoind.cpp
git diff --stat

mkdir build-android
cd build-android
# shellcheck disable=SC2086
cmake .. \
  -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK_ROOT/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-24 -DANDROID_STL=c++_shared \
  -DBUILD_DAEMON=ON -DBUILD_CLI=OFF -DBUILD_TX=OFF -DBUILD_UTIL=OFF -DBUILD_GUI=OFF \
  -DBUILD_TESTS=OFF -DBUILD_BENCH=OFF -DBUILD_FUZZ_BINARY=OFF -DENABLE_WALLET=OFF \
  -DWITH_ZMQ=OFF -DWITH_USDT=OFF -DENABLE_IPC=OFF $EXTRA \
  -DCMAKE_PREFIX_PATH="$DEPS" -DCMAKE_FIND_ROOT_PATH="$DEPS" \
  -DCMAKE_FIND_ROOT_PATH_MODE_INCLUDE=BOTH -DCMAKE_FIND_ROOT_PATH_MODE_LIBRARY=BOTH \
  -DBoost_INCLUDE_DIR="$DEPS/include" \
  -DCMAKE_HAVE_LIBC_PTHREAD=1 -DCMAKE_USE_PTHREADS_INIT=1 -DTHREADS_FOUND=TRUE > cmake.log 2>&1 \
  || { tail -40 cmake.log; exit 1; }
make -j"$(nproc)" bitcoind > make.log 2>&1 || { tail -40 make.log; exit 1; }

"$STRIP" bin/bitcoind -o "/out/$LIB"
sha256sum "/out/$LIB"
