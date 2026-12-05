package com.termux.app.debian;

import android.system.ErrnoException;
import android.system.Os;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.logger.Logger;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Minimal streaming tar reader used to unpack the Debian rootfs layer and the data tars of .deb
 * packages.
 *
 * Supports the ustar format plus the GNU long name/link extensions and POSIX pax path overrides,
 * which is what the Docker registry layers and Debian packages use. Device nodes and fifos are
 * skipped since proot bind mounts real /dev entries into the guest anyway.
 */
public final class TarExtractor {

    private static final String LOG_TAG = "TarExtractor";

    private static final int BLOCK_SIZE = 512;

    // Tar entry type flags.
    private static final byte TYPE_REGULAR = '0';
    private static final byte TYPE_HARDLINK = '1';
    private static final byte TYPE_SYMLINK = '2';
    private static final byte TYPE_DIRECTORY = '5';
    private static final byte TYPE_GNU_LONG_NAME = 'L';
    private static final byte TYPE_GNU_LONG_LINK = 'K';
    private static final byte TYPE_PAX_EXTENDED = 'x';

    /** Destination root: paths are normalized and verified to stay inside it. */
    @NonNull
    private final File destinationRoot;

    public TarExtractor(@NonNull File destinationRoot) {
        this.destinationRoot = destinationRoot;
    }

    /**
     * Extract all entries of the tar stream rooted at {@code destinationRoot}.
     *
     * @param tarStream already decompressed tar byte stream
     */
    public void extract(@NonNull InputStream tarStream) throws IOException {
        byte[] header = new byte[BLOCK_SIZE];
        String pendingLongName = null;
        String pendingLongLink = null;

        while (true) {
            if (!readFully(tarStream, header)) {
                // End of archive (or a block of zeros followed by eof).
                return;
            }
            if (isZeroBlock(header))
                continue;

            String name = parseString(header, 0, 100);
            int mode = (int) parseOctal(header, 100, 8);
            long size = parseOctal(header, 124, 12);
            byte typeFlag = header[156];
            String linkName = parseString(header, 157, 100);
            String ustarPrefix = parseUstarPrefix(header);

            if (typeFlag == TYPE_GNU_LONG_NAME || typeFlag == TYPE_GNU_LONG_LINK) {
                byte[] data = new byte[(int) size];
                if (!readFully(tarStream, data))
                    throw new IOException("Unexpected end of tar stream in GNU long name entry");
                String longName = parseLongName(data);
                if (typeFlag == TYPE_GNU_LONG_NAME)
                    pendingLongName = longName;
                else
                    pendingLongLink = longName;
                continue;
            }

            if (typeFlag == TYPE_PAX_EXTENDED) {
                String paxPath = parsePaxPath(tarStream, size);
                if (paxPath != null)
                    pendingLongName = paxPath;
                continue;
            }

            if (ustarPrefix != null && !ustarPrefix.isEmpty() && (pendingLongName == null || pendingLongName.isEmpty()))
                name = ustarPrefix + "/" + name;

            if (pendingLongName != null && !pendingLongName.isEmpty()) {
                name = pendingLongName;
                pendingLongName = null;
            }
            if (pendingLongLink != null && !pendingLongLink.isEmpty()) {
                linkName = pendingLongLink;
                pendingLongLink = null;
            }

            // Docker layers use ".wh." whiteout entries that must not be extracted.
            String baseName = new File(name).getName();
            if (baseName.startsWith(".wh.")) {
                skipEntry(tarStream, size);
                continue;
            }

            File target = safeTarget(name);

            switch (typeFlag) {
                case TYPE_REGULAR:
                case 0:
                    extractRegularFile(target, tarStream, size, mode);
                    break;
                case TYPE_DIRECTORY:
                    mkdirsWithParents(target);
                    setPermissions(target, mode);
                    skipEntry(tarStream, size);
                    break;
                case TYPE_SYMLINK:
                    mkdirsWithParents(target.getParentFile());
                    target.delete();
                    try {
                        Os.symlink(linkName, target.getAbsolutePath());
                    } catch (ErrnoException e) {
                        // A broken/duplicated symlink from the layer is not fatal.
                        Logger.logWarn(LOG_TAG, "Failed to create symlink " + name + " -> " + linkName + ": " + e.getMessage());
                    }
                    skipEntry(tarStream, size);
                    break;
                case TYPE_HARDLINK:
                    mkdirsWithParents(target.getParentFile());
                    target.delete();
                    File linkTarget = safeTarget(linkName);
                    try {
                        Os.link(linkTarget.getAbsolutePath(), target.getAbsolutePath());
                    } catch (ErrnoException e) {
                        Logger.logWarn(LOG_TAG, "Failed to create hardlink " + name + " -> " + linkName + ": " + e.getMessage());
                    }
                    skipEntry(tarStream, size);
                    break;
                default:
                    // Character/block devices, fifos, pax global headers, ... are skipped.
                    skipEntry(tarStream, size);
                    break;
            }
        }
    }

