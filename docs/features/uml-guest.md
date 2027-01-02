---
layout: default
title: Linux Guest (UML)
---

# Linux Guest (UML)

The **Linux Guest (UML)** transport boots an arm64 User-Mode Linux kernel (`libvmlinux.so`) as an unprivileged Android app process. Unlike [Local Shell (PRoot)](local-linux.md), which translates paths in userspace against Android's host kernel, UML runs its own Linux kernel with its own `/proc`, `ptrace`, virtual block devices, and isolated TCP/IP stack.

Linux Guest (UML) is included in the **Full** edition on `arm64-v8a` devices and requires about 600 MB of free app storage on first boot.

## When to use UML vs. PRoot vs. System VM

| Runtime | Startup time | Kernel & isolation | Best for |
| --- | --- | --- | --- |
| **Local Shell (PRoot)** | Instant (~4 MB initial download) | Shares Android kernel via syscall translation | Everyday CLI tools, compilers, `docker`/`docker compose`, and GUI desktops |
| **Linux Guest (UML)** | 10–20 seconds (~536 MB ext4 image) | Real arm64 Linux kernel running natively as a host process | Tools that break under PRoot (`ptrace`/debuggers, unusual `/proc` checks, `mount`), or isolated testing of untrusted scripts |
| **QEMU System VM** ([Desktops](desktops.md)) | Minutes (full hardware emulation) | Full emulated `aarch64` or `x86_64` machine (UEFI/BIOS) | Booting foreign `.iso`/`.qcow2` OS images (custom Linux kernels, BSD, Windows) |

## Getting started

1. Open **Connections -> +** and select **Linux Guest (UML)** as the transport, then give the profile a name and save. (If the transport is hidden, check **Settings -> About -> Edition & install source** to confirm you are on the arm64 **Full** edition.)
2. Tap the connection to start it. The first boot unpacks a ~536 MB Alpine aarch64 ext4 rootfs image into private app storage; subsequent boots skip unpacking and reach the `uml:~#` root prompt in roughly 10–20 seconds.
3. Run `apk update` once inside the guest, then install packages normally (for example, `apk add python3 gcc musl-dev git nodejs`).
4. Close the terminal tab (or run `poweroff`) when finished. Haven sends a clean shutdown signal so the journaled ext4 filesystem unmounts cleanly, preserving any files or packages you installed inside the image.

## Resources, storage, and host file sharing

- **Fixed memory and disk:** Each booted UML guest gets **384 MB of RAM** and the **~536 MB ext4 root disk**. Close guest tabs you are not actively using to reclaim RAM.
- **Isolated storage by default:** The guest kernel cannot see `/sdcard`, your contacts, or other PRoot containers. If you want to pass output files out to Haven, mount the confined shared directory inside the guest:

```bash
mkdir -p /host
mount -t hostfs none /host
```

`/host` maps strictly to Haven's private `uml/share` folder (the same folder where the [USB card rescue console](usb-recovery-live.md) writes `ddrescue` images).
- **Image upgrades:** If a future Haven release bumps the bundled `uml/rootfs.version`, the base rootfs image is re-unpacked on next boot. Copy important work out through `/host`, `git`, or `scp` rather than treating the rootfs image as permanent archival storage.

## Sandboxed execution for AI chat and MCP (`run_in_uml`)

When driven headlessly by [AI chat](chat.md) or an external MCP agent via `run_in_uml`, Haven boots the UML kernel over an **ephemeral Copy-On-Write ext4 overlay** (`persistent: false` by default, discarding disk edits when the command exits) with an isolated per-job `/host` scratch folder and three selectable network modes:

- `offline` (default): Boots the kernel with no network interface (`vec0` omitted), creating an air-gapped Linux sandbox.
- `egress_consent`: Routes all outbound guest traffic through Haven's `EgressGateProxy`, prompting you on the phone (`Allow once`, `Allow session`, `Deny`) per destination host while blocking loopback and private-LAN SSRF targets.
- `online`: Connects `vec0` through userspace [passt](https://passt.top) (`--no-map-gw`, keeping the phone's own `127.0.0.1` services unreachable from the guest).

## Source availability (GPL-2.0)

The bundled UML kernel (`libvmlinux.so`) and `passt` binary are licensed under GPL-2.0 (and GPL-2.0-or-later). Complete corresponding source code, Android compatibility patches, and reproducible build scripts are published in the [uml-transport repository](https://github.com/GlassOnTin/uml-transport), with SHA-256-pinned artifacts verified by [`core/local/fetch-uml.sh`](https://github.com/GlassHaven/Haven/blob/main/core/local/fetch-uml.sh). The Alpine 3.22 aarch64 rootfs contains unmodified packages from official Alpine repositories (`busybox`, `apk-tools`, `e2fsprogs`, `util-linux`, `ddrescue`, `nbd`, `mtools`) plus the plain-text `/sbin/haven-recover` shell script inside the image.

---

[← All features](../FEATURES.md) · [Local Linux on-device](local-linux.md) · [USB card rescue console](usb-recovery-live.md)
