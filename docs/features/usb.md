---
layout: default
title: USB device forwarding
---

# USB device forwarding

On unrooted Android phones, `/dev/bus/usb` cannot be opened directly by local Linux containers or background shells; only an Android app granted runtime USB permission by the user can talk to an attached USB-C / OTG device. Haven requests that standard Android USB permission and forwards the device to three targets without requiring root:

1. **A remote Linux server over USB/IP** (for example, plugging a YubiKey into your phone and authenticating SSH/FIDO2 on a remote workstation while tapping the YubiKey physically on your phone)
2. **On-device PRoot Linux apps** via Haven's `libhaven_usb.so` userspace shim (`hidraw`, CDC serial, and `usbfs` / `libusb-1.0`)
3. **Paired MCP agents** via consent-gated control and bulk USB transfer tools

> **Only need a serial console or USB flash drive?**
> - For Arduinos, ESP32 boards, 3D printers, and USB-TTL cables, create a **USB serial** profile directly on the **Connections** tab instead; see [Serial consoles](terminal.md#serial-consoles-bluetooth-ble-usb) and [Serial-to-TCP bridge](terminal.md#serial-to-tcp-bridge).
> - To read files off a Linux-formatted (`ext4`, GPT, LUKS) USB flash drive or SSD on the phone, see [Reading USB drives](usb-drives.md) (or [USB card rescue console](usb-recovery-live.md) for failing SD cards).

## Device-class support

Support depends on whether the consumer is a **Local PRoot Linux container** (userspace shim, no kernel drivers) or a **Remote Linux host over USB/IP** (which attaches the device to the remote machine's real Linux kernel):

| USB device class | Local PRoot guest | Remote Linux (USB/IP) | Notes |
| --- | :---: | :---: | --- |
| **HID** (FIDO2/CTAPHID security keys, keyboards) | Yes (`/dev/hidraw*`) | Yes | Verified with YubiKey FIDO2 / SSH (`ed25519-sk`) |
| **CDC-ACM serial** (ESP32-S3, microcontrollers) | Yes (PTY shim) | Yes | Verified with `esptool` flash & serial I/O |
| **Bulk / control `libusb` devices** (another Android phone via `adb` / `scrcpy` / `fastboot`, SDRs, printers, MTP cameras) | Yes (`usbfs` shim) | Yes | Emulates `/dev/bus/usb/001/001` (`USBDEVFS_*` + async URBs) |
| **Mass storage** (flash drives, SSDs, card readers) | No (use [USB drives VM](usb-drives.md)) | Yes | Local PRoot has no kernel block layer |
| **USB network adapters** (RNDIS / CDC-ECM / NCM) | No | Yes | Remote host provides the kernel `netdev` driver |
| **Webcams (UVC) & USB audio (UAC)** | No | No (use SPICE `usbredir`) | Android's Java USB API lacks isochronous transfers; use `start_usbredir_export` for QEMU/SPICE VMs |

## To a remote host over USB/IP

Haven runs a built-in userspace USB/IP server and tunnels port `3240` over SSH (`-R 3240`), allowing a standard Linux machine with the `vhci-hcd` kernel module and `usbip` tool to attach your phone's USB device as if it were plugged directly into that server.

### Automatic per-connection USB forwarding

1. Edit a saved **SSH** profile on the **Connections** tab and scroll to **USB device forwarding** (below *Post-login command*).
2. Pick your plugged-in USB device (saved by `VID:PID` so it survives unplugging and replugging).
3. Whenever that SSH profile connects, Haven prompts for Android USB permission (first time), starts the local USB/IP server, opens a remote `-R 3240` forward to `127.0.0.1:3240` on the server, and runs `sudo usbip attach` on the remote host. Disconnecting detaches and closes the device cleanly.

### Optional passwordless `sudoers` rule on the remote Linux host

For automatic `usbip attach` on connect without typing a `sudo` password, install `/etc/sudoers.d/haven-usbip` on the remote Linux server (replace `<your-user>` with your remote username, verify binary paths with `command -v modprobe usbip`, and check syntax with `sudo visudo -cf /etc/sudoers.d/haven-usbip`):

```text
Cmnd_Alias HAVEN_USBIP = /usr/sbin/modprobe vhci_hcd, \
                         /usr/bin/usbip attach *, \
                         /usr/bin/usbip detach *, \
                         /usr/bin/usbip port

<your-user> ALL=(root) NOPASSWD: HAVEN_USBIP
```

If you prefer not to add a `sudoers` rule, Haven still sets up the `-R 3240` tunnel and logs the exact manual attach command to run on the server:

```bash
sudo bash -c 'modprobe vhci_hcd; usbip attach -r 127.0.0.1 -b <busid>'
```

### Tip for `ssh-keygen` with a forwarded YubiKey

When generating an `ed25519-sk` key on the remote Linux host against a forwarded YubiKey, pass the explicit `/dev/hidrawN` path so OpenSSH skips its multi-device probe:

```bash
ssh-keygen -t ed25519-sk -O device=/dev/hidraw0 -O application=ssh:myserver
```

## To on-device PRoot Linux apps (`libhaven_usb.so`)

1. Enable **Settings -> Connections screen -> Expose USB devices to the Linux guest** (off by default).
2. Attach the USB device via the `usb_attach_to_guest` MCP tool (each attach prompts for explicit consent on the phone).
3. Inside your PRoot Linux shell or desktop, preload `libhaven_usb.so` (built for both `glibc` and `musl`) so `/dev/hidraw0`, CDC serial nodes, or `/dev/bus/usb/001/001` (`usbfs` synchronous ioctls and asynchronous `eventfd`-backed URBs for `libusb-1.0`) resolve through Haven's USB broker:

```bash
# Example: drive a second Android phone over USB-OTG from on-device Linux
LD_PRELOAD=/usr/local/lib/haven/libhaven_usb.so adb start-server
adb devices -l
scrcpy
```

## Direct MCP agent access

Paired MCP clients can inspect and interact with attached USB hardware using `list_usb_devices`, `request_usb_permission`, `usb_control_transfer`, `usb_bulk_transfer`, `start_usbip_export`, and `start_usbredir_export`. Every device open and raw transfer is gated by user consent on the phone.

---

[← All features](../FEATURES.md) · [Reading USB drives](usb-drives.md) · [Serial consoles](terminal.md#serial-consoles-bluetooth-ble-usb)
