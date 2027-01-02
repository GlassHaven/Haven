---
layout: default
title: USB card rescue console
---

# USB card rescue console

When an SD card or USB flash drive starts developing bad sectors, mounting its filesystem in a full virtual machine wastes precious reads and risks further wear. Haven's **USB card rescue console** (available in the **Full** edition on `arm64` devices) attaches the reader's raw sectors straight into Haven's lightweight [User-Mode Linux guest](uml-guest.md) as `/dev/nbd0` in 10–30 seconds, strictly read-only and unmounted, ready for `ddrescue`.

## Rescue console vs. normal USB drive reader

| Feature | Rescue console (this page) | [Reading USB drives](usb-drives.md) (helper VM) |
| --- | --- | --- |
| Startup time | 10–30 seconds | A few minutes |
| How the drive appears | Raw unmounted block device (`/dev/nbd0`) in a terminal | Mounted folders (`/mnt/sda1`) in the **Files** tab |
| Mounts `ext4` / `LUKS` filesystems | No (deliberately unmounted for imaging) | Yes |
| Primary job | Image a failing card with `ddrescue` or inspect FAT via `mdir` | Browse and copy files off a healthy Linux drive |

## How to image a failing card

1. Insert the card into a USB-C / OTG card reader and plug it into your phone.
2. Open **Desktop -> Manage**, open the overflow menu next to the distro selector, and tap **Open USB card directly (rescue console)...**.
3. Open the newly created **`USB: <reader> (live)`** entry on the **Connections** tab to enter the root rescue shell.
4. Run `ddrescue` to image the raw card into `/host/` (which writes directly to Haven's private `uml/share` folder on phone storage, logging bad blocks so interrupted runs can resume where they stopped):

```bash
# Image the entire card with a resumable mapfile:
ddrescue -f /dev/nbd0 /host/sdcard.img /host/sdcard.log

# Or list files on a FAT partition without mounting it:
mdir -i /dev/nbd0p1 ::
```

5. When finished, tap **Close live session** under **Desktop -> Manage** (or unplug the reader) to power off the rescue guest cleanly, then copy `sdcard.img` onward from phone storage or over `adb`.

## Safety and requirements

- **Read-only enforcement:** Haven blocks write requests before they reach the physical USB reader when opened from **Desktop -> Manage** so accidental commands inside the console cannot overwrite a damaged card. (Only an explicit consent-gated MCP call `open_usb_drive` with `route: "guest"` and writable mode enabled can write an image back to media.)
- **Storage requirements:** Shares the ~536 MB rootfs of [Linux Guest (UML)](uml-guest.md) on arm64 **Full** edition builds, plus enough free phone storage to hold the rescued `.img` file you write into `/host/`.

---

[← All features](../FEATURES.md) · [Reading USB drives](usb-drives.md) · [Linux Guest (UML)](uml-guest.md)
