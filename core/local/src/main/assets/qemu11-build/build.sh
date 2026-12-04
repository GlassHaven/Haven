#!/bin/sh
# Install QEMU 11.1.3 + virglrenderer (with Venus socket bridge) into
# /opt/qemu11 inside the active PRoot guest (#829).
#
# Fast-path (Ubuntu 26.04 LTS aarch64, unless FORCE_SOURCE_BUILD=1):
#   Downloads the SHA-256-pinned prebuilt /opt/qemu11 archive built inside
#   Canonical's ubuntu-base-26.04.1 arm64 rootfs from GlassOnTin/virglrenderer
#   Releases and installs only the runtime shared libraries + OVMF + swtpm.
#
# Source fallback (all other Debian/Ubuntu or Arch guests, or when the prebuilt
# URL is unreachable / FORCE_SOURCE_BUILD=1):
#   1. Windows 11 DirectX 11 / Vulkan under virtio-vga-gl (blob=on, venus=on,
#      hostmem=4G) requires QEMU 11 + post-1.3 virglrenderer Venus SHM resource
#      support plus Haven's VIRGL_RENDER_SERVER_SOCKET bridge so QEMU inside
#      PRoot talks to Android's native libvirgl_render_server.so over /tmp.
#   2. PRoot guests have no /dev/dri render node; qemu-egl-surfaceless.patch
#      lets `-display egl-headless` fall back cleanly to Mesa's
#      EGL_PLATFORM_SURFACELESS_MESA (PBUFFER config + memfd dma-buf import)
#      while keeping GBM untouched when /dev/dri is present.
#
# Idempotent: exits 0 immediately when /opt/qemu11 already matches both pins
# unless FORCE_REBUILD=1 is set.

set -eu

PREFIX="${PREFIX:-/opt/qemu11}"
WORK="${WORK:-/opt/qemu11-src}"
PATCH="${PATCH:-/usr/local/share/haven/qemu11-build/qemu-egl-surfaceless.patch}"
OS_RELEASE="${OS_RELEASE:-/etc/os-release}"
LOG_TAG="[qemu11-build]"

VIRGL_REPO=https://github.com/GlassOnTin/virglrenderer.git
VIRGL_COMMIT=eb4f3107e761af63d9b3b18081f134766d121b90

QEMU_VERSION=11.1.3
QEMU_TARBALL="qemu-${QEMU_VERSION}.tar.xz"
QEMU_URL="https://download.qemu.org/${QEMU_TARBALL}"
QEMU_SHA256=5a8289c7940dc77d3873c81a6c29ba3afe1446fc9d36e77fa1658cdbecb84b22

PREBUILT_TAG=qemu11-11.1.3-virgl-eb4f3107-r1
PREBUILT_ARCHIVE=qemu11-11.1.3-virgl-eb4f3107-ubuntu-26.04-aarch64.tar.zst
PREBUILT_URL="${PREBUILT_URL:-https://github.com/GlassOnTin/virglrenderer/releases/download/${PREBUILT_TAG}/${PREBUILT_ARCHIVE}}"
PREBUILT_SHA256="${PREBUILT_SHA256:-f21632bb85079e561250b3c29ad10e863d4afe4e6c00f61e1ec069c503b9646a}"

# Exact Ubuntu 26.04 (Resolute) runtime packages resolved via ldd + dpkg -S
# against ubuntu-base-26.04.1-base-arm64.tar.gz, plus dlopen'd EGL/Mesa/Vulkan
# drivers required at runtime by libepoxy (-display egl-headless / surfaceless).
PREBUILT_UBUNTU_2604_RUNTIME_PKGS="
  libatomic1 libblkid1 libc6 libdrm2 libepoxy0 libexpat1 libfdt1 libffi8
  libgbm1 libglib2.0-0t64 libgmp10 libgnutls30t64 libhogweed6t64 libidn2-0
  libjpeg-turbo8 libmount1 libnettle8t64 libp11-kit0 libpcre2-8-0
  libpixman-1-0 libpng16-16t64 libselinux1 libslirp0 libtasn1-6 libudev1
  libunistring5 libusb-1.0-0 libusbredirparser1t64 libzstd1 zlib1g
  libegl1 libegl-mesa0 libgl1 libgl1-mesa-dri libgles2 libvulkan1
