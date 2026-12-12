# NETBRIDGE – Android mesh internet relay (Kotlin, minSdk 29)

Phones relay each other's TCP traffic, hop by hop, until a phone with a working internet connection
(the gateway) exits it to the internet. Everything between phones is end-to-end encrypted.

## Build
Open the folder in Android Studio (Koala+ / JDK 17), let Gradle sync (it downloads AGP 8.5.2, Gradle 8.7),
then **Build > Build APK(s)** or `./gradlew assembleDebug` after Studio generates the wrapper
(`gradle wrapper --gradle-version 8.7`). APK: `app/build/outputs/apk/debug/app-debug.apk`.
Install on 2+ phones, set the **same mesh passphrase** on all, Start mesh.
On the phone with internet: enable "Share my internet", then Allow each requesting device.

## Architecture
| Piece | File | What it really does |
|---|---|---|
| Secure link | Crypto.kt | Ephemeral ECDH P-256, HKDF salted with PBKDF2 of the mesh passphrase (peer auth), AES-256-GCM frames with counters |
| Mesh core | Mesh.kt | Stream multiplexing (OPEN/DATA/CLOSE), multi-hop relay (TTL 8), gateway hop advertisement with split horizon, per-peer approval, keepalive + RTT, reconnect |
| Multipath | Paths.kt, Mesh.kt | Flow-level multipath: new connections are spread by weighted-random choice over (a) mesh links to a gateway and (b) local networks (Wi-Fi + cellular + PAN) using sockets bound per `Network`; weights come from measured RTT/throughput; failed attempts fail over to the next path |
| Client entry | Proxy.kt, BrowserActivity.kt | Loopback SOCKS5 + HTTP proxy 127.0.0.1:1080; in-app browser is forced through it |
| BLE | BleTransport.kt | Advertises id + hops-to-internet, duty-cycled scan, RSSI list, triggers other transports |
| Wi-Fi Aware | AwareTransport.kt | Publish/subscribe + PSK-protected NAN data path, IPv6 sockets |
| Wi-Fi Direct | DirectTransport.kt | DNS-SD discovery, group formation, client dials group owner |
| Hotspot | HotspotTransport.kt | LocalOnlyHotspot host; join any hotspot through WifiNetworkSpecifier |
| Bluetooth PAN | HotspotTransport.kt (PanTransport) | Detects OS-managed PAN network as an internet path; deep links to system settings |

## Honest limitations (Android restrictions, not bugs)
* **Bluetooth PAN / tethering**: no public API lets an app enable Bluetooth tethering, start normal Wi-Fi tethering,
  or connect the PAN profile (`BluetoothPan` is hidden API). The user pairs and enables tethering in system settings
  (buttons deep-link there). Once Android connects the PAN, NetBridge sees it as a network and uses it. A tethering
  phone needs **no** NetBridge. Throughput over BT PAN is typically ~1–2 Mbit/s.
* **No system-wide VPN capture**: only traffic sent to the local proxy (in-app browser, or apps/Wi-Fi proxy settings that
  accept a proxy) is relayed. A full-device tunnel needs `VpnService` plus a user-space TCP/IP stack (tun2socks);
  it is not implemented.
* **Multipath is per-connection, not per-packet bonding.** One TCP flow uses one path; many flows use many paths.
  Android has no MPTCP API for apps.
* **Relay phones other than the gateway must run NetBridge** (they forward frames). Only a *plain tethering/hotspot
  gateway* works without NetBridge, because it is just a network the client joins.
* Wi-Fi Aware and Wi-Fi Direct depend on hardware; Direct shows a system invitation prompt; WifiNetworkSpecifier shows an
  approval prompt; Aware/Direct/hotspot may disturb the normal Wi-Fi connection on some devices.
* LocalOnlyHotspot has no internet and is not tethering; peers reach the internet via NetBridge relaying.
* Security: a passphrase-derived key authenticates peers. An active attacker can try offline guesses against
  a captured handshake, so use a long passphrase. The loopback proxy is reachable by other apps on the same phone.
  The passphrase is stored in app-private SharedPreferences.
* UDP, ICMP and DNS-over-UDP are not relayed (TCP only; hostnames are resolved by the exit node).
* Backpressure is a bounded 512-chunk queue per stream; a slow reader closes the stream rather than growing memory.
* Battery: BLE scans 8 s every 30–120 s, low-power advertising, Aware discovery is native low-power; keepalive every 5 s;
  a foreground service is required for the mesh to keep running (Android does not allow silent background networking).
