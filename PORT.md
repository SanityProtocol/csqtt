# csqtt 2.5.0 — the swg-panel patch, ported (build label 2.5.0, release tag csqtt-2.5.0)

Source: amurcanov's PUBLISHED 2.5.0 — https://github.com/amurcanov/csqtt commit d02da9b, release v2.5.0 (2026-10-20). Its
server build-input hash (his recipe, scripts/server_asset_provenance.ps1) is 61520B20…, the `buildInputSha256` in his v2.5.0
APK's csqtt.server-provenance.json. (The first port, 2026-10-16, was on the pre-release source.zip he sent; rebased here
with no conflicts.)

**Beyond the integration, one datapath fix** (rust-server/tun_device.rs): his small-UDP pin held any UDP flow carrying a
small packet on ONE stream; VK caps an allocation near 2 Mbit/s downlink, so a QUIC-like download fell from 20 to 2.1
Mbit/s. A flow keeps the pin only while it fits in one stream (3/4 of TB_RATE in 250 ms windows; above it bulk for 2 s,
rotating in 16 KiB bursts). Tests downlink_bulk_udp_with_small_packets_is_not_pinned / downlink_game_flow_with_large_packets_stays_pinned.

**2.5.1-2 (2026-10-20):** under `--no-web` the server no longer prints the web panel's generated password (it opens
nothing — no web panel runs — and a secret has no place in the journal), and logs "Web: off (--no-web)" instead of an
address nothing listens on. Nothing else changes.

## What 2.5 changed under the 2.1.9-4 patch

| 2.1.9-4 part | in 2.5 | port |
|---|---|---|
| `--iface` / `--tun-addr` (iface, gw, /24 in dataplane, shard index, route index, address pool) | same consts, plus NEW users: tproxy/proxy-route iptables rules, KernelNetworking firewall rules, MSS purge, `OWNER_TUNNEL_IP` (.2), get_next_ip (.3–.250) | all follow swgpanel |
| `--no-web` (headless) | same shape | same |
| `--no-nat` (inert since 2.1.5) | **2.5 changes the HOST at start**: ip_forward, v6 forwarding, rp_filter all/default=2, default_qdisc=fq, tcp_congestion_control=bbr + 6 tcp sysctls, `modprobe tcp_bbr`, iptables FORWARD ACCEPT in/out, nat MASQUERADE `-s subnet ! -o iface`, ip6tables FORWARD, and deletes mangle TCPMSS rules on the subnet (2.6.0 lowers the MSS in its own code instead, with or without `--no-nat`: «TCP MSS clamp» below) | **meaningful again**: under `--no-nat` none of that runs — the node owns forwarding/NAT/firewall (as for 2.1). Only the per-iface `rp_filter=2` of its own TUN stays (scoped to the interface it creates). |
| `--desired` reconcile loop | — | ported to the device-less entry; `workers` and `device_limit` of a password are read too (absent: no stream limit, one device), a key's further addresses are in the store's `extra_ips`; a removal/deactivation cuts live sessions as the stock web panel's delete/toggle do (`derived_keys.remove` + `drop_password_sessions`), then `refresh_credentials` |
| `--max-passwords` | 2.5 has NO password cap (the pool .3–.250 is the bound) | accepted, inert (every unit passes it) |
| uplink source check (2.1.9-2) | **native**: `uplink_source_matches` on both write_ingress paths, with a drop counter | IPv4 as stock. Non-IPv4 uplink passes stock's check; under `--desired` it is dropped (parity with 2.1.9-2; our nodes carry no csqtt v6, the TUN has no v6 address). Pre-tunnel `InjectTun` path (the datagram that asked for the tunnel): stock has no check; ours goes through `write_ingress_packet` like every later datagram, so packet by packet and with its check. Do not bring stock's arm back. |
| password-bound address / device borrow (2.1.9-2) | **native**: no devices at all; the address lives on the password (`passwords.ip`), access is by password alone | dropped |
| Rebind, one config on several devices (2.1.9-3) | **native**: no device lock exists | dropped |
| move-back hold, main password's first bind (2.1.9-4) | nothing moves, no device to bind | dropped |

## 2.6.0 server additions (P1)
- **Watchdog (S2):** a hung server exits (code 70) after 60 s without a beat from its main runtime or its dataplane, so
  `Restart=on-failure` or Docker's `--restart` starts it again. Under systemd it sends `READY=1` and, with `WatchdogSec`,
  `WATCHDOG=1`; `Type=simple` units are unaffected.
