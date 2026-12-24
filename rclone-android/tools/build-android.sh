#!/usr/bin/env bash
# Build rclone Go bridge for Android via gomobile.
# Produces jniLibs/{arm64-v8a,x86_64}/libgojni.so
#
# Prerequisites:
#   - Go 1.26+ (on PATH, or /usr/local/go/bin)
#   - gomobile  (go install golang.org/x/mobile/cmd/gomobile@latest)
#   - gobind    (go install golang.org/x/mobile/cmd/gobind@latest)
#   - Android NDK (ANDROID_NDK_HOME env var, or auto-detected from ANDROID_HOME)
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
PROJECT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
GO_DIR="$PROJECT_DIR/go"
JNI_DIR="$PROJECT_DIR/jniLibs"
JNI_TERMINAL_DIR="$PROJECT_DIR/jniLibs-terminal"
AAR_DIR="$PROJECT_DIR/build"

# Ensure Go is on PATH (supports /usr/local/go and GOPATH/bin)
export PATH="/usr/local/go/bin:${GOPATH:-$HOME/go}/bin:${PATH}"

# gobind needs -mod=mod to resolve golang.org/x/mobile/bind from the module cache
# -buildvcs=false: this module sits inside the Haven git repo, and gomobile
# builds it from a temp dir, so Go's VCS stamping shells out to git and fails
# with "error obtaining VCS status: exit status 128" — the whole bind aborts on
# a checkout that is otherwise fine. The stamp is of no use to us and embedding
# git state in a shipped binary works against reproducible builds anyway (#493).
# -ldflags=-checklinkname=0: netbird's interface-enumeration dependency
# (wlynxg/anet, also under tailscale) does //go:linkname into Go's net
# package internals (net.zoneCache), which Go 1.23+ refuses to link by
# default; without this the libgojni link dies with "invalid reference to
# net.zoneCache". anet is maintained with upstream Go's cooperation, so the
# check is release-valved rather than a real hazard.
export GOFLAGS="${GOFLAGS:+$GOFLAGS }-mod=mod -buildvcs=false -ldflags=-checklinkname=0"

# Detect Android SDK/NDK from environment
ANDROID_HOME="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -z "$ANDROID_HOME" ]; then
    echo "ERROR: ANDROID_HOME or ANDROID_SDK_ROOT must be set" >&2
    exit 1
fi
export ANDROID_HOME

if [ -z "${ANDROID_NDK_HOME:-}" ]; then
    # Pick the newest NDK version available under ANDROID_HOME/ndk
    NDK_DIR="$ANDROID_HOME/ndk"
    if [ -d "$NDK_DIR" ]; then
        ANDROID_NDK_HOME="$(ls -d "$NDK_DIR"/*/ 2>/dev/null | sort -V | tail -1)"
        ANDROID_NDK_HOME="${ANDROID_NDK_HOME%/}"
    fi
fi
if [ -z "${ANDROID_NDK_HOME:-}" ]; then
    echo "ERROR: ANDROID_NDK_HOME must be set or an NDK must exist under \$ANDROID_HOME/ndk/" >&2
    exit 1
fi
export ANDROID_NDK_HOME

echo "=== rclone-android build ==="
echo "Go:           $(go version)"
echo "ANDROID_HOME: $ANDROID_HOME"
echo "NDK:          $ANDROID_NDK_HOME"
echo "Source:       $GO_DIR"
echo "Output:       $JNI_DIR"
echo ""

# Ensure OpenVPN3 static archives exist before gomobile bind links ./ovpnbridge.
# Gradle's :rclone-android:buildRcloneNative depends on buildOpenvpn3Native, but
# standalone callers (such as F-Droid's metadata/sh.haven.app.yml build block)
# invoke tools/build-android.sh directly before Gradle runs.
OPENVPN3_DIR="$PROJECT_DIR/../openvpn3-core"
OPENVPN3_OUT="${OPENVPN3_OUTPUT:-$PROJECT_DIR/../core/tunnel/jniLibs-openvpn3}"
if [ -d "$OPENVPN3_DIR" ] && { \
    [ ! -f "$OPENVPN3_OUT/arm64-v8a/libopenvpn3_android_arm64.a" ] || \
    [ ! -f "$OPENVPN3_OUT/armeabi-v7a/libopenvpn3_android_armeabi-v7a.a" ] || \
    [ ! -f "$OPENVPN3_OUT/x86_64/libopenvpn3_android_amd64.a" ]; \
}; then
    echo ">>> Building OpenVPN3 static libraries for ovpnbridge"
    bash "$OPENVPN3_DIR/fetch-deps.sh" --prepare
    OPENVPN3_OUTPUT="$OPENVPN3_OUT" \
        ANDROID_HOME="$ANDROID_HOME" \
        ANDROID_NDK_HOME="$ANDROID_NDK_HOME" \
        bash "$OPENVPN3_DIR/build-android.sh"
fi

