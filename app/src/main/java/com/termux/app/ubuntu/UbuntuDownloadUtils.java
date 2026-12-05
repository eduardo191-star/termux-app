package com.termux.app.debian;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.logger.Logger;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Small HTTP helpers used by the Debian proot distribution installer.
 *
 * All downloads are verified by HTTP status code and, when a checksum is known, by the caller.
 */
public final class DebianDownloadUtils {

    private static final String LOG_TAG = "DebianDownloadUtils";

    private static final int CONNECT_TIMEOUT_MS = 20000;
    private static final int READ_TIMEOUT_MS = 60000;
    private static final int MAX_REDIRECTS = 5;
    /** Attempts per download; large rootfs downloads over mobile networks benefit from retries. */
    private static final int MAX_ATTEMPTS = 3;

    private DebianDownloadUtils() {
    }

    /** Progress callback receiving the number of bytes processed so far and the total size (-1 if unknown). */
    public interface ProgressListener {
        void onProgress(long bytes, long totalBytes);
    }

    /** Download a URL to a local file, following redirects and retrying once on transient failures. */
    public static void downloadToFile(@NonNull String url, @NonNull File targetFile,
                                      @Nullable ProgressListener progressListener) throws IOException {
        downloadToFile(url, java.util.Collections.emptyMap(), targetFile, progressListener);
    }

    /** Download a URL to a local file with custom request headers. */
    public static void downloadToFile(@NonNull String url, @NonNull java.util.Map<String, String> headers,
                                      @NonNull File targetFile,
                                      @Nullable ProgressListener progressListener) throws IOException {
        IOException lastError = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                if (targetFile.exists() && !targetFile.delete())
                    throw new IOException("Failed to delete stale download target " + targetFile.getAbsolutePath());
                downloadToFileOnce(url, headers, targetFile, progressListener);
                return;
            } catch (IOException e) {
                lastError = e;
                Logger.logWarn(LOG_TAG, "Download attempt " + attempt + "/" + MAX_ATTEMPTS + " for \"" + url + "\" failed: " + e.getMessage());
            }
        }
        throw lastError != null ? lastError : new IOException("Download failed: " + url);
    }

    private static void downloadToFileOnce(@NonNull String url, @NonNull java.util.Map<String, String> headers,
                                           @NonNull File targetFile,
                                           @Nullable ProgressListener progressListener) throws IOException {
        // Request properties must be set before the connection is made, so the headers are
        // passed to openConnection() instead of being applied to the connected instance.
        HttpURLConnection connection = openConnection(url, "GET", headers);
        try {
            int code = connection.getResponseCode();
            if (code < 200 || code >= 300)
                throw new IOException("HTTP " + code + " while downloading " + url);

            long totalBytes = connection.getContentLengthLong();
            File tempFile = new File(targetFile.getAbsolutePath() + ".part");
            try (InputStream input = connection.getInputStream();
                 OutputStream output = new FileOutputStream(tempFile)) {
                byte[] buffer = new byte[65536];
                long processed = 0;
                int read;
                while ((read = input.read(buffer)) != -1) {
                    output.write(buffer, 0, read);
                    processed += read;
                    if (progressListener != null)
                        progressListener.onProgress(processed, totalBytes);
                }
            }
            if (!tempFile.renameTo(targetFile))
                throw new IOException("Failed to move downloaded file to " + targetFile.getAbsolutePath());
        } finally {
            connection.disconnect();
        }
    }

    /** Fetch a (small) text resource. Redirects are followed. */
    @NonNull
    public static String fetchText(@NonNull String url) throws IOException {
        return fetchText(url, java.util.Collections.emptyMap());
    }

    /** Fetch a (small) text resource with custom request headers. */
    @NonNull
    public static String fetchText(@NonNull String url, @NonNull java.util.Map<String, String> headers) throws IOException {
        // Request properties must be set before the connection is made, so the headers are
        // passed to openConnection() instead of being applied to the connected instance.
        HttpURLConnection connection = openConnection(url, "GET", headers);
        try {
            int code = connection.getResponseCode();
            if (code < 200 || code >= 300)
                throw new IOException("HTTP " + code + " while fetching " + url);
            try (InputStream input = connection.getInputStream();
                 ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192];
                int read;
                while ((read = input.read(buffer)) != -1)
                    output.write(buffer, 0, read);
                return new String(output.toByteArray(), StandardCharsets.UTF_8);
            }
        } finally {
            connection.disconnect();
        }
    }

    /**
     * Open a connection that identifies itself and follows both HTTP and (best effort) relative redirects.
     * All request properties (the given headers plus the default User-Agent) are set before the
     * connection is made, since setRequestProperty() throws IllegalStateException afterwards.
     */
    private static HttpURLConnection openConnection(@NonNull String url, @NonNull String method,
                                                    @NonNull java.util.Map<String, String> headers) throws IOException {
        String currentUrl = url;
        for (int redirects = 0; redirects < MAX_REDIRECTS; redirects++) {
            HttpURLConnection connection = (HttpURLConnection) new URL(currentUrl).openConnection();
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setRequestMethod(method);
            connection.setInstanceFollowRedirects(false);
            for (java.util.Map.Entry<String, String> header : headers.entrySet())
                connection.setRequestProperty(header.getKey(), header.getValue());
            if (!hasHeader(headers, "User-Agent"))
                connection.setRequestProperty("User-Agent",
                    "termux-app-debian-proot-bootstrap (+https://github.com/termux/termux-app)");

            int code = connection.getResponseCode();
            if (code >= 300 && code < 400) {
                String location = connection.getHeaderField("Location");
                connection.disconnect();
                if (location == null || location.isEmpty())
                    throw new IOException("Redirect without Location header from " + currentUrl);
                currentUrl = resolveRedirect(currentUrl, location);
                continue;
            }
            return connection;
        }
        throw new IOException("Too many redirects while fetching " + url);
    }

    /** Check whether the header map already defines a request property with the given name (case-insensitive). */
    private static boolean hasHeader(@NonNull java.util.Map<String, String> headers, @NonNull String name) {
        for (String key : headers.keySet()) {
            if (name.equalsIgnoreCase(key))
                return true;
        }
        return false;
    }

    @NonNull
    private static String resolveRedirect(@NonNull String baseUrl, @NonNull String location) throws IOException {
        // Absolute http(s) locations are what registry-1.docker.io uses for its blob redirects.
        if (location.startsWith("http://") || location.startsWith("https://"))
            return location;
        if (location.startsWith("//"))
            return "https:" + location;
        // Path absolute ("/artifacts-downloads/...", used by mirror.gcr.io blob redirects) and
        // relative locations are resolved against the current url (RFC 3986, section 5).
        java.net.URL base = new URL(baseUrl);
        if (location.startsWith("/")) {
            String port = base.getPort() != -1 ? ":" + base.getPort() : "";
            return base.getProtocol() + "://" + base.getHost() + port + location;
        }
        int lastSlash = baseUrl.lastIndexOf('/');
        return lastSlash >= 0 ? baseUrl.substring(0, lastSlash + 1) + location : location;
    }
}