    private void extractRegularFile(@NonNull File target, @NonNull InputStream tarStream,
                                    long size, int mode) throws IOException {
        mkdirsWithParents(target.getParentFile());
        target.delete();
        try (OutputStream output = new FileOutputStream(target)) {
            byte[] buffer = new byte[65536];
            long remaining = size;
            while (remaining > 0) {
                int toRead = (int) Math.min(buffer.length, remaining);
                int read = tarStream.read(buffer, 0, toRead);
                if (read == -1)
                    throw new IOException("Unexpected end of tar stream while reading " + target);
                output.write(buffer, 0, read);
                remaining -= read;
            }
        }
        skipPadding(tarStream, size);
        setPermissions(target, mode);
    }

    private void skipEntry(@NonNull InputStream tarStream, long size) throws IOException {
        long remaining = size;
        byte[] buffer = new byte[65536];
        while (remaining > 0) {
            int toRead = (int) Math.min(buffer.length, remaining);
            int read = tarStream.read(buffer, 0, toRead);
            if (read == -1)
                throw new IOException("Unexpected end of tar stream");
            remaining -= read;
        }
        skipPadding(tarStream, size);
    }

    private void skipPadding(@NonNull InputStream stream, long size) throws IOException {
        long padding = (BLOCK_SIZE - (size % BLOCK_SIZE)) % BLOCK_SIZE;
        if (padding > 0 && skipFully(stream, padding) != padding)
            throw new IOException("Unexpected end of tar stream in padding");
    }

    private static long skipFully(@NonNull InputStream stream, long count) throws IOException {
        long skipped = 0;
        byte[] buffer = new byte[4096];
        while (skipped < count) {
            int read = stream.read(buffer, 0, (int) Math.min(buffer.length, count - skipped));
            if (read == -1) break;
            skipped += read;
        }
        return skipped;
    }

    private boolean readFully(@NonNull InputStream stream, byte[] buffer) throws IOException {
        int offset = 0;
        while (offset < buffer.length) {
            int read = stream.read(buffer, offset, buffer.length - offset);
            if (read == -1) return offset == 0;
            offset += read;
        }
        return true;
    }

    private static boolean isZeroBlock(byte[] block) {
        for (byte b : block)
            if (b != 0) return false;
        return true;
    }

    @NonNull
    private static String parseString(byte[] header, int offset, int length) {
        int end = offset;
        while (end < offset + length && header[end] != 0)
            end++;
        return new String(header, offset, end - offset, java.nio.charset.StandardCharsets.UTF_8).trim();
    }

    private static String parseUstarPrefix(byte[] header) {
        if (header[257] == 'u' && header[258] == 's' && header[259] == 't' && header[260] == 'a'
            && (header[263] == '0' || header[263] == ' '))
            return parseString(header, 345, 155);
        return null;
    }

    private static long parseOctal(byte[] header, int offset, int length) {
        long value = 0;
        boolean started = false;
        for (int i = offset; i < offset + length; i++) {
            byte b = header[i];
            if (b == 0 || b == ' ') {
                if (started) break;
                continue;
            }
            started = true;
            value = value << 3 | (b - '0');
        }
        return value;
    }

