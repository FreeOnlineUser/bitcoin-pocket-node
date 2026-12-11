#!/bin/bash
# Builds one of the two Rust libraries inside the build image and writes it to /out.
#   build-rust.sh ldk-node    libldk_node.so, the Lightning node (holds the wallet keys)
#   build-rust.sh wtclient    libldk_watchtower_client.so, the watchtower client and Tor (Arti)
# Both are built from a fixed commit with the Cargo.lock that commit carries.
set -euo pipefail

TARGET="${1:?usage: build-rust.sh ldk-node|wtclient}"
case "$TARGET" in
  ldk-node)
    REPO=https://github.com/FreeOnlineUser/ldk-node.git
    COMMIT=0128c3cb16a162c3cc98a0d105aadaab6ead42bd
    CARGO_ARGS="--profile release-smaller --features uniffi"
    BUILT=release-smaller/libldk_node.so
    LIB=libldk_node.so
    STRIP_IT=no
    ;;
  wtclient)
    REPO=https://github.com/FreeOnlineUser/ldk-watchtower-client.git
    COMMIT=e6282e2231fdde83877adfdebfdc9c4e9973b258
    CARGO_ARGS="--release --lib"
    BUILT=release/libldk_watchtower_client.so
    LIB=libldk_watchtower_client.so
    STRIP_IT=yes
    ;;
  *) echo "no recipe for $TARGET" >&2; exit 2 ;;
esac

SRC="/src/$TARGET"
mkdir -p /src
git init -q "$SRC"
cd "$SRC"
git remote add origin "$REPO"
git fetch -q --depth 1 origin "$COMMIT"
git checkout -q FETCH_HEAD
HEAD="$(git rev-parse HEAD)"
if [ "$HEAD" != "$COMMIT" ]; then
  echo "checked out $HEAD, expected $COMMIT" >&2
  exit 1
fi

export PATH="$ANDROID_NDK_ROOT/toolchains/llvm/prebuilt/linux-x86_64/bin:$PATH"
export RUSTFLAGS="-C link-args=-Wl,-z,max-page-size=16384,-z,common-page-size=16384"
export CFLAGS="-D__ANDROID_MIN_SDK_VERSION__=21"
export AR=llvm-ar
export CC=aarch64-linux-android21-clang
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=aarch64-linux-android21-clang

# shellcheck disable=SC2086
cargo build --locked $CARGO_ARGS --target aarch64-linux-android

OUT="target/aarch64-linux-android/$BUILT"
if [ "$STRIP_IT" = yes ]; then
  llvm-strip -o "/out/$LIB" "$OUT"
else
  cp "$OUT" "/out/$LIB"
fi
sha256sum "/out/$LIB"
