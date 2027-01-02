#!/usr/bin/env python3
"""Check ABI split contents and compression before publishing any APK."""
import sys
import zipfile
from pathlib import Path

root = Path(sys.argv[1])
expected = {
    "arm64-v8a": {"arm64-v8a"},
    "armeabi-v7a": {"armeabi-v7a"},
    "universal": {"arm64-v8a", "armeabi-v7a"},
}
for name, abis in expected.items():
    apk = root / f"app-{name}-release.apk"
    with zipfile.ZipFile(apk) as archive:
        libs = [i for i in archive.infolist() if i.filename.startswith("lib/") and i.filename.endswith(".so")]
        actual = {i.filename.split("/")[1] for i in libs}
        if actual != abis or not libs or any(i.compress_type != zipfile.ZIP_DEFLATED for i in libs):
            raise SystemExit(f"{apk}: expected compressed libs for {abis}, got {actual}")
        if not all(any(i.filename in (f"lib/{abi}/libbox.so", f"lib/{abi}/libgojni.so") for i in libs) for abi in abis):
            raise SystemExit(f"{apk}: libbox missing")
        if not all(any(i.filename == f"lib/{abi}/libmasterdns.so" for i in libs) for abi in abis):
            raise SystemExit(f"{apk}: DNS tunnel engine missing")
    print(f"{apk.name}: {apk.stat().st_size:,} bytes, ABI {', '.join(sorted(abis))}")