"

log() { echo "$LOG_TAG $*"; }

# --- Gate 1: skip when matching /opt/qemu11 build is already installed --------
if [ "${FORCE_REBUILD:-0}" != "1" ] &&
   [ -x "$PREFIX/bin/qemu-system-x86_64" ] &&
   [ -x "$PREFIX/bin/qemu-system-aarch64" ] &&
   [ -f "$PREFIX/virgl-commit.txt" ] &&
   [ -f "$PREFIX/qemu-sha256.txt" ]; then
    INSTALLED_VIRGL="$(tr -d '[:space:]' < "$PREFIX/virgl-commit.txt" || true)"
    INSTALLED_QEMU="$(awk '{print $1}' "$PREFIX/qemu-sha256.txt" || true)"
    if [ "$INSTALLED_VIRGL" = "$VIRGL_COMMIT" ] && [ "$INSTALLED_QEMU" = "$QEMU_SHA256" ]; then
        log "QEMU ${QEMU_VERSION} + virglrenderer ${VIRGL_COMMIT} already installed at $PREFIX"
        exit 0
    fi
fi

# --- Gate 1b: prebuilt fast-path for Ubuntu 26.04 LTS (aarch64) ---------------
if [ "${FORCE_SOURCE_BUILD:-0}" = "1" ]; then
    log "FORCE_SOURCE_BUILD=1 — skipping prebuilt fast-path and compiling from source"
else
    HOST_ARCH="$(uname -m 2>/dev/null || echo unknown)"
    DISTRO_ID=""
    DISTRO_VERSION=""
    if [ -f "$OS_RELEASE" ]; then
        DISTRO_ID="$(sed -n 's/^ID=//p' "$OS_RELEASE" | head -n 1 | tr -d '"'\''[:space:]')"
        DISTRO_VERSION="$(sed -n 's/^VERSION_ID=//p' "$OS_RELEASE" | head -n 1 | tr -d '"'\''[:space:]')"
    fi

    if [ "$HOST_ARCH" = "aarch64" ] &&
       [ "$DISTRO_ID" = "ubuntu" ] &&
       [ "$DISTRO_VERSION" = "26.04" ] &&
       command -v apt-get >/dev/null 2>&1; then
        log "detected Ubuntu 26.04 (aarch64) — installing runtime dependencies + prebuilt ${PREBUILT_TAG}"
        export DEBIAN_FRONTEND=noninteractive
        apt-get update -qq || log "apt-get update warned — continuing"
        # shellcheck disable=SC2086
        apt-get install -y --no-install-recommends \
            curl ca-certificates zstd ovmf qemu-efi-aarch64 swtpm swtpm-tools \
            $PREBUILT_UBUNTU_2604_RUNTIME_PKGS

        PREBUILT_TMP="${TMPDIR:-/tmp}/qemu11-prebuilt-$$.tar.zst"
        rm -f "$PREBUILT_TMP"
        log "downloading prebuilt archive $PREBUILT_URL"
        if curl -fL --retry 3 -o "$PREBUILT_TMP" "$PREBUILT_URL"; then
            log "verifying SHA-256 of prebuilt archive"
            if ! printf '%s  %s\n' "$PREBUILT_SHA256" "$PREBUILT_TMP" | sha256sum -c -; then
                rm -f "$PREBUILT_TMP"
                log "FATAL: SHA-256 mismatch for prebuilt archive $PREBUILT_ARCHIVE"
                exit 5
            fi

            STAGE_PARENT="$(dirname "$PREFIX")"
            EXTRACT_DIR="$STAGE_PARENT/.qemu11-extract-$$"
            STAGE_DIR="${PREFIX}.staging"
            rm -rf "$EXTRACT_DIR" "$STAGE_DIR"
            mkdir -p "$EXTRACT_DIR"
            zstd -dc "$PREBUILT_TMP" | tar -C "$EXTRACT_DIR" -xf -
            rm -f "$PREBUILT_TMP"

            if [ -d "$EXTRACT_DIR/qemu11" ]; then
                mv "$EXTRACT_DIR/qemu11" "$STAGE_DIR"
                rmdir "$EXTRACT_DIR" 2>/dev/null || rm -rf "$EXTRACT_DIR"
            else
                rm -rf "$EXTRACT_DIR"
                log "FATAL: prebuilt archive missing top-level qemu11/ directory"
                exit 6
            fi

            if LD_LIBRARY_PATH="$STAGE_DIR/lib${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}" \
                   "$STAGE_DIR/bin/qemu-system-x86_64" --version >/dev/null 2>&1 &&
               LD_LIBRARY_PATH="$STAGE_DIR/lib${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}" \
                   "$STAGE_DIR/bin/qemu-system-aarch64" --version >/dev/null 2>&1; then
                printf '%s\n' "$VIRGL_COMMIT" > "$STAGE_DIR/virgl-commit.txt"
                printf '%s  %s\n' "$QEMU_SHA256" "$QEMU_TARBALL" > "$STAGE_DIR/qemu-sha256.txt"
                printf 'prebuilt-ubuntu-26.04-aarch64\n' > "$STAGE_DIR/install-source.txt"
                rm -rf "$PREFIX"
                mv "$STAGE_DIR" "$PREFIX"
                LD_LIBRARY_PATH="$PREFIX/lib${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}" "$PREFIX/bin/qemu-system-x86_64" --version
                LD_LIBRARY_PATH="$PREFIX/lib${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}" "$PREFIX/bin/qemu-system-aarch64" --version
                log "installed prebuilt QEMU ${QEMU_VERSION} + virglrenderer ${VIRGL_COMMIT} into $PREFIX"
                exit 0
            else
                rm -rf "$STAGE_DIR"
                if [ "${PREBUILT_STRICT:-0}" = "1" ]; then
                    log "FATAL: prebuilt binary smoke check failed"
                    exit 7
                fi
                log "WARNING: prebuilt binary smoke check failed; falling back to local source build"
            fi
        else
            rm -f "$PREBUILT_TMP"
            if [ "${PREBUILT_STRICT:-0}" = "1" ]; then
                log "FATAL: prebuilt archive download failed"
                exit 6
            fi
            log "WARNING: prebuilt archive download failed; falling back to local source build"
        fi
    else
        log "no prebuilt /opt/qemu11 archive for ${DISTRO_ID:-unknown} ${DISTRO_VERSION:-unknown} ($HOST_ARCH); compiling from source"
    fi
