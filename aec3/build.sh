#!/bin/bash
# Builds libhcaec.so (WebRTC AEC3 + JNI wrapper) for arm64 into app/src/main/jniLibs.
# Uses the standalone webrtc-audio-processing (freedesktop / PulseAudio) with meson.
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/.." && pwd)
NDK=${ANDROID_NDK_HOME:?}
API=29
TC=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin
WORK=${RUNNER_TEMP:-/tmp}/aec3
TAG=v1.3
mkdir -p "$WORK"
cd "$WORK"
[ -d wap ] || git clone --depth 1 --branch "$TAG" https://gitlab.freedesktop.org/pulseaudio/webrtc-audio-processing.git wap

cat > cross.txt <<EOF
[binaries]
c = '$TC/aarch64-linux-android$API-clang'
cpp = '$TC/aarch64-linux-android$API-clang++'
ar = '$TC/llvm-ar'
strip = '$TC/llvm-strip'
pkg-config = 'false'

[host_machine]
system = 'android'
cpu_family = 'aarch64'
cpu = 'armv8'
endian = 'little'
EOF

pip install --quiet meson ninja
rm -rf build inst
meson setup build wap --cross-file cross.txt --buildtype=release -Ddefault_library=static \
  --force-fallback-for=abseil-cpp --prefix="$WORK/inst" -Db_staticpic=true
ninja -C build
ninja -C build install

ABSL=$(ls -d wap/subprojects/abseil-cpp-*/ | head -n1)
INC=$(ls -d "$WORK"/inst/include/webrtc-audio-processing-*/ | head -n1)
LIBS=$(find build -name '*.a' | sort)
echo "static libs:"; echo "$LIBS"

OUT="$ROOT/app/src/main/jniLibs/arm64-v8a"
mkdir -p "$OUT"
"$TC/aarch64-linux-android$API-clang++" -std=c++17 -O2 -fPIC -shared \
  -DWEBRTC_POSIX -DWEBRTC_LINUX -DWEBRTC_ANDROID \
  -I"$INC" -I"$ABSL" \
  "$HERE/hcaec.cpp" -o "$OUT/libhcaec.so" \
  -Wl,--start-group $LIBS -Wl,--end-group \
  -static-libstdc++ -llog -lm -Wl,--gc-sections -Wl,-z,max-page-size=16384 -s
ls -la "$OUT"
