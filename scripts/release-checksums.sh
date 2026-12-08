#!/bin/bash
# Writes SHA256SUMS for the files of a release, to upload next to them.
#
# Run it on the release APK just before uploading it to GitHub:
#   ./scripts/release-checksums.sh path/to/bitcoin-pocket-node-vX.Y.Z-alpha.apk
#
# SHA256SUMS lands in the same directory as the files. People can then check a
# download with `sha256sum -c SHA256SUMS` (Linux) or `shasum -a 256 -c SHA256SUMS`
# (macOS). If apksigner is found, the script also prints the SHA-256 of the
# signing certificate, the value to compare with `apksigner verify --print-certs`.

set -euo pipefail

if [ "$#" -lt 1 ]; then
    echo "usage: $0 FILE [FILE...]" >&2
    exit 2
fi

DIR="$(cd "$(dirname "$1")" && pwd)"
for f in "$@"; do
    if [ ! -f "$f" ]; then
        echo "not a file: $f" >&2
        exit 2
    fi
    if [ "$(cd "$(dirname "$f")" && pwd)" != "$DIR" ]; then
        echo "all files must be in the same directory: $f" >&2
        exit 2
    fi
done

if command -v sha256sum >/dev/null 2>&1; then
    SHA256=(sha256sum)
elif command -v shasum >/dev/null 2>&1; then
    SHA256=(shasum -a 256)
else
    echo "neither sha256sum nor shasum found" >&2
    exit 1
fi

NAMES=()
for f in "$@"; do
    NAMES+=("$(basename "$f")")
done

cd "$DIR"
"${SHA256[@]}" "${NAMES[@]}" > SHA256SUMS
"${SHA256[@]}" -c SHA256SUMS >/dev/null
echo "Wrote $DIR/SHA256SUMS:"
cat SHA256SUMS

APKSIGNER="$(command -v apksigner || true)"
if [ -z "$APKSIGNER" ] && [ -n "${ANDROID_HOME:-}" ]; then
    APKSIGNER="$(find "$ANDROID_HOME/build-tools" -name apksigner -type f 2>/dev/null | sort | tail -n 1)"
fi
if [ -n "$APKSIGNER" ]; then
    for n in "${NAMES[@]}"; do
        case "$n" in
            *.apk)
                echo
                echo "Signing certificate of $n:"
                "$APKSIGNER" verify --print-certs "$n" | grep -i 'SHA-256 digest' || true
                ;;
        esac
    done
fi
