---
layout: default
title: Files & cloud storage
---

# Files & cloud storage

The **Files** tab gives local folders, SAF document trees, SFTP/SCP servers, Windows/Samba (SMB) shares, [Reticulum `rnsh` nodes](reticulum.md), and 60+ cloud storage providers (via [rclone](https://rclone.org)) a single file browser with cross-backend copy and paste. (Note: rclone cloud remotes are included in the **Full** and **Storage** editions; FFmpeg conversion requires the **Full** edition.)

## Browsing, cross-backend transfers, and Share intake

- **Cross-filesystem clipboard:** Long-press or tap **Select** to pick multiple files and folders, tap **Copy** or **Cut**, switch to any other local, SFTP, SMB, or cloud tab, and tap **Paste**. When copying between two rclone cloud remotes on supporting providers, rclone performs a direct server-side copy without routing bytes through the phone.
- **Share via SFTP (built-in SFTP server):** On any Local or SAF folder tab, tap the **Share** icon in the top bar to expose a selected folder over active Wi-Fi on an unprivileged TCP port (default `8022`) without root or an open terminal tab. Shares default to read-only (with optional folder and per-key write permissions and `30 min` / `1 h` / `4 h` auto-stop timers), authenticate clients exclusively by SSH public key (`ssh-ed25519`, `ecdsa-sha2-nistp256/384/521`, `rsa-sha2-256/512`), display a stable Tink-protected `ssh-ed25519` host key fingerprint for `sshfs` and `sftp` verification, disable shell/`exec`/port-forwarding channels, let you revoke keys or disconnect active clients live, and close immediately if Wi-Fi disconnects or Android revokes folder access.
- **Share from other Android apps:** Choosing **Haven** in Android's system **Share** sheet (`ACTION_SEND` / `SEND_MULTIPLE`) saves the shared files safely into your `Downloads` folder (renaming collisions to `name (1).ext`) and opens the **Files** tab straight to them. Sharing a single archive opens it directly in the archive viewer.
- **Permissions editor:** Edit octal permissions and `rwx` owner/group/other checkboxes on SFTP/SCP and local filesystems.

## Archives and `age` file encryption

- **Archive inspection & extraction:** Tap `.zip` (including password-protected WinZip AES archives) or `.7z` files to browse contents, adjust legacy filename character encodings if non-UTF-8 names appear garbled, and extract selected entries or the whole archive.
- **`age` encryption & decryption:** Encrypt any file to one or more saved `age1...` recipients (managed on the **Keys** tab) or a passphrase, and decrypt `.age` files in place.

## Built-in editors and viewers

- **Text & code editor:** Syntax highlighting, find and replace, configurable wrap, and color schemes matched to your terminal theme.
- **Markdown preview:** Tapping any `.md` file renders GitHub-Flavored Markdown (tables, task lists, callout alerts, fenced code blocks with copy buttons, and sibling images on the same storage backend) with a heading outline drawer and relative `.md` link navigation. Tap **Edit** to switch into the text editor. Remote `http(s)://` images are shown as links rather than fetched automatically so opening a document never leaks your IP.
- **Image tools (`Full` edition):** Preview images and apply crop, 90-degree rotation, or four-corner perspective correction.

## Cloud storage and folder sync (rclone)

Connect Google Drive, Dropbox, OneDrive, S3-compatible buckets, Backblaze B2, WebDAV, Nextcloud, Mega, Proton Drive, and dozens of other rclone backends with automatic browser OAuth where required:

- **Folder sync profiles:** Create reusable **Copy**, **Mirror (Sync)**, or **Move** jobs between any two paths with include/exclude globs, file-size limits, bandwidth caps, and a **Dry run** preview before modifying files.
- **Share links & folder size:** Generate public provider share URLs on supported backends and compute recursive folder totals.
- **DLNA server:** Expose local or cloud media folders to smart TVs and network players on your LAN.

## Media playback, TV projection, and FFmpeg conversion

- **Built-in Media3 player:** Play audio and video straight from Local, SAF, SFTP, SMB, or rclone tabs with `0.25x`–`2x` playback speed, track selection, `A−`/`A+` subtitle font scaling (`7sp`–`32sp`), and automatic local HLS stream-copy escalation for containers ExoPlayer cannot seek directly.
- **External TV / monitor projection:** When an HDMI, USB-C DisplayPort, or wireless display is connected, video projects full-screen onto the external display while the phone screen turns into a dark OLED touchpad remote (single-tap to show/hide controls, double-tap center to play/pause, double-tap left or right to seek `−10s` / `+10s`).
- **On-device FFmpeg conversion (`Full` edition):** Long-press any audio or video file (or share a video from another app) and tap **Convert**. Powered by FFmpeg 8.0 (with an optional toggle to run FFmpeg inside an installed guest Linux distro instead):
  - Choose container (`MP4`, `MKV`, `WebM`, `MOV`, `AVI`, `MPEG-TS`, `MP3`, `WAV`, `OGG`, `Opus`, `FLAC`, `M4A`), video codec (`H.264`, `H.265`, `VP9`, `VP8`, `MPEG-4`, or lossless **Stream copy**), and audio codec (`AAC`, `MP3`, `Opus`, `Vorbis`, `FLAC`, `PCM`, or **Stream copy**).
  - Preview video filters (brightness, contrast, saturation, gamma, sharpen, denoise, deshake stabilization, auto color, speed, rotation) on a live still frame and test audio filters (gain, EBU R128 loudness normalization) on a 5-second clip before encoding.
  - For rclone cloud files, FFmpeg streams the source directly over an internal HTTP VFS bridge and can upload the finished output straight back to the remote cloud directory without downloading the entire source file to phone storage first.
  - **HLS LAN streaming:** Transcode or remux any local or cloud media file into a live HTML5 HLS stream on your LAN IP so another device or browser on the same Wi-Fi can watch immediately.

---

[← All features](../FEATURES.md)
