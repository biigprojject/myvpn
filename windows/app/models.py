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
    def score(self) -> float:
        """Bigger is better: reachability first, then speed, then latency."""
        base = {"A": 3000.0, "B": 2000.0, "C": 1000.0}[self.tier]
        base += self.sites_passed * 20
        base += min(self.speed_mbps, 200) * 10
        base += max(0, 800 - self.latency_ms) / 10
        return base
