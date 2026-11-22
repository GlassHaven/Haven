---
layout: default
title: Desktops
---

# Desktops

Remote and on-device desktops: a VNC viewer, an RDP client, a SPICE client, a
GLKVM / PiKVM out-of-band console client, a GPU-accelerated native Wayland
compositor that runs inside Haven, and a multi-distro manager for full Linux
desktops on the phone. For the local *shell* side of the on-device distros, see
[Local Linux](local-linux.md).

## Desktop (VNC)

Remote desktop viewer with RFB 3.8 protocol support. Pinch-to-zoom, two-finger pan and scroll, single-finger drag for window management, configurable touch click gestures (**Settings → Desktop**: bind long-press, two-finger tap, and three-finger tap to right-click, middle-click, left-click, or disabled across VNC, RDP, SPICE, and GLKVM), and soft keyboard with X11 KeySym mapping. Fullscreen mode with NoMachine-style corner hotspot for session controls. Connect directly or tunnel through SSH. Supports Raw, CopyRect, RRE, Hextile, and ZLib encodings. Security types: **None**, classic **VncAuth** (DES), **VeNCrypt** (security type 19) with TLSPlain/X509Plain/TLSVnc/X509Vnc/TLSNone/X509None/Plain sub-types — connects to wayvnc, TigerVNC, libvncserver, x11vnc and other servers that require a username alongside a password, wrapping the socket in TLS after sub-type negotiation — and **Apple Remote Desktop** (security type 30) for macOS Screen Sharing. With a username set, Haven logs into that macOS account, so the server shares the user's own desktop; a password-only VncAuth login is tied to no account, and current macOS answers it with a separate login-window session.

## Desktop (RDP)

