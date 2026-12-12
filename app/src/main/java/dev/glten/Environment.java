package dev.glten;

import android.content.Context;
import android.content.res.AssetManager;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/**
 * Owns the on-device layout and the one-time installation of everything the
 * Linux environment needs:
 *
 * <pre>
 * files/
 *   termux/bin/proot          PRoot binary (Termux build, bionic linked)
 *   termux/lib/*.so*          its shared libraries
 *   rootfs/                   Debian bookworm arm64 userland
 *   tmp/                      PROOT_TMP_DIR
 *   shm/                      bind-mounted as /dev/shm (needed by the JVM)
 *   download/                 verified artifacts, deleted after install
 *   .installed                marker with the layout version
 * </pre>
 */
final class Environment {

    private static final String TAG = "glten";
    private static final String LAYOUT_VERSION = "1";
    private static final String OVERLAY_ASSET = "rootfs-overlay";
    private static final int COPY_BUFFER = 64 * 1024;
    /** Rootfs image imported from device storage instead of the pinned download. */
    private static final String CUSTOM_ROOTFS = "custom-rootfs.tar.xz";
    private static final String RESOLV_CONF =
            "# Written by glten\nnameserver 1.1.1.1\nnameserver 8.8.8.8\n";

    interface Progress {
        /** @param total -1 when the size is unknown. */
        void onProgress(String stage, long done, long total);
    }

    private final Context context;

    Environment(Context context) {
        this.context = context.getApplicationContext();
    }

    File root() {
        return context.getFilesDir();
    }

    File rootfs() {
        return new File(root(), "rootfs");
    }

    File termux() {
        return new File(root(), "termux");
    }

    File proot() {
        return new File(termux(), "bin/proot");
    }

    File libDir() {
        return new File(termux(), "lib");
    }

    /**
     * PRoot never execs the guest program directly: it execs this helper, which
     * maps the binary and jumps into its interpreter. Android has no
     * /lib/ld-linux-aarch64.so.1, so the loader is the only way in.
     */
    File loader() {
        return new File(termux(), ProotLauncher.LOADER);
    }

    File tmpDir() {
        return new File(root(), "tmp");
    }

    File shmDir() {
        return new File(root(), "shm");
    }

    File downloadDir() {
        return new File(root(), "download");
    }

    File marker() {
        return new File(root(), ".installed");
    }

    File customRootfs() {
        return new File(downloadDir(), CUSTOM_ROOTFS);
    }

    boolean isInstalled() {
        return marker().isFile()
                && proot().isFile()
                && new File(rootfs(), "bin/bash").exists()
                && new File(rootfs(), ProotLauncher.ENTRYPOINT.substring(1)).exists();
    }

    /**
     * Makes sure everything Android needs at exec time is in place. Cheap, and
     * it repairs an environment installed before the loader was handled: the
     * file was copied then, but without its executable bit.
     */
    void ensureRuntime() throws IOException {
        if (!loader().isFile()) {
            throw new IOException("the PRoot loader is missing; reinstall the environment");
        }
        Archive.setMode(loader(), 0755);
        Archive.setMode(proot(), 0755);
    }

    void uninstall() {
        Archive.deleteRecursively(rootfs());
        Archive.deleteRecursively(termux());
        // The verified artifacts in download/ are kept: a reinstall then works
        // without network, which matters after an offline import.
        //noinspection ResultOfMethodCallIgnored
        marker().delete();
    }

    /** Drops the cached or imported artifacts. */
    void clearBootstrapCache() {
        Archive.deleteRecursively(downloadDir());
    }

    /** Moves an imported rootfs image into place, replacing any previous one. */
    void useCustomRootfs(File file) throws IOException {
        //noinspection ResultOfMethodCallIgnored
        downloadDir().mkdirs();
        Files.move(file.toPath(), customRootfs().toPath(), StandardCopyOption.REPLACE_EXISTING);
        Log.i(TAG, "imported rootfs " + customRootfs() + " sha256=" + Hashing.sha256(customRootfs()));
    }

    void install(Progress progress) throws IOException {
        //noinspection ResultOfMethodCallIgnored
        tmpDir().mkdirs();
        //noinspection ResultOfMethodCallIgnored
        shmDir().mkdirs();
        //noinspection ResultOfMethodCallIgnored
        downloadDir().mkdirs();

        progress.onProgress("Preparing PRoot", 0, -1);
        installProot(progress);

        progress.onProgress("Preparing Debian rootfs", 0, -1);
        installRootfs(progress);

        progress.onProgress("Configuring", 0, -1);
        writeResolvConf();
        copyOverlay();
        Archive.setMode(new File(rootfs(), ProotLauncher.ENTRYPOINT.substring(1)), 0755);

        try (OutputStream out = new FileOutputStream(marker())) {
            out.write(LAYOUT_VERSION.getBytes(StandardCharsets.UTF_8));
        }

        progress.onProgress("Ready", 1, 1);
    }

