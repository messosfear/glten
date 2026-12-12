package dev.glten;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.apache.commons.compress.archivers.ar.ArArchiveEntry;
import org.apache.commons.compress.archivers.ar.ArArchiveOutputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.archivers.tar.TarConstants;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.tukaani.xz.LZMA2Options;
import org.tukaani.xz.XZOutputStream;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Set;
import java.util.zip.GZIPOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;

public class ArchiveTest {

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void extractsFilesDirectoriesAndModes() throws Exception {
        File tarball = writeTarXz("root/bin/tool", "root/etc/conf", "root/opt/dir/");
        File destination = temporaryFolder.newFolder("out");

        Archive.extractTarXz(tarball, destination, "root");

        File tool = new File(destination, "bin/tool");
        File conf = new File(destination, "etc/conf");
        assertTrue(tool.isFile());
        assertTrue(conf.isFile());
        assertTrue(new File(destination, "opt/dir").isDirectory());
        assertTrue("mode 0755 must be preserved", tool.canExecute());
        assertFalse("mode 0644 must not be executable", conf.canExecute());
        assertEquals("hello", new String(Files.readAllBytes(conf.toPath()), StandardCharsets.UTF_8));
        assertFalse("the strip prefix itself must not be recreated",
                new File(destination, "root").exists());
    }

    @Test
    public void createsSymlinksAndHardlinksButSkipsDevices() throws Exception {
        File destination = temporaryFolder.newFolder("out");
        File tarball = new File(temporaryFolder.getRoot(), "links.tar.xz");

        try (OutputStream file = new FileOutputStream(tarball);
             XZOutputStream xz = new XZOutputStream(file, new LZMA2Options());
             TarArchiveOutputStream tar = new TarArchiveOutputStream(xz)) {
            addFile(tar, "bin/real", "data", 0755);

            TarArchiveEntry symlink = new TarArchiveEntry("bin/link", TarConstants.LF_SYMLINK);
            symlink.setLinkName("real");
            tar.putArchiveEntry(symlink);
            tar.closeArchiveEntry();

            TarArchiveEntry hardlink = new TarArchiveEntry("bin/copy", TarConstants.LF_LINK);
            hardlink.setLinkName("bin/real");
            tar.putArchiveEntry(hardlink);
            tar.closeArchiveEntry();

            TarArchiveEntry device = new TarArchiveEntry("dev/null", TarConstants.LF_CHR);
            device.setMode(0666);
            device.setDevMajor(1);
            device.setDevMinor(3);
            tar.putArchiveEntry(device);
            tar.closeArchiveEntry();
        }

        Archive.extractTarXz(tarball, destination, null);

        Path link = new File(destination, "bin/link").toPath();
        assertTrue(Files.isSymbolicLink(link));
        assertEquals("real", Files.readSymbolicLink(link).toString());
        assertTrue(Files.isSameFile(link, new File(destination, "bin/real").toPath()));
        assertTrue(Files.isSameFile(new File(destination, "bin/copy").toPath(), link));
        assertFalse("device nodes must be skipped", new File(destination, "dev/null").exists());
    }

    @Test
    public void rejectsEntriesEscapingTheDestination() throws Exception {
        File destination = temporaryFolder.newFolder("out");
        File tarball = new File(temporaryFolder.getRoot(), "evil.tar.xz");

        try (OutputStream file = new FileOutputStream(tarball);
             XZOutputStream xz = new XZOutputStream(file, new LZMA2Options());
             TarArchiveOutputStream tar = new TarArchiveOutputStream(xz)) {
            addFile(tar, "../escaped", "nope", 0644);
        }

        try {
            Archive.extractTarXz(tarball, destination, null);
            fail("expected the traversal entry to be rejected");
        } catch (IOException expected) {
            assertFalse(new File(temporaryFolder.getRoot(), "escaped").exists());
        }
    }