# Retry Go/gomobile commands that touch proxy.golang.org or sum.golang.org.
# Shared CI/F-Droid runners intermittently hit HTTP/2 stream resets from
# sum.golang.org ("reading https://sum.golang.org/tile/...: stream error: ...
# INTERNAL_ERROR; received from peer") during gomobile's synthetic `go mod tidy`.
# Retrying with GODEBUG=http2client=0 falls back to HTTP/1.1 for the host tool's
# module fetches without changing compiler flags or the resulting libgojni.so.
run_go_with_retry() {
    local max_attempts=3
    local attempt=1
    local rc=0
    while true; do
        if [ "$attempt" -eq 1 ]; then
            if "$@"; then
                return 0
            else
                rc=$?
            fi
        else
            if GODEBUG="${GODEBUG:+$GODEBUG,}http2client=0" "$@"; then
                return 0
            else
                rc=$?
            fi
        fi
        if [ "$attempt" -ge "$max_attempts" ]; then
            echo "ERROR: command failed after ${attempt} attempts (exit ${rc}): $*" >&2
            return "$rc"
        fi
        local delay=$(( attempt * ${HAVEN_GO_RETRY_BASE_SLEEP:-3} ))
        echo "WARNING: command failed (attempt ${attempt}/${max_attempts}, exit ${rc}); retrying in ${delay}s with HTTP/1.1 (GODEBUG=http2client=0)..." >&2
        sleep "$delay"
        attempt=$((attempt + 1))
    done
}

# Initialize gomobile (downloads NDK toolchain bindings)
echo ">>> gomobile init"
run_go_with_retry gomobile init

# Build AAR via gomobile bind. Gradle sets HAVEN_GOMOBILE_TARGETS from
# -PtargetAbi; standalone callers (F-Droid) get every ABI.
GOMOBILE_TARGETS="${HAVEN_GOMOBILE_TARGETS:-android/arm64,android/amd64,android/arm}"
echo ">>> gomobile bind ($GOMOBILE_TARGETS)"
mkdir -p "$AAR_DIR"
cd "$GO_DIR"

echo ">>> Pre-warming Go module & sumdb cache"
run_go_with_retry go mod download

run_go_with_retry gomobile bind \
    -target="$GOMOBILE_TARGETS" \
    -javapkg=sh.haven.rclone.binding \
    -androidapi=26 \
    -o "$AAR_DIR/rcbridge.aar" \
    . ./wgbridge ./tsbridge ./nbbridge ./yggbridge ./ovpnbridge ./ocbridge

# Second bind WITHOUT the root package (`.` == rcbridge == rclone), for the
# terminal build flavour (#510). rclone is the overwhelming bulk of this
# library: dropping it takes the stripped, compressed .so from ~28 MB to
# ~8 MB while tailscale and WireGuard stay.
#
# The bindings JAR from the FULL bind is the one everything compiles
# against, so `sh.haven.rclone.bridge.RcloneBridge` still exists in a
# terminal build — it just has no native code behind it, which is why
# callers gate on NativeFeatures.rclone rather than catching a link error.
echo ">>> gomobile bind (terminal flavour: no rclone)"
run_go_with_retry gomobile bind \
    -target="$GOMOBILE_TARGETS" \
    -javapkg=sh.haven.rclone.binding \
    -androidapi=26 \
    -o "$AAR_DIR/rcbridge-terminal.aar" \
    ./wgbridge ./tsbridge ./nbbridge ./yggbridge ./ovpnbridge ./ocbridge

echo ">>> Extracting native libraries from AAR"
mkdir -p "$JNI_DIR"

# AAR is a zip; extract jni/ subdirectories
cd "$AAR_DIR"
# A previous bind's extraction may hold other ABIs; start from this bind only.
rm -rf extracted/jni extracted-terminal/jni
unzip -o rcbridge.aar "jni/*" -d extracted

# Copy every ABI the bind produced.
copy_abis() {  # <extracted dir> <jni dir>
    local abi_dir abi
    for abi_dir in "$1"/jni/*/; do
        abi="$(basename "$abi_dir")"
        mkdir -p "$2/$abi"
        cp "$abi_dir/libgojni.so" "$2/$abi/"
    done
}
copy_abis extracted "$JNI_DIR"

# Terminal-flavour natives, kept in their own tree so the app can choose
# between them per flavour. Same file name — gomobile always emits
# libgojni.so — so they cannot share a directory.
unzip -o rcbridge-terminal.aar "jni/*" -d extracted-terminal
copy_abis extracted-terminal "$JNI_TERMINAL_DIR"

# Also extract the Java/Kotlin bindings JAR from the AAR
unzip -o rcbridge.aar "classes.jar" -d extracted
cp extracted/classes.jar "$AAR_DIR/rcbridge-bindings.jar"

# Strip DWARF debug info and unneeded static symbol tables (.symtab/.strtab)
# from the packaged Go libraries (#762, #834). gomobile has no strip option and
# AGP's default strip pass only runs --strip-debug, leaving ~7.9 MB of static
# .symtab/.strtab on disk (~1.6 MB compressed) even on the terminal library.
# --strip-unneeded keeps .dynsym (JNI exports) and the Go runtime's .gopclntab
# (in .data.rel.ro/.rodata), so gomobile calls and Go panic backtraces are
# unaffected.
LLVM_STRIP="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip"
if [ -x "$LLVM_STRIP" ]; then
    for lib in "$JNI_DIR"/*/libgojni.so "$JNI_TERMINAL_DIR"/*/libgojni.so; do
        [ -f "$lib" ] || continue
        before=$(stat -c %s "$lib")
        "$LLVM_STRIP" --strip-unneeded "$lib"
        echo "stripped $(basename "$(dirname "$lib")")/libgojni.so: $before -> $(stat -c %s "$lib") bytes"
    done
else
    echo "WARNING: llvm-strip not found at $LLVM_STRIP — packaging unstripped Go libraries" >&2
fi

# Clean up
rm -rf extracted extracted-terminal

echo ""
echo "=== Build complete ==="
# Whatever ABIs this bind produced (HAVEN_GOMOBILE_TARGETS may name only one).
ls -lh "$JNI_DIR"/*/libgojni.so "$JNI_TERMINAL_DIR"/*/libgojni.so "$AAR_DIR/rcbridge-bindings.jar"
