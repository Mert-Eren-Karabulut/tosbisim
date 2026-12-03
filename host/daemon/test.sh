#!/usr/bin/env bash
# Run the daemon's control tests (test/controls_test.c) on an Android device over adb: ./test.sh [adb serial].
# Any phone or emulator will do: no root, no sound card; nothing is installed and the binary is removed again.
set -eu
cd "$(dirname "$0")"
ADB="${ADB:-$HOME/Library/Android/sdk/platform-tools/adb}"
[ -x "$ADB" ] || ADB=adb
S=${1:+-s $1}
ABI=$("$ADB" $S shell getprop ro.product.cpu.abi | tr -d '\r')
case "$ABI" in arm64-v8a|armeabi-v7a) ;; *) echo "this device is '$ABI': the tests are built for ARM only"; exit 2 ;; esac
./deps.sh
NDK="${ANDROID_NDK_HOME:-$(ls -d "$HOME"/Library/Android/sdk/ndk/* | sort -V | tail -1)}"
CMAKE="$(ls -d "$HOME"/Library/Android/sdk/cmake/*/bin/cmake 2>/dev/null | sort -V | tail -1 || true)"
CMAKE="${CMAKE:-cmake}"
NINJA="$(dirname "$CMAKE")/ninja"
[ -x "$NINJA" ] || NINJA=ninja
"$CMAKE" -S . -B "build/$ABI" -G Ninja -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI="$ABI" -DANDROID_PLATFORM=29 -DCMAKE_MAKE_PROGRAM="$NINJA" >/dev/null
out=$("$CMAKE" --build "build/$ABI" --target controls_test 2>&1) || { echo "$out" | grep -E "error|Error"; echo "BUILD FAILED"; exit 1; }
"$ADB" $S push "build/$ABI/controls_test" /data/local/tmp/controls_test >/dev/null
"$ADB" $S shell 'chmod 755 /data/local/tmp/controls_test; cd /data/local/tmp; ./controls_test; r=$?; rm -f controls_test; exit $r'
