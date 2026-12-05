package com.termux.app.debian;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.logger.Logger;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * Helpers for downloading and unpacking Debian/termux .deb packages without external tooling.
 *
 * A .deb file is an <a href="https://en.wikipedia.org/wiki/Ar_(archiver)">ar archive</a> whose
 * members are control.tar.*, data.tar.* and debian-binary. The data tar contains the package
 * files which are extracted with {@link TarExtractor}.
 *
 * Decompression of the data tar is supported for gzip, xz and zstd:
 * - gzip through the JDK,
 * - xz through org.tukaani:xz,
 * - zstd through com.github.luben:zstd-jni (used by newer Debian releases like trixie).
 */
public final class DebianPackageUtils {

    private static final String LOG_TAG = "DebianPackageUtils";

    /** Magic bytes of an ar archive. */
    private static final byte[] AR_MAGIC = "!<arch>\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII);

    private DebianPackageUtils() {
    }

    /** One member of an ar archive. */
    public static final class ArMember {
        @NonNull
        public final String name;
        @NonNull
        public final byte[] data;

        ArMember(@NonNull String name, @NonNull byte[] data) {
            this.name = name;
            this.data = data;
        }
    }

    /** Read all members of an ar archive (.deb) from a stream. */
    @NonNull
    public static java.util.List<ArMember> readArArchive(@NonNull InputStream input) throws IOException {
        java.util.List<ArMember> members = new java.util.ArrayList<>();
        byte[] magic = new byte[AR_MAGIC.length];
        if (!readFully(input, magic) || !java.util.Arrays.equals(magic, AR_MAGIC))
            throw new IOException("Not an ar archive (missing !<arch> magic)");

        byte[] header = new byte[60];
        while (readFully(input, header)) {
            String name = new String(header, 0, 16, java.nio.charset.StandardCharsets.US_ASCII).trim();
            String sizeString = new String(header, 48, 10, java.nio.charset.StandardCharsets.US_ASCII).trim();
            long size;
            try {
                size = Long.parseLong(sizeString);
            } catch (NumberFormatException e) {
                throw new IOException("Malformed ar member header (size \"" + sizeString + "\")");
            }
            // GNU style extended names live in the "//" member, bsd style uses "#1/<len>" prefixes;
            // Debian packages use plain short names, which is all we need to support.
            String cleanName = name.endsWith("/") ? name.substring(0, name.length() - 1) : name;
            if (cleanName.startsWith("#1/")) {
                int nameLength = Integer.parseInt(cleanName.substring(3));
                byte[] nameBytes = new byte[nameLength];
                if (!readFully(input, nameBytes))
                    throw new IOException("Unexpected end of ar archive in bsd long name");
                cleanName = new String(nameBytes, java.nio.charset.StandardCharsets.US_ASCII).trim();
                size -= nameLength;
            }

            byte[] data = new byte[(int) size];
            if (!readFully(input, data))
                throw new IOException("Unexpected end of ar archive in member " + cleanName);
            if ((size % 2) == 1)
                // Consume the padding byte to the even boundary (may be absent at the end).
                input.read();

            members.add(new ArMember(cleanName, data));
        }
        return members;
    }

    /** Find the data.tar member of a .deb and decompress it into a plain tar stream. */
    @NonNull
    public static InputStream openDataTar(@NonNull byte[] debBytes) throws IOException {
        java.util.List<ArMember> members = readArArchive(new java.io.ByteArrayInputStream(debBytes));
        for (ArMember member : members) {
            if (member.name.startsWith("data.tar")) {
                return decompressTar(member.name, member.data);
            }
        }
        throw new IOException("No data.tar member found in package");
    }

    @NonNull
    private static InputStream decompressTar(@NonNull String memberName, @NonNull byte[] data) throws IOException {
        if (memberName.endsWith(".tar.gz")) {
            return new GZIPInputStream(new java.io.ByteArrayInputStream(data));
        } else if (memberName.endsWith(".tar.xz")) {
            return newXzStream(data);
        } else if (memberName.endsWith(".tar.zst") || memberName.endsWith(".tar.zstd")) {
            return newZstdStream(data);
        }
        throw new IOException("Unsupported data tar compression: " + memberName);
    }

