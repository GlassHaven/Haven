---
layout: default
title: GPU acceleration
---

# GPU acceleration for on-device Linux

On unrooted Android devices, apps inside a PRoot container cannot open `/dev/dri` or talk directly to the kernel GPU driver. Without help from the host app, Linux graphical programs fall back to CPU software rendering (`llvmpipe`).

Haven works around this by running a native GPU broker inside Haven's Android process (where Android's own `libEGL` and `libvulkan` drivers are permitted) and exposing a Unix socket into the Linux guest. This requires the **Full** edition and requires no root access.

## Available GPU modes

Haven offers two GPU acceleration paths for local Linux **App windows** (single-app Wayland `cage` sessions launched from **Desktop -> Manage**) and accelerated local desktops:

| Mode | Graphics APIs exposed to guest | Status | Best for |
| --- | --- | --- | --- |
| **virgl** (default) | Desktop OpenGL 2.1, OpenGL ES | On by default | Lightweight 2D/3D Linux apps, emulators, older games, `glxgears` |
| **Venus + Zink** (experimental) | Vulkan 1.4, Desktop OpenGL 3.2 Core (via Zink) | Opt-in toggle | Vulkan apps (`vkcube`), modern OpenGL 3.x apps, Qt 3D CAD tools (such as OpenSCAD) |

Note: The **Native Wayland Desktop** (`labwc`) always composites its own windows directly on the phone GPU via GLES2 (`AHardwareBuffer` + `ASurfaceControl`). The modes above control how **guest Linux client apps** inside PRoot render 3D graphics.

## Enabling Venus + Zink (Vulkan and OpenGL 3.2)

`virgl` is capped at desktop OpenGL 2.1 because Android's host EGL driver exposes OpenGL ES rather than desktop OpenGL. If a Linux application requires Vulkan or OpenGL 3.0–3.2 Core profile:

1. Open a shell in your installed PRoot distro (**Desktop -> Manage -> Shell**) and install Mesa's Vulkan drivers (`virtio` / Venus ICD):
   - Debian / Ubuntu: `sudo apt update && sudo apt install mesa-vulkan-drivers vulkan-tools`
   - Arch Linux: `sudo pacman -S vulkan-virtio vulkan-tools`
   - Alpine: `apk add mesa-vulkan-ati mesa-vulkan-swrast vulkan-tools` (or distro equivalent providing `libvulkan_virtio.so`)
2. Open **Settings -> Desktop (VNC & RDP)** and enable **Experimental GPU stack (venus + zink)**.
3. Launch your application from **Desktop -> Manage -> App windows** (or start a new desktop session).

When Venus mode is enabled for the first time in a supported distro, Haven builds and caches a small guest-side Mesa shim (`libgallium`, `libEGL`, and `libvulkan_virtio.so`) so windowed Zink OpenGL 3.2 frames flush cleanly over Android's shared-memory Wayland transport without flickering.

You can verify which renderer is active from a terminal inside the graphical session:

```bash
# Check Vulkan passthrough (Venus mode):
vulkaninfo --summary

# Check OpenGL renderer (reports virgl by default, or zink on Venus):
glxinfo -B
```

## Application and toolkit compatibility

Because Android's `libEGL` does not expose `EGL_EXT_image_dma_buf_import` for cross-process Linux `dma-buf` descriptors, Haven's Wayland compositors present guest GPU frames over `wl_shm` (CPU-copied shared memory after rendering on the hardware GPU). Different Linux UI toolkits handle this differently:

- **Native Vulkan apps (`vkcube`, Vulkan games/tools):** Render on the phone GPU and present cleanly when Venus is enabled (`MESA_VK_WSI_DEBUG=sw` handles `wl_shm` presentation automatically).
- **Qt / Wayland-EGL 3D apps (for example, OpenSCAD, FreeCAD):** Work with GPU acceleration under Venus + Zink when running natively on Wayland (`QT_QPA_PLATFORM=wayland` with `qtwayland5` / `qt6-wayland` installed).
- **wxWidgets X11/GLX 3D apps (for example, KiCad 3D/GAL canvas, PrusaSlicer):** Most distro builds of `wxWidgets` (`libwx_gtk3u_gl`) compile against X11 `GLX` only rather than Wayland `EGL`. Under Xwayland without a kernel `/dev/dri` DRI3 render node, GLX cannot attach to Zink/Venus and falls back to software rendering or reports an OpenGL context error.
- **GLES-only Wayland compositors (Hyprland, niri):** These compositors require a kernel DRM render node (`/dev/dri/renderD128`) during startup and cannot run on top of a client-side `virgl` or `Venus` socket. Use **Sway**, **Xfce4**, **Openbox**, or the **Native Wayland Desktop** (`labwc`) instead.

## QEMU System VMs

If you run a full bootable `.qcow2` or `.iso` image under **Desktop -> Manage -> System VM**, QEMU has its own **GPU acceleration** toggle (`Upgrade QEMU 11 + Virgl`) independent of PRoot's Venus setting. System VMs emulate a whole machine in software (`tcg` without KVM on unrooted phones), so graphics inside a System VM are suited for compatibility rather than high-frame-rate 3D workloads.

## Technical summary: how the host broker works

For developers curious about how Haven reaches the hardware GPU without root or `/dev/dri`:

1. **Host render server:** Haven launches a NDK build of `virgl_test_server` (and `libvirgl_render_server.so` for Venus) inside the Android app sandbox, holding a surfaceless Android `EGLContext` and native `libvulkan.so` device handle.
2. **Android memory allocation:** Stock `virglrenderer` Venus expects Linux `minigbm` and `/dev/dri` to allocate exportable GPU memory. Haven patches `virglrenderer` to allocate `AHardwareBuffer` (`BLOB` and 2D swapchain buffers) and import their file descriptors into Vulkan via `VK_EXT_external_memory_dma_buf` and `VK_ANDROID_external_memory_android_hardware_buffer`.
3. **ARM cache coherency & fence sync:** Over the `vtest` Unix socket transport, Haven disables Venus fence-feedback polling (`VN_PERF=no_fence_feedback`) so `vkWaitForFences` does not stall, and flushes mapped host-visible buffers (`dc cvac` to the ARM Point of Coherency) before command submission so streamed uniforms and animated vertex buffers stay flicker-free on mobile GPUs.
4. **Kopper Wayland presentation:** In guest Mesa, Haven routes Wayland `wl_shm` EGL displays onto Zink's `kopper` software-WSI swapchain while keeping hardware GPU rendering active on Venus.

---

[← All features](FEATURES.md) · [Desktops](features/desktops.md) · [Local Linux on-device](features/local-linux.md)