    private void installProot(Progress progress) throws IOException {
        File staging = new File(root(), "staging");
        Archive.deleteRecursively(staging);
        for (Artifacts.Artifact artifact : Artifacts.PROOT_DEBS) {
            Archive.extractDeb(fetch(artifact, progress), staging);
        }

        File usr = new File(staging, "data/data/com.termux/files/usr");
        if (!usr.isDirectory()) {
            throw new IOException("unexpected layout in PRoot packages");
        }
        Archive.deleteRecursively(termux());
        Archive.copyTree(usr, termux());
        Archive.deleteRecursively(staging);
        Archive.setMode(proot(), 0755);
        if (!loader().isFile()) {
            throw new IOException("the PRoot package does not contain its loader");
        }
        Archive.setMode(loader(), 0755);
        Log.i(TAG, "PRoot installed at " + proot() + " with loader " + loader());
    }

    private void installRootfs(Progress progress) throws IOException {
        File tarball = customRootfs();
        if (tarball.isFile()) {
            progress.onProgress("Extracting imported rootfs", 0, -1);
            Log.i(TAG, "using imported rootfs, sha256=" + Hashing.sha256(tarball));
        } else {
            tarball = fetch(Artifacts.ROOTFS, progress);
            progress.onProgress("Extracting Debian rootfs", 0, -1);
        }

        Archive.deleteRecursively(rootfs());
        Archive.extractRootfsTarball(tarball, rootfs(), Artifacts.ROOTFS_PREFIX);
        Archive.hoistSingleDirectory(rootfs());
        if (!new File(rootfs(), "bin/bash").exists()) {
            throw new IOException("rootfs image does not contain bin/bash");
        }
        Log.i(TAG, "rootfs installed at " + rootfs());
    }

    private void writeResolvConf() throws IOException {
        File resolv = new File(rootfs(), "etc/resolv.conf");
        File parent = resolv.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IOException("cannot create " + parent);
        }
        //noinspection ResultOfMethodCallIgnored
        resolv.delete();
        try (OutputStream out = new FileOutputStream(resolv)) {
            out.write(RESOLV_CONF.getBytes(StandardCharsets.UTF_8));
        }
    }

    private void copyOverlay() throws IOException {
        AssetManager assets = context.getAssets();
        copyAssetTree(assets, OVERLAY_ASSET, rootfs());
    }

    private static void copyAssetTree(AssetManager assets, String path, File destination)
            throws IOException {
        String[] children = assets.list(path);
        if (children == null || children.length == 0) {
            File parent = destination.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
                throw new IOException("cannot create " + parent);
            }
            try (InputStream in = assets.open(path);
                 OutputStream out = new FileOutputStream(destination)) {
                byte[] buffer = new byte[COPY_BUFFER];
                int read;
                while ((read = in.read(buffer)) > 0) {
                    out.write(buffer, 0, read);
                }
            }
            return;
        }
        if (!destination.isDirectory() && !destination.mkdirs() && !destination.isDirectory()) {
            throw new IOException("cannot create " + destination);
        }
        for (String child : children) {
            copyAssetTree(assets, path + "/" + child, new File(destination, child));
        }
    }

    /** Downloads an artifact unless a cached copy already matches the pinned hash. */
    private File fetch(Artifacts.Artifact artifact, Progress progress) throws IOException {
        File cached = new File(downloadDir(), artifact.fileName);
        if (cached.isFile() && artifact.sha256.equals(Hashing.sha256(cached))) {
            return cached;
        }

        File partial = new File(downloadDir(), artifact.fileName + ".part");
        //noinspection ResultOfMethodCallIgnored
        partial.delete();

        Log.i(TAG, "downloading " + artifact.url);
        HttpURLConnection connection = (HttpURLConnection) new URL(artifact.url).openConnection();
        try {
            connection.setConnectTimeout(30_000);
            connection.setReadTimeout(60_000);
            connection.setInstanceFollowRedirects(true);
            connection.setRequestProperty("User-Agent", "glten/1.0 (Android)");
            connection.setRequestProperty("Accept-Encoding", "identity");

            int status = connection.getResponseCode();
            if (status != HttpURLConnection.HTTP_OK) {
                throw new IOException("HTTP " + status + " while downloading " + artifact.fileName);
            }

            long total = connection.getContentLengthLong();
            if (total <= 0) {
                total = artifact.expectedBytes;
            }

            long done = 0;
            long nextReport = 0;
            try (InputStream in = connection.getInputStream();
                 OutputStream out = new FileOutputStream(partial)) {
                byte[] buffer = new byte[COPY_BUFFER];
                int read;
                while ((read = in.read(buffer)) > 0) {
                    out.write(buffer, 0, read);
                    done += read;
                    if (done >= nextReport) {
                        progress.onProgress("Downloading " + artifact.fileName, done, total);
                        nextReport = done + 512 * 1024;
                    }
                }
            }
            progress.onProgress("Downloading " + artifact.fileName, done, total);
        } finally {
            connection.disconnect();
        }

        String actual = Hashing.sha256(partial);
        if (!artifact.sha256.equals(actual)) {
            //noinspection ResultOfMethodCallIgnored
            partial.delete();
            throw new IOException("checksum mismatch for " + artifact.fileName
                    + " (expected " + artifact.sha256 + ", got " + actual + ")");
        }

        Files.move(partial.toPath(), cached.toPath(), StandardCopyOption.REPLACE_EXISTING);
        return cached;
    }
}
