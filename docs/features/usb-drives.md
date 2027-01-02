---
layout: default
title: Reading USB drives
---

# Reading USB drives (flash drives, SSDs, SD cards)

Android phones natively mount FAT32 and exFAT flash drives, but usually ignore Linux-formatted drives (`ext4`), Raspberry Pi SD cards, multi-partition GPT disks, or LUKS-encrypted volumes.

In the **Full** edition, Haven lets you open those drives without rooting your phone by booting a small, dedicated Linux helper VM inside the app, forwarding the USB block device into that VM, and opening the mounted partitions directly in Haven's **Files** browser.

> **Have a dying SD card that is starting to fail reads?** Skip full filesystem mounting and use the [USB card rescue console](usb-recovery-live.md) instead. It attaches the raw card in 10–30 seconds without mounting it so you can image it immediately with `ddrescue`.

## How to use it

1. **Connect the USB drive** to your phone with a USB-C connector or USB-OTG adapter.
2. Open **Desktop -> Manage**, open the overflow menu next to the distro selector, and tap **Open USB drive...** (read-only by default) or **Open USB drive (writable)** if you need to modify files or run repairs.
3. **Wait for the helper VM to start:**
   - On the **very first run**, Haven downloads and prepares a ~280 MB Linux helper appliance; this one-time setup takes a few minutes and shows live stage updates under **Desktop -> Manage**.
   - On **later runs**, Haven skips setup and boots the cached helper VM directly.
4. **Browse your files:** Once mounted, Haven opens the **Files** tab automatically to `/mnt` (where partitions appear as `/mnt/sda1`, `/mnt/sda2`, and so on) and saves a **`USB: <drive name>`** bookmark on the **Connections** tab so you can also open a Linux terminal straight into the helper VM.
5. **Unlock LUKS partitions (if encrypted):** If a partition is LUKS-encrypted, an **Unlock...** button appears on its card under **Desktop -> Manage** so you can enter the passphrase without rebooting the VM.
6. **Eject cleanly:** When finished, return to **Desktop -> Manage** and tap **Eject USB drive** (important after writable mounts so pending writes flush and unmount cleanly before power-off). To reclaim the ~280 MB helper image later, use **Delete USB helper Linux** in the same menu.

## Supported filesystems, multiple drives, and repair tools

- **Filesystems & partition tables:** `ext2`/`ext3`/`ext4`, `LUKS`, `GPT` and `MBR` partition layouts, plus `FAT32`/`exFAT`/`NTFS`.
- **Multiple drives at once:** Plugging in a second drive via a powered USB-C hub attaches it into the same running helper VM with its own `/mnt` path and independent **Eject** action.
- **Pre-installed disk repair & recovery tools:** Open the saved `USB: ...` connection in a **Terminal** tab to run `testdisk` / `photorec`, `gdisk` / `sgdisk`, `parted`, `smartctl`, `ddrescue`, `fsck.ext4`, `ntfsfix`, or `fsck.vfat` against a real Linux kernel block device (mount writable first if repairing in place).

## Performance expectations (`Why this is hard`)

### Why this is hard

Mounting an `ext4` or `LUKS` disk requires real Linux kernel block and filesystem drivers. Lightweight container tools like [PRoot](local-linux.md) share Android's kernel and cannot load kernel filesystem drivers, so Haven boots a real Linux kernel inside an emulated QEMU virtual machine and attaches your USB drive over a local loopback USB/IP link.

Because unrooted Android apps do not have hardware virtualization (`/dev/kvm`) access, that helper VM runs on software CPU emulation. It is built for browsing, rescuing, and copying files off Linux drives rather than high-speed daily desktop use. For fast everyday Linux shells and GUI apps on your phone, use [Local Linux on-device](local-linux.md) instead.

## MCP agent tools

Paired MCP agents can mount and browse USB storage (gated by user consent on `open_usb_drive`) using `open_usb_drive`, `list_usb_drives` (polling until `vm.phase` reaches `ready` and reading `profileId`), `unlock_usb_drive_partition`, `close_usb_drive`, and `delete_usb_appliance`, then reading files through standard `list_directory` and `serve_file` calls.

---

[← All features](../FEATURES.md) · [USB card rescue console](usb-recovery-live.md) · [USB device forwarding](usb.md)
