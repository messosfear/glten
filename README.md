# glten

A command line client for Android that boots into a real Debian arm64 userland:
`apt`, `git`, `python3` and `javac` work, on a normal unrooted phone.

There is no cross-compiled toy shell here. The app downloads a Debian rootfs,
runs it through [PRoot](https://proot-me.github.io/), and attaches a real
pseudo terminal to it, so job control, colours, `nano`, `less`, `python3`'s
REPL and `javac` all behave the way they do on a laptop.

```
┌─────────────────────────────────────────────────────────────┐
│ WebView: xterm.js  (rendering, keyboard, extra keys row)    │
│        ▲  base64 bytes over the JS bridge  ▼                │
│ MainActivity  ──►  TerminalService (foreground, survives    │
│                        app backgrounding)                   │
│                         │                                   │
│                         ▼                                   │
│                    Session ── pipes ──► libptyexec.so       │
│                                            │ forkpty()      │
│                                            ▼                │
│                                         proot -0 -r rootfs  │
│                                            │                │
│                          ┌─────────────────┴─────────────┐  │
│                          │ Debian 12 arm64               │  │
│                          │ apt · git · python3 · javac   │  │
│                          └───────────────────────────────┘  │
└─────────────────────────────────────────────────────────────┘
```

## What you get

| | |
|---|---|
| Shell | `/bin/bash`, real PTY, job control, `$TERM=xterm-256color` |
| Packages | `apt-get install` from Debian bookworm arm64 |
| Provisioned on first launch | `git`, `python3` (+ `pip`, `venv`), OpenJDK 17 (`javac`, `java`), `curl`, `wget`, `less`, `nano`, `unzip`, `zip`, `procps` |
| Persistence | The rootfs lives in app storage; `apt` installs survive restarts |
| Session | Keeps running in a foreground service while the app is backgrounded |
| Root | Not required |

## Requirements

* `arm64-v8a` device (every 64-bit phone and tablet since ~2017). The APK ships
  no other ABI on purpose: the PRoot binary and the rootfs are arm64 only.
* Android 8.0 (API 26) or newer.
* ~300 MB of storage: ~250 MB for the userland plus the ~44 MB of verified
  bootstrap files the app keeps cached so a reinstall works offline.

## Build

```bash
export ANDROID_HOME=/path/to/android-sdk   # platform 34, build-tools 34.0.0
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The Gradle build needs JDK 17+ and pulls NDK 27 and CMake 3.22 from the SDK for
the native PTY helper. The debug build installs as `dev.glten.debug` so it
can live next to a release build.

Tests:

```bash
./gradlew :app:testDebugUnitTest
python3 tools/test_ptyexec.py      # native PTY helper, compiled for the host
```

The extractor tests can also run against the real upstream artifacts, which is
worth doing whenever a pinned version changes:

```bash
mkdir -p /tmp/artifacts
# bookworm.tar.xz, proot.deb, libtalloc.deb, libandroid-shmem.deb
./gradlew :app:testDebugUnitTest -Dglten.artifacts=/tmp/artifacts
```

## Installing without network

First launch downloads four files. If the phone has no usable network, put
those files on it and import them instead.

On a machine that does have network:

```bash
./tools/fetch-bootstrap.sh              # writes glten-bootstrap/
adb push glten-bootstrap /sdcard/Download/
```

(or copy the folder over USB, an SD card, anything). Then in glten tap
**Import from storage** — also in the overflow menu — and pick the folder, or
the four files individually. They are matched by SHA-256, so the names do not
matter: a file the browser saved as `download (3).deb` is still recognised.

That removes the 43 MB download. The first launch still runs
`apt-get update && apt-get install git python3 openjdk-17-jdk-headless`
inside the rootfs, which needs network once. For a first launch that needs no
network at all, build an image that already has the tools:

```bash
./tools/make-provisioned-rootfs.sh      # needs Docker, ~200 MB of packages
adb push glten-provisioned /sdcard/Download/
```

Import that folder instead. The image is not one of the pinned downloads, so
glten shows its SHA-256 and asks before using it; the entrypoint then finds
git, python3 and javac already installed and skips apt completely.

### Downloading the files from CI

You do not need a Linux box to get these. The **bootstrap artifacts** workflow
publishes every file as its own artifact:

1. Actions → *bootstrap artifacts* → **Run workflow** (or pick the run for a
   release tag — it also runs on `v*`).
2. Download the artifacts: `proot.deb`, `libtalloc.deb`,
   `libandroid-shmem.deb`, `debian-bookworm-arm64.tar.xz`. Each artifact is a
   zip holding exactly that file; `SHA256SUMS` holds the checksums the run
   verified.
3. Unzip them into one folder, copy it to the phone, and import that folder.

Run the workflow with the **provisioned** input set to get the offline-first
image instead: it builds `debian-bookworm-aarch64-provisioned.tar.xz` (git,
python3 and javac preinstalled) on arm64 emulation and publishes it as its own
artifact. That run takes about ten minutes; the plain one takes under a minute.

Imported files stay in the app's private storage (`files/download`), so
**Reinstall environment** works offline too. That cache is why an imported
image costs its own size on top of the extracted userland; the menu's **Clear
bootstrap files** frees it.

## Signing

`debug.jks` at the repository root is the debug signing key, committed on
purpose: every debug build — locally and in CI — is signed with the same
certificate, so APKs upgrade each other cleanly and the CI artifact is
installable.

| | |
|---|---|
| Keystore | `debug.jks` (JKS) |
| Alias | `glten-debug` |
| Store and key password | `android` |
| Certificate | `CN=glten debug, OU=Android, O=glten, C=US`, RSA 2048, valid until 2054 |
| SHA-256 | `8A:BA:A7:A5:E7:45:01:B3:7B:01:49:FD:F1:43:FA:2D:5B:58:A8:EE:6F:52:0E:D1:8E:87:24:EB:04:91:3C:61` |

`app/build.gradle` points the `debug` signing config at it, so a plain
`./gradlew :app:assembleDebug` signs with this key instead of the machine-local
`~/.android/debug.keystore`. Override the credentials with the
`glten.debugKeyAlias`, `glten.debugKeyPassword` and `glten.debugKeystorePassword`
Gradle properties if you ever regenerate the key. If `debug.jks` is missing the
build falls back to the default debug keystore and logs a warning.

**This key is public.** Anyone can sign an APK with it, so never use it for a
release build: create a separate keystore for that and keep it out of the
repository.

## Continuous integration

`.github/workflows/android.yml` runs on pull requests and on pushes to `main`:

1. installs JDK 21, the Android SDK, NDK 27.2.12479018 and CMake 3.22.1;
2. runs the JVM unit tests and the native PTY tests;
3. builds the debug APK;
4. fails if `apksigner` reports a signer other than `debug.jks` — the
   certificate SHA-256 is pinned in the workflow;
5. uploads `app-debug.apk` as the `glten-debug-apk` artifact.

`.github/workflows/bootstrap-artifacts.yml` is separate and manual: it
downloads the four pinned bootstrap files, verifies their SHA-256 and uploads
each one as a separate artifact, so they can be imported on a phone without
building anything locally. It can optionally build the provisioned rootfs too.

## How the environment is built

1. `Environment` downloads four artifacts into `files/download` and verifies each
   one against a pinned SHA-256 (`Artifacts.java`):
   * Termux's `proot` plus `libtalloc` and `libandroid-shmem`, because those are
     the builds that run on Android's bionic libc without root;
   * the proot-distro Debian 12 arm64 tarball, which already ships without
     device nodes.
2. `Archive` extracts them in Java: `ar` member parsing for the `.deb` files,
   `tar.xz` for the rootfs, preserving symlinks, hard links and permission bits.
   Device nodes are skipped — PRoot bind-mounts the host `/dev` over them.
3. An asset overlay is copied into the rootfs (`/opt/glten/entrypoint.sh`,
   `/etc/motd`, `/etc/profile.d/glten.sh`) and `/etc/resolv.conf` is written.
4. The session runs:

   ```
   libptyexec.so <rows> <cols> <socket> proot --kill-on-exit -0 -r rootfs -w /root \
       -b /dev -b /proc -b /sys -b /dev/urandom:/dev/random \
       -b /proc/self/fd:/dev/fd -b files/shm:/dev/shm \
       /usr/bin/env -i HOME=/root TERM=xterm-256color LANG=C.UTF-8 PATH=... \
       /bin/bash /opt/glten/entrypoint.sh
   ```

   `entrypoint.sh` installs the packages once (its output streams into the
   terminal, so the first launch shows real `apt` progress), prints a version
   banner, then `exec`s an interactive login shell.

## Design notes

**Why `targetSdk 28`.** Android 10 blocks `execve()` of files inside an app's
data directory for apps targeting API 29+. The whole userland — `bash`, `apt`,
`javac` — lives there, so the app targets 28. This is the same trade-off Termux
makes, and it is why the app is distributed as a sideloadable APK rather than
through Google Play.

**Why a native PTY helper.** Pipes would give you a working `apt` but no job
control, no `SIGWINCH`, no line editing, and no `vim`/`less`/`nano`.
`libptyexec.so` is a tiny C program (`app/src/main/cpp/ptyexec.c`) that opens a
PTY, `forkpty`s the command, and bridges it to its own stdin/stdout. Window size
changes arrive out of band on an abstract Unix socket (`resize <rows> <cols>`),
because the data channel has to stay a raw byte stream. The binary is named
`lib*.so` so AGP packages it and extracts it with the exec bit set, and it is
linked with `max-page-size=16384` so it also runs on 16 KB-page devices.

**Why PRoot needs its loader.** PRoot never `execve`s the guest program: it
`execve`s a small loader helper, which maps the binary and jumps into its
interpreter. That is not an optimisation — Android's root has no
`/lib/ld-linux-aarch64.so.1`, so a plain `execve` of a glibc binary cannot work
at all. The Termux `proot` binary has the Termux prefix compiled in as the
loader path, so the app sets `PROOT_LOADER` to the copy unpacked from the
`proot` package (`files/termux/libexec/proot/loader`). Without it, every exec
inside the rootfs fails with `proot error: execve('/usr/bin/env'): No such file
or directory`, and the app never reaches a shell.

**Why PRoot gets `--link2symlink`.** SELinux refuses `link(2)` between files in
an app's data directory, and `dpkg` backs its database up with exactly that
call, so every install died with `error creating new backup file
'/var/lib/dpkg/status-old': permission denied` even though `dpkg` could create
`status-new` next to it. `--link2symlink` makes PRoot emulate hard links with
symlinks, which is what proot-distro does by default ("only safe to disable on
devices with SELinux in permissive mode"). Our own extractor hits the same wall
and falls back to copying.

**The terminal WebView is never hidden.** xterm paints rows from a
`requestAnimationFrame` callback, and Android keeps a WebView's timers and
compositor paused while the view is not visible. A page loaded into a `GONE`
WebView therefore accepts `term.write()` calls, updates its DOM, and draws
nothing — the text only appeared after the app was backgrounded and the surface
was recreated. The setup panel is an opaque overlay instead, the WebView stays
laid out from the first frame, and `resumeTerminal()` calls `WebView.onResume()`
plus `window.psResume()` (refit + `term.refresh()`) whenever the terminal comes
back on screen.

**Why `/dev/shm` is bind-mounted.** The JVM (`javac`, `java`) needs a writable
`/dev/shm`; the rootfs cannot provide one, so an app-private directory is bound
over it.

**Why the session lives in a service.** `apt-get install openjdk-17-jdk-headless`
takes minutes; the foreground service keeps the process alive when the screen
turns off or the user switches apps, and the activity can re-attach to the same
session (the last 256 KB of output is replayed into xterm.js).

## Verification performed

* `:app:testDebugUnitTest` — 25 tests: extraction of files/dirs/modes, symlinks,
  hard links, device-node skipping, path-traversal rejection, `.deb` parsing,
  xz/gzip/plain rootfs images, single-top-level-directory hoisting, SHA-256
  vectors, PRoot argv construction, and the offline import matcher (files
  matched by content, missing and foreign files reported, canonical rename).
* The terminal page was driven in a browser against the vendored xterm build
  with a stub bridge: writing while its container is hidden renders nothing,
  `psResume()` after showing it paints the buffered line, and the page reports
  its grid size back. `TerminalPageTest` fails if the hooks `MainActivity`
  calls by name stop existing in the page.
* `tools/test_ptyexec.py` — 10 tests against the real `ptyexec.c` compiled for
  the host: controlling tty allocation, interactive round trip, initial window
  size, resize over the control socket, `kill`, EOF handling, exit codes.
* `RealArtifactsTest` — the real 43 MB Debian tarball and the real Termux `.deb`
  files are extracted by the production code (`bin` stays a symlink, `apt-get`
  keeps its exec bit, no `dev/null` is created).
* The import path was run against the real artifacts with browser-style names
  (`download (1).deb`, `debian bookworm.tar.xz`): all four matched by SHA-256,
  were renamed to the names the installer expects, and the PRoot packages and
  the 43 MB rootfs extracted from the imported copies.
* The entrypoint was run with and without the tools present: with them it
  provisions nothing and records the marker; without them it attempts apt and,
  when that fails, prints the offline hint.
* The provisioned rootfs was booted under qemu-user on arm64:
  `apt-get update` plus `apt-get install git python3 openjdk-17-jdk-headless`
  succeeded, `javac Hello.java && java Hello` printed
  `Hello from glten: aarch64`, `python3` ran a script importing `json` and
  `sqlite3`, `git` initialised a repository, and `apt-get install cowsay`
  worked afterwards. See "Verified on device?" below for what that does and does
  not cover.

## Verified on device?

The APK builds, and the userland it downloads is exercised end to end on arm64
under emulation. Two things can only be confirmed on real hardware, because they
depend on the device kernel: PRoot's `ptrace` path and the exec permission for
app-private files. Both are the same mechanisms Termux relies on, and the app
targets API 28 precisely to keep the second one working. If a device does refuse
them, the terminal shows the PRoot error verbatim.

## Limitations

* arm64 only; no 32-bit, no x86 emulator support.
* PRoot is a `ptrace` interpreter, so syscall-heavy work is roughly 10–30 %
  slower than native. Fine for shells, builds and scripting; not for gaming.
* DNS is fixed to public resolvers (1.1.1.1, 8.8.8.8) because Android's
  per-network resolvers are not reachable from inside the rootfs.
* No X11, no GUI apps, no `systemd`.
* Artifacts are pinned by URL and SHA-256; if upstream deletes a release the
  bootstrap fails loudly rather than silently using something else. Update
  `Artifacts.java` to move to a new version.

## Third-party components

Downloaded at runtime, not redistributed with the APK:

* [PRoot](https://github.com/termux/proot) (GPL-2.0) and
  [libandroid-shmem](https://github.com/termux/libandroid-shmem) (MIT) from the
  Termux package repository; `libtalloc` (LGPL-3.0) from Samba.
* [Debian](https://www.debian.org/) 12 arm64 rootfs from proot-distro.

Bundled in the APK:

* [xterm.js](https://xtermjs.org/) 5.3.0 and `xterm-addon-fit` 0.8.0 (MIT) —
  `app/src/main/assets/terminal/`, licences included next to the files.
