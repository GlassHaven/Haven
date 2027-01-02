---
layout: default
title: Features
---

# User Guide

Haven combines an SSH and serial terminal, remote and on-device desktops, a multi-protocol file and cloud manager, email, local Linux containers and virtual machines, AI chat, and an MCP agent bridge in one Android app.

Use the search icon at the top of this guide to find any topic, setting, or protocol, or open a section below. For install channels, editions, and build instructions, see the [overview page](index.md).

## Remote access and networking

- [Connections & networking](features/connections.md): saved connection profiles, SSH key and `step-ca` certificate management, TOTP and `age` keys, port forwarding (`-L`/`-R`/`-D`/`-J`), per-app userspace tunnels (WireGuard, Tailscale, NetBird, OpenVPN, AnyConnect, Yggdrasil, `stunnel`), proxies, port knocking, and `fwknop` Single Packet Authorization.
- [Terminal](features/terminal.md): SSH, Mosh, Eternal Terminal, Telnet, and USB/Bluetooth/BLE serial consoles; multiplexer session restore (`tmux`, `zellij`, `screen`, `byobu`); customizable keyboard toolbar and 16-color themes; serial-to-TCP bridging; OSC clipboard, URL, and notification sequences.
- [Desktops](features/desktops.md): VNC, RDP (IronRDP with EGFX), SPICE, and GLKVM/PiKVM hardware KVM viewers; native GPU-accelerated Wayland compositor (`labwc`); multi-distro local Linux desktop manager; QEMU System VMs (`.qcow2`/`.iso`).
- [Reticulum mesh](features/reticulum.md): offline-capable `rnsh` shell sessions, file transfers, and `-L`/`-D` TCP port forwarding over Reticulum networks.

## Files, mail, and AI

- [Files & cloud storage](features/files-and-cloud.md): unified file browser for local storage, SFTP/SCP, SMB, and 60+ cloud remotes via rclone; archive extraction (ZIP, 7z); `age` file encryption; Markdown preview, text editor, and image tools; built-in Media3 player with TV projection; on-device FFmpeg conversion and HLS/DLNA streaming.
- [Email & Mail Rules](features/email.md): multi-account IMAP/SMTP mail reader and composer, cross-filesystem attachments, and inbound Mail Rules automation with a background approval queue.
- [AI chat](features/chat.md): direct or tunneled chat against OpenAI-compatible, Ollama, Anthropic, and Gemini endpoints; system prompts, reasoning-effort controls, encrypted per-profile memory vaults, vision uploads, and on-device or external MCP tool servers.

## On-device Linux and USB

- [Local Linux on-device](features/local-linux.md): unrooted Linux distributions via PRoot (Alpine, Debian, Ubuntu, Arch, Void), daemonless OCI/Docker image pull, `Dockerfile` builds, `docker compose` projects, and per-distro DNS/proxy routing.
- [Linux Guest (UML)](features/uml-guest.md): an arm64 User-Mode Linux kernel running as an unprivileged app process with its own ext4 disk and isolated network stack (`Full` edition on arm64).
- [GPU acceleration](gpu-acceleration.md): how local Linux apps use the phone's GPU through Haven's host-brokered `virgl` (OpenGL 2.1) and opt-in `Venus + Zink` (Vulkan 1.4 and OpenGL 3.2) renderers, including toolkit compatibility notes.
- [USB device forwarding](features/usb.md): forward phone-attached USB devices (such as YubiKeys, ESP32 boards, or `adb` targets) to local Linux guests or to remote Linux hosts over USB/IP.
- [Reading USB drives](features/usb-drives.md): mount Linux-formatted (`ext4`, GPT, LUKS) USB flash drives and SSDs inside a local helper VM and browse them in the Files tab (`Full` edition).
- [USB card rescue console](features/usb-recovery-live.md): attach a failing SD card or reader directly as a raw block device (`/dev/nbd0`) in seconds for `ddrescue` imaging (`Full` edition on arm64).

## Automation, security, and languages

- [Agent transport (MCP)](mcp-tools.md): local and SSH-tunneled Model Context Protocol server with 260+ consent-gated tools, on-device RapidOCR desktop inspection, and Mutiny desktop terminal peering.
- [Automation (Tasker / Automate / MacroDroid)](features/automation.md): run commands on saved SSH servers from Android automation apps with variable passback (`%hstdout`, `%hstderr`, `%hexit`) and live terminal notifications.
- [Security & privacy](features/security.md): biometric app lock, deletion lock, private-keyboard flags, post-quantum SSH settings, forwarded-agent sign prompts, SSRF-guarded egress consent, and encrypted backups.
- [Backup file format](backup-format.md): wire specification and standalone Python decryption script for Haven `.enc` backup files, plus remote backup sync details.
- [Languages & translation](features/i18n.md): per-app language selection across 12 translated languages and how to contribute fixes on the web translation page.

---

[Overview](index.md) · [Backup file format](backup-format.md) · [Translate](translate.html) · [Privacy policy](privacy-policy.html) · [Vision](https://github.com/GlassHaven/Haven/blob/main/VISION.md)