    @Test
    public void extractsDebianPackageData() throws Exception {
        File dataTarXz = writeTarXz("data/data/com.termux/files/usr/bin/proot",
                "data/data/com.termux/files/usr/lib/libtalloc.so.2");
        File deb = new File(temporaryFolder.getRoot(), "proot.deb");
        try (ArArchiveOutputStream ar = new ArArchiveOutputStream(new FileOutputStream(deb))) {
            byte[] magic = "2.0\n".getBytes(StandardCharsets.US_ASCII);
            ar.putArchiveEntry(new ArArchiveEntry("debian-binary", magic.length));
            ar.write(magic);
            ar.closeArchiveEntry();

            byte[] data = Files.readAllBytes(dataTarXz.toPath());
            ar.putArchiveEntry(new ArArchiveEntry("data.tar.xz", data.length));
            ar.write(data);
            ar.closeArchiveEntry();
        }

        File destination = temporaryFolder.newFolder("deb");
        Archive.extractDeb(deb, destination);

        assertTrue(new File(destination,
                "data/data/com.termux/files/usr/bin/proot").isFile());
        assertTrue(new File(destination,
                "data/data/com.termux/files/usr/lib/libtalloc.so.2").isFile());
    }

    @Test
    public void rejectsArchivesWithoutDataMember() throws Exception {
        File deb = new File(temporaryFolder.getRoot(), "broken.deb");
        try (ArArchiveOutputStream ar = new ArArchiveOutputStream(new FileOutputStream(deb))) {
            byte[] magic = "2.0\n".getBytes(StandardCharsets.US_ASCII);
            ar.putArchiveEntry(new ArArchiveEntry("debian-binary", magic.length));
            ar.write(magic);
            ar.closeArchiveEntry();
        }
        try {
            Archive.extractDeb(deb, temporaryFolder.newFolder("broken"));
            fail("expected an IOException");
        } catch (IOException expected) {
            assertNotNull(expected.getMessage());
            assertTrue(expected.getMessage().contains("data.tar"));
        }
    }

    @Test
    public void copyTreeKeepsTheExecutableBit() throws Exception {
        // The PRoot loader is copied out of the package and then exec'd by
        // PRoot itself; losing its mode makes every guest exec fail.
        File source = temporaryFolder.newFolder("pkg");
        File loader = new File(source, "libexec/proot/loader");
        Files.createDirectories(loader.getParentFile().toPath());
        Files.write(loader.toPath(), "elf".getBytes(StandardCharsets.UTF_8));
        Archive.setMode(loader, 0755);

        File target = temporaryFolder.newFolder("termux");
        Archive.copyTree(source, target);

        Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(
                new File(target, "libexec/proot/loader").toPath());
        assertTrue(permissions.contains(PosixFilePermission.OWNER_EXECUTE));
    }

    @Test
    public void copyTreeKeepsSymbolicLinks() throws Exception {
        File source = temporaryFolder.newFolder("src");
        File real = new File(source, "libtalloc.so.2.5.0");
        Files.write(real.toPath(), "binary".getBytes(StandardCharsets.UTF_8));
        Files.createSymbolicLink(new File(source, "libtalloc.so.2").toPath(),
                Path.of("libtalloc.so.2.5.0"));

        File target = temporaryFolder.newFolder("dst");
        Archive.copyTree(source, target);

        Path link = new File(target, "libtalloc.so.2").toPath();
        assertTrue(Files.isSymbolicLink(link));
        assertEquals("libtalloc.so.2.5.0", Files.readSymbolicLink(link).toString());
    }


    @Test
    public void extractsAnImportedRootfsWhicheverCompressionItUses() throws Exception {
        for (String kind : new String[]{"xz", "gz", "tar"}) {
            File tarball = writeImage(kind, "debian-bookworm-aarch64/bin/bash", "debian-bookworm-aarch64/etc/hostname");
            File destination = temporaryFolder.newFolder("import-" + kind);

            Archive.extractRootfsTarball(tarball, destination, "debian-bookworm-aarch64");

            assertTrue(kind, new File(destination, "bin/bash").isFile());
            assertTrue(kind, new File(destination, "etc/hostname").isFile());
        }
    }

