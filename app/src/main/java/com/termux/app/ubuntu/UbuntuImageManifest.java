package com.termux.app.debian;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * Selection helpers for the JSON documents of the Docker registry v2 API: the manifest list
 * (or OCI image index) of an image tag and the image manifest of a single platform.
 *
 * <p>
 * The official {@code debian} image is published as an <em>OCI image index</em> whose entries
 * look like {@code {"digest":"sha256:...","platform":{"architecture":"arm64","os":"linux",
 * "variant":"v8"},...}}. The platform data is nested inside a dedicated object, so both the
 * docker manifest list and the OCI index are handled through the same nested access here
 * (a legacy flat layout next to "digest" is tolerated as well).
 */
public final class DebianImageManifest {

    private DebianImageManifest() {
    }

    /**
     * Find the digest of the linux manifest for the given architecture inside a manifest list
     * or OCI image index. For 32 bit arm the v7 variant is preferred, with any other arm
     * variant as fallback.
     */
    @Nullable
    public static String findManifestDigest(@NonNull String manifestListJson,
                                            @NonNull String architecture) throws IOException {
        Map<String, Object> document = DebianJsonUtils.asMap(DebianJsonUtils.parse(manifestListJson));
        if (document == null)
            throw new IOException("Manifest list is not a JSON object");
        Object manifestsObject = document.get("manifests");
        if (!(manifestsObject instanceof List))
            throw new IOException("Manifest list has no \"manifests\" array");

        String armFallback = null;
        for (Object entryObject : (List<?>) manifestsObject) {
            Map<String, Object> entry = DebianJsonUtils.asMap(entryObject);
            if (entry == null) continue;
            String digest = DebianJsonUtils.text(entry, "digest");
            if (digest == null) continue;

            // The platform data lives in a nested "platform" object in both the docker
            // manifest list and OCI image index formats.
            Map<String, Object> platform = DebianJsonUtils.map(entry, "platform");
            String os = DebianJsonUtils.text(platform, "os");
            if (os == null) os = DebianJsonUtils.text(entry, "os");
            String arch = DebianJsonUtils.text(platform, "architecture");
            if (arch == null) arch = DebianJsonUtils.text(entry, "architecture");
            String variant = DebianJsonUtils.text(platform, "variant");
            if (variant == null) variant = DebianJsonUtils.text(entry, "variant");

            if (os != null && !os.equals("linux")) continue;
            if (architecture.equals("arm")) {
                if ("arm".equals(arch) && (variant == null || variant.startsWith("v7"))) {
                    if (variant != null && variant.startsWith("v7")) return digest;
                    armFallback = digest;
                }
                continue;
            }
            if (architecture.equals(arch))
                return digest;
        }
        return armFallback;
    }

    /** Return the digest of the last layer of a docker/OCI image manifest. */
    @Nullable
    public static String findLastLayerDigest(@NonNull String manifestJson) throws IOException {
        Map<String, Object> document = DebianJsonUtils.asMap(DebianJsonUtils.parse(manifestJson));
        if (document == null)
            throw new IOException("Image manifest is not a JSON object");
        Object layersObject = document.get("layers");
        if (!(layersObject instanceof List)) return null;
        String last = null;
        for (Object layerObject : (List<?>) layersObject) {
            String digest = DebianJsonUtils.text(layerObject, "digest");
            if (digest != null) last = digest;
        }
        return last;
    }

    /** Extract the bearer token from a docker registry anonymous pull token response. */
    @Nullable
    public static String findToken(@NonNull String tokenResponseJson) throws IOException {
        return DebianJsonUtils.text(DebianJsonUtils.parse(tokenResponseJson), "token");
    }
}
