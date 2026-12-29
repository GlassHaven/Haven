#!/usr/bin/env bash
# Same source-preparation boundary as openvpn3-core: F-Droid prepares once,
# then builds from .deps/sources offline. No upstream build scripts execute.
set -euo pipefail
cd "$(dirname "$0")"
mode=${1:---prepare}
case "$mode" in --prepare|--offline) ;; *) echo "usage: $0 [--prepare|--offline]" >&2; exit 1;; esac
fingerprint=$(cat deps.lock fetch-deps.sh libzt.patch | sha256sum | cut -d' ' -f1)
if [[ -f .deps/sources/.prepared && $(<.deps/sources/.prepared) == "$fingerprint" &&
      -f .deps/sources/src/Controls.cpp && -f .deps/sources/ext/ZeroTierOne/node/Topology.cpp &&
      -f .deps/sources/ext/lwip/src/api/sockets.c && -f .deps/sources/ext/lwip-contrib/ports/unix/port/sys_arch.c ]]; then
    exit 0
fi
mkdir -p .deps/downloads
stage=$(mktemp -d .deps/stage.XXXXXX)
trap 'rm -rf "$stage"' EXIT
while IFS='|' read -r name repo revision checksum; do
    [[ -z "$name" || "$name" == \#* ]] && continue
    archive="$name-$revision.tar.gz"
    cached=".deps/downloads/$archive"
    if [[ ! -f "$cached" ]]; then
        if [[ "$mode" == --offline ]]; then
            echo "Missing $cached; run bash core/zerotier/fetch-deps.sh before building offline" >&2
            exit 1
        fi
        curl -fsSL --retry 3 --connect-timeout 30 --max-time 300 \
            "https://codeload.github.com/$repo/tar.gz/$revision" -o "$stage/$archive"
        echo "$checksum  $stage/$archive" | sha256sum -c -
        mv "$stage/$archive" "$cached"
    fi
    echo "$checksum  $cached" | sha256sum -c -
    dest="$stage/libzt"
    if [[ "$name" != libzt ]]; then dest="$dest/ext/$name"; fi
    mkdir -p "$dest"
    tar -xzf "$cached" -C "$dest" --strip-components=1
done < deps.lock
patch -d "$stage/libzt" -p1 --fuzz=0 < libzt.patch
# Do not put sample projects, binaries, tests or tools into the source tarball.
mkdir -p "$stage/src/ext/ZeroTierOne" "$stage/src/ext/lwip" "$stage/src/ext/lwip-contrib/ports/unix"
mv "$stage/libzt"/{src,include,LICENSE.txt} "$stage/src/"
mv "$stage/libzt/ext"/{concurrentqueue,THIRDPARTY.txt} "$stage/src/ext/"
zt="$stage/libzt/ext/ZeroTierOne"
mv "$zt"/{node,include,osdep,version.h,LICENSE.txt} "$stage/src/ext/ZeroTierOne/"
mkdir -p "$stage/src/ext/ZeroTierOne/ext"
mv "$zt/ext/prometheus-cpp-lite-1.0" "$stage/src/ext/ZeroTierOne/ext/"
mv "$stage/libzt/ext/lwip"/{src,COPYING} "$stage/src/ext/lwip/"
mv "$stage/libzt/ext/lwip-contrib/ports/unix/port" "$stage/src/ext/lwip-contrib/ports/unix/"
echo "$fingerprint" > "$stage/src/.prepared"
rm -rf .deps/sources
mv "$stage/src" .deps/sources
