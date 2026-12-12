# AGENTS.md

Notes for future sessions working in this repository.

## What this is

`glten`: an Android CLI client that boots a Debian arm64 userland through
PRoot. Terminal is xterm.js in a WebView; the session is a native PTY helper
driving `proot`.

## Build and test

```bash
export ANDROID_HOME=/path/to/android-sdk      # platform-34, build-tools 34.0.0, ndk 27, cmake 3.22.1
./gradlew :app:assembleDebug                  # -> app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:testDebugUnitTest              # 11 unit tests
./gradlew :app:testDebugUnitTest -Dglten.artifacts=/tmp/artifacts
```

`-Dglten.artifacts` points at a directory holding the real upstream files
(`bookworm.tar.xz`, `proot.deb`, `libtalloc.deb`, `libandroid-shmem.deb`) and
turns on `RealArtifactsTest`. Re-run it whenever `Artifacts.java` pins change.

## Layout

| Path | Role |
|---|---|
| `Artifacts.java` | pinned URLs + SHA-256 of everything downloaded |
| `Environment.java` | on-device layout, download/verify, install orchestration |
| `Archive.java` | `ar` (.deb) and `tar.xz` extraction, symlinks/hardlinks/modes |
| `ProotLauncher.java` | PRoot argv (bind mounts, fake root, entrypoint) |
| `Session.java` | PTY child process, resize control socket, scrollback ring buffer |
| `TerminalService.java` | foreground service owning the session |
| `MainActivity.java` | WebView + JS bridge + install UI |
| `app/src/main/cpp/ptyexec.c` | forkpty wrapper, abstract-socket resize channel |
| `app/src/main/assets/terminal/` | xterm.js page and vendored MIT libraries |
| `app/src/main/assets/rootfs-overlay/` | files copied into the rootfs (entrypoint, motd, profile) |

## Gotchas

* **`targetSdk` must stay 28.** Android 10+ refuses `execve()` of files in the
  app data dir for apps targeting 29+, and the rootfs lives there. Do not bump it.
* **Native executable packaging.** `ptyexec` is an `add_executable` named
  `libptyexec.so` with `useLegacyPackaging = true`; that is what makes AGP extract
  it with the exec bit. Link with `-Wl,-z,max-page-size=16384` for 16 KB-page
  devices (Android 15).
* **commons-compress quirks.** `TarArchiveEntry.isFile()` returns true for
  character devices, so the extractor must test `isCharacterDevice()` /
  `isBlockDevice()` / `isFIFO()` explicitly. PAX headers need `commons-lang3`,
  which arrives transitively — do not exclude it.
* **Kotlin stdlib pin.** appcompat pulls `kotlin-stdlib-jdk8 1.6.21` next to
  `kotlin-stdlib 1.8.22`; `app/build.gradle` forces all `kotlin-stdlib*` to
  1.8.22 to avoid duplicate classes.
* **PRoot libraries.** Termux's `proot` needs `libtalloc.so.2` and
  `libandroid-shmem.so`; they are downloaded as separate `.deb`s and exposed via
  `LD_LIBRARY_PATH` (`DT_RUNPATH` points at the Termux prefix, which does not
  exist here).
* **PRoot's loader.** `proot` execs `libexec/proot/loader` *instead of* the
  guest program (see `get_loader_path` in PRoot's `execve/enter.c`), because
  Android has no `/lib/ld-linux-aarch64.so.1` for the kernel to resolve. The
  Termux build has `/data/data/com.termux/files/usr/libexec/proot/loader`
  compiled in, so `ProotLauncher.environment` sets `PROOT_LOADER` to our copy
  and `Environment.installProot` fails loudly if the package lacks it. If that
  file is missing or not executable, every exec reports
  `execve('/usr/bin/env'): No such file or directory` — the message names the
  guest program, not the loader, so it looks like a broken rootfs.
* **Copying the Termux tree must preserve modes.** `Archive.copyTree` copies
  POSIX permissions; `Files.copy` alone drops them and the loader then has no
  execute bit. `Environment.ensureRuntime` re-applies it on each session start,
  which also repairs environments installed before the loader was handled.
* **PRoot must run with `--link2symlink`.** Android SELinux denies `link(2)`
  in app data, and `dpkg` creates `/var/lib/dpkg/status-old` with `link()`, so
  without the flag every apt/dpkg run fails with "error creating new backup
  file ... permission denied". proot-distro passes the same flag by default.
* **Never hide the terminal WebView.** xterm renders from
  `requestAnimationFrame`; a WebView that is `GONE` (or whose window is not
  drawing) has its timers and compositor paused, so `term.write()` updates the
  DOM without ever painting, and the text only shows up when the surface is
  recreated by backgrounding the app. The setup screen is an opaque overlay on
  top of the WebView, and `MainActivity.resumeTerminal()` calls
  `WebView.onResume()` + `window.psResume()` on resume/show.
* **`/dev/shm`** must be bind-mounted from an app-private directory or the JVM
  inside the rootfs misbehaves.
* **Offline import.** `BootstrapImport` matches files picked through the
  Storage Access Framework by SHA-256 (never by name) and drops them into
  `files/download` under their canonical names, which is the same cache
  `Environment.fetch` reads, so an import bypasses the network entirely.
  Anything that is not a pinned artifact but looks like a tarball is offered as
  a custom rootfs and stored as `download/custom-rootfs.tar.xz`; `installRootfs`
  prefers it over the pinned tarball and `Archive.hoistSingleDirectory` copes
  with images that have a top-level directory. `Environment.uninstall` keeps
  the cache so a reinstall stays offline.
* **Bootstrap artifacts.** `.github/workflows/bootstrap-artifacts.yml` runs
  `tools/fetch-bootstrap.sh` and uploads each file as its own artifact named
  after the file; the `provisioned` dispatch input swaps the stock rootfs for
  `tools/make-provisioned-rootfs.sh` output. Artifact names, the script's URLs
  and `Artifacts.java` all have to stay in step.
* **Provisioning skips itself** when git, python3 and javac are already in the
  image, which is what makes a pre-provisioned rootfs usable with no network.
* **Debug signing key.** `debug.jks` (alias `glten-debug`, password `android`) is
  committed and wired into the `debug` signing config, so builds no longer depend
  on `~/.android/debug.keystore`. CI pins the certificate SHA-256
  (`8abaa7a5…3c61`) and fails if the APK is signed by anything else. Never reuse
  this key for a release build.

## Emulating the userland for verification

binfmt + qemu-user lets you boot the arm64 rootfs on an x86_64 host:

```bash
sudo mount -o remount,rw /proc/sys/fs/binfmt_misc
sudo sh -c 'echo ":qemu-aarch64:M::\x7fELF\x02\x01\x01\x00\x00\x00\x00\x00\x00\x00\x00\x00\x02\x00\xb7\x00:\xff\xff\xff\xff\xff\xff\xff\x00\xff\xff\xff\xff\xff\xff\xff\xff\xfe\xff\xff\xff:/usr/bin/qemu-aarch64-static:F" > /proc/sys/fs/binfmt_misc/register'
sudo tar -xJf bookworm.tar.xz -C /tmp/armroot --strip-components=1 --numeric-owner
sudo cp /usr/bin/qemu-aarch64-static /tmp/armroot/usr/bin/
sudo mount -t proc proc /tmp/armroot/proc && sudo mount --bind /dev /tmp/armroot/dev
sudo chroot /tmp/armroot /opt/glten/entrypoint.sh < /dev/null
```

PRoot itself cannot be tested this way (it needs real `ptrace`), so the PRoot
invocation is verified by argument-level unit tests plus on-device use.
