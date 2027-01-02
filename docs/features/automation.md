---
layout: default
title: Automation (Tasker / Automate / MacroDroid)
---

# Automation (Tasker / Automate / MacroDroid)

Trigger SSH commands on your saved servers from Android automation apps using Haven's built-in Tasker / Locale plugin action, or call Haven's local [MCP HTTP/HTTPS endpoint](../mcp-tools.md) from scripts.

## Plugin setup (`Run command on a Haven server`)

Haven includes the plugin directly in the main app (no separate companion APK):

- **Tasker:** Add `Action -> Plugin -> Haven`.
- **Automate:** Add the `Apps -> Plug-in action` block, tap `Pick plug-in`, and select `Haven`.
- **MacroDroid:** Add `Actions -> Applications -> Locale/Tasker Plugin -> Haven`.

Tap to configure the action:

- **Haven server:** Choose one of your saved SSH profiles.
- **Command:** Enter the shell command to run in the remote login shell. Your automation app substitutes its own `%variables` or `{lv=...}` placeholders into the command string before firing.
- **Wait until the command finishes:** Holds the macro step until the remote command exits and returns output variables (leave off for fire-and-forget execution).
- **Show the command in a live terminal:** Posts a one-tap **Watch `<server>`** notification (since Android blocks background broadcasts from opening foreground activities directly). Tapping the notification brings Haven forward, opens or reuses the profile's terminal tab, and runs the command live.

## Returned variables (wait mode)

When **Wait until the command finishes** is enabled, Haven returns three local variables to the automation host:

| Variable | Value |
| --- | --- |
| `%hstdout` | Standard output from the remote command |
| `%hstderr` | Standard error from the remote command |
| `%hexit` | Remote exit status (`-1` if the SSH connection failed) |

## Authentication and credential limits

- **Capability-token protection:** Saving a plugin action in Haven's configuration screen mints an HMAC-SHA256 capability token bound to that profile and execution mode inside the plugin bundle, while keeping the command text open for host variable substitution. Unauthenticated broadcasts from other apps on the phone are rejected.
- **Headless SSH rules:** Background plugin runs reuse an already-connected SSH session if one is open; otherwise Haven connects headlessly in the background. Headless connects work with stored passwords, unencrypted SSH keys, and passphrase-encrypted software keys whose passphrase is saved in Haven (without biometric key-unlock enabled). Hardware FIDO2/security-chip keys, biometric-locked keys, and interactive 2FA prompts require opening the connection interactively in Haven first.

## Scripted HTTP / HTTPS access (MCP)

For shell scripts, `curl`, or HTTP blocks in automation apps, enable **Settings -> AI agent (MCP)** to expose `run_command` (and 260+ other tools) on `http://127.0.0.1:8730/mcp` (or local TLS `https://127.0.0.1:8750/mcp` with an exportable root CA `.crt`). Pair once on the phone to obtain a Bearer token. See [Agent transport (MCP)](../mcp-tools.md).

---

[← All features](../FEATURES.md)
