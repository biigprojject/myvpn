# Android automatic recovery (5.5.0)

In Automatic mode the Android VPN tests an HTTPS response through the local
proxy before reporting Online. After consecutive failures it tests the relay,
rotates between Cloudflare, Google and Quad9 encrypted DNS **through the VPN**,
and scans proxy candidates in bounded batches. Large cached lists are tried in
successive windows. If refreshing fails, the cached list is kept. A pinned
server remains pinned in Stable mode. An explicitly selected local DNS setting
is respected and may use the device network's resolver; automatic recovery does
not switch to local or direct DNS on its own.

These are HTTPS probes to specific providers, not proof that every app or site
works. If those probe destinations are blocked, a viable path can appear
unhealthy. No DNS resolver, proxy or app can guarantee internet access in a
complete network blackout. This does not implement WARP, MASQUE, DNS tunneling,
or any other separate client; such systems need compatible and verified client
software, valid credentials and/or a reachable server.

The changes have automated policy and configuration tests, but still require
real-device verification, including network changes, offline startup with cached
servers, a DNS-only outage, a dead server, intentional disconnect during retry,
service restart, and split-tunneling on the user's networks. Do not uninstall
an existing installation to make an experimental APK fit: its signing identity
must match for an in-place update and uninstalling can remove app data.

## Android physical-network and diagnostic corrections (5.5.1)

The platform monitor requests an Internet-capable non-VPN network, rather than
using the app's active network as its underlay after establishing TUN. On API
31+ it observes the best match; older supported versions use a network request.
VPN socket protection failures are surfaced instead of silently ignored. The
architecture is informed by the official open-source [sing-box Android default
network listener](https://github.com/SagerNet/sing-box-for-android/blob/176cc080b440283b41133efaecd086ff4e3f34c3/app/src/main/java/io/nekohasekai/sfa/bg/DefaultNetworkListener.kt).
This fixes a plausible routing loop; only a device test can confirm its effect.

The diagnostic no longer uses cleartext HTTP, which Android can reject before
any network request. It reports tunnel checks as not run when the local proxy is
absent; a provider-specific failed test does not prove all internet is down.
Free mode no longer tells users to enter a code. When a dead cache cannot be
refreshed from the curated source, the service can also try the existing public
fallback sources; public servers are untrusted, may be blocked or stale, and
should not be treated as private infrastructure.

## Reported slow scans and real-core fixture

A scan now tests one rotating target per probe on its first pass rather than
serially waiting on all five destinations for every candidate. A shorter first
pass can still miss slow or destination-filtered paths; a failed probe is not
proof a server is unusable. Fast mode no longer forces TLS fragmentation on
all servers; emergency mode or the explicit fragmentation option still does.
Unsupported URI transports (including XHTTP in the shipped core) are skipped
instead of being silently misrepresented or breaking the entire core config.

CI also uses an actual ConfigBuilder-produced config and a local VLESS relay to
verify HTTP and SOCKS traffic through a Linux sing-box core. Its TUN inbound is
removed for this fixture, so this is not an Android device or carrier test.
