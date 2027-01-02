---
layout: default
title: Haven
---

<p align="center" style="font-size:.9em">
  <b>English</b> · <a href="zh/">简体中文</a> · <a href="es/">Español</a> · <a href="fr/">Français</a> · <a href="de/">Deutsch</a> · <a href="pt/">Português</a> · <a href="ru/">Русский</a> · <a href="ja/">日本語</a> · <a href="ko/">한국어</a> · <a href="ar/">العربية</a> · <a href="hi/">हिन्दी</a> · <a href="bn/">বাংলা</a>
</p>

<p align="center">
  <a href="https://github.com/GlassHaven/Haven/releases/latest">
    <img src="https://img.shields.io/github/v/release/GlassHaven/Haven?style=flat-square" alt="Release" />
  </a>
  <a href="https://f-droid.org/en/packages/sh.haven.app">
    <img src="https://img.shields.io/f-droid/v/sh.haven.app?style=flat-square" alt="F-Droid" />
  </a>
  <a href="https://github.com/GlassHaven/Haven/actions/workflows/ci.yml?query=branch%3Amain">
    <img src="https://img.shields.io/github/check-runs/GlassHaven/Haven/main?style=flat-square&label=build" alt="Build" />
  </a>
  <a href="https://github.com/GlassHaven/Haven/blob/main/LICENSE">
    <img src="https://img.shields.io/github/license/GlassHaven/Haven?style=flat-square" alt="License" />
  </a>
  <img src="https://img.shields.io/badge/Android-8.0%2B-3ddc84?style=flat-square&logo=android&logoColor=white" alt="Android 8.0+" />
</p>

<p align="center">
  Open source under AGPLv3. No telemetry. No ads. No account.
</p>

<p align="center">
  <img src="hero-ai-chat.jpg" width="280" style="max-width:46%;border-radius:8px;vertical-align:top" alt="Haven Chat calling a remote ComfyUI MCP server over SSH and rendering the generated poster inline" />
  &nbsp;&nbsp;
  <video autoplay loop muted playsinline width="280" style="max-width:46%;border-radius:8px;vertical-align:top">
    <source src="https://github.com/GlassHaven/Haven/releases/download/v5.60.4/haven-transparency.webm" type="video/webm">
    <source src="https://github.com/GlassHaven/Haven/releases/download/v5.60.4/haven-transparency.mp4" type="video/mp4">
  </video>
</p>

<p align="center" style="font-size:.85em">
  Left: Haven Chat driving a self-hosted 30B model and ComfyUI MCP server over SSH, rendering the generated poster inline. Right: terminal transparency over a live device wallpaper (<a href="https://magicfluids.com/">MagicFluids</a>).
</p>

## Download and editions

Haven requires Android 8.0 (API 26) or newer and is published on two signing tracks:

<table>
<thead><tr><th>Source</th><th>What it ships</th></tr></thead>
<tbody>
<tr><td><a href="https://f-droid.org/en/packages/sh.haven.app"><b>F-Droid</b></a></td><td>Built from source by F-Droid and signed with F-Droid's key. Ships the <b>Full</b> edition.</td></tr>
<tr><td><a href="https://github.com/GlassHaven/Haven/releases/latest"><b>GitHub Releases</b></a></td><td>Signed with Haven's release key (also used by Obtainium and ObtainX). Ships <b>Full</b>, <b>Storage</b>, and <b>Terminal</b> editions for arm64, armv7, and x86_64.</td></tr>
</tbody>
</table>

### Choosing an edition

GitHub Releases provides three APK editions sharing the `sh.haven.app` package ID:

