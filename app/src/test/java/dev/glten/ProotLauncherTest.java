package dev.glten;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.util.List;
import java.util.Map;

public class ProotLauncherTest {

    private final File proot = new File("/data/app/bin/proot");
    private final File rootfs = new File("/data/app/rootfs");
    private final File shm = new File("/data/app/shm");

    @Test
    public void pointsProotAtTheLoaderThatShipsWithTheApp() {
        File termux = new File("/data/app/files/termux");
        File tmp = new File("/data/app/files/tmp");
        File home = new File("/data/app/files");

        Map<String, String> env = ProotLauncher.environment(termux, tmp, home);

        // PRoot execs this file instead of the guest program; the Termux build
        // would otherwise look under /data/data/com.termux.
        assertEquals("/data/app/files/termux/libexec/proot/loader", env.get("PROOT_LOADER"));
        assertEquals("/data/app/files/termux/lib", env.get("LD_LIBRARY_PATH"));
        assertEquals("/data/app/files/tmp", env.get("PROOT_TMP_DIR"));
        assertEquals("1", env.get("PROOT_NO_SECCOMP"));
    }

    @Test
    public void bootsTheRootfsWithFakeRootAndHostBindMounts() {
        List<String> command = ProotLauncher.command(proot, rootfs, shm);

        assertEquals(proot.getAbsolutePath(), command.get(0));
        assertTrue(command.contains("--kill-on-exit"));
        assertTrue(command.contains("-0"));
        // dpkg links /var/lib/dpkg/status to status-old, and Android SELinux
        // denies hard links in app data, so the emulation has to be on.
        assertTrue(command.contains("--link2symlink"));
        assertEquals(rootfs.getAbsolutePath(), command.get(command.indexOf("-r") + 1));
        assertEquals("/root", command.get(command.indexOf("-w") + 1));

        // Every bind mount needs a -b flag in front of it.
        for (int i = 0; i < command.size(); i++) {
            if (command.get(i).equals("-b")) {
                assertTrue("missing bind source after index " + i, i + 1 < command.size());
            }
        }
        assertTrue(command.contains("/dev"));
        assertTrue(command.contains("/proc"));
        assertTrue(command.contains("/sys"));
        assertTrue(command.contains("/dev/urandom:/dev/random"));
        assertTrue(command.contains(shm.getAbsolutePath() + ":/dev/shm"));

        int envIndex = command.indexOf("/usr/bin/env");
        assertEquals("-i", command.get(envIndex + 1));
        assertTrue(command.contains("HOME=/root"));
        assertTrue(command.contains("TERM=xterm-256color"));
        assertEquals("/bin/bash", command.get(command.size() - 2));
        assertEquals(ProotLauncher.ENTRYPOINT, command.get(command.size() - 1));
    }
}
