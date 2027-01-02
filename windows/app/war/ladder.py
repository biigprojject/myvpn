"""Experimental ladder metadata. External-client rungs are disabled.

No capability, throughput, or success is guaranteed by this metadata.
"""

# seconds to wait for a probe on each rung. DNS tunnelling is slow to come up:
# the first connection can take 30-60s, so that rung gets a longer budget.
PROBE_TIMEOUT = {
    "reality": 25,
    "frag_chain": 30,
    "warp_wg": 25,
    "dns_tunnel": 60,
    "warp_masque": 20,
}

ORDER = ["reality", "frag_chain", "warp_wg", "dns_tunnel", "warp_masque"]

MASQUE_COMMANDS = [
    "warp-cli tunnel protocol set MASQUE",
    "warp-cli tunnel masque-options set h2-only",
    "warp-cli tunnel endpoint set 162.159.198.160:443",
    "warp-cli mode warp",
    "warp-cli connect",
]


class Layer:
    """One rung: what it is, whether we can try it, and its probe budget."""

    def __init__(self, name, title, needs=(), probe_timeout=None, note=""):
        self.name = name
        self.title = title
        self.needs = tuple(needs)
        self.probe_timeout = probe_timeout or PROBE_TIMEOUT.get(name, 25)
        self.note = note

    def __repr__(self):
        return f"<Layer {self.name}>"


def default_ladder(store=None):
    """All rungs, in order. `store` is only used to describe availability."""
    return [
        Layer("reality", "سرورهای معمولی (سریع)",
              note="حالت سریع فعلی — اگه این وصل شد، کار تمام است."),
        Layer("frag_chain", "اضطراری + زنجیره دوهاپ",
              note="Fragment و double-hop برای وقتی سرور مستقیم دیده می‌شود."),
        Layer("warp_wg", "WARP وایرگارد (کلید ثبت‌شده)",
              needs=("warp_account",),
              note="ثبت‌نام خودکار پشتیبانی نمی‌شود؛ کلاینت رسمی را بررسی کنید."),
        Layer("dns_tunnel", "تونل DNS (SlipNet)",
              needs=("slipnet_link",),
              note="آزمایشی — اتصال و سرعت تضمین نشده‌اند."),
        Layer("warp_masque", "WARP روی TCP/443 (MASQUE)",
              needs=("warp_cli",),
              note="وقتی همه UDP بسته است — کلاینت رسمی WARP روی HTTP/2."),
    ]


def available(layer_name, store=None, has_warp_cli=None):
    """Can this rung be attempted with what we have offline?"""
    # These rungs need external clients whose integration is not verified.
    if layer_name in ("dns_tunnel", "warp_masque"):
        return False
    layer = next((l for l in default_ladder() if l.name == layer_name), None)
    if layer is None:
        return False
    for need in layer.needs:
        if need == "warp_account":
            if not (store and store.has_warp()):
                return False
        elif need == "slipnet_link":
            if not (store and store.load_links()):
                return False
        elif need == "warp_cli":
            if not has_warp_cli:
                return False
    return True


def missing_hint(layer_name):
    """Persian one-liner telling the user what to prepare."""
    return {
        "warp_wg": "اکانت آزمایش‌شده در دسترس نیست؛ کلاینت رسمی را بررسی کنید.",
        "dns_tunnel": "لینک SlipNet نداری — با دکمه «افزودن لینک SlipNet» اضافه کن.",
        "warp_masque": "کلاینت رسمی WARP نصب نیست — از cloudflare.com/warp دانلود کن.",
    }.get(layer_name, "پیش‌نیازهای این لایه آماده نیست.")
