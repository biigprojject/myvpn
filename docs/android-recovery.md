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