Remote Desktop Protocol client built on [IronRDP](https://github.com/Devolutions/IronRDP) via UniFFI Kotlin bindings. Connects to Windows Remote Desktop, xrdp (Linux), and GNOME Remote Desktop. **EGFX (MS-RDPEGFX) graphics-pipeline support** — ClearCodec and RemoteFX Progressive decoders light up the fast graphics path on modern Windows (verified against Windows Server 2025), with a slow-path fallback for servers that don't negotiate it. Pinch-to-zoom, pan, keyboard with per-connection layout selection (`en-US`, `en-GB`, `de-DE`, `de-CH`, `fr-FR`, `fr-BE`, `fr-CH`, `es-ES`, `es-419`, `it-IT`, `pt-PT`, `pt-BR`, `sv-SE`, `pl-PL`, or automatic device locale), mouse input, and per-connection audio and device redirection (remote sound routing, microphone input redirection, two-way text clipboard sync, single-folder sharing, location forwarding, and camera redirection). SSH tunnel support with auto-connect through saved SSH profiles. Saved connection profiles with optional stored password.

## Desktop (SPICE)

[SPICE](https://www.spice-space.org/) client for QEMU/KVM and libvirt virtual machines, built on a vendored Rust SPICE core exposed through UniFFI Kotlin bindings (the same approach as the RDP client). The display channel decodes the SPICE image codecs — raw bitmap, **LZ**, **GLZ** and **ZLIB-GLZ** dictionary compression, and **QUIC** (SFALIC), plus the image cache — alongside server draw operations, hardware-cursor shape and position, and multiple display surfaces. Input covers the keyboard (PC XT/AT Set-1 make/break and extended `0xE0` scancodes, with per-connection guest keyboard layout selection matching the RDP layout catalog), an absolute or server-relative pointer, mouse buttons and the scroll wheel. The viewer shares the VNC/RDP gestures: two-finger pinch-zoom and pan, and a soft keyboard. SSH tunnelling is supported — the SPICE core dials its own TCP socket, so Haven opens a local `-L` forward through a saved SSH profile and points the client at `127.0.0.1`. Decoding is verified pixel-correct against QEMU and Windows Server 2025 guests (the GLZ and QUIC paths). Configure SPICE connections in the Connections tab or via the agent (MCP).

## Desktop (GLKVM / PiKVM)

Out-of-band hardware KVM client for GL.iNet GLKVM units (a PiKVM `kvmd` fork) over HTTPS. Opens as a desktop tab alongside VNC, RDP, and SPICE: plays the device's live H.264 stream (`/streamer/stream`, hardware-decoded, up to 30 fps) and falls back to polling full-resolution HDMI snapshots from `/streamer/snapshot` when the stream is not `video/h264` (stock PiKVM serves MJPEG there) or cannot be opened or decoded, and sends touches, drags, scroll wheel notches, and keyboard input as USB HID events (`/api/hid/events/*`), so a phone can control a target machine with no software agent installed on the target. Relative mouse mode (BIOS/UEFI, installers, and anything without absolute pointing) drives the cursor with raw trackpad deltas: no local cursor is drawn, the trackpad speed control applies, and a tap clicks in place. Each profile has a **Mouse mode** setting (Auto, Absolute, Relative); on units that offer both mouse outputs, a toolbar button switches during the session.

- **Trust-on-first-use TLS & tunnel routing** — pins the unit's self-signed TLS leaf certificate on first connect (stored in the shared TOFU store) and routes over any per-profile SSH, WireGuard, Tailscale, or SOCKS tunnel.
- **Target keyboard layout table** — maps ASCII characters to physical `KeyboardEvent.code` key positions + `Shift` for UK or US target OS layouts (preventing `kvmd`'s US-only `/api/hid/print` printer from swapping `"`, `@`, `#`, and `\` on UK targets), falling back to `hid/print` for non-ASCII characters.
- **Automatic horizontal pillarbox calibration** — detects symmetric black pillarbox bars on decoded frames (such as a 16:10 laptop display mirrored inside a 16:9 `2560x1440` HDMI signal) and maps the USB HID absolute digitizer across the active desktop bounds while keeping full-bleed 16:9 displays unscaled.

## Agent-driven desktop control (RapidOCR + 2D k-d tree)

Every remote desktop tab (VNC, RDP, SPICE, and GLKVM) can be inspected and driven through the [MCP agent endpoint](../mcp-tools.md):

- **On-device RapidOCR + 2D k-d tree spatial index** — `inspect_desktop_tab` and `tap_desktop_text` run PP-OCRv5 mobile text detection and recognition on-device via ONNX Runtime (`RapidOcrEngine`) and build a cached 2D k-d tree (`OcrScreenIndex`) over `block`, `line`, and `word` bounding boxes.
- **Coordinate, text, and tree queries** — query `(x, y)` to find which text bounding box contains a point plus the `k` nearest UI labels (with both center and rectangle-edge distances), search text by substring or exact match (including a space-insensitive pass for narrow kerning) optionally anchored near `(nearX, nearY)`, or dump the full hierarchical `block -> line -> word` tree.
- **Pointer, anchor, and keyboard verbs** — click a matched label by text (`tap_desktop_text` with `anchor = center|left|right|top|bottom` and `nearX`/`nearY` disambiguation), move or drag the pointer (`move_desktop_mouse`, `drag_desktop_tab`), and send text or special key chords (`type_desktop_text` with `key` names like `Enter`/`Tab`/`Escape`/`Backspace`/arrows/`F1`–`F12` and `ctrl`/`alt`/`shift`/`meta` modifiers).
- **Shared-session collaboration & visual indicator** — user clicks, pointer moves, scroll gestures, and keystrokes on the desktop viewer are recorded in a per-tab ring buffer and returned in `inspect_desktop_tab` and `capture_desktop_tab` (`userInteractedSinceLastAgentAction`, `recentUserInteractions`), with each user click or move resolved through the 2D k-d tree to report the text label under or nearest to the user's touch. While the agent is interacting with a desktop tab, the pulsing red-eyed blue robot icon appears on the Desktop navigation tab, tab chip, top action bar, and fullscreen corner overlay; rotating the phone or toggling fullscreen does not affect MCP coordinates.

## Native Wayland Desktop

GPU-accelerated Wayland compositor (labwc) running natively inside Haven. Full interactive terminal with keyboard input, mouse interaction, server-side window decorations, pinch-to-zoom, and fullscreen mode with corner overlay menu. The GPU pipeline renders via GLES2 on the device's GPU (AHardwareBuffer allocator, ASurfaceControl zero-copy presentation). Native Wayland clients can render 3D content — includes a built-in GLES2 benchmark (rotating lit cube at 60fps on Mali-G715). **Display-scale / resolution control** — pick the compositor's output resolution from the toolbar or fullscreen menu; it reflows windows at the new resolution rather than just visually zooming. Configurable shell (/bin/sh, bash, zsh, fish) and shared keyboard toolbar (Esc, Tab, Ctrl, Alt, arrows, function keys, plus a Super/Mod4 key for compositor keybinds). External Wayland clients can connect via Shizuku (symlinks the socket to `/data/local/tmp/haven-wayland/`). No root required — runs in PRoot with an Alpine Linux rootfs.

## GPU-accelerated Linux GL apps

A single Linux GUI app can run in a **cage** (single-app kiosk compositor) with the device GPU passed through — no `/dev/dri`, no root. A host-side [virglrenderer](https://gitlab.freedesktop.org/virgl/virglrenderer) broker hands the **Mali** GPU to the guest:

- **virgl** (default) translates the guest's OpenGL onto the host GPU — OpenGL 2.1, on by default for cage apps (`GL_RENDERER = virgl (Mali-G715)`).
- **venus + zink** (experimental, toggled in Settings) routes the guest's Vulkan straight to the GPU and runs **zink** on top for modern OpenGL (~3.2 core), for apps that need newer GL than virgl exposes. Needs `mesa-vulkan-drivers` in the guest; off falls back to virgl. Verified on Mali-G715 with vkcube and a geometry-animating GL demo (the clip on the [landing page](../index.md)) running accelerated.

## Local Desktops (multi-distro manager)

A **Desktop → Manage** view installs and runs full Linux desktops on-device via PRoot, with no root. Pick a distro — **Alpine** (APK), **Debian** (APT; 13 Trixie or 12 Bookworm), **Ubuntu 26.04 LTS** or **24.04 LTS** (APT), **Arch Linux** (PACMAN), or **Void** (XBPS) — and install them side-by-side; each carries its native package manager. For each installed distro you can install, start, and stop desktop environments, open a shell into it, and read a Room-backed install log that names the layer that broke if a package install fails.

Desktop environments:

- **X11 (via Xvnc)** — Xfce4 or Openbox, each on its own VNC port, viewed through the in-app VNC client.
- **Nested Wayland (via wayvnc)** — a headless wlroots compositor inside the rootfs, surfaced over VNC. **Sway** is the supported, working option. Hyprland and niri are offered but GPU-limited: their renderers (aquamarine / smithay) are GLES-only with no software fallback, and the Android GPU isn't driveable by Mesa inside PRoot, so they can't currently initialise a backend (tracked on #162). For a GPU-accelerated local desktop, use the Native Wayland Desktop above; for a single GPU-accelerated app, use the cage path above.

### App Windows, Guest Services, and Community Recipes

Under **Desktop → Manage**, each installed PRoot distro also supports single-app Wayland/Xwayland windows (**App windows**) and supervised loopback daemons (**Guest services**):

- Built-in catalog presets cover GUI apps (`qmmp`, `audacious`, `dosbox`, `fs-uae`, `vice`) and local daemons (`mariadb` on `127.0.0.1:3306`, `ollama` on `127.0.0.1:11434`), applying PRoot audio/GL config stanzas and verifying SHA-256 checksums on any auxiliary assets.
- Tap **Browse catalog…** (or call `browse_guest_recipe_catalog` over MCP) to browse and filter Haven's published `schemaVersion: 1` recipe index (`https://glasshaven.github.io/Haven/recipes/index.json`, backed by `docs/recipes/index.json`) or a persisted custom `https://` catalog URL, inspect any recipe's generated guest shell script, and selectively add chosen app packs or service presets.
- Tap **Import recipe…** (or call `import_guest_recipes` / `export_guest_recipes` over MCP) to load additional `schemaVersion: 1` JSON recipe manifests directly from an `https://` URL (with optional 64-hex SHA-256 manifest pinning and selective `ids`) or a local `.json` file.
- Before adding any imported recipe, Haven previews the full generated guest install script and supervised daemon command. Recipes validate package-family keys (`APK`, `APT`, `PACMAN`, `XBPS`), package tokens, rootfs-relative `verifyBinary` / `verifyBinaries` paths, `https://` + 64-hex `sha256` asset pins, optional `postInstallScript` blocks (for both app packs and service presets, running after `sha256sum -c` asset verification), `supportedArches` (`uname -m`), and optional `/etc/os-release` `distroRules` (`osId`, `minVersion`, and per-distro `extraPackages`).

---

[← All features](../FEATURES.md)
