# The toolchain that builds the app's native libraries. See docs/NATIVE-LIBS.md.
#
# Everything that compiles code that ends up in a library is pinned by hash or
# version: the Android NDK (clang, lld, libc++), the Rust toolchain, Boost and
# libevent. The Debian packages only drive the build (git, cmake, make) or
# compile Rust build scripts that run on the build machine (gcc).
FROM debian:bookworm-slim@sha256:e67eeead736ff7bbe258ef088bff683635c561b1fcfefad0806c1df4ab49ce0e

RUN apt-get update \
 && apt-get install -y --no-install-recommends \
      ca-certificates curl unzip git make cmake python3 gcc libc6-dev \
 && rm -rf /var/lib/apt/lists/*

# Android NDK r27c (27.2.12479018)
ENV ANDROID_NDK_ROOT=/opt/android-ndk-r27c
RUN curl -fsSLo /tmp/ndk.zip https://dl.google.com/android/repository/android-ndk-r27c-linux.zip \
 && echo "59c2f6dc96743b5daf5d1626684640b20a6bd2b1d85b13156b90333741bad5cc  /tmp/ndk.zip" | sha256sum -c - \
 && unzip -q /tmp/ndk.zip -d /opt \
 && rm /tmp/ndk.zip

# Rust 1.95.0 with the Android target
ENV RUSTUP_HOME=/opt/rustup CARGO_HOME=/opt/cargo PATH=/opt/cargo/bin:$PATH
RUN curl -fsSLo /tmp/rustup-init https://static.rust-lang.org/rustup/archive/1.28.2/x86_64-unknown-linux-gnu/rustup-init \
 && echo "20a06e644b0d9bd2fbdbfd52d42540bdde820ea7df86e92e533c073da0cdd43c  /tmp/rustup-init" | sha256sum -c - \
 && chmod +x /tmp/rustup-init \
 && /tmp/rustup-init -y --no-modify-path --profile minimal --default-toolchain 1.95.0 --target aarch64-linux-android \
 && rm /tmp/rustup-init

# Boost headers and libevent for Bitcoin Core, in /opt/android-deps
COPY build-deps.sh /tmp/build-deps.sh
RUN /tmp/build-deps.sh && rm /tmp/build-deps.sh
