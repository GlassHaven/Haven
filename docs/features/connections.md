---
layout: default
title: Connections & networking
---

# Connections & networking

The **Connections** tab manages your saved servers, serial devices, cloud remotes, AI endpoints, and local Linux containers, along with the tunnels and firewall hooks that run before a session opens. SSH keys, certificates, TOTP codes, and `age` encryption keys live on the **Keys** tab.

## Connection profiles and quick connect

Each saved profile targets one transport:

- **Terminal & shell:** SSH, Mosh, Eternal Terminal (ET), Telnet, Local Shell (PRoot), Linux Guest (UML), and [USB, Bluetooth Classic, or BLE serial consoles](terminal.md#serial-consoles-bluetooth-ble-usb)
- **Desktops (`Full` edition):** VNC, RDP, SPICE, and GLKVM / PiKVM
- **Files, mail, mesh, & AI:** SFTP/SCP, SMB, Cloud Storage (rclone), Email (IMAP/SMTP), [Reticulum mesh](reticulum.md), TLS (`stunnel`), and [AI chat endpoints](chat.md)

From the **Connections** tab you can:

- Use the quick-connect bar at the top (or `ssh://`, `rdp://`, `vnc://`, and `haven://connect` links) to open a one-off **Connect without saving** session.
- Tap **Import hosts** in the top bar (or inside **New Connection -> SSH**) to bulk-import hosts from an OpenSSH `~/.ssh/config` file (including wildcard defaults, `%h`, and `ProxyJump`), JSON host exports, or CSV files.
- Organize profiles into collapsible groups, swipe left or long-press to **Pin to top**, or enable **Lock against deletion** (requiring biometric or device-PIN authentication before a profile can be removed).
- Place the resizable **Saved Connections** widget on your Android home screen, optionally filtered to one group and sorted by saved order or recent activity.

## SSH forwarding, jump hosts, and agent safety

SSH profiles verify server host keys during key exchange before sending any user credentials. Unknown host keys prompt interactively on foreground connects and fail closed during background auto-reconnect or headless execution.

- **Port forwarding (`-L`, `-R`, `-D`):** Bind local (`-L`), remote (`-R`), or dynamic SOCKS5 (`-D`) forwards on any SSH or client-mode `stunnel` profile. Tunnel-only SSH profiles can bring up forwards without opening an interactive shell.
- **Jump hosts (`-J`):** Chain multi-hop SSH connections via **Jump host** (`ProxyJump`); dependent connections render as a nested tree in the Connections list.
- **SSH agent forwarding:** When agent forwarding is enabled on an SSH profile, remote programs cannot silently sign with your keys. Every signature request raises an **Allow SSH key use?** prompt on the phone naming the connection, key, and purpose (`log in as <user>` or `sign data`), and automatically denies the request if left unanswered.

## Per-app tunnels and proxies

Manage standalone tunnels under **Settings -> Tunnels**, or bind any connection profile to a tunnel via **Route through**. Because Haven runs its tunnels in userspace, they do not consume Android's single system VPN slot, leaving other apps on your phone untouched.

Supported tunnel and proxy types:

- **WireGuard** and **Tailscale** (including **Tailscale exit nodes**: tap **Fetch exit nodes** in the tunnel editor to select a tailnet exit node for the next connect)
- **NetBird** and **Yggdrasil** IPv6 mesh
- **OpenVPN** and **Cisco AnyConnect / OpenConnect (`ocserv`)**
- **Cloudflare Access** and **SOCKS4 / SOCKS5 / HTTP** proxies (compatible with Tor `.onion` services)
- **TLS (`stunnel`):** Client-mode TLS wrapper available both under **Settings -> Tunnels** and as a first-class **Connections** transport. Supports decoupled `Custom SNI` and `Certificate hostname` (`checkHost`), leaf/CA/SPKI (`pin-sha256:`) pinning with `Fetch & pin cert`, mutual TLS (mTLS) client certificates from Android `KeyChain` or `.p12`/`.pfx` bundles, and dual SOCKS5/HTTP or raw TCP listeners.

### Proxy bypass list and underlay routing

- **Proxy bypass list:** Under **Settings -> Tunnels -> Proxy bypass list**, enter IPv4/IPv6 addresses, CIDRs, hostnames, wildcards (`*.lan`), or `:port` rules that should connect directly instead of traversing an active tunnel or SSH `-D` proxy.
- **Carrier tunnels & interface binding:** When a `Yggdrasil`, `AnyConnect`, or `stunnel` gateway is only reachable inside another private network, set **Route underlay through** in the tunnel editor to chain it over another saved tunnel's loopback SOCKS5 port. On `WireGuard`, `AnyConnect`, and `stunnel` tunnels, **Underlay network** can also bind outbound tunnel sockets directly to `Wi-Fi`, `Cellular`, or `Ethernet` when the phone is attached to an isolated LAN without default internet routing.

## Port knocking and Single Packet Authorization (`fwknop`)

For servers whose SSH or desktop ports stay closed at the firewall until authorized:

- **Port knocking:** Enter whitespace- or comma-separated `port[/proto]` tokens (such as `7000/tcp 8000/udp 9000/tcp`) on a connection profile. Haven sends the TCP/UDP sequence before dialing on direct connections and includes a **Test knock** button in the editor.
- **Single Packet Authorization (`fwknop`):** Sends a single AES-256-CBC encrypted, HMAC-SHA256 authenticated UDP packet compatible with `fwknopd` (`2.6.x` default format) before dialing. Configure the Rijndael and HMAC keys (passphrase or base64), access ports (such as `tcp/22`), UDP destination port (default `62201`), and allow-IP mode (**Source IP** `0.0.0.0` for mobile/CGNAT networks, **Resolve public IP**, or **Explicit IP**). Use **Test SPA** in the profile editor to verify firewall rules before saving.

## Keys, certificates, TOTP, and `age`

Open the **Keys** tab to manage credentials stored on the phone:

### SSH keys and hardware tokens

- **Software keys:** Generate or import Ed25519, ECDSA, RSA, or hybrid post-quantum **ML-DSA-44 + Ed25519** (`ssh-mldsa44-ed25519`, automatically using Haven's `sshlib` engine) keys in OpenSSH, PEM, or Dropbear format. Use **Deploy key** to install a public key into a server's `~/.ssh/authorized_keys`.
- **FIDO2 / SK security keys (`ed25519-sk`, `ecdsa-sk`):** Authenticate over USB-C or NFC with external hardware keys such as a YubiKey, including resident-key discovery and OpenSSH CA certificate attachment (`sk-*-cert-v01@openssh.com`). You can also forward a USB YubiKey to a remote server; see [USB device forwarding](usb.md).
- **Phone security-chip keys (StrongBox / TEE):** Generate an ECDSA P-256 key inside the phone's hardware keystore. The private key never leaves the chip, cannot be exported or included in `.enc` backups, and requires fresh biometric confirmation on each SSH sign-in (only when the server accepts that public key). Factory resets or biometric re-enrollment invalidate security-chip keys, and headless background tasks cannot use them.
- **OpenKeychain (PGP):** Delegate SSH authentication to keys managed in the external OpenKeychain app.

### SSH certificates (`step-ca`)

Under **Keys**, add a Smallstep `step-ca` Certificate Authority (bootstrapped by URL + root fingerprint or PEM) to mint short-lived SSH user certificates via OIDC PKCE sign-in, and optionally trust SSH host CA public keys across your connections.

### Authenticator (TOTP) and `age` file encryption

- **Authenticator (TOTP):** Scan an `otpauth://` QR image or paste a base32 secret on the **Keys** tab to generate 6-digit time-based one-time codes with one-tap copy.
- **Encryption identities (`age`):** Generate or import X25519 `age1...` identities on the **Keys** tab to encrypt and decrypt `.age` files directly from the [Files browser](files-and-cloud.md).

---

[← All features](../FEATURES.md)
