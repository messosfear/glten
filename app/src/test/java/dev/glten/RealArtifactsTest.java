package dev.glten;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Exercises the extractors against the exact upstream artifacts the app
 * downloads. Skipped unless -Dglten.artifacts=<dir> points at a directory
 * holding bookworm.tar.xz, proot.deb, libtalloc.deb and libandroid-shmem.deb.
 */
public class RealArtifactsTest {

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    private static File artifacts() {
        String dir = System.getProperty("glten.artifacts");
        return dir == null ? null : new File(dir);
    }

    @Test
    public void extractsTheRealDebianRootfs() throws Exception {
        File dir = artifacts();
        Assume.assumeTrue(dir != null && dir.isDirectory());
        File tarball = new File(dir, "bookworm.tar.xz");
        Assume.assumeTrue(tarball.isFile());

        File destination = temporaryFolder.newFolder("rootfs");
        long start = System.currentTimeMillis();
        Archive.extractTarXz(tarball, destination, Artifacts.ROOTFS_PREFIX);
        System.out.println("rootfs extracted in " + (System.currentTimeMillis() - start) + " ms");

        assertTrue(new File(destination, "bin/bash").exists());
        assertTrue(new File(destination, "usr/bin/apt-get").exists());
        assertTrue("apt-get must be executable",
                new File(destination, "usr/bin/apt-get").canExecute());
        assertTrue("bin must stay a symlink to usr/bin",
                Files.isSymbolicLink(new File(destination, "bin").toPath()));
        assertTrue(new File(destination, "etc/passwd").isFile());
        assertTrue(new File(destination, "var/lib/dpkg/status").isFile());
        assertFalse("device nodes must not be created", new File(destination, "dev/null").exists());
        assertTrue("symlinked dev entries survive as links",
                Files.isSymbolicLink(new File(destination, "dev/stdin").toPath()));
    }

    @Test
    public void extractsTheRealProotPackages() throws Exception {
        File dir = artifacts();
        Assume.assumeTrue(dir != null && dir.isDirectory());
        File proot = new File(dir, "proot.deb");
        Assume.assumeTrue(proot.isFile());

        File staging = temporaryFolder.newFolder("staging");
        Archive.extractDeb(proot, staging);
        Archive.extractDeb(new File(dir, "libtalloc.deb"), staging);
        Archive.extractDeb(new File(dir, "libandroid-shmem.deb"), staging);

        File usr = new File(staging, "data/data/com.termux/files/usr");
        File binary = new File(usr, "bin/proot");
        assertTrue(binary.isFile());
        assertTrue("proot must be executable", binary.canExecute());

        Path talloc = new File(usr, "lib/libtalloc.so.2").toPath();
        assertTrue("libtalloc.so.2 symlink missing", Files.isSymbolicLink(talloc));
        assertTrue(new File(usr, "lib/libtalloc.so.2.5.0").isFile());
        assertTrue(new File(usr, "lib/libandroid-shmem.so").isFile());
    }
}
