package dev.glten;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Matches files picked from device storage against the pinned artifacts.
 *
 * <p>Matching is done on the SHA-256 of the bytes rather than on the file name,
 * because a file saved by a browser or a file manager rarely keeps the name the
 * bootstrap would give it. The digest is computed while the file is copied out
 * of the storage provider, so the bytes that get matched are exactly the bytes
 * that later get installed.
 */
final class BootstrapImport {

    /** A file copied out of device storage, with the digest computed while copying. */
    static final class Staged {
        final String name;
        final String sha256;
        final File file;

        Staged(String name, String sha256, File file) {
            this.name = name;
            this.sha256 = sha256;
            this.file = file;
        }
    }

    static final class Result {
        /** Pinned artifacts found in the selection, with the file that provides them. */
        final Map<Artifacts.Artifact, Staged> matched = new LinkedHashMap<>();
        /** Pinned artifacts the selection does not contain. */
        final List<Artifacts.Artifact> missing = new ArrayList<>();
        /** Files that are not one of the pinned artifacts. */
        final List<Staged> unmatched = new ArrayList<>();

        boolean isComplete() {
            return missing.isEmpty();
        }
    }

    private BootstrapImport() {
    }

    static Result classify(List<Staged> staged, List<Artifacts.Artifact> expected) {
        Result result = new Result();
        List<Staged> leftovers = new ArrayList<>(staged);
        for (Artifacts.Artifact artifact : expected) {
            Staged match = null;
            for (Staged candidate : leftovers) {
                if (artifact.sha256.equalsIgnoreCase(candidate.sha256)) {
                    match = candidate;
                    break;
                }
            }
            if (match == null) {
                result.missing.add(artifact);
            } else {
                result.matched.put(artifact, match);
                leftovers.remove(match);
            }
        }
        result.unmatched.addAll(leftovers);
        return result;
    }

    /** Moves the matched files into the download directory under their canonical names. */
    static void commit(Result result, File downloadDir) throws IOException {
        if (!downloadDir.isDirectory() && !downloadDir.mkdirs() && !downloadDir.isDirectory()) {
            throw new IOException("cannot create " + downloadDir);
        }
        for (Map.Entry<Artifacts.Artifact, Staged> entry : result.matched.entrySet()) {
            Files.move(entry.getValue().file.toPath(),
                    new File(downloadDir, entry.getKey().fileName).toPath(),
                    StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
