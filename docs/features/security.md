---
layout: default
title: Security & privacy
---

# Security & privacy

Haven contains zero telemetry, analytics SDKs, crash-reporting trackers, or Haven user accounts. Connection profiles, keys, and settings stay in local app storage unless you explicitly connect to a server or configure remote backup sync.

## App lock, deletion lock, and keyboard privacy

- **Biometric / PIN app lock:** Under **Settings -> Security & privacy**, lock Haven behind biometric authentication or your device PIN/pattern/password with an adjustable lock timeout (`Immediate`, `30s`, `1m`, `5m`, or `Never`), and optionally hide Haven's window previews from Android's recent-apps switcher.
- **Lock against deletion:** Long-press or swipe left on individual saved connections, PRoot Linux distros, or QEMU System VM images to enable **Lock against deletion**, requiring fresh biometric or device-credential verification before that item can be deleted.
- **Private keyboard enforcement:** Password, passphrase, PIN, token, SSH key, and terminal/desktop compose fields set `IME_FLAG_NO_PERSONALIZED_LEARNING` so soft keyboards do not record secrets into personalized dictionaries, and Haven warns when your active keyboard app holds full internet permission.

## SSH hardening and forwarded-agent prompts

- **Pre-auth host-key verification:** SSH sessions verify server host keys during key exchange before transmitting passwords, keys, or agent signatures. Unknown or changed host keys fail closed during background auto-reconnect, headless Tasker/MCP commands, and key deployment.
- **Post-quantum KEX & RSA refusal:** Under **Settings -> Security & privacy**, you can enable **Require post-quantum SSH KEX by default** and **Refuse RSA SSH algorithms by default** globally across interactive SSH, Mosh/ET bootstrap, headless SSH, key deploy, and MCP reverse tunnels (with per-connection overrides when talking to legacy equipment). On the **Keys** tab you can also generate hybrid post-quantum `ML-DSA-44 + Ed25519` keys, FIDO2/SK hardware keys, or non-exportable phone security-chip keys.
- **Forwarded SSH agent confirmation:** When SSH agent forwarding is enabled on a connection, remote processes cannot silently sign challenges. Every forwarded signature request triggers an **Allow SSH key use?** prompt on the phone showing the connection name, key label, and signature purpose (`log in as <user>` or `sign data`), defaulting to Deny on timeout.

## Agent consent, emergency stop, and SSRF-guarded egress

- **Off and loopback-only by default:** The [MCP agent server](../mcp-tools.md) under **Settings -> AI agent (MCP)** is disabled until turned on, binds to `127.0.0.1` by default, pairs each client with an explicit approval prompt and SHA-256-hashed 256-bit Bearer token, and gates sensitive tools per call or per session.
- **Emergency stop & flood muting:** Every agent consent sheet includes an emergency-stop button that denies all pending requests and shuts off the MCP server in one tap. Repeated egress prompts to the same `host:port` (6 prompts within 60 seconds) are auto-muted for 10 minutes and can be reviewed under **Settings -> AI agent (MCP)**.
- **Outbound egress gate & Linux sandboxes:** On-device AI/MCP tools (`web_fetch`, `run_in_uml(network="egress_consent")`, and `run_in_proot(network="egress_consent")`) require explicit per-host approval (`Allow once`, `Allow session`, or `Deny`), perform zero DNS lookups when denied, and enforce post-DNS SSRF blocks against loopback, RFC 1918 private LANs, link-local, and CGNAT/mesh IP ranges across redirects. `run_in_uml` defaults to an air-gapped kernel boot (`network="offline"`) over a disposable Copy-On-Write ext4 overlay.
- **Desktop coding-agent jail:** For workstation agents, the repository's `host/linux-sandbox/` helper pairs a Linux network-namespace jail with Haven's `request_egress_grant` tool so outbound connections from a desktop sandbox require HMAC-signed approval on your phone.

## Encrypted backups and vulnerability reporting

Backups exported or synced under **Settings -> Backup** are encrypted with AES-256-GCM using a 600,000-iteration PBKDF2-HMAC-SHA256 key (`HAVEN_BACKUP_V2`); see [Backup file format](../backup-format.md) for the wire specification and offline Python decrypter.

For privacy details and responsible security disclosure instructions, see the [privacy policy](../privacy-policy.html) and [SECURITY.md](https://github.com/GlassHaven/Haven/blob/main/SECURITY.md).

---

[← All features](../FEATURES.md) · [Backup file format](../backup-format.md)
