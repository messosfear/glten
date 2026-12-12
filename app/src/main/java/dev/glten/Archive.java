package dev.glten;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.tukaani.xz.XZInputStream;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.zip.GZIPInputStream;

/**
 * Extraction for the two container formats the bootstrap needs: Debian
 * packages (ar archives holding a data.tar.xz member) and plain tar.xz
 * tarballs.
 *
 * <p>Symbolic links, hard links and permission bits are preserved, because a
 * Linux userland does not work without them. Device nodes are skipped: PRoot
 * binds the real /dev over them anyway.
 */
final class Archive {

    private static final String AR_MAGIC = "!<arch>\n";
    private static final int AR_HEADER_SIZE = 60;
    private static final int COPY_BUFFER = 64 * 1024;

    private Archive() {
    }

    /** Extracts the {@code data.tar.xz} member of a .deb into {@code destination}. */
    static void extractDeb(File deb, File destination) throws IOException {
        byte[] data = readArMember(deb, "data.tar");
        if (data == null) {
            throw new IOException("no data.tar member in " + deb.getName());
        }
        try (XZInputStream xz = new XZInputStream(new ByteArrayInputStream(data))) {
            extractTar(xz, destination, null);
        }
    }

    /** Extracts a .tar.xz, dropping the first path component when {@code stripTopLevel} is set. */
    static void extractTarXz(File tarball, File destination, String stripTopLevel) throws IOException {
        try (InputStream raw = new BufferedInputStream(new FileInputStream(tarball), COPY_BUFFER);
             XZInputStream xz = new XZInputStream(raw)) {
            extractTar(xz, destination, stripTopLevel);
        }
    }

    /**
     * Extracts a rootfs image whose compression is detected from the magic
     * bytes, so an image someone built themselves works whatever it is named.
     */
    static void extractRootfsTarball(File tarball, File destination, String stripTopLevel)
            throws IOException {
        byte[] magic = new byte[6];
        int read;
        try (InputStream in = new FileInputStream(tarball)) {
            read = readFully(in, magic);
        }
        try (InputStream raw = new BufferedInputStream(new FileInputStream(tarball), COPY_BUFFER)) {
            InputStream decoded;
            if (read >= 6 && (magic[0] & 0xff) == 0xfd && (magic[1] & 0xff) == 0x37
                    && (magic[2] & 0xff) == 0x7a && (magic[3] & 0xff) == 0x58
                    && (magic[4] & 0xff) == 0x5a) {
                decoded = new XZInputStream(raw);
            } else if (read >= 2 && (magic[0] & 0xff) == 0x1f && (magic[1] & 0xff) == 0x8b) {
                decoded = new GZIPInputStream(raw);
            } else {
                decoded = raw;
            }
            try (InputStream tarStream = decoded) {
                extractTar(tarStream, destination, stripTopLevel);
            }
        }
    }

    /**
     * Moves the contents of a single top-level directory up one level. Images
     * built with {@code tar -C rootfs -cJf image.tar.xz .} are already flat,
     * but one built as {@code tar -cJf image.tar.xz rootfs} lands as
     * {@code rootfs/rootfs/...}; this puts it where the launcher expects it.
     *
     * @return true when something was moved
     */
    static boolean hoistSingleDirectory(File root) throws IOException {
        File[] children = root.listFiles();
        if (children == null) {
            return false;
        }
        File only = null;
        for (File child : children) {
            if (child.getName().startsWith(".")) {
                continue;
            }
            if (!Files.isDirectory(child.toPath()) || Files.isSymbolicLink(child.toPath())) {
                return false;
            }
            if (only != null) {
                return false;
            }
            only = child;
        }
        if (only == null
                || !new File(only, "etc").isDirectory()
                || !new File(only, "bin").exists()) {
            return false;
        }

        File scratch = new File(root, ".hoist");
        deleteRecursively(scratch);
        Files.move(only.toPath(), scratch.toPath());
        File[] moved = scratch.listFiles();
        if (moved != null) {
            for (File file : moved) {
                Files.move(file.toPath(), new File(root, file.getName()).toPath());
            }
        }
        deleteRecursively(scratch);
        return true;
    }

