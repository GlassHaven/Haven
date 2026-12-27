---
layout: default
title: Security & privacy
---

# Security & privacy

Screen lock with biometric or device PIN/password/pattern, configurable timeout (immediate/30s/1m/5m/never), no telemetry or analytics, local storage only. Keyboard security: credential, PIN, token, SSH key, and terminal/desktop compose inputs enforce `IME_FLAG_NO_PERSONALIZED_LEARNING` so keyboard apps do not add secrets to personalized dictionaries, with a warning when the active keyboard has internet access. SSH connections verify server host keys during key exchange before sending user credentials (failing closed on unknown host keys during background auto-reconnect and auto-deploy). Encrypted backup/restore with AES-256-GCM. See the [privacy policy](../privacy-policy.html) and [SECURITY.md](https://github.com/GlassHaven/Haven/blob/main/SECURITY.md) for private vulnerability reporting.

For desktop coding agents, `host/linux-sandbox/` provides a Linux network-namespace jail and root egress proxy that asks Haven (`request_egress_grant`) for user approval (`Allow once`, `Allow session`, or `Deny`) on the phone, verifying HMAC-signed grants before opening outbound connections.

For on-device AI chat and local MCP tools, `web_fetch`, `run_in_uml(network="egress_consent")`, and `run_in_proot(network="egress_consent")` enforce the same non-bypassable `Allow once` / `Allow session` / `Deny` egress sheet on device alongside pre-consent hostname validation (no DNS queries on `Deny`) and post-DNS SSRF filtering against loopback, RFC 1918 LAN, link-local, and CGNAT/mesh addresses. `run_in_uml` defaults to an air-gapped kernel boot (`network="offline"`, no `vec0` NIC) over an ephemeral Copy-On-Write disk overlay (`persistent=false`), while `run_in_proot` supports `sandbox=true` (isolated `/tmp` and stripped host bind mounts) and `strict_loopback` socket filtering.

The encrypted backup wire format (PBKDF2/AES-GCM envelope) and a Python recipe for manual decryption are documented in [Backup file format](../backup-format.md).

---

[← All features](../FEATURES.md)
