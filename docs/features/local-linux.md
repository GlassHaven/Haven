---
layout: default
title: Local Linux on-device
---

# Local Linux on-device

Haven runs full Linux userlands directly inside its app sandbox without root access, custom ROMs, or unlocking your bootloader. You can start with a 4 MB Alpine shell in seconds, install multiple distributions side by side, pull OCI / Docker container images, or build `Dockerfile` and `docker-compose.yml` stacks on the phone.

If a workload requires a real Linux kernel (`ptrace`, kernel block devices, isolated kernel networking, or `mount`) rather than userspace syscall translation, see [Linux Guest (UML)](uml-guest.md) or **System VM** in [Desktops](desktops.md).

## Local Shell and multi-distro PRoot

- **Quick Alpine shell:** Create a **Local Shell (PRoot)** profile on the **Connections** tab. On first connect, Haven downloads a ~4 MB Alpine Linux rootfs with `apk` ready to install `git`, `python3`, `nodejs`, `openssh`, compilers, or CLI tools.
- **Side-by-side distributions (`Desktop -> Manage`):** Install **Alpine** (`apk`), **Debian 12 Bookworm** or **13 Trixie** (`apt`), **Ubuntu 24.04 LTS** or **26.04 LTS** (`apt`), **Arch Linux** (`pacman`), or **Void Linux** (`xbps`), including foreign-architecture `x86_64` catalogs executed transparently through `qemu-user`.
- **Resumable downloads & deletion lock:** Rootfs downloads resume automatically across network drops, and long-pressing or swiping an installed distro lets you **Pin to top** or **Lock against deletion** behind biometric confirmation.

PRoot translates filesystem paths and root-owned package permissions in userspace (`ptrace`), so package managers (`apt`, `pacman`, `apk`, `xbps`) run normally while staying confined inside Haven's Android app storage.

## OCI / Docker images, `Dockerfile` builds, and Compose

Haven includes a daemonless OCI container engine that runs inside PRoot without requiring kernel user namespaces or a background `dockerd` root daemon:

- **Pull public container images:** Open **Desktop -> Manage** and tap **Pull OCI / Docker image...** to pull any OCI Distribution v2 or Docker Registry v2 image (such as `ubuntu:24.04`, `debian:trixie-slim`, `python:3.13-alpine`, or `ghcr.io/owner/app:tag`) directly into a runnable guest distro, handling multi-arch manifest resolution, SHA-256 layer verification, whiteout extraction, and container `ENV` setup.
- **In-guest `docker` and `docker-compose` CLI:** Inside any installed guest shell, Haven provides `docker`, `docker-compose`, and `haven-docker` commands backed by a Unix-socket host broker:
  - Build single- and multi-stage `Dockerfile` projects (`FROM ... AS`, `COPY --from`, `.dockerignore`, `ARG`/`ENV`, `WORKDIR`, `COPY`, `ADD`, `RUN`, `USER`, `EXPOSE`, `ENTRYPOINT`, `CMD`).
  - Run multi-service `docker-compose.yml` stacks with `.env` / `env_file:` interpolation, `depends_on` startup ordering, `/etc/hosts` service-name aliases on `127.0.0.1`, loopback port relays, bind mounts, and rolling service logs.
- **Container supervision (`Desktop -> Manage -> OCI / Docker containers`):** Start, stop, force-kill, remove, or inspect the live `/proc` process tree (`docker top`) and rolling stdout/stderr logs for individual containers and Compose services, launch a pulled or built OCI image with editable startup command and TCP port relays (pre-filled from `.haven-oci.json` `ENTRYPOINT` / `CMD` and `EXPOSE` with `+2000` low-port remapping on unrooted Android), or jump straight into an interactive shell inside the container's rootfs. Paired MCP clients can inspect and control containers with `list_oci_containers`, `manage_oci_container`, and `compose_oci_project`.

## Guest DNS and per-distro network routing

Because Android has no `/etc/resolv.conf`, Haven writes DNS configuration into each container before launch. Expand **Guest options** under **Desktop -> Manage** to configure DNS and network routing:

- **Guest DNS:** Pick **Network (DHCP)** (tracks Android's active network DNS servers), **Public** (`8.8.8.8` and `1.1.1.1`), or **Custom** resolver IPs.
- **Per-distro proxy & tunnel routing:** Each installed distro can choose:
  - **Follow active tunnel** (default): Exports `HAVEN_TUNNEL_SOCKS5` when a Haven tunnel is running, and populates `ALL_PROXY`, `HTTP_PROXY`, and `HTTPS_PROXY` when **Settings -> Tunnels -> Auto-proxy guests** is enabled.
  - **Direct (no proxy):** Keeps that distro off proxy environment variables even when **Auto-proxy guests** is on.
  - **Haven tunnel:** Binds the distro to a specific saved standalone tunnel (WireGuard, Tailscale, NetBird, OpenVPN, AnyConnect, or `stunnel`), starting the tunnel's loopback SOCKS5 listener automatically whenever the distro launches.
  - **Custom SOCKS5** (`socks5h://` so DNS resolves through the proxy) or **Custom HTTP(S)**.
  - **Wrap with `proxychains4`:** Generates `/etc/proxychains-haven.conf` (keeping `127.0.0.0/8` and `::1` direct for local X11/VNC sockets) and wraps dynamic binaries with `proxychains4` when `proxychains4` / `proxychains-ng` is installed inside the distro.

### Networking limits under PRoot

PRoot runs as an unprivileged app process without `CAP_NET_ADMIN` or kernel network namespaces. Per-distro routing works via standard proxy environment variables (`apt`, `pacman`, `apk`, `curl`, `git`, `pip`, `npm`, `cargo`) and `LD_PRELOAD` TCP interception (`proxychains4`). Statically linked binaries ignore `LD_PRELOAD` (relying on `ALL_PROXY`/`HTTP_PROXY`), and raw ICMP (`ping`) or arbitrary non-DNS UDP packets are not proxied.

---

[← All features](../FEATURES.md) · [Desktops](desktops.md) · [Linux Guest (UML)](uml-guest.md) · [GPU acceleration](../gpu-acceleration.md)
