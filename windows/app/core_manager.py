"""Download and cache the sing-box core binary for the current platform."""
import json
import os
import platform
import re
import tarfile
import time
import urllib.request
import zipfile
from pathlib import Path

GITHUB_API = "https://api.github.com/repos/SagerNet/sing-box/releases/latest"


def _exe_name():
    return "sing-box.exe" if platform.system() == "Windows" else "sing-box"


def _asset_name(version: str):
    os_name = platform.system().lower()
    arch = platform.machine().lower()
    if arch in ("x86_64", "amd64"):
        arch = "amd64"
    elif arch in ("aarch64", "arm64"):
        arch = "arm64"
    if os_name == "windows":
        return f"sing-box-{version}-windows-{arch}.zip", "zip"
    if os_name == "linux":
        return f"sing-box-{version}-linux-{arch}.tar.gz", "tar"
    if os_name == "darwin":
        return f"sing-box-{version}-darwin-{arch}.tar.gz", "tar"
    raise RuntimeError(f"Unsupported OS: {os_name}")


def _api_json(url: str, on_log=None):
    """GitHub API GET, authenticated when a token is available, with retries.

    CI runners share IPs and the anonymous limit (60 requests/hour) is easily
    exhausted; GITHUB_TOKEN (present in Actions) lifts it to 1000/hour.
    """
    headers = {"User-Agent": "personal-vpn", "Accept": "application/vnd.github+json"}
    token = os.environ.get("GITHUB_TOKEN") or os.environ.get("GH_TOKEN")
    if token:
        headers["Authorization"] = f"Bearer {token}"
    last = None
    for attempt in range(3):
        try:
            req = urllib.request.Request(url, headers=headers)
            with urllib.request.urlopen(req, timeout=30) as r:
                return json.load(r)
        except Exception as e:                      # noqa: BLE001 - retry, then raise
            last = e
            if on_log:
                on_log(f"GitHub API attempt {attempt + 1}/3 failed: {e}")
            time.sleep(2 * (attempt + 1))
    raise RuntimeError(f"GitHub API failed after 3 attempts: {last}")


def ensure_core(bin_dir: Path, on_log=None) -> Path:
    bin_dir.mkdir(parents=True, exist_ok=True)
    exe = bin_dir / _exe_name()
    ver_file = bin_dir / "version.txt"
    if exe.exists() and ver_file.exists():
        return exe

    # version.txt is a PIN when present: download exactly that release and skip
    # the API call entirely. Keeps CI deterministic and rate-limit-proof; bump
    # the file (or delete it) to move to another core version.
    tag = ""
    if ver_file.exists():
        tag = ver_file.read_text(encoding="utf-8").strip()
        if not re.match(r"^v\d+\.\d+", tag):
            tag = ""
    if not tag:
        tag = _api_json(GITHUB_API, on_log)["tag_name"]   # e.g. v1.14.6
    version = tag.lstrip("v")
    asset, kind = _asset_name(version)
    url = f"https://github.com/SagerNet/sing-box/releases/download/{tag}/{asset}"

    if on_log:
        on_log(f"دانلود هسته sing-box نسخه {tag} ...")
    archive = bin_dir / asset
    last = None
    for attempt in range(3):
        try:
            req = urllib.request.Request(url, headers={"User-Agent": "personal-vpn"})
            with urllib.request.urlopen(req, timeout=180) as r, open(archive, "wb") as f:
                f.write(r.read())
            last = None
            break
        except Exception as e:                      # noqa: BLE001 - retry, then raise
            last = e
            if on_log:
                on_log(f"download attempt {attempt + 1}/3 failed: {e}")
            time.sleep(3 * (attempt + 1))
    if last is not None:
        raise RuntimeError(f"دانلود هسته ناموفق بود: {last}")

    if kind == "zip":
        with zipfile.ZipFile(archive) as z:
            z.extractall(bin_dir)
    else:
        with tarfile.open(archive) as t:
            t.extractall(bin_dir)

    # move the binary (and wintun.dll on Windows) next to bin_dir root
    exe_name = _exe_name()
    for p in bin_dir.rglob(exe_name):
        if p.is_file() and p.parent != bin_dir:
            p.replace(exe)
            break
    for p in bin_dir.rglob("wintun.dll"):
        if p.is_file() and p.parent != bin_dir:
            p.replace(bin_dir / "wintun.dll")
            break
    if not exe.exists():
        raise RuntimeError("دانلود هسته ناموفق بود؛ فایل sing-box پیدا نشد.")
    ver_file.write_text(tag)
    try:
        archive.unlink()
    except OSError:
        pass
    if on_log:
        on_log("هسته آماده شد.")
    return exe