    @NonNull
    private static String parseLongName(byte[] data) {
        int end = 0;
        while (end < data.length && data[end] != 0)
            end++;
        return new String(data, 0, end, java.nio.charset.StandardCharsets.UTF_8);
    }

    /** Parse a pax extended header payload and return an overridden "path" record if present. */
    @Nullable
    private static String parsePaxPath(@NonNull InputStream stream, long size) throws IOException {
        byte[] data = new byte[(int) size];
        if (!readFullyStatic(stream, data))
            throw new IOException("Unexpected end of tar stream in pax header");
        skipPaddingStatic(stream, size);

        int offset = 0;
        while (offset < data.length) {
            int space = offset;
            while (space < data.length && data[space] != ' ')
                space++;
            if (space >= data.length)
                break;
            int length;
            try {
                length = Integer.parseInt(new String(data, offset, space - offset, java.nio.charset.StandardCharsets.UTF_8));
            } catch (NumberFormatException e) {
                break;
            }
            if (length <= 0 || offset + length > data.length)
                break;
            String record = new String(data, space + 1, offset + length - (space + 1) - 1, java.nio.charset.StandardCharsets.UTF_8);
            if (record.startsWith("path="))
                return record.substring("path=".length());
            offset += length;
        }
        return null;
    }

    private static boolean readFullyStatic(@NonNull InputStream stream, byte[] buffer) throws IOException {
        int offset = 0;
        while (offset < buffer.length) {
            int read = stream.read(buffer, offset, buffer.length - offset);
            if (read == -1) return offset == 0;
            offset += read;
        }
        return true;
    }

    private static void skipPaddingStatic(@NonNull InputStream stream, long size) throws IOException {
        long padding = (BLOCK_SIZE - (size % BLOCK_SIZE)) % BLOCK_SIZE;
        long skipped = 0;
        byte[] buffer = new byte[4096];
        while (skipped < padding) {
            int read = stream.read(buffer, 0, (int) Math.min(buffer.length, padding - skipped));
            if (read == -1) break;
            skipped += read;
        }
    }

    /** Resolve an entry name below the destination root, rejecting traversal attempts. */
    @NonNull
    private File safeTarget(@NonNull String name) throws IOException {
        String cleaned = name;
        if (cleaned.startsWith("./"))
            cleaned = cleaned.substring(2);
        while (cleaned.startsWith("/"))
            cleaned = cleaned.substring(1);
        File target = new File(destinationRoot, cleaned);
        String canonical;
        try {
            canonical = target.getCanonicalPath();
        } catch (IOException e) {
            canonical = target.getAbsolutePath();
        }
        if (!canonical.startsWith(destinationRoot.getCanonicalPath() + File.separator) && !canonical.equals(destinationRoot.getCanonicalPath()))
            throw new IOException("Refusing to extract tar entry outside destination root: " + name);
        return target;
    }

    private void mkdirsWithParents(@Nullable File directory) throws IOException {
        if (directory == null) return;
        if (directory.exists()) {
            if (directory.isDirectory()) return;
            throw new IOException("Path exists but is not a directory: " + directory.getAbsolutePath());
        }
        if (!directory.mkdirs())
            throw new IOException("Failed to create directory " + directory.getAbsolutePath());
    }

    private void setPermissions(@NonNull File file, int mode) {
        // The app runs as a single uid, so only the owner bits can meaningfully be enforced;
        // still, honor the archive mode for owner/group/others as far as chmod allows.
        int perms = mode & 0777;
        if (perms == 0)
            perms = file.isDirectory() ? 0755 : 0644;
        try {
            Os.chmod(file.getAbsolutePath(), perms);
        } catch (ErrnoException e) {
            Logger.logWarn(LOG_TAG, "chmod failed for " + file.getAbsolutePath() + ": " + e.getMessage());
        }
    }
}