    static void extractTar(InputStream tarStream, File destination, String stripTopLevel) throws IOException {
        File root = destination.getCanonicalFile();
        if (!root.isDirectory() && !root.mkdirs() && !root.isDirectory()) {
            throw new IOException("cannot create " + root);
        }
        String rootPath = root.getPath();

        // Directory modes are applied last so that read-only directories do not
        // block their own children from being written.
        List<File> directories = new ArrayList<>();
        List<Integer> directoryModes = new ArrayList<>();

        try (TarArchiveInputStream tar = new TarArchiveInputStream(tarStream)) {
            TarArchiveEntry entry;
            while ((entry = tar.getNextEntry()) != null) {
                String name = normalize(entry.getName(), stripTopLevel);
                if (name == null) {
                    continue;
                }
                File target = new File(root, name);
                if (!isInside(rootPath, target)) {
                    throw new IOException("archive entry escapes destination: " + entry.getName());
                }

                if (entry.isDirectory()) {
                    if (!target.isDirectory() && !target.mkdirs() && !target.isDirectory()) {
                        throw new IOException("cannot create directory " + target);
                    }
                    directories.add(target);
                    directoryModes.add(entry.getMode());
                } else if (entry.isSymbolicLink()) {
                    createParent(target);
                    Files.deleteIfExists(target.toPath());
                    Files.createSymbolicLink(target.toPath(), Paths.get(entry.getLinkName().trim()));
                } else if (entry.isLink()) {
                    String linkName = normalize(entry.getLinkName().trim(), stripTopLevel);
                    if (linkName == null) {
                        continue;
                    }
                    File linkTarget = new File(root, linkName);
                    createParent(target);
                    Files.deleteIfExists(target.toPath());
                    try {
                        Files.createLink(target.toPath(), linkTarget.toPath());
                    } catch (IOException | UnsupportedOperationException e) {
                        Files.copy(linkTarget.toPath(), target.toPath());
                    }
                } else if (entry.isFile()
                        && !entry.isCharacterDevice()
                        && !entry.isBlockDevice()
                        && !entry.isFIFO()) {
                    createParent(target);
                    try (OutputStream out = new FileOutputStream(target)) {
                        copy(tar, out);
                    }
                    setMode(target, entry.getMode());
                }
                // Device nodes and FIFOs are intentionally skipped: isFile() is
                // true for them, and PRoot binds the host /dev over them anyway.
            }
        }

        for (int i = directories.size() - 1; i >= 0; i--) {
            setMode(directories.get(i), directoryModes.get(i));
        }
    }

