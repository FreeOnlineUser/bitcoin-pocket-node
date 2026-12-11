#!/bin/bash
# Bitcoin Core's two build dependencies for Android, installed to /opt/android-deps:
# Boost 1.81.0 (headers only) and libevent 2.1.12 (static). Runs while the image is built.
set -euo pipefail

DEPS=/opt/android-deps
WORK=/tmp/deps
mkdir -p "$WORK" "$DEPS/include"
cd "$WORK"

curl -fsSLO https://archives.boost.io/release/1.81.0/source/boost_1_81_0.tar.gz
curl -fsSLO https://github.com/libevent/libevent/releases/download/release-2.1.12-stable/libevent-2.1.12-stable.tar.gz
sha256sum -c - <<'EOF'
205666dea9f6a7cfed87c7a6dfbeb52a2c1b9de55712c9c1a87735d7181452b6  boost_1_81_0.tar.gz
92e6de1be9ec176428fd2367677e61ceffc2ee1cb119035037a27d346b0403bb  libevent-2.1.12-stable.tar.gz
EOF

tar xzf boost_1_81_0.tar.gz boost_1_81_0/boost
cp -r boost_1_81_0/boost "$DEPS/include/"

# Core 30 and later look for Boost with find_package(Boost CONFIG)
mkdir -p "$DEPS/lib/cmake/Boost-1.81.0"
cat > "$DEPS/lib/cmake/Boost-1.81.0/BoostConfig.cmake" <<'EOF'
set(Boost_VERSION "1.81.0")
set(Boost_VERSION_MAJOR 1)
set(Boost_VERSION_MINOR 81)
set(Boost_VERSION_PATCH 0)
set(Boost_FOUND TRUE)
if(NOT TARGET Boost::headers)
  add_library(Boost::headers INTERFACE IMPORTED)
  set_target_properties(Boost::headers PROPERTIES
    INTERFACE_INCLUDE_DIRECTORIES "${CMAKE_CURRENT_LIST_DIR}/../../../include"
  )
endif()
EOF
cat > "$DEPS/lib/cmake/Boost-1.81.0/BoostConfigVersion.cmake" <<'EOF'
set(PACKAGE_VERSION "1.81.0")
if(PACKAGE_FIND_VERSION_MAJOR EQUAL 1)
  if(PACKAGE_FIND_VERSION_MINOR LESS_EQUAL 81)
    set(PACKAGE_VERSION_COMPATIBLE TRUE)
    if(PACKAGE_FIND_VERSION_MINOR EQUAL 81)
      set(PACKAGE_VERSION_EXACT TRUE)
    endif()
  endif()
endif()
EOF

tar xzf libevent-2.1.12-stable.tar.gz
mkdir libevent-2.1.12-stable/build-android
cd libevent-2.1.12-stable/build-android
# The THREADS and PTHREAD settings are there because FindThreads fails when cross-compiling
# for Android; the policy setting because libevent 2.1.12 predates current CMake.
cmake .. \
  -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK_ROOT/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-24 -DANDROID_STL=c++_shared \
  -DEVENT__DISABLE_OPENSSL=ON -DEVENT__DISABLE_TESTS=ON -DEVENT__DISABLE_SAMPLES=ON \
  -DEVENT__DISABLE_BENCHMARK=ON -DEVENT__LIBRARY_TYPE=STATIC \
  -DCMAKE_INSTALL_PREFIX="$DEPS" -DCMAKE_POLICY_VERSION_MINIMUM=3.5 \
  -DCMAKE_HAVE_LIBC_PTHREAD=1 -DCMAKE_USE_PTHREADS_INIT=1 -DTHREADS_FOUND=TRUE > cmake.log
make -j"$(nproc)" > make.log
make install > install.log

cd /
rm -r "$WORK"