| Edition | Included features |
| --- | --- |
| **Full** | Everything: SSH/Mosh/ET/serial terminal, SFTP/SMB, rclone cloud remotes, PRoot Linux, Wayland/VNC/RDP/SPICE/GLKVM desktops, QEMU and UML virtual machines, FFmpeg media conversion, and on-device RapidOCR. |
| **Storage** | Terminal, tunnels, keys, SFTP/SMB, rclone cloud remotes, and PRoot Linux shells. Excludes remote/local desktop viewers, virtual machines, FFmpeg, and RapidOCR. |
| **Terminal** | Smallest download (~40 MB on arm64): SSH/Mosh/ET/Telnet/serial terminal, tunnels, keys, SFTP/SMB, and PRoot Linux shells. Excludes rclone, desktops, virtual machines, FFmpeg, and RapidOCR. |

### Switching editions or install sources

To move between `Full`, `Storage`, and `Terminal`, or between F-Droid and GitHub Releases, open **Settings -> About -> Edition & install source**:

- **Between GitHub Releases editions (same signing key):** Haven downloads the target APK for your device ABI and installs it in place, keeping your connections, SSH keys, and local Linux containers intact.
- **Between F-Droid and GitHub Releases (different signing keys):** Android requires an uninstall before changing signing keys. The dialog warns if you have non-exportable hardware-backed SSH keys or local Linux containers, walks through exporting an encrypted backup first, and provides one-tap links for Obtainium/ObtainX (`obtainium://`) or F-Droid clients before you uninstall and restore under **Settings -> Backup**.

## Screenshots

<p align="center">
  <img src="https://raw.githubusercontent.com/GlassHaven/Haven/main/fastlane/metadata/android/en-US/images/phoneScreenshots/1_terminal.png" width="160" alt="Terminal" />
  <img src="https://raw.githubusercontent.com/GlassHaven/Haven/main/fastlane/metadata/android/en-US/images/phoneScreenshots/2_connections.png" width="160" alt="Connections" />
  <img src="https://raw.githubusercontent.com/GlassHaven/Haven/main/fastlane/metadata/android/en-US/images/phoneScreenshots/3_wayland_desktop.png" width="160" alt="Wayland desktop" />
  <img src="https://raw.githubusercontent.com/GlassHaven/Haven/main/fastlane/metadata/android/en-US/images/phoneScreenshots/4_cloud_storage.png" width="160" alt="Cloud storage" />
  <img src="https://raw.githubusercontent.com/GlassHaven/Haven/main/fastlane/metadata/android/en-US/images/phoneScreenshots/6_vnc_desktop.png" width="160" alt="VNC desktop" />
  <img src="https://raw.githubusercontent.com/GlassHaven/Haven/main/fastlane/metadata/android/en-US/images/phoneScreenshots/7_keys.png" width="160" alt="Keys" />
</p>

## What Haven includes

- [Terminal](features/terminal.md): SSH, Mosh, Eternal Terminal, Telnet, and USB/Bluetooth/BLE serial consoles with `tmux` session restore, customizable keyboard toolbars, and custom 16-color palettes.
- [Desktops](features/desktops.md): VNC, RDP (IronRDP + EGFX), SPICE, and GLKVM/PiKVM viewers, a native GPU-accelerated Wayland compositor, local PRoot Linux desktops, and QEMU System VMs.
- [Files & cloud storage](features/files-and-cloud.md): SFTP/SCP, SMB, and 60+ rclone cloud providers with cross-backend copy/paste, archive extraction, Markdown preview, Media3 playback with TV projection, and FFmpeg conversion.
- [Connections & networking](features/connections.md): SSH keys (including FIDO2, Android Keystore hardware keys, `ML-DSA-44 + Ed25519`, and `step-ca` certificates), TOTP and `age` identities, port forwarding, per-app WireGuard/Tailscale/NetBird/OpenVPN/AnyConnect/Yggdrasil/`stunnel` tunnels, port knocking, and `fwknop` SPA.
- [Email & Mail Rules](features/email.md): multi-account IMAP/SMTP client with cross-filesystem attachments and rule-based inbound automation.
- [AI chat](features/chat.md): OpenAI-compatible, Ollama, Anthropic, and Gemini chat over direct, SSH-forwarded, or tunneled routes, with live thinking blocks, encrypted memory vaults, and MCP tools.
- [Local Linux on-device](features/local-linux.md): Alpine, Debian, Ubuntu, Arch, and Void via PRoot, plus daemonless OCI/Docker image pulls, `Dockerfile` builds, and `docker compose`.
- [Linux Guest (UML)](features/uml-guest.md): an arm64 User-Mode Linux kernel running as an app process with its own ext4 disk and network stack.
- [USB drives](features/usb-drives.md), [rescue console](features/usb-recovery-live.md), and [USB forwarding](features/usb.md): read `ext4`/LUKS USB drives, image failing SD cards with `ddrescue`, or forward USB hardware to remote hosts over USB/IP.
- [Reticulum mesh](features/reticulum.md): shell, file transfer, and TCP port forwarding over offline-capable Reticulum networks.
- [Agent transport (MCP)](mcp-tools.md): 260+ consent-gated tools, on-device RapidOCR desktop inspection, and Mutiny desktop terminal peering.
- [Security & privacy](features/security.md): biometric lock, private-keyboard flags, post-quantum SSH options, SSRF-guarded egress approval, and AES-256-GCM encrypted backups with optional remote sync.

