"""Experimental offline archive. Secrets are excluded unless explicitly requested.

Archives including secrets are plaintext and must not be shared publicly.
"""
import json
import time
import zipfile
from pathlib import Path

PLAYBOOK_FA = """راهنمای آماده‌سازی JungleMan

این بسته آزمایشی است و اتصال در زمان قطعی را تضمین نمی‌کند.
نتایج اسکن DNS به معنی موفقیت تونل نیستند؛ تست واقعی روی همان شبکه لازم است.
کلیدها و لینک‌های شخصی به صورت پیش‌فرض در بسته قرار نمی‌گیرند.
برای استفاده از WARP به برنامه و راهنمای رسمی ارائه‌دهنده مراجعه کنید.
"""


def build_pack(store, out_dir=None, *, include_secrets=False):
    """Create an offline archive; secrets require an explicit opt-in."""
    root = Path(store.root)
    out_dir = Path(out_dir) if out_dir else root / "pack"
    out_dir.mkdir(parents=True, exist_ok=True)
    out = out_dir / "JungleMan-WarPack.zip"

    manifest = {
        "created_at": int(time.time()),
        "warp": store.has_warp(),
        "resolvers": len(store.load_resolvers()),
        "links": len(store.load_links()),
        "includes_secrets": bool(include_secrets),
        "note": "experimental; keep private if secrets are included",
    }

    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
        z.writestr("README-FA.txt", PLAYBOOK_FA)
        z.writestr("manifest.json", json.dumps(manifest, ensure_ascii=False,
                                               indent=2))
        names = ("resolvers.csv",) + (("warp_account.json", "links.json") if include_secrets else ())
        for name in names:
            src = root / name
            if src.exists():
                z.write(src, name)
    return out
