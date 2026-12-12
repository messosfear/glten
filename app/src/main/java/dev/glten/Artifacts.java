package dev.glten;

/**
 * Everything the bootstrap downloads, pinned by version and SHA-256.
 *
 * <p>All artifacts are arm64-v8a. PRoot and its shared libraries come from the
 * Termux package repository because those builds are the ones known to run on
 * Android's bionic libc without root; the userland comes from proot-distro's
 * Debian bookworm image, which ships no device nodes and is already prepared
 * for PRoot.
 */
final class Artifacts {

    private static final String TERMUX_REPO = "https://packages.termux.dev/apt/termux-main/pool/main";
    private static final String PROOT_DISTRO = "https://github.com/termux/proot-distro/releases/download";

    static final Artifact PROOT = new Artifact(
            "proot.deb",
            TERMUX_REPO + "/p/proot/proot_5.1.107.105_aarch64.deb",
            "da329490a50b9708d3be17357013cb3cd1c20b84c1849b51d437cb19ea2b1439",
            116476);

    static final Artifact TALLOC = new Artifact(
            "libtalloc.deb",
            TERMUX_REPO + "/libt/libtalloc/libtalloc_2.5.0_aarch64.deb",
            "556591f43bb773ad8777e1a29522640866a55f95dab71914418b94a8c58ad5a7",
            34036);

    static final Artifact ANDROID_SHMEM = new Artifact(
            "libandroid-shmem.deb",
            TERMUX_REPO + "/liba/libandroid-shmem/libandroid-shmem_0.7_aarch64.deb",
            "0da3a24d558b93c92bcf8d611e0826a99ff96e396b148e6cdf33b47c47c57ff6",
            7216);

    /** Debian 12 (bookworm) arm64, ~43 MB compressed, ~250 MB on disk. */
    static final Artifact ROOTFS = new Artifact(
            "debian-bookworm-arm64.tar.xz",
            PROOT_DISTRO + "/v4.17.3/debian-bookworm-aarch64-pd-v4.17.3.tar.xz",
            "3a841a794ae5999b33e33b329582ed0379d4f54ca62c6ce5a8eb9cff5ef8900b",
            42912980);

    static final Artifact[] PROOT_DEBS = {PROOT, TALLOC, ANDROID_SHMEM};

    /** Everything a complete offline import has to contain. */
    static final Artifact[] ALL = {PROOT, TALLOC, ANDROID_SHMEM, ROOTFS};

    /** Root directory inside the rootfs tarball. */
    static final String ROOTFS_PREFIX = "debian-bookworm-aarch64";

    private Artifacts() {
    }

    static final class Artifact {
        final String fileName;
        final String url;
        final String sha256;
        final long expectedBytes;

        Artifact(String fileName, String url, String sha256, long expectedBytes) {
            this.fileName = fileName;
            this.url = url;
            this.sha256 = sha256;
            this.expectedBytes = expectedBytes;
        }
    }
}
