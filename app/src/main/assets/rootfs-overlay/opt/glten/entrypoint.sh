#!/bin/bash
# glten session entrypoint. Runs as fake root inside the Debian rootfs on
# every launch; the package installation only happens once.

set -u

export DEBIAN_FRONTEND=noninteractive
export HOME=/root
export LANG=C.UTF-8
export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin

cd /root 2>/dev/null || cd /

MARKER=/opt/glten/.provisioned

have_tools() {
    command -v git >/dev/null 2>&1 &&
        command -v python3 >/dev/null 2>&1 &&
        command -v javac >/dev/null 2>&1
}

if [ ! -f "$MARKER" ]; then
    if have_tools; then
        # An imported image that already carries the tools needs no network at
        # all: record that it is provisioned and go straight to the shell.
        touch "$MARKER" 2>/dev/null
    else
        printf '\033[1;36mglten\033[0m: installing git, python3 and OpenJDK 17 (javac).\n'
        printf '\033[0;90mThis needs network access and takes a few minutes. Do not close the app.\033[0m\n\n'

        if apt-get update; then
            if apt-get install -y --no-install-recommends \
                    git \
                    python3 python3-pip python3-venv \
                    openjdk-17-jdk-headless \
                    ca-certificates curl less nano unzip zip procps; then
                touch "$MARKER"
            else
                printf '\n\033[1;31mInstallation failed.\033[0m Retry with:\n'
                printf '  apt-get install -y git python3 openjdk-17-jdk-headless\n\n'
            fi
            # Drop the downloaded .deb files but keep the package indexes, so
            # "apt-get install <pkg>" works straight after the first launch.
            apt-get clean
        else
            printf '\n\033[1;31mapt-get update failed.\033[0m Check the network, then run:\n'
            printf '  apt-get update && apt-get install -y git python3 openjdk-17-jdk-headless\n\n'
            printf '\033[0;90mNo network at all? Import a rootfs image that already has the\n'
            printf 'tools from device storage and reinstall the environment.\033[0m\n\n'
        fi
    fi
fi

if [ -f "$MARKER" ]; then
    printf '\n  \033[1;36mglten\033[0m  Debian %s  %s\n' \
        "$(cat /etc/debian_version 2>/dev/null)" "$(uname -m)"
    printf '  \033[0;90mgit %s | python %s | javac %s\033[0m\n\n' \
        "$(git --version 2>/dev/null | awk '{print $3}')" \
        "$(python3 -V 2>/dev/null | awk '{print $2}')" \
        "$(javac -version 2>&1 | awk '{print $2}')"
fi

exec /bin/bash -l
