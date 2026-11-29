#!/bin/bash
# Downloads a prebuilt sing-box libbox.aar into app/libs/ so the Android app
# can be built without installing Go, the NDK and gomobile.
#
# The artifact is a stock sing-box 1.14.4 build (all four ABIs, ~118 MB).
# Verify it yourself with the printed SHA-256, or build it from the official
# source with scripts/build-libbox.sh instead.
set -e
cd "$(dirname "$0")/.."

VERSION="1.14.4-fix.1"
URL="https://github.com/benisonchan/sing-box-jitpack/releases/download/${VERSION}/libbox.aar"
EXPECTED_SHA256="75942ac94de2ae2e888034a4ec67ccbdfd11fee5eba4437f5158d7408de10509"

mkdir -p app/libs
if [ -f app/libs/libbox.aar ]; then
  echo "app/libs/libbox.aar already exists — delete it first to re-download."
  exit 0
fi

echo "==> downloading libbox.aar (${VERSION})…"
curl -L --fail --progress-bar "$URL" -o app/libs/libbox.aar

echo "==> verifying checksum…"
ACTUAL=$(sha256sum app/libs/libbox.aar | awk '{print $1}')
if [ "$ACTUAL" != "$EXPECTED_SHA256" ]; then
  echo "!! checksum mismatch"
  echo "   expected: $EXPECTED_SHA256"
  echo "   actual:   $ACTUAL"
  rm -f app/libs/libbox.aar
  exit 1
fi
echo "OK — $ACTUAL"
echo ""
echo "Next: open the android/ folder in Android Studio and press Run."
