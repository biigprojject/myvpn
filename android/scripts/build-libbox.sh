#!/bin/bash
# Builds libbox.aar from the official sing-box source yourself.
# Use this if you would rather not trust a prebuilt binary.
#
# Needs (Linux or macOS):
#   - Go 1.24+          https://go.dev/dl/
#   - JDK 17            https://adoptium.net
#   - Android NDK r28   (Android Studio → SDK Manager → NDK)
#   - gomobile
#
# Usage:  ./scripts/build-libbox.sh [sing-box-tag]
#   e.g.  ./scripts/build-libbox.sh v1.14.6
set -e
cd "$(dirname "$0")/.."

TAG="${1:-v1.14.6}"
WORK="$(pwd)/.corebuild"

: "${ANDROID_NDK_HOME:=${ANDROID_HOME:-$HOME/Android/Sdk}/ndk/28.0.13004108}"
if [ ! -d "$ANDROID_NDK_HOME" ]; then
  echo "NDK not found at $ANDROID_NDK_HOME"
  echo "Install NDK 28 via Android Studio → SDK Manager, or set ANDROID_NDK_HOME."
  exit 1
fi
export ANDROID_NDK_HOME

echo "==> toolchain"
go version || { echo "Go is missing: https://go.dev/dl/"; exit 1; }
java -version 2>&1 | head -1

echo "==> fetching sing-box $TAG"
rm -rf "$WORK"
mkdir -p "$WORK"
git clone --depth 1 --branch "$TAG" https://github.com/SagerNet/sing-box "$WORK/sing-box"

echo "==> installing gomobile"
go install github.com/sagernet/gomobile/cmd/gomobile@v0.1.13
go install github.com/sagernet/gomobile/cmd/gobind@v0.1.13
export PATH="$PATH:$(go env GOPATH)/bin"
gomobile init

echo "==> binding (this takes a while)"
cd "$WORK/sing-box"
gomobile bind -target android/arm64,android/arm -androidapi 24 \
  -javapkg io.nekohasekai -libname box -trimpath \
  -tags with_gvisor,with_quic,with_utls,with_wireguard,with_clash_api,with_dhcp,with_naive_outbound,with_low_memory \
  -ldflags "-s -w -checklinkname=0 -X github.com/sagernet/sing-box/constant.Version=${TAG#v}" \
  -o "$OLDPWD/app/libs/libbox.aar" ./experimental/libbox

cd "$OLDPWD"
ls -lh app/libs/libbox.aar
echo "OK — rebuild the app now."
