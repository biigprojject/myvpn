"""War-ready survival ladder for JungleMan (Windows).

A single entry point — `director.WarDirector` — that walks a ladder of
increasingly drastic connection layers and locks onto the first one that
actually carries traffic:

  L1 reality     the normal modes (fast) — untouched, fastest
  L2 frag_chain  emergency: ClientHello fragmentation + double-hop chains
  L3 warp_wg     Cloudflare WARP WireGuard, pre-enrolled key, rotating IP:port
  L4 dns_tunnel  SlipNet CLI (VayDNS/NoizDNS/DNSTT) -> local SOCKS -> sing-box
  L5 warp_masque official WARP client over HTTP/2 on TCP 443 (guide only)

Nothing here promises full internet during a total blackout. DNS tunnelling
is the last rung: 20-50 KB/s, enough for text messages, not for video.
"""
from .store import WarStore          # noqa: F401
from .ladder import Layer, default_ladder  # noqa: F401
from .director import WarDirector    # noqa: F401
