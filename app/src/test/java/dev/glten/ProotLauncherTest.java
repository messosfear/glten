package dev.glten;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.util.List;

public class ProotLauncherTest {

    private final File proot = new File("/data/app/bin/proot");
    private final File rootfs = new File("/data/app/rootfs");
    private final File shm = new File("/data/app/shm");

    @Test
    public void bootsTheRootfsWithFakeRootAndHostBindMounts() {
        List<String> command = ProotLauncher.command(proot, rootfs, shm);

        assertEquals(proot.getAbsolutePath(), command.get(0));
        assertTrue(command.contains("--kill-on-exit"));
        assertTrue(command.contains("-0"));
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
