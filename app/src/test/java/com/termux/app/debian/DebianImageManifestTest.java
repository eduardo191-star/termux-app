package com.termux.app.debian;

import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;

/**
 * Unit tests for the docker registry manifest selection helpers, including the OCI image
 * index format with nested platform objects that the official debian image is published as.
 */
public class DebianImageManifestTest {

    /** The OCI image index shape actually served for debian:latest (as of 2026-11). */
    private static final String OCI_IMAGE_INDEX = "{"
        + "\"schemaVersion\":2,"
        + "\"mediaType\":\"application/vnd.oci.image.index.v1+json\","
        + "\"manifests\":["
        + "{\"mediaType\":\"application/vnd.oci.image.manifest.v1+json\",\"size\":1041,"
        + "\"digest\":\"sha256:amd64digest\","
        + "\"platform\":{\"architecture\":\"amd64\",\"os\":\"linux\"},"
        + "\"annotations\":{\"com.docker.official-images.bashburn.arch\":\"amd64\"}},"
        + "{\"mediaType\":\"application/vnd.oci.image.manifest.v1+json\",\"size\":1041,"
        + "\"digest\":\"sha256:armv5digest\","
        + "\"platform\":{\"architecture\":\"arm\",\"os\":\"linux\",\"variant\":\"v5\"}},"
        + "{\"mediaType\":\"application/vnd.oci.image.manifest.v1+json\",\"size\":1041,"
        + "\"digest\":\"sha256:armv7digest\","
        + "\"platform\":{\"architecture\":\"arm\",\"os\":\"linux\",\"variant\":\"v7\"}},"
        + "{\"mediaType\":\"application/vnd.oci.image.manifest.v1+json\",\"size\":1041,"
        + "\"digest\":\"sha256:arm64digest\","
        + "\"platform\":{\"architecture\":\"arm64\",\"os\":\"linux\",\"variant\":\"v8\"}},"
        + "{\"mediaType\":\"application/vnd.oci.image.manifest.v1+json\",\"size\":559,"
        + "\"digest\":\"sha256:attestationdigest\","
        + "\"platform\":{\"architecture\":\"unknown\",\"os\":\"unknown\"}}"
        + "]}";

    /** The classic docker manifest list v2 shape. */
    private static final String DOCKER_MANIFEST_LIST = "{"
        + "\"schemaVersion\":2,"
        + "\"mediaType\":\"application/vnd.docker.distribution.manifest.list.v2+json\","
        + "\"manifests\":["
        + "{\"mediaType\":\"application/vnd.docker.distribution.manifest.v2+json\","
        + "\"size\":1561,\"digest\":\"sha256:x86digest\","
        + "\"platform\":{\"architecture\":\"386\",\"os\":\"linux\"}},"
        + "{\"mediaType\":\"application/vnd.docker.distribution.manifest.v2+json\","
        + "\"size\":1561,\"digest\":\"sha256:armv7digest\","
        + "\"platform\":{\"architecture\":\"arm\",\"os\":\"linux\",\"variant\":\"v7\"}}"
        + "]}";

    /** A docker/OCI image manifest for a single platform. */
    private static final String IMAGE_MANIFEST = "{"
        + "\"schemaVersion\":2,"
        + "\"mediaType\":\"application/vnd.oci.image.manifest.v1+json\","
        + "\"config\":{\"mediaType\":\"application/vnd.oci.image.config.v1+json\","
        + "\"size\":8442,\"digest\":\"sha256:configdigest\"},"
        + "\"layers\":[{\"mediaType\":\"application/vnd.oci.image.layer.v1.tar+gzip\","
        + "\"size\":49616823,\"digest\":\"sha256:layerdigest\"}]"
        + "}";

    private static final String TOKEN_RESPONSE = "{"
        + "\"token\":\"eyJhbGciOiJub25lIn0.x\","
        + "\"expires_in\":300,\"issued_at\":\"2026-12-05T00:00:00Z\""
        + "}";

    @Test
    public void ociIndexWithNestedPlatform_selectsRequestedArchitecture() throws IOException {
        Assert.assertEquals("sha256:arm64digest",
            DebianImageManifest.findManifestDigest(OCI_IMAGE_INDEX, "arm64"));
        Assert.assertEquals("sha256:amd64digest",
            DebianImageManifest.findManifestDigest(OCI_IMAGE_INDEX, "amd64"));
    }

    @Test
    public void ociIndex_prefersArmV7Variant() throws IOException {
        Assert.assertEquals("sha256:armv7digest",
            DebianImageManifest.findManifestDigest(OCI_IMAGE_INDEX, "arm"));
    }

    @Test
    public void ociIndex_skipsUnknownPlatformEntries() throws IOException {
        // Only the attestation entry has architecture "unknown"; nothing else must match it.
        Assert.assertNull(DebianImageManifest.findManifestDigest(OCI_IMAGE_INDEX, "s390x"));
    }

    @Test
    public void dockerManifestList_selectsRequestedArchitecture() throws IOException {
        Assert.assertEquals("sha256:armv7digest",
            DebianImageManifest.findManifestDigest(DOCKER_MANIFEST_LIST, "arm"));
        Assert.assertEquals("sha256:x86digest",
            DebianImageManifest.findManifestDigest(DOCKER_MANIFEST_LIST, "386"));
    }

    @Test
    public void flatPlatformLayout_isTolerated() throws IOException {
        String flat = "{\"manifests\":[{\"digest\":\"sha256:flatdigest\","
            + "\"architecture\":\"riscv64\",\"os\":\"linux\"}]}";
        Assert.assertEquals("sha256:flatdigest",
            DebianImageManifest.findManifestDigest(flat, "riscv64"));
    }

    @Test
    public void imageManifest_returnsLastLayerDigest() throws IOException {
        Assert.assertEquals("sha256:layerdigest",
            DebianImageManifest.findLastLayerDigest(IMAGE_MANIFEST));
    }

    @Test
    public void imageManifestWithoutLayers_returnsNull() throws IOException {
        Assert.assertNull(DebianImageManifest.findLastLayerDigest("{\"schemaVersion\":2}"));
    }

    @Test
    public void tokenResponse_returnsToken() throws IOException {
        Assert.assertEquals("eyJhbGciOiJub25lIn0.x",
            DebianImageManifest.findToken(TOKEN_RESPONSE));
    }

    @Test
    public void malformedJson_throwsIOException() {
        try {
            DebianImageManifest.findManifestDigest("{\"manifests\":[", "arm64");
            Assert.fail("Expected an IOException for malformed JSON");
        } catch (IOException e) {
            // Expected.
        }
    }
}
