#!/usr/bin/env bash
# Build a pinned MIT-licensed upstream client as an Android PIE executable.
# Executables are packaged as extracted native files, not loaded via JNI.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
SRC="${MASTERDNS_SOURCE_DIR:-$ROOT/.masterdns-upstream}"
PIN=0ad3e94ec89d3a265eae8a641a7619db83f6d3f5
[ "$(git -C "$SRC" rev-parse HEAD)" = "$PIN" ] || { echo 'unexpected MasterDNS source revision' >&2; exit 1; }
NDK=$(find "${ANDROID_HOME:?}/ndk" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -1)
[ -n "$NDK" ]
TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
cd "$SRC"
IFS=, read -ra ABIS <<< "${MASTERDNS_ABIS:-arm64-v8a,armeabi-v7a}"
for abi in "${ABIS[@]}"; do
  case "$abi" in
    arm64-v8a) GOARCH=arm64; CC="$TOOLCHAIN/aarch64-linux-android24-clang"; GOARM= ;;
    armeabi-v7a) GOARCH=arm; CC="$TOOLCHAIN/armv7a-linux-androideabi24-clang"; GOARM=7 ;;
    x86_64) GOARCH=amd64; CC="$TOOLCHAIN/x86_64-linux-android24-clang"; GOARM= ;;
    *) echo "unsupported ABI" >&2; exit 1 ;;
  esac
  output="$ROOT/android/app/src/main/jniLibs/$abi/libmasterdns.so"
  mkdir -p "$(dirname "$output")"
  GOOS=android GOARCH="$GOARCH" GOARM="$GOARM" CGO_ENABLED=1 CC="$CC" \
    go build -trimpath -buildmode=pie -ldflags='-s -w' -o "$output" ./cmd/client
  file "$output"
done