    @NonNull
    private static InputStream newXzStream(@NonNull byte[] data) throws IOException {
        try {
            Class<?> clazz = Class.forName("org.tukaani.xz.XZInputStream");
            java.lang.reflect.Constructor<?> constructor = clazz.getConstructor(InputStream.class);
            return (InputStream) constructor.newInstance(new java.io.ByteArrayInputStream(data));
        } catch (Exception e) {
            throw new IOException("xz decompression unavailable (org.tukaani:xz missing on classpath)", e);
        }
    }

    @NonNull
    private static InputStream newZstdStream(@NonNull byte[] data) throws IOException {
        try {
            Class<?> clazz = Class.forName("com.github.luben.zstd.ZstdInputStream");
            java.lang.reflect.Constructor<?> constructor = clazz.getConstructor(InputStream.class);
            return (InputStream) constructor.newInstance(new java.io.ByteArrayInputStream(data));
        } catch (Exception e) {
            throw new IOException("zstd decompression unavailable (com.github.luben:zstd-jni missing on classpath)", e);
        }
    }

    /**
     * Extract the package payload below a destination directory. Paths that start with
     * {@code stripPrefix} (used for termux packages which ship "data/data/com.termux/files/...")
     * are rewritten relative to the destination root.
     */
    public static void extractPackage(@NonNull byte[] debBytes, @NonNull File destinationRoot,
                                      @Nullable String stripPrefix) throws IOException {
        try (InputStream tar = openDataTar(debBytes)) {
            new TarExtractor(destinationRoot).extract(tar);
        }
        if (stripPrefix != null && !stripPrefix.isEmpty()) {
            File stripped = new File(destinationRoot, stripPrefix);
            if (stripped.isDirectory()) {
                moveChildren(stripped, destinationRoot);
                deleteRecursively(stripped);
            }
        }
    }

    /** Move the children of a directory into the parent and clean up empty directories. */
    private static void moveChildren(@NonNull File fromDir, @NonNull File toDir) throws IOException {
        File[] children = fromDir.listFiles();
        if (children == null) return;
        for (File child : children) {
            File target = new File(toDir, child.getName());
            if (child.isDirectory() && !child.getName().equals("..")) {
                moveChildren(child, target);
            } else {
                File parent = target.getParentFile();
                if (parent != null && !parent.isDirectory() && !parent.mkdirs())
                    throw new IOException("Failed to create directory " + parent.getAbsolutePath());
                if (!child.renameTo(target))
                    throw new IOException("Failed to move " + child.getAbsolutePath() + " to " + target.getAbsolutePath());
            }
        }
    }

