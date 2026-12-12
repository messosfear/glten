package dev.glten;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Builds the PRoot invocation that boots the Debian userland.
 *
 * <p>PRoot is a ptrace-based user-space chroot: it maps the rootfs into place
 * and fakes uid 0, which is what lets apt, dpkg and friends run on an
 * unrooted device. The host /dev, /proc and /sys are bind-mounted in, because
 * the rootfs cannot create them itself and Java needs a working /proc.
 */
final class ProotLauncher {

    static final String ENTRYPOINT = "/opt/glten/entrypoint.sh";
    static final String PATH = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin";

    private ProotLauncher() {
    }

    static List<String> command(File proot, File rootfs, File shmDir) {
        List<String> command = new ArrayList<>();
        command.add(proot.getAbsolutePath());
        command.add("--kill-on-exit");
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
