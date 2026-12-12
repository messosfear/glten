package dev.glten;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Copies bootstrap files out of the Storage Access Framework (a multi-file
 * pick or a picked folder) into app storage, hashing them on the way so the
 * result can be matched against the pinned artifacts.
 */
final class StorageImporter {

    private static final String[] PACKAGE_SUFFIXES = {".deb"};
    private static final String[] IMAGE_SUFFIXES = {".tar.xz", ".txz", ".tar.gz", ".tgz", ".tar"};
    private static final int COPY_BUFFER = 64 * 1024;

    private final Context context;

    StorageImporter(Context context) {
        this.context = context.getApplicationContext();
    }

    /** True for names that could be a bootstrap package or a rootfs image. */
    static boolean looksLikeBootstrap(String name) {
        return endsWithAny(name, PACKAGE_SUFFIXES) || endsWithAny(name, IMAGE_SUFFIXES);
    }

    /** True for names that could be a rootfs image. */
    static boolean looksLikeImage(String name) {
        return endsWithAny(name, IMAGE_SUFFIXES);
    }

    private static boolean matchesPinnedSize(long size) {
        if (size <= 0) {
            return false;
        }
        for (Artifacts.Artifact artifact : Artifacts.ALL) {
            if (artifact.expectedBytes == size) {
                return true;
            }
        }
        return false;
    }

    private static boolean endsWithAny(String name, String[] suffixes) {
        if (name == null) {
            return false;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        for (String suffix : suffixes) {
            if (lower.endsWith(suffix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Documents inside a picked folder, filtered to files that can plausibly be
     * bootstrap files so that picking the whole Downloads folder is not an
     * accidental 2 GB copy.
     */
    List<Uri> documentsIn(Uri treeUri) throws IOException {
        ContentResolver resolver = context.getContentResolver();
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(
                treeUri, DocumentsContract.getTreeDocumentId(treeUri));
        String[] columns = {
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_SIZE,
        };
        List<Uri> documents = new ArrayList<>();
        try (Cursor cursor = resolver.query(children, columns, null, null, null)) {
            if (cursor == null) {
                throw new IOException("cannot list the selected folder");
            }
            while (cursor.moveToNext()) {
                String name = cursor.getString(1);
                long size = cursor.isNull(2) ? -1 : cursor.getLong(2);
                // A file renamed by a browser has no telling name, so a size
                // that matches one of the pinned artifacts also counts.
                if (looksLikeBootstrap(name) || matchesPinnedSize(size)) {
                    documents.add(DocumentsContract.buildDocumentUriUsingTree(treeUri, cursor.getString(0)));
                }
            }
        }
        return documents;
    }

    /** Copies every document into {@code stagingDir}, hashing while copying. */
    List<BootstrapImport.Staged> stage(List<Uri> uris, File stagingDir,
                                       Environment.Progress progress)
            throws IOException {
        Archive.deleteRecursively(stagingDir);
        if (!stagingDir.isDirectory() && !stagingDir.mkdirs() && !stagingDir.isDirectory()) {
            throw new IOException("cannot create " + stagingDir);
        }

        long total = 0;
        for (Uri uri : uris) {
            long size = sizeOf(uri);
            if (size > 0) {
                total += size;
            }
        }

        List<BootstrapImport.Staged> staged = new ArrayList<>();
        long done = 0;
        for (int i = 0; i < uris.size(); i++) {
            Uri uri = uris.get(i);
            String name = displayName(uri, i);
            File target = new File(stagingDir, i + "-" + safeName(name));
            MessageDigest digest = Hashing.newDigest();

            long nextReport = 0;
            try (InputStream in = open(uri);
                 OutputStream out = new FileOutputStream(target)) {
                byte[] buffer = new byte[COPY_BUFFER];
                int read;
                while ((read = in.read(buffer)) > 0) {
                    out.write(buffer, 0, read);
                    digest.update(buffer, 0, read);
                    done += read;
                    if (done >= nextReport) {
                        progress.onProgress("Importing " + name, done, total > 0 ? total : -1);
                        nextReport = done + 512 * 1024;
                    }
                }
            }
            staged.add(new BootstrapImport.Staged(name, Hashing.hex(digest.digest()), target));
        }
        progress.onProgress("Importing", done, total > 0 ? total : -1);
        return staged;
    }

    private InputStream open(Uri uri) throws IOException {
        InputStream in = context.getContentResolver().openInputStream(uri);
        if (in == null) {
            throw new IOException("cannot read " + uri);
        }
        return in;
    }

    private long sizeOf(Uri uri) {
        try (Cursor cursor = context.getContentResolver().query(
                uri, new String[]{OpenableColumns.SIZE}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) {
                return cursor.getLong(0);
            }
        } catch (RuntimeException ignored) {
            // Providers are free not to answer; progress then stays indeterminate.
        }
        return -1;
    }

    private String displayName(Uri uri, int index) {
        try (Cursor cursor = context.getContentResolver().query(
                uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) {
                String name = cursor.getString(0);
                if (name != null && !name.isEmpty()) {
                    return name;
                }
            }
        } catch (RuntimeException ignored) {
            // Fall through to the URI.
        }
        String fallback = uri.getLastPathSegment();
        return fallback == null || fallback.isEmpty() ? "file-" + index : fallback;
    }

    private static String safeName(String name) {
        StringBuilder safe = new StringBuilder(name.length());
        for (int i = 0; i < name.length() && safe.length() < 96; i++) {
            char c = name.charAt(i);
            safe.append(c == '/' || c == '\\' || c < 0x20 ? '_' : c);
        }
        return safe.length() == 0 ? "file" : safe.toString();
    }
}
