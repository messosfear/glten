package dev.glten;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;

public class BootstrapImportTest {

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void matchesOnContentNotOnFileName() throws Exception {
        Artifacts.Artifact rootfs = artifact("debian-bookworm-arm64.tar.xz", "rootfs bytes");
        Artifacts.Artifact proot = artifact("proot.deb", "proot bytes");

        BootstrapImport.Result result = BootstrapImport.classify(Arrays.asList(
                staged("download (3).deb", "proot bytes"),
                staged("debian.tar.xz", "rootfs bytes")
        ), Arrays.asList(rootfs, proot));

        assertTrue(result.isComplete());
        assertEquals("download (3).deb", result.matched.get(proot).name);
        assertEquals("debian.tar.xz", result.matched.get(rootfs).name);
        assertTrue(result.unmatched.isEmpty());
    }

    @Test
    public void reportsArtifactsThatAreNotInTheSelection() throws Exception {
        Artifacts.Artifact present = artifact("proot.deb", "proot bytes");
        Artifacts.Artifact absent = artifact("libtalloc.deb", "talloc bytes");

        BootstrapImport.Result result = BootstrapImport.classify(
                List.of(staged("proot.deb", "proot bytes")), Arrays.asList(present, absent));

        assertFalse(result.isComplete());
        assertEquals(1, result.matched.size());
        assertEquals(List.of(absent), result.missing);
    }

    @Test
    public void reportsFilesThatMatchNothing() throws Exception {
        Artifacts.Artifact proot = artifact("proot.deb", "proot bytes");

        BootstrapImport.Result result = BootstrapImport.classify(Arrays.asList(
                staged("proot.deb", "proot bytes"),
                staged("holiday.tar.xz", "not a rootfs")
        ), List.of(proot));

        assertEquals(1, result.unmatched.size());
        assertEquals("holiday.tar.xz", result.unmatched.get(0).name);
    }

    @Test
    public void ignoresAFileWhoseBytesChanged() throws Exception {
        Artifacts.Artifact proot = artifact("proot.deb", "proot bytes");
        BootstrapImport.Staged tampered = staged("proot.deb", "proot bytez");

        BootstrapImport.Result result = BootstrapImport.classify(List.of(tampered), List.of(proot));

        assertTrue(result.matched.isEmpty());
        assertEquals(List.of(proot), result.missing);
        assertEquals(List.of(tampered), result.unmatched);
    }

    @Test
    public void commitRenamesToTheNamesTheInstallerExpects() throws Exception {
        Artifacts.Artifact rootfs = artifact("debian-bookworm-arm64.tar.xz", "rootfs bytes");
        BootstrapImport.Staged picked = staged("random-name.tar.xz", "rootfs bytes");
        BootstrapImport.Result result = BootstrapImport.classify(List.of(picked), List.of(rootfs));

        File downloadDir = temporaryFolder.newFolder("download");
        BootstrapImport.commit(result, downloadDir);

        File installed = new File(downloadDir, "debian-bookworm-arm64.tar.xz");
        assertTrue(installed.isFile());
        assertEquals("rootfs bytes",
                new String(Files.readAllBytes(installed.toPath()), StandardCharsets.UTF_8));
        assertFalse(picked.file.exists());
    }

    @Test
    public void keepsTheFirstFileWhenTwoHaveTheSameDigest() throws Exception {
        Artifacts.Artifact proot = artifact("proot.deb", "proot bytes");
        BootstrapImport.Staged first = staged("a.deb", "proot bytes");
        BootstrapImport.Staged second = staged("b.deb", "proot bytes");

        BootstrapImport.Result result =
                BootstrapImport.classify(Arrays.asList(first, second), List.of(proot));

        assertSame(first, result.matched.get(proot));
        assertEquals(List.of(second), result.unmatched);
    }

    private Artifacts.Artifact artifact(String fileName, String content) {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        return new Artifacts.Artifact(fileName, "https://example.invalid/" + fileName,
                Hashing.sha256(bytes), bytes.length);
    }

    private BootstrapImport.Staged staged(String name, String content) throws Exception {
        File file = new File(temporaryFolder.newFolder(), name);
        Files.write(file.toPath(), content.getBytes(StandardCharsets.UTF_8));
        return new BootstrapImport.Staged(name, Hashing.sha256(file), file);
    }
}
