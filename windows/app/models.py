"""Data model for a proxy config."""
from dataclasses import dataclass, field


@dataclass
class ProxyConfig:
    raw: str                 # original share link
    protocol: str            # vless | vmess | trojan | ss
    name: str                # display name
    server: str
    port: int
    outbound: dict           # sing-box outbound JSON
    latency_ms: int = -1     # -1 = not tested
    alive: bool = False
    exit_ip: str = ""
    source: str = ""
    # deep-probe results
    sites: dict = field(default_factory=dict)   # {"youtube": True, ...}
    speed_mbps: float = 0.0                     # measured through the tunnel
    essential: bool = False                      # reaches YouTube + AI Studio
    cdn: bool = False                            # server sits behind Cloudflare

    @property
    def sites_passed(self) -> int:
        return sum(1 for v in self.sites.values() if v)

    @property
    def tier(self) -> str:
        """A = everything opens, B = most, C = partial."""
        if self.essential and self.sites_passed >= 3:
            return "A"
        if self.essential or self.sites_passed >= 2:
            return "B"
        return "C"

    @property
    def survivability(self) -> float:
        """How likely this config is to survive Iranian DPI, from its shape alone.

        Reality > TLS > plain, ws/grpc on a common HTTPS port > raw tcp.  This
        is a tie-breaker: a config that passes the runner's test but is shaped
        like something the filter eats is worth less on a phone in Tehran.
        """
        ob = self.outbound or {}
        tls = ob.get("tls") if isinstance(ob.get("tls"), dict) else {}
        tr = ob.get("transport") if isinstance(ob.get("transport"), dict) else {}
        pts = 0.0
        if tls.get("enabled"):
            pts += 3
        if tls.get("reality"):
            pts += 4
        if self.port in (443, 8443, 2053, 2083, 2087, 2096):
            pts += 2
        if tr.get("type") in ("ws", "grpc", "httpupgrade", "http"):
            pts += 2
        if ob.get("type") in ("vless", "trojan"):
            pts += 1
        if self.protocol == "vmess" and tr.get("type", "tcp") == "tcp" and not tls.get("enabled"):
            pts -= 2
        if self.cdn:
            pts += 3        # Cloudflare edge: the filter cannot block it wholesale
        return pts

    @property
    def score(self) -> float:
        """Bigger is better: reachability first, then speed, then latency."""
        base = {"A": 3000.0, "B": 2000.0, "C": 1000.0}[self.tier]
        base += self.sites_passed * 20
        base += self.survivability * 40
        base += min(self.speed_mbps, 200) * 10
        base += max(0, 800 - self.latency_ms) / 10
        return base