    private static void deleteRecursively(@NonNull File file) {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children)
                deleteRecursively(child);
        }
        if (!file.delete())
            Logger.logWarn(LOG_TAG, "Failed to delete " + file.getAbsolutePath());
    }

    /**
     * Parse a termux-style apt Packages index and return the pool-relative filename of the newest
     * version of a package. The index contains stanzas with Package/Version/Filename/SHA256 fields.
     */
    @Nullable
    public static PackageEntry findNewestInPackagesIndex(@NonNull String packagesIndexText,
                                                         @NonNull String packageName,
                                                         @NonNull String architecture) {
        PackageEntry newest = null;
        for (String stanza : packagesIndexText.split("\n\n")) {
            String pkg = getField(stanza, "Package");
            if (!packageName.equals(pkg)) continue;
            String arch = getField(stanza, "Architecture");
            if (arch != null && !arch.equals(architecture) && !arch.equals("all")) continue;
            String filename = getField(stanza, "Filename");
            String version = getField(stanza, "Version");
            String sha256 = getField(stanza, "SHA256");
            if (filename == null || version == null) continue;
            PackageEntry entry = new PackageEntry(packageName, version, filename, sha256);
            if (newest == null || compareVersions(entry.version, newest.version) > 0)
                newest = entry;
        }
        return newest;
    }

    /**
     * Parse a Debian pool directory listing and return the filename of the newest package version,
     * e.g. "proot_5.4.0-3_arm64.deb" out of "http://deb.debian.org/debian/pool/main/p/proot/".
     */
    @Nullable
    public static PackageEntry findNewestInPoolListing(@NonNull String poolListingHtml,
                                                       @NonNull String packageName,
                                                       @NonNull String architecture) {
        Pattern pattern = Pattern.compile(
            "(" + Pattern.quote(packageName) + ")_([0-9][^\"<]*?)(" + Pattern.quote(architecture) + "|all)\\.deb");
        Matcher matcher = pattern.matcher(poolListingHtml);
        PackageEntry newest = null;
        while (matcher.find()) {
            String version = matcher.group(2);
            String filename = matcher.group(0);
            if (newest == null || compareVersions(version, newest.version) > 0)
                newest = new PackageEntry(packageName, version, filename, null);
        }
        return newest;
    }

    @Nullable
    private static String getField(@NonNull String stanza, @NonNull String field) {
        Pattern pattern = Pattern.compile("^" + field + ": (.*)$", Pattern.MULTILINE);
        Matcher matcher = pattern.matcher(stanza);
        return matcher.find() ? matcher.group(1).trim() : null;
    }

    /**
     * Compare Debian style version strings ("5.4.0-3", "5.1.107.104", "2.4.0-f2") with an
     * approximation of dpkg semantics: split into numeric and non numeric chunks and compare.
     */
    public static int compareVersions(@NonNull String a, @NonNull String b) {
        java.util.regex.Pattern chunker = Pattern.compile("\\d+|\\D+");
        java.util.List<String> chunksA = chunk(a, chunker);
        java.util.List<String> chunksB = chunk(b, chunker);
        int count = Math.max(chunksA.size(), chunksB.size());
        for (int i = 0; i < count; i++) {
            String chunkA = i < chunksA.size() ? chunksA.get(i) : "";
            String chunkB = i < chunksB.size() ? chunksB.get(i) : "";
            boolean numericA = isNumeric(chunkA);
            boolean numericB = isNumeric(chunkB);
            int result;
            if (numericA && numericB) {
                long la = Long.parseLong(chunkA.isEmpty() ? "0" : chunkA);
                long lb = Long.parseLong(chunkB.isEmpty() ? "0" : chunkB);
                result = Long.compare(la, lb);
            } else if (numericA) {
                result = 1;
            } else if (numericB) {
                result = -1;
            } else {
                result = chunkA.compareTo(chunkB);
            }
            if (result != 0) return result;
        }
        return 0;
    }

    @NonNull
    private static java.util.List<String> chunk(@NonNull String value, @NonNull Pattern chunker) {
        java.util.List<String> chunks = new java.util.ArrayList<>();
        Matcher matcher = chunker.matcher(value);
        while (matcher.find())
            chunks.add(matcher.group());
        return chunks;
    }

    private static boolean isNumeric(@Nullable String value) {
        if (value == null || value.isEmpty()) return false;
        for (int i = 0; i < value.length(); i++)
            if (!Character.isDigit(value.charAt(i))) return false;
        return true;
    }

    /** A downloadable package referenced by an apt index or a pool listing. */
    public static final class PackageEntry {
        @NonNull
        public final String name;
        @NonNull
        public final String version;
        /** Pool relative filename ("pool/main/p/proot/proot_5.4.0-3_arm64.deb") or plain filename. */
        @NonNull
        public final String filename;
        @Nullable
        public final String sha256;

        PackageEntry(@NonNull String name, @NonNull String version, @NonNull String filename, @Nullable String sha256) {
            this.name = name;
            this.version = version;
            this.filename = filename;
            this.sha256 = sha256;
        }

        @NonNull
        public String getBareFilename() {
            int slash = filename.lastIndexOf('/');
            return slash >= 0 ? filename.substring(slash + 1) : filename;
        }
    }

    private static boolean readFully(@NonNull InputStream stream, byte[] buffer) throws IOException {
        int offset = 0;
        while (offset < buffer.length) {
            int read = stream.read(buffer, offset, buffer.length - offset);
            if (read == -1) return offset == 0;
            offset += read;
        }
        return true;
    }
}