    /**
     * Copies a directory tree, preserving symbolic links. Used to lay the
     * Termux packages out under our own lib/bin directories.
     */
    static void copyTree(File from, File to) throws IOException {
        Path source = from.toPath();
        Path target = to.toPath();
        if (!Files.exists(source)) {
            return;
        }
        if (Files.isSymbolicLink(source)) {
            Files.deleteIfExists(target);
            Files.createSymbolicLink(target, Files.readSymbolicLink(source));
            return;
        }
        if (Files.isDirectory(source)) {
            Files.createDirectories(target);
            File[] children = from.listFiles();
            if (children != null) {
                for (File child : children) {
                    copyTree(child, new File(to, child.getName()));
                }
            }
            return;
        }
        Files.createDirectories(target.getParent());
        Set<PosixFilePermission> permissions = null;
        try {
            permissions = Files.getPosixFilePermissions(source);
        } catch (IOException | UnsupportedOperationException ignored) {
            // Non-POSIX storage; the explicit chmods after the copy still apply.
        }
        Files.copy(source, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        if (permissions != null) {
            try {
                Files.setPosixFilePermissions(target, permissions);
            } catch (IOException | UnsupportedOperationException ignored) {
                // Keep whatever the copy produced.
            }
        }
    }

    static void deleteRecursively(File file) {
        if (file == null || !file.exists()) {
            return;
        }
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteRecursively(child);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }

    static void setMode(File file, int mode) {
        Set<PosixFilePermission> permissions = toPermissions(mode);
        try {
            Files.setPosixFilePermissions(file.toPath(), permissions);
        } catch (IOException | UnsupportedOperationException ignored) {
            // Non-POSIX storage: fall back to the executable bit only.
            //noinspection ResultOfMethodCallIgnored
            file.setExecutable((mode & 0111) != 0, false);
        }
    }

    private static byte[] readArMember(File archive, String memberPrefix) throws IOException {
        try (InputStream in = new BufferedInputStream(new FileInputStream(archive), COPY_BUFFER)) {
            byte[] magic = new byte[AR_MAGIC.length()];
            if (readFully(in, magic) != magic.length
                    || !AR_MAGIC.equals(new String(magic, StandardCharsets.US_ASCII))) {
                throw new IOException(archive.getName() + " is not an ar archive");
            }
            while (true) {
                byte[] header = new byte[AR_HEADER_SIZE];
                int read = readFully(in, header);
                if (read == 0) {
                    return null;
                }
                if (read < AR_HEADER_SIZE) {
                    throw new IOException("truncated ar header in " + archive.getName());
                }
                String name = new String(header, 0, 16, StandardCharsets.US_ASCII).trim();
                if (name.endsWith("/")) {
                    name = name.substring(0, name.length() - 1);
                }
                long size = Long.parseLong(new String(header, 48, 10, StandardCharsets.US_ASCII).trim());

                if (name.startsWith(memberPrefix)) {
                    if (size > Integer.MAX_VALUE) {
                        throw new IOException("ar member too large: " + name);
                    }
                    byte[] data = new byte[(int) size];
                    if (readFully(in, data) != data.length) {
                        throw new IOException("truncated ar member " + name);
                    }
                    return data;
                }
                skipFully(in, size + (size % 2));
            }
        }
    }

    private static int readFully(InputStream in, byte[] buffer) throws IOException {
        int total = 0;
        while (total < buffer.length) {
            int read = in.read(buffer, total, buffer.length - total);
            if (read < 0) {
                break;
            }
            total += read;
        }
        return total;
    }

    private static void skipFully(InputStream in, long count) throws IOException {
        long remaining = count;
        while (remaining > 0) {
            long skipped = in.skip(remaining);
            if (skipped <= 0) {
                if (in.read() < 0) {
                    throw new IOException("unexpected end of archive");
                }
                remaining--;
            } else {
                remaining -= skipped;
            }
        }
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[COPY_BUFFER];
        int read;
        while ((read = in.read(buffer)) > 0) {
            out.write(buffer, 0, read);
        }
    }

    private static void createParent(File file) throws IOException {
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IOException("cannot create " + parent);
        }
    }

    private static boolean isInside(String rootPath, File candidate) throws IOException {
        String path = candidate.getCanonicalPath();
        return path.equals(rootPath) || path.startsWith(rootPath + File.separator);
    }

    private static String normalize(String rawName, String stripTopLevel) {
        String name = rawName.replace('\\', '/');
        while (name.startsWith("./")) {
            name = name.substring(2);
        }
        while (name.startsWith("/")) {
            name = name.substring(1);
        }
        if (stripTopLevel != null) {
            if (name.equals(stripTopLevel)) {
                return null;
            }
            if (name.startsWith(stripTopLevel + "/")) {
                name = name.substring(stripTopLevel.length() + 1);
            }
        }
        return name.isEmpty() ? null : name;
    }

    private static Set<PosixFilePermission> toPermissions(int mode) {
        Set<PosixFilePermission> permissions = EnumSet.noneOf(PosixFilePermission.class);
        if ((mode & 0400) != 0) permissions.add(PosixFilePermission.OWNER_READ);
        if ((mode & 0200) != 0) permissions.add(PosixFilePermission.OWNER_WRITE);
        if ((mode & 0100) != 0) permissions.add(PosixFilePermission.OWNER_EXECUTE);
        if ((mode & 0040) != 0) permissions.add(PosixFilePermission.GROUP_READ);
        if ((mode & 0020) != 0) permissions.add(PosixFilePermission.GROUP_WRITE);
        if ((mode & 0010) != 0) permissions.add(PosixFilePermission.GROUP_EXECUTE);
        if ((mode & 0004) != 0) permissions.add(PosixFilePermission.OTHERS_READ);
        if ((mode & 0002) != 0) permissions.add(PosixFilePermission.OTHERS_WRITE);
        if ((mode & 0001) != 0) permissions.add(PosixFilePermission.OTHERS_EXECUTE);
        return permissions;
    }
}
