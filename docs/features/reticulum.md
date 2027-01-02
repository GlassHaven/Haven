---
layout: default
title: Reticulum mesh
---

# Reticulum mesh

Connect to [Reticulum](https://reticulum.network) mesh nodes natively from Haven without internet connectivity or external Python runtimes.

## Shell, discovery, and radio interfaces

Create a **Reticulum** connection profile on the **Connections** tab to open interactive two-way `rnsh` terminal sessions over IFAC-protected TCP gateways, local Wi-Fi auto-interfaces, or paired RNode LoRa radios (with validated `0..37 dBm` TX power settings). Use the **Scan** button in the profile editor to discover nearby `rnsh` announces on the mesh, and configure optional IFAC network names and passphrases per gateway.

## File browser and TCP port forwarding over `rnsh`

In addition to interactive terminal tabs, an `rnsh` profile supports file transfers and TCP tunneling across the mesh using portable POSIX/`busybox` commands so both full Linux servers and embedded OpenWrt routers work as targets:

- **File browsing & transfer:** Open a connected Reticulum profile in the **Files** tab to list directories (`ls -la`), create folders, rename or delete entries, download files, and upload binary-safe files over a single Reticulum Link. Because mesh links often run over low-bandwidth radio hops, file transfers are suited to configuration files, keys, logs, and scripts rather than large media archives.
- **TCP port forwarding (`-L` and `-D`):** Bind local (`-L`) port forwards or a dynamic (`-D`) SOCKS5 proxy on a Reticulum profile to tunnel TCP connections across the mesh (bridged via remote `nc`) to services behind a Reticulum gateway.

---

[← All features](../FEATURES.md)
