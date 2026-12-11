#!/bin/bash
# Rebuilds the native libraries the app bundles, in Docker, and compares them
# with the copies in app/src/main/jniLibs/arm64-v8a/.
#
#   scripts/native/build.sh              all six libraries
#   scripts/native/build.sh ldk-node     one or more of: bitcoind-30.4 bitcoind-31.2
#                                        bitcoind-32.1 ldk-node wtclient libc++
#
# Needs Docker on an x86_64 machine (the Android NDK for Linux is x86_64 only).
# The first run builds the image: about 5 GB, mostly the NDK. Output goes to
# scripts/native/out/. See docs/NATIVE-LIBS.md.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../.." && pwd)"
IMAGE=pocket-node-native
OUT="$HERE/out"
BUNDLED="$REPO/app/src/main/jniLibs/arm64-v8a"

if [ "$#" -eq 0 ]; then
  set -- bitcoind-30.4 bitcoind-31.2 bitcoind-32.1 ldk-node wtclient libc++
fi

mkdir -p "$OUT"
docker build --platform linux/amd64 -t "$IMAGE" "$HERE"

run() {
  docker run --rm --platform linux/amd64 -v "$HERE:/recipe:ro" -v "$OUT:/out" "$IMAGE" "$@"
}

for target in "$@"; do
  echo "== $target"
  case "$target" in
    bitcoind-*) run /recipe/build-bitcoind.sh "${target#bitcoind-}" ;;
    ldk-node|wtclient) run /recipe/build-rust.sh "$target" ;;
    libc++) run sh -c 'cp "$ANDROID_NDK_ROOT/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/aarch64-linux-android/libc++_shared.so" /out/' ;;
    *) echo "unknown target: $target" >&2; exit 2 ;;
  esac
done

if command -v sha256sum >/dev/null 2>&1; then
  SHA256=(sha256sum)
else
  SHA256=(shasum -a 256)
fi

echo
status=0
for built in "$OUT"/*.so; do
  name="$(basename "$built")"
  got="$("${SHA256[@]}" "$built" | cut -d' ' -f1)"
  if [ ! -f "$BUNDLED/$name" ]; then
    echo "NOT BUNDLED  $name  $got"
    continue
  fi
  want="$("${SHA256[@]}" "$BUNDLED/$name" | cut -d' ' -f1)"
  if [ "$got" = "$want" ]; then
    echo "same       $name  $got"
  else
    echo "DIFFERENT  $name  built $got  bundled $want"
    status=1
  fi
done
exit $status
