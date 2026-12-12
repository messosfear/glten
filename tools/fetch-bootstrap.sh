#!/usr/bin/env bash
# Downloads the pinned bootstrap files into a folder you can copy to a phone
# and install with "Import from storage" in glten.
#
#   ./tools/fetch-bootstrap.sh [--packages-only] [destination]
#
# --packages-only skips the rootfs tarball, for when you build your own image
# with tools/make-provisioned-rootfs.sh.
#
# Every file is verified against the same SHA-256 the app checks, so a broken
# or tampered download fails here instead of on the phone.
#
# Keep the URLs and hashes in step with
# app/src/main/java/dev/glten/Artifacts.java.
set -euo pipefail

packages_only=0
if [ "${1:-}" = "--packages-only" ]; then
    packages_only=1
    shift
fi
dest="${1:-glten-bootstrap}"
termux="https://packages.termux.dev/apt/termux-main/pool/main"
distro="https://github.com/termux/proot-distro/releases/download/v4.17.3"

mkdir -p "$dest"
cd "$dest"

fetch() {
    local name="$1" url="$2"
    if [ -f "$name" ]; then
        echo "already here: $name"
        return
    fi
    echo "fetching $name"
    curl -fL --retry 3 --progress-bar -o "$name.part" "$url"
    mv "$name.part" "$name"
}

cat >SHA256SUMS <<'EOF'
da329490a50b9708d3be17357013cb3cd1c20b84c1849b51d437cb19ea2b1439  proot.deb
556591f43bb773ad8777e1a29522640866a55f95dab71914418b94a8c58ad5a7  libtalloc.deb
0da3a24d558b93c92bcf8d611e0826a99ff96e396b148e6cdf33b47c47c57ff6  libandroid-shmem.deb
3a841a794ae5999b33e33b329582ed0379d4f54ca62c6ce5a8eb9cff5ef8900b  debian-bookworm-arm64.tar.xz
EOF

fetch proot.deb "$termux/p/proot/proot_5.1.107.105_aarch64.deb"
fetch libtalloc.deb "$termux/libt/libtalloc/libtalloc_2.5.0_aarch64.deb"
fetch libandroid-shmem.deb "$termux/liba/libandroid-shmem/libandroid-shmem_0.7_aarch64.deb"
if [ "$packages_only" -eq 0 ]; then
    fetch debian-bookworm-arm64.tar.xz "$distro/debian-bookworm-aarch64-pd-v4.17.3.tar.xz"
else
    sed -i '/debian-bookworm-arm64.tar.xz/d' SHA256SUMS
fi

sha256sum -c SHA256SUMS

cat >README.txt <<'EOF'
glten bootstrap files
=====================

Copy this whole folder to the phone (USB, adb push, a file manager, an SD
card - anything), then in glten tap "Import from storage" and pick either the
four files or this folder.

  proot.deb, libtalloc.deb, libandroid-shmem.deb
      PRoot and the two libraries it needs, from the Termux repository.
  debian-bookworm-arm64.tar.xz
      Debian 12 arm64 userland, from proot-distro.

The app matches them by SHA-256, so the names do not matter.

This gets glten running without downloading anything. The first launch still
runs "apt-get update && apt-get install git python3 openjdk-17-jdk-headless"
inside the rootfs, which needs network once. For a first launch that needs no
network at all, build a provisioned image with tools/make-provisioned-rootfs.sh
and import that tarball instead - glten uses it as the rootfs and skips the
package installation because the tools are already there.
EOF

echo
echo "ready: $(pwd)"
echo "copy the folder to the phone and use Import from storage"
