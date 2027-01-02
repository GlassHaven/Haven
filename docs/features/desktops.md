---
layout: default
title: Desktops
---

# Desktops

The **Desktop** tab (included in the **Full** edition) hosts remote graphical sessions (VNC, RDP, SPICE, and GLKVM/PiKVM hardware KVMs) alongside on-device Linux desktops: a native GPU-accelerated Wayland compositor, PRoot multi-distro desktops and single-app windows, and full QEMU System VMs.

All remote desktop viewers share up to `20x` pinch-to-zoom, inward bezel panning so corner controls can be pulled away from curved screen edges, fullscreen mode with a corner control hotspot, the configurable keyboard toolbar (including the `Fn` `F1`–`F12` overlay), and customizable multi-finger click gestures under **Settings -> Desktop (VNC & RDP)** (binding long-press, two-finger tap, and three-finger tap to right, middle, or left click).

## VNC

RFB 3.8 viewer supporting Raw, CopyRect, RRE, Hextile, and ZLib encodings over direct connections, SSH tunnels, or userspace tunnels:

- **Authentication:** `None`, classic `VncAuth`, **VeNCrypt** (TLS and X.509 sub-types with username + password for `wayvnc`, TigerVNC, `x11vnc`, and `libvncserver`), and **Apple Remote Desktop** (type 30) for macOS Screen Sharing (supplying your macOS username logs directly into that account's desktop session).
- **Input:** Touchscreen or virtual-touchpad cursor modes, deferred tap-and-drag handling so multi-selections in remote file managers are not cleared on drag start, and a text-compose helper for characters that cannot be sent directly as X11 KeySyms.

## RDP

Remote Desktop Protocol client powered by [IronRDP](https://github.com/Devolutions/IronRDP) for Windows Remote Desktop, Linux `xrdp`, GNOME Remote Desktop, and KDE `KRDP`:

- **Fast graphics pipeline:** Negotiates **EGFX (`MS-RDPEGFX`)** with ClearCodec, RemoteFX Progressive, and hardware-decoded H.264/AVC420 streams, falling back automatically for older servers.
- **Authentication & layouts:** Supports both NLA (CredSSP) and SSL/TLS-only PAM logins (`Use NLA` toggle), plus per-connection guest keyboard layouts (`en-US`, `en-GB`, `de-DE`, `de-CH`, `fr-FR`, `fr-BE`, `fr-CH`, `es-ES`, `es-419`, `it-IT`, `pt-PT`, `pt-BR`, `sv-SE`, `pl-PL`, or automatic device locale).
- **Device redirection:** Per-profile toggles for remote audio playback, phone microphone input, two-way text clipboard sync, single-folder sharing, GPS location forwarding, and camera redirection.

## SPICE

[SPICE](https://www.spice-space.org/) viewer for QEMU/KVM and `libvirt` virtual machines. Decodes Raw, LZ, GLZ, ZLIB-GLZ, and QUIC display streams with server draw operations and hardware cursors, sends PC XT/AT Set-1 scancodes with per-connection keyboard layout selection, and tunnels automatically over a saved SSH profile when configured.

## GLKVM / PiKVM (hardware KVM-over-IP)

Out-of-band BIOS/OS console viewer for GL.iNet GLKVM and PiKVM (`kvmd`) appliances over HTTPS:

- **Video & audio:** Hardware-decodes live H.264 video (`/streamer/stream` up to 30 fps) and falls back automatically to `/streamer/snapshot` polling on units serving MJPEG (such as stock PiKVM). Automatically calibrates symmetric horizontal pillarbox bars on non-16:9 target displays so absolute touch coordinates land accurately.
- **Low-latency USB HID input:** Streams keyboard, shortcut, scroll-wheel, and pointer events over binary `/api/ws` WebSocket frames (with REST fallback). Supports **Auto**, **Absolute**, and **Relative** mouse modes (switchable live from the session toolbar for BIOS/UEFI screens or OS installers without absolute tablet support) and maps US or UK target OS keyboard layouts to physical key positions.
- **TLS pinning:** Pins the appliance's self-signed TLS leaf certificate on first connect (TOFU) and works over any saved SSH or userspace tunnel.

## Native Wayland Desktop (`labwc`)

Runs a `labwc` Wayland compositor natively inside Haven on an Alpine PRoot userland without VNC encoding overhead:

- **Hardware GLES2 compositing:** Renders windows directly on the phone's GPU using `AHardwareBuffer` and `ASurfaceControl`.
- **Dynamic output resolution:** Change the compositor's virtual display scale and resolution live from the toolbar or fullscreen menu to reflow windows cleanly rather than zooming pixels.
- **External Wayland bridge:** Can expose the Wayland socket via Shizuku (`/data/local/tmp/haven-wayland/`) for external local clients.

## Local Desktops, App Windows, and Recipes (`Desktop -> Manage`)

Open **Desktop -> Manage** to install and run full Linux distributions side by side via PRoot (no root required): **Alpine**, **Debian** (12 Bookworm or 13 Trixie), **Ubuntu** (24.04 LTS or 26.04 LTS), **Arch Linux**, Void Linux, foreign-arch `x86_64` catalogs via `qemu-user`, or any pulled [OCI / Docker image](local-linux.md).

For each installed distro you can launch:

- **Full desktops:** **Xfce4** or **Openbox** over X11 (`Xvnc`), or **Sway** over Wayland (`wayvnc`), viewed automatically in an in-app desktop tab. (Note: `Hyprland` and `niri` require a kernel `/dev/dri` DRM node unavailable on unrooted Android.)
- **Single-app GPU windows (`App windows`):** Run individual Linux GUI applications inside a single-window `cage` compositor with hardware OpenGL 2.1 (`virgl`) or opt-in Vulkan 1.4 + OpenGL 3.2 (`Venus + Zink`). See [GPU acceleration](../gpu-acceleration.md) for setup and toolkit notes.
- **Supervised daemons (`Guest services`):** Start and monitor background loopback services (such as `mariadb`, `postgresql`, `redis`, `syncthing`, or `ollama`) bound to `127.0.0.1`.
- **Guest Recipe Catalog:** Tap **Browse catalog...** or **Import recipe...** on `App windows` or `Guest services` to inspect and install verified one-click recipes (including GIMP, Inkscape, LibreOffice, KiCad, Audacity, `mpv`, Geany, DB Browser for SQLite, and IntelliJ IDEA) with full shell-script preview and SHA-256 asset checks before execution.

## QEMU System VMs (`Desktop -> Manage -> System VM`)

When PRoot or the [arm64 UML kernel](uml-guest.md) cannot run an operating system you need (for example, a custom kernel, BSD, `x86_64` bootable ISO, or Windows image), expand **System VM** under **Desktop -> Manage**:

- Tap **Import image...** to add a bootable `.qcow2`, `.img`, or `.iso` image from device storage or a URL, choosing the matching guest architecture (`aarch64` or `x86_64`).
- Optional per-VM toggles provide **UEFI firmware (OVMF)**, **TPM 2.0 (`swtpm`)**, **GPU acceleration (QEMU 11 + Virgl)**, and configurable **Loopback TCP port forwards** (`127.0.0.1:<hostPort>-:<guestPort>`).
- Starting a System VM attaches its display automatically to an in-app VNC tab. Long-press or swipe a VM image to **Pin to top** or **Lock against deletion**. Because unrooted Android does not expose `/dev/kvm` to normal apps, System VMs run under QEMU software emulation (`tcg`).

## Agent-driven desktop control (RapidOCR)

When the [MCP agent endpoint](../mcp-tools.md) is enabled, paired AI agents can inspect and interact with VNC, RDP, SPICE, and GLKVM desktop tabs using on-device PP-OCRv5 text detection (`RapidOcrEngine`) and a 2D k-d tree spatial index (`inspect_desktop_tab`, `tap_desktop_text`, `move_desktop_mouse`, `type_desktop_text`). While an agent is interacting with a desktop tab, Haven shows a pulsing robot indicator on the tab bar and fullscreen overlay and logs your own concurrent clicks and keystrokes so you and the agent do not step on each other.

---

[← All features](../FEATURES.md) · [GPU acceleration](../gpu-acceleration.md) · [Local Linux on-device](local-linux.md)