fi

# --- Gate 2: install build + UEFI/TPM2 dependencies ---------------------------
if [ ! -f "$PATCH" ]; then
    log "FATAL: missing patch asset at $PATCH"
    exit 1
fi

if command -v apt-get >/dev/null 2>&1; then
    log "installing APT build dependencies (QEMU 11 + virglrenderer + OVMF + swtpm)"
    export DEBIAN_FRONTEND=noninteractive
    apt-get update -qq || log "apt-get update warned — continuing"
    apt-get install -y --no-install-recommends \
        build-essential git curl ca-certificates xz-utils meson ninja-build pkg-config \
        python3 python3-venv python3-pip python3-setuptools python3-wheel \
        python3-packaging python3-mako python3-yaml \
        libepoxy-dev libdrm-dev libgbm-dev libegl-dev libgles-dev \
        libvulkan-dev libglib2.0-dev libpixman-1-dev libfdt-dev zlib1g-dev \
        libslirp-dev libusb-1.0-0-dev libusbredirparser-dev \
        libgnutls28-dev libjpeg-dev libpng-dev libzstd-dev \
        ovmf qemu-efi-aarch64 swtpm swtpm-tools
elif command -v pacman >/dev/null 2>&1; then
    log "installing pacman build dependencies (QEMU 11 + virglrenderer + OVMF + swtpm)"
    pacman -Sy --noconfirm --needed \
        base-devel git curl ca-certificates xz meson ninja pkgconf \
        python python-packaging python-mako python-yaml \
        libepoxy libdrm mesa vulkan-headers vulkan-icd-loader glib2 pixman dtc zlib \
        libslirp libusb usbredir gnutls libjpeg-turbo libpng zstd \
        edk2-ovmf edk2-aarch64 swtpm
else
    log "FATAL: unsupported distro package manager (use a Debian/Ubuntu or Arch guest)"
    exit 2
fi

mkdir -p "$WORK" "$PREFIX"