Browse the [User Guide index](FEATURES.md) for every topic.

## How the pieces work together

Because transports, filesystems, local containers, and tunnels share one process, workflows do not require juggling separate helper apps:

- Route individual SSH, desktop, or AI profiles through WireGuard, Tailscale, NetBird, or `stunnel` without occupying Android's single system VPN slot.
- Copy a directory from an S3 or Google Drive remote, switch tabs, and paste it directly onto an SFTP or SMB server.
- Stream a cloud video to FFmpeg over an internal HTTP bridge and upload the converted output straight back to the cloud folder without staging the full source file on phone storage.
- Connect an SSH jump host or local port forward and open a VNC, RDP, SPICE, or GLKVM desktop tab over that tunnel with shared clipboard and keyboard toolbars.
- Plug a YubiKey into the phone over USB-C and forward it over SSH + USB/IP to a remote Linux workstation, approving touches physically on the phone.
- Run a CLI tool or multi-container `docker compose` stack inside on-device Linux while forwarding your SSH agent (with per-signature phone approval).

## Languages

Haven's interface is translated into 12 languages (English, Simplified Chinese, Spanish, Hindi, Arabic with RTL layout, Portuguese, Bengali, Russian, Japanese, Korean, French, and German) and can be switched independently of the system language under **Settings -> Appearance -> Language**.

See [Languages & translation](features/i18n.md) or visit the [web translation page](translate.html) to suggest fixes or start a new locale.

## Build from source

Building the full app from source requires Android SDK/NDK, [Rust](https://rustup.rs/) with Android targets and `cargo-ndk`, and [Go](https://go.dev/dl/) 1.26+ with `gomobile`:

```bash
# Rust targets (RDP, SPICE, Reticulum)
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
cargo install cargo-ndk

# Go mobile bindings (rclone, tunnels)
go install golang.org/x/mobile/cmd/gomobile@latest
go install golang.org/x/mobile/cmd/gobind@latest

git clone --recurse-submodules https://github.com/GlassHaven/Haven.git
cd Haven
./gradlew :app:assembleArm64FullDebug -PtargetAbi=arm64
```

Output APKs are written under `app/build/outputs/apk/`.

## Links

- [User Guide index](FEATURES.md)
- [GitHub issues](https://github.com/GlassHaven/Haven/issues)
- [Privacy policy](privacy-policy.html)
- [Source repository](https://github.com/GlassHaven/Haven)
- [Ko-fi](https://ko-fi.com/glassontin)

---

<p align="center">
  <sub>
    Haven is open source under <a href="https://github.com/GlassHaven/Haven/blob/main/LICENSE">AGPLv3</a>.
    &middot; Android is a trademark of Google LLC.
  </sub>
</p>
