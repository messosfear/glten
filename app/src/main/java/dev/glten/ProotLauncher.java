package dev.glten;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds the PRoot invocation that boots the Debian userland.
 *
 * <p>PRoot is a ptrace-based user-space chroot: it maps the rootfs into place
 * and fakes uid 0, which is what lets apt, dpkg and friends run on an
 * unrooted device. The host /dev, /proc and /sys are bind-mounted in, because
 * the rootfs cannot create them itself and Java needs a working /proc.
 *
 * <p>{@code --link2symlink} is not optional on Android: SELinux refuses
 * {@code link(2)} between files in app data, and dpkg backs up its status file
 * with exactly that call, so without the emulation every install dies with
 * "error creating new backup file '/var/lib/dpkg/status-old': permission
 * denied". proot-distro passes the same flag by default.
 */
final class ProotLauncher {

    static final String ENTRYPOINT = "/opt/glten/entrypoint.sh";
    /** Path of PRoot's loader, relative to the directory the Termux packages are unpacked into. */
    static final String LOADER = "libexec/proot/loader";
    static final String PATH = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin";

    private ProotLauncher() {
    }

    /**
     * Environment for the PRoot process itself.
     *
     * <p>{@code PROOT_LOADER} matters most: PRoot does not exec the guest program,
     * it execs this helper so that the program's ELF interpreter is mapped by
     * PRoot rather than resolved by the kernel against the Android root, where
     * /lib/ld-linux-aarch64.so.1 does not exist. The Termux build has the Termux
     * prefix compiled in as the loader path, so the app has to override it or
     * every exec inside the rootfs fails with ENOENT.
     */
    static Map<String, String> environment(File termux, File tmpDir, File home) {
        Map<String, String> env = new HashMap<>();
        env.put("LD_LIBRARY_PATH", new File(termux, "lib").getAbsolutePath());
        env.put("PROOT_LOADER", new File(termux, LOADER).getAbsolutePath());
        env.put("PROOT_TMP_DIR", tmpDir.getAbsolutePath());
        // Some Android kernels reject PRoot's seccomp accelerator; the ptrace
        // path always works, just a little slower.
        env.put("PROOT_NO_SECCOMP", "1");
        env.put("HOME", home.getAbsolutePath());
        env.put("TMPDIR", tmpDir.getAbsolutePath());
        return env;
    }

    static List<String> command(File proot, File rootfs, File shmDir) {
        List<String> command = new ArrayList<>();
        command.add(proot.getAbsolutePath());
        command.add("--kill-on-exit");
        // Android SELinux denies link(2) inside app data; dpkg's status backup
        // is a hard link, so let PRoot emulate it with a symlink instead.
        command.add("--link2symlink");
        command.add("-0");
        command.add("-r");
        command.add(rootfs.getAbsolutePath());
        command.add("-w");
        command.add("/root");
        command.add("-b");
        command.add("/dev");
        command.add("-b");
        command.add("/proc");
        command.add("-b");
        command.add("/sys");
        command.add("-b");
        command.add("/dev/urandom:/dev/random");
        command.add("-b");
        command.add("/proc/self/fd:/dev/fd");
        command.add("-b");
        command.add(shmDir.getAbsolutePath() + ":/dev/shm");
        command.add("/usr/bin/env");
        command.add("-i");
        command.add("HOME=/root");
        command.add("TERM=xterm-256color");
        command.add("LANG=C.UTF-8");
        command.add("PATH=" + PATH);
        command.add("/bin/bash");
        command.add(ENTRYPOINT);
        return Collections.unmodifiableList(command);
    }
}