# --- Step 1: fetch & verify pinned virglrenderer ------------------------------
VIRGL_SRC="$WORK/virglrenderer"
if [ ! -d "$VIRGL_SRC/.git" ]; then
    rm -rf "$VIRGL_SRC"
    mkdir -p "$VIRGL_SRC"
    git -C "$VIRGL_SRC" init -q
    git -C "$VIRGL_SRC" remote add origin "$VIRGL_REPO"
fi
log "fetching virglrenderer at $VIRGL_COMMIT"
git -C "$VIRGL_SRC" fetch -q --depth 1 origin "$VIRGL_COMMIT"
git -C "$VIRGL_SRC" checkout -q --force FETCH_HEAD
GOT_VIRGL="$(git -C "$VIRGL_SRC" rev-parse HEAD)"
if [ "$GOT_VIRGL" != "$VIRGL_COMMIT" ]; then
    log "FATAL: virglrenderer checked out $GOT_VIRGL, expected $VIRGL_COMMIT"
    exit 3
fi

log "building virglrenderer (-Dvenus=true)"
rm -rf "$WORK/virgl-build"
meson setup "$WORK/virgl-build" "$VIRGL_SRC" \
    --prefix="$PREFIX" --libdir=lib --buildtype=release \
    -Dvenus=true -Dplatforms=egl -Dtests=false -Dfuzzer=false
ninja -C "$WORK/virgl-build"
ninja -C "$WORK/virgl-build" install

# --- Step 2: fetch & verify pinned QEMU 11.1.3 tarball ------------------------
TARBALL_PATH="$WORK/$QEMU_TARBALL"
if [ ! -f "$TARBALL_PATH" ]; then
    log "downloading $QEMU_URL"
    curl -fL --retry 3 -o "$TARBALL_PATH" "$QEMU_URL"
fi
log "verifying SHA-256 of $QEMU_TARBALL"
if ! printf '%s  %s\n' "$QEMU_SHA256" "$TARBALL_PATH" | sha256sum -c -; then
    rm -f "$TARBALL_PATH"
    log "FATAL: SHA-256 mismatch for $QEMU_TARBALL"
    exit 4
fi

QEMU_SRC="$WORK/qemu-${QEMU_VERSION}"
rm -rf "$QEMU_SRC"
log "extracting $QEMU_TARBALL"
tar -xf "$TARBALL_PATH" -C "$WORK"

log "applying PRoot surfaceless egl-headless patch"
patch -d "$QEMU_SRC" -p1 < "$PATCH"

log "configuring QEMU ${QEMU_VERSION} (x86_64-softmmu, aarch64-softmmu)"
rm -rf "$WORK/qemu-build"
mkdir -p "$WORK/qemu-build"
(
    cd "$WORK/qemu-build"
    PKG_CONFIG_PATH="$PREFIX/lib/pkgconfig${PKG_CONFIG_PATH:+:$PKG_CONFIG_PATH}" \
        "$QEMU_SRC/configure" \
        --prefix="$PREFIX" \
        --libdir="$PREFIX/lib" \
        --target-list=x86_64-softmmu,aarch64-softmmu \
        --enable-opengl \
        --enable-virglrenderer \
        --enable-vnc \
        --enable-slirp \
        --enable-libusb \
        --enable-usb-redir \
        --enable-tpm \
        --enable-tools \
        --disable-werror \
        --disable-docs \
        --disable-download \
        --extra-ldflags="-Wl,-rpath,$PREFIX/lib"
    ninja
    ninja install
)

printf '%s\n' "$VIRGL_COMMIT" > "$PREFIX/virgl-commit.txt"
printf '%s  %s\n' "$QEMU_SHA256" "$QEMU_TARBALL" > "$PREFIX/qemu-sha256.txt"
printf 'source\n' > "$PREFIX/install-source.txt"

# Clean bulky source/build trees while keeping /opt/qemu11 intact
rm -rf "$WORK/virgl-build" "$WORK/qemu-build" "$QEMU_SRC"

"$PREFIX/bin/qemu-system-x86_64" --version
"$PREFIX/bin/qemu-system-aarch64" --version
log "installed QEMU ${QEMU_VERSION} + virglrenderer ${VIRGL_COMMIT} into $PREFIX"
