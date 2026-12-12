#!/usr/bin/env bash
# Builds a Debian arm64 rootfs that already contains git, python3 and OpenJDK,
# so glten installs and runs with no network access at all.
#
#   ./tools/make-provisioned-rootfs.sh [output-dir]     # default: glten-provisioned
#
# Needs Docker. On an x86 machine Docker has to be able to run arm64
# containers: Docker Desktop does it out of the box, on Linux run
#   docker run --privileged --rm tonistiigi/binfmt --install arm64
#
# The folder it writes holds the image plus the three PRoot packages, so one
# copy to the phone is enough: import the whole folder with "Import from
# storage" and glten skips both the download and the apt step.
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
image="debian:bookworm-slim"
platform="linux/arm64"
top="debian-bookworm-aarch64"
name="$top-provisioned.tar.xz"

if [ "${1:-}" = "-h" ] || [ "${1:-}" = "--help" ]; then
    sed -n '2,13p' "$0" | sed 's/^# \{0,1\}//'
    exit 0
fi

out="${1:-glten-provisioned}"
mkdir -p "$out"
out="$(cd "$out" && pwd)"

inner="$(mktemp)"
trap 'rm -f "$inner"' EXIT
cat >"$inner" <<INNER
set -euo pipefail
export DEBIAN_FRONTEND=noninteractive
apt-get update
apt-get install -y --no-install-recommends \\
    git \\
    python3 python3-pip python3-venv \\
    openjdk-17-jdk-headless \\
    ca-certificates curl less nano unzip zip procps \
    xz-utils
apt-get clean
# /var/lib/apt/lists stays, so "apt-get install <pkg>" works on first use the
# same way it does after a normal first launch.
tar -C / \\
    --exclude=./proc --exclude=./sys --exclude=./dev \\
    --exclude=./run --exclude=./tmp --exclude=./out \\
    --transform 's,^\\./,$top/,' \\
    -cJf /out/$name .
chmod 644 /out/$name
INNER

echo "==> building the image (this takes a while: ~200 MB of packages)"
docker run --rm --platform "$platform" \
    -v "$out:/out:rw" \
    -v "$inner:/build.sh:ro" \
    "$image" bash /build.sh

echo "==> fetching the PRoot packages"
"$here/fetch-bootstrap.sh" --packages-only "$out" >/dev/null

cat >"$out/README.txt" <<'EOF'
glten provisioned bootstrap
===========================

Copy this whole folder to the phone and use "Import from storage" in glten.

  debian-bookworm-aarch64-provisioned.tar.xz
      Debian 12 arm64 with git, python3 and OpenJDK 17 already installed.
      glten cannot verify this image against a pinned checksum, so it asks
      before using it. Build it yourself with tools/make-provisioned-rootfs.sh
      if you want to know what is in it.
  proot.deb, libtalloc.deb, libandroid-shmem.deb
      PRoot and its libraries from the Termux repository, checksum-verified.

With these files glten installs, boots and gives you a shell with git,
python3 and javac without ever touching the network.
EOF

echo
ls -lh "$out"
echo "copy the folder to the phone and use Import from storage"