- **`--instance-slot <1-7>` (S4):** a named instance's policy table, fwmark, TPROXY ports and egress table. Without it a
  named instance keeps 2.5.3's 30002 / 0x7532 / 10766; the default instance keeps 30001 / 0x7531 / 10666. The DPI/syscalls
  sockets (46003/46004) run only for the default instance with its web panel.
- **`--host-tuning=auto|off` (S5):** `auto` (the default) is 2.5's host-wide set without `ipv6/conf/all/forwarding`;
  `off` writes only its own TUN's `rp_filter`. `--no-nat` implies `off`, as before.
- **TCP MSS clamp:** the server lowers the MSS option of every TCP SYN and SYN-ACK between its clients and its TUN to
  1 116 in its own code, both ways (as it writes a client's packet to the TUN and as it reads one for a client; the
  client's own clamp, `shared/mss_clamp.rs`, at `wire_protocol::TUNNEL_TCP_MSS`), with or without `--no-nat`: so a client
  that does not clamp itself sends and gets the same full segments as one that does — at most 1 198 bytes on the wire
  in this version's unified wrap, 1 200 from a 2.5.3 core's own — whether its connection is forwarded, ends on the box itself (the web panel, sshd) or goes through
  the SOCKS5 exit. It installs no TCPMSS rule; a mangle FORWARD pair an earlier server left (each value one set, 1 116
  included) is purged at a start without `--no-nat`.
- **`--version` (S6):** prints `csqtt <version> CSQTT-WIRE-3`.
- **`--web-bind <ip>` (D22):** the panel's address, default 0.0.0.0; 127.0.0.1 serves it only to a reverse proxy on the
  same host. Behind an HTTP proxy that appends X-Forwarded-For, `CSQTT_TRUST_XFF=1` counts failed logins per visitor
  (its last entry); a TLS passthrough leaves it unset.
- **SOCKS5 exit host (M-19):** a profile's SOCKS5 server may sit at any IPv4 address (default 127.0.0.1, older profiles
  keep it).
- **Routing rules (M-16, M-56):** a rule the client would refuse (a bad package name, a list over 4096) is refused at
  save with the entry named; one stored before is sent without those entries, with one warning per rule.

## 2.6.1: home networks behind a router (card p3-networks)
- **`desired.json`, `nets` beside a password:** `["192.168.1.0/24"]`, the IPv4 networks behind that password's router; the first 8 entries are read. A value that is no
  network, overlaps the server's own /24 or an earlier network is left out; the rest of the file applies. Without `--desired` there are none.
- **Who carries:** a device whose program says `w1` in its `GETCONF` caps and has a device id (the core says it with `CSQTT_NETWORKS=1`; the app never
  does). Of two such devices of a password the first keeps them while it is on; silent for 30 s, it gives way to one that is on.
- **Dataplane:** a source other than the client's own address passes only from the device that carries that network and only towards the server's own /24;
  a packet to a network goes to that device. A packet of the client's own address, or to the /24, is not looked up. The node routes the networks to the
  TUN and puts its own tunnel address on what comes from its other interfaces.
- **`<config dir>/networks.json`** (0600), for the node: `{"<password>": {"held": ["192.168.1.0/24"], "by": "10.66.67.5"}}`, `by` is empty while nobody carries, and while the
  device that carries is silent for 30 s, though the networks still go to it.
  Removed at the start before the TUN is there, written at once (`{}` without networks), when it changes and when it is gone.
  That it is there says the server can: whoever puts an older program in its place removes it, after this server has stopped (a running one puts it back).
- **`NETWORKS:{"version":1,"to":["192.168.1.0/24"],"from":"10.66.67.0/24"}`**, one line, tells the router its networks, the same again every minute; `to` is empty when
  it carries nothing. The core passes it on as the event `NETWORKS`.

## Node (swg-noded) consequences
- `_csqtt_read_store` selects `device_id` FROM passwords + reads `devices`: a 2.5 store has neither → the query fails
  silently → the instance reports an empty store. It must read by the line that runs: 2.5 → `passwords.ip`, 2.1 →
  `devices` (a store that visited 2.5 keeps a stale `ip` column under 2.1, and a stale `devices` table under 2.5).
- A switch 2.1 → 2.5 re-addresses users in connect order (2.5 ignores the `devices` table). Back to 2.1: P0 measures.

## P0 (open)
Wire matrix (2.5 brought DTLS, wire revision CSQTT-WIRE-3), store round trip, phone legs.