    @Test
    public void keepsAnImageWithoutTopLevelDirectoryFlat() throws Exception {
        File tarball = writeImage("xz", "bin/bash", "etc/hostname");
        File destination = temporaryFolder.newFolder("flat");

        Archive.extractRootfsTarball(tarball, destination, "debian-bookworm-aarch64");

        assertTrue(new File(destination, "bin/bash").isFile());
        assertFalse(Archive.hoistSingleDirectory(destination));
    }

    @Test
    public void hoistsASingleTopLevelDirectory() throws Exception {
        File root = temporaryFolder.newFolder("hoist");
        File inner = new File(root, "my-rootfs");
        Files.createDirectories(new File(inner, "etc").toPath());
        Files.createDirectories(new File(inner, "bin").toPath());
        Files.write(new File(inner, "bin/bash").toPath(), "#!/bin/sh".getBytes(StandardCharsets.UTF_8));

        assertTrue(Archive.hoistSingleDirectory(root));
        assertTrue(new File(root, "bin/bash").isFile());
        assertTrue(new File(root, "etc").isDirectory());
        assertFalse(new File(root, "my-rootfs").exists());
    }

    @Test
    public void doesNotHoistSomethingThatIsNotARootfs() throws Exception {
        File root = temporaryFolder.newFolder("not-a-rootfs");
        File inner = new File(root, "photos");
        Files.createDirectories(inner.toPath());
        Files.write(new File(inner, "a.jpg").toPath(), new byte[]{1, 2, 3});

        assertFalse(Archive.hoistSingleDirectory(root));
        assertTrue(new File(root, "photos/a.jpg").isFile());
    }

    private File writeImage(String kind, String... entries) throws IOException {
        File tarball = File.createTempFile("image", ".tar." + kind, temporaryFolder.getRoot());
        try (OutputStream file = new FileOutputStream(tarball);
             OutputStream encoded = switch (kind) {
                 case "xz" -> new XZOutputStream(file, new LZMA2Options());
                 case "gz" -> new GZIPOutputStream(file);
                 default -> file;
             };
             TarArchiveOutputStream tar = new TarArchiveOutputStream(encoded)) {
            for (String entry : entries) {
                int slash = entry.lastIndexOf('/');
                if (slash > 0) {
                    TarArchiveEntry dir = new TarArchiveEntry(entry.substring(0, slash + 1));
                    dir.setMode(0755);
                    tar.putArchiveEntry(dir);
                    tar.closeArchiveEntry();
                }
                addFile(tar, entry, "hello", 0644);
            }
        }
        return tarball;
    }

    private File writeTarXz(String... entries) throws IOException {
        File tarball = File.createTempFile("archive", ".tar.xz", temporaryFolder.getRoot());
        try (OutputStream file = new FileOutputStream(tarball);
             XZOutputStream xz = new XZOutputStream(file, new LZMA2Options());
             TarArchiveOutputStream tar = new TarArchiveOutputStream(xz)) {
            for (String entry : entries) {
                if (entry.endsWith("/")) {
                    TarArchiveEntry dir = new TarArchiveEntry(entry);
                    dir.setMode(0755);
                    tar.putArchiveEntry(dir);
                    tar.closeArchiveEntry();
                } else {
                    addFile(tar, entry, "hello", entry.contains("tool") ? 0755 : 0644);
                }
            }
        }
        return tarball;
    }

    private static void addFile(TarArchiveOutputStream tar, String name, String content, int mode)
            throws IOException {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        TarArchiveEntry entry = new TarArchiveEntry(name);
        entry.setMode(mode);
        entry.setSize(bytes.length);
        tar.putArchiveEntry(entry);
        tar.write(bytes);
        tar.closeArchiveEntry();
    }
}
