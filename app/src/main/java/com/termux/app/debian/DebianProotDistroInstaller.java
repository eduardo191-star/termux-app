package com.termux.app.debian;

import android.app.Activity;
import android.app.ProgressDialog;
import android.content.Intent;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.app.activities.DebianSetupActivity;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.shell.command.environment.TermuxShellEnvironment;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

import static com.termux.shared.termux.TermuxConstants.TERMUX_PREFIX_DIR_PATH;

/**
 * Installs a Debian rootfs distribution that is booted through proot and automatically replaces
 * the classic Termux bootstrap as the user facing environment.
 *
 * <p>
 * The installer:
 * <ol>
 *   <li>asks the user once for a basic profile (user name, password, full name, host name) via
 *       {@link DebianSetupActivity};</li>
 *   <li>downloads the latest stable Debian (trixie) rootfs for the device architecture;</li>
 *   <li>downloads the newest proot build for Android from the termux packages repository, which
 *       is used to boot the guest, and the newest proot/libtalloc2 packages from Debian, which
 *       are installed into the guest itself;</li>
 *   <li>applies the environment/PATH, SELinux, permissions and network corrections documented in
 *       {@code docs/debian-proot-bootstrap.md};</li>
 *   <li>provisions the user account (user, password, sudo, host name, storage links) on first
 *       boot through proot;</li>
 *   <li>installs a login wrapper at $PREFIX/bin/login so every new terminal session boots the
 *       Debian distribution automatically.</li>
 * </ol>
 *
 * The classic (small, bundled) Termux bootstrap is still installed first because it provides the
 * minimal host tooling (grep/sed/cut, the am socket client, ...) required to download and boot
 * the distribution; it is no longer the environment the user lands in.
 */
public final class DebianProotDistroInstaller {

    private static final String LOG_TAG = "DebianProotDistroInstaller";

    /** Request code used when launching the setup profile activity. */
    public static final int REQUEST_CODE_SETUP_PROFILE = 7001;

    private static final AtomicBoolean INSTALL_IN_PROGRESS = new AtomicBoolean(false);

    private static final long FIRSTBOOT_TIMEOUT_MS = 10 * 60 * 1000;

    private DebianProotDistroInstaller() {
    }

    /** Whether the distribution is fully installed and provisioned. */
    public static boolean isDistroInstalled() {
        return new File(DebianProotConstants.DEBIAN_INSTALLED_MARKER_PATH).exists();
    }

    /**
     * Entry point called after the termux bootstrap setup finished (or when an existing prefix is
     * detected). Installs the Debian proot distribution if necessary and then runs {@code whenDone}.
     */
    public static void setupDebianProotDistro(@NonNull final Activity activity, @NonNull final Runnable whenDone) {
        if (INSTALL_IN_PROGRESS.getAndSet(true)) {
            // Another install is already running (e.g. activity recreation); just wait it out
            // by finishing silently - the whenDone callback of the running install will start
            // the session.
            Logger.logDebug(LOG_TAG, "Debian proot distribution install already in progress");
            return;
        }

        if (isDistroInstalled()) {
            Logger.logInfo(LOG_TAG, "Debian proot distribution already installed");
            INSTALL_IN_PROGRESS.set(false);
            whenDone.run();
            return;
        }

        // First ask the user for the basic profile (user, password, ...) if not done yet.
        if (!DebianSetupProfileManager.isProfileConfigured(activity)) {
            INSTALL_IN_PROGRESS.set(false);
            Intent intent = new Intent(activity, DebianSetupActivity.class);
            activity.startActivityForResult(intent, REQUEST_CODE_SETUP_PROFILE);
            return;
        }

        INSTALL_IN_PROGRESS.set(false);
        installDistro(activity, whenDone);
    }

    /**
     * Called from {@code TermuxActivity.onActivityResult} when the setup profile activity finished.
     * A cancelled setup keeps going with the default profile so that the automatic replacement of
     * the bootstrap by the proot distribution still happens.
     */
    public static void onProfileSetupResult(@NonNull Activity activity, int requestCode,
                                            int resultCode, @Nullable Intent data,
                                            @NonNull Runnable whenDone) {
        if (requestCode != REQUEST_CODE_SETUP_PROFILE) return;
        if (!DebianSetupProfileManager.isProfileConfigured(activity)) {
            // User skipped or backed out: fall back to a sensible default profile.
            DebianSetupProfileManager.saveProfile(activity,
                DebianProotConstants.DEFAULT_DEBIAN_USER, null,
                DebianProotConstants.DEFAULT_DEBIAN_HOSTNAME, null);
        }
        Logger.logDebug(LOG_TAG, "Profile setup finished with result code " + resultCode + "; installing distribution");
        installDistro(activity, whenDone);
    }

    private static void installDistro(@NonNull final Activity activity, @NonNull final Runnable whenDone) {
        if (INSTALL_IN_PROGRESS.getAndSet(true)) {
            Logger.logDebug(LOG_TAG, "Debian proot distribution install already in progress");
            return;
        }

        final ProgressDialog progress = ProgressDialog.show(activity, null,
            activity.getString(com.termux.R.string.debian_installer_body), true, false);

        new Thread() {
            @Override
            public void run() {
                try {
                    runInstall(activity, progress);
                    activity.runOnUiThread(whenDone);
                } catch (final Exception e) {
                    Logger.logErrorExtended(LOG_TAG, "Debian proot distribution installation failed\n"
                        + Logger.getStackTracesStringArray(e)[0]);
                    activity.runOnUiThread(() -> {
                        // Clean the broken distribution so the next start retries from scratch.
                        com.termux.shared.file.FileUtils.deleteFile("debian proot distribution directory",
                            DebianProotConstants.DEBIAN_DISTRO_DIR_PATH, true);
                        showErrorDialog(activity, e.getMessage() != null ? e.getMessage() : e.toString(), whenDone);
                    });
                } finally {
                    INSTALL_IN_PROGRESS.set(false);
                    activity.runOnUiThread(() -> {
                        try {
                            progress.dismiss();
                        } catch (RuntimeException ignored) {
                            // Activity already dismissed.
                        }
                    });
                }
            }
        }.start();
    }

    private static void runInstall(@NonNull Activity activity, @NonNull ProgressDialog progress) throws Exception {
        File distroDir = new File(DebianProotConstants.DEBIAN_DISTRO_DIR_PATH);
        File rootfsDir = new File(DebianProotConstants.DEBIAN_ROOTFS_DIR_PATH);
        File stagingDir = new File(DebianProotConstants.DEBIAN_DISTRO_DIR_PATH, "staging-rootfs");
        File downloadsDir = new File(DebianProotConstants.DEBIAN_DISTRO_DIR_PATH, "downloads");

        boolean rootfsPresent = new File(rootfsDir, "etc/os-release").exists();

        if (!rootfsPresent) {
            // Fresh installation: clean any leftovers first.
            com.termux.shared.file.FileUtils.deleteFile("debian proot distribution directory",
                DebianProotConstants.DEBIAN_DISTRO_DIR_PATH, true);
            if (!distroDir.mkdirs() && !distroDir.isDirectory())
                throw new IOException("Failed to create " + distroDir.getAbsolutePath());
            if (!downloadsDir.mkdirs() && !downloadsDir.isDirectory())
                throw new IOException("Failed to create " + downloadsDir.getAbsolutePath());
            if (!stagingDir.mkdirs() && !stagingDir.isDirectory())
                throw new IOException("Failed to create " + stagingDir.getAbsolutePath());

            setProgressMessage(activity, progress, com.termux.R.string.debian_installer_download_rootfs);
            File rootfsTarball = new File(downloadsDir, "rootfs.tar.gz");
            downloadDebianRootfs(rootfsTarball);

            setProgressMessage(activity, progress, com.termux.R.string.debian_installer_extract_rootfs);
            try (InputStream input = new FileInputStream(rootfsTarball);
                 GZIPInputStream gzip = new GZIPInputStream(input, 65536)) {
                new TarExtractor(stagingDir).extract(gzip);
            }
            if (!new File(stagingDir, "etc/os-release").exists())
                throw new IOException("The downloaded rootfs does not look like a Debian rootfs");

            // The app uid owns everything that gets extracted; make sure the important
            // directories have sane permissions (the permission fix usually done by the
            // termux bootstrap second stage).
            fixRootfsPermissions(stagingDir);

            if (!stagingDir.renameTo(rootfsDir))
                throw new IOException("Failed to move staging rootfs to " + rootfsDir.getAbsolutePath());
            rootfsTarball.delete();

            // Download the newest proot packages from Debian and install them into the guest.
            setProgressMessage(activity, progress, com.termux.R.string.debian_installer_download_proot);
            installDebianProotIntoGuest(rootfsDir, downloadsDir);
        } else {
            Logger.logInfo(LOG_TAG, "Debian rootfs already present at \"" + rootfsDir.getAbsolutePath() + "\"");
        }

        // Host side proot (Android/bionic build) used to boot the guest.
        if (!new File(DebianProotConstants.PROOT_HOST_BIN_PATH).exists()) {
            setProgressMessage(activity, progress, com.termux.R.string.debian_installer_download_proot_host);
            installHostProot();
        }

        // Network configuration, guest tools and symlinks into the guest filesystem.
        writeDistributionConfig(activity, rootfsDir);

        // First boot provisioning (user, password, basic info, storage, sudo).
        if (!new File(DebianProotConstants.DEBIAN_FIRSTBOOT_MARKER_PATH).exists()) {
            setProgressMessage(activity, progress, com.termux.R.string.debian_installer_firstboot);
            runFirstBoot(activity, rootfsDir);
        }

        // Finally install the login wrapper so sessions boot into Debian automatically.
        writeLoginWrapper(activity, rootfsDir);

        if (!new File(DebianProotConstants.DEBIAN_INSTALLED_MARKER_PATH).createNewFile())
            throw new IOException("Failed to write install marker");

        // Recreate the termux env file so host side helpers keep working.
        TermuxShellEnvironment.writeEnvironmentToFile(activity);

        Logger.logInfo(LOG_TAG, "Debian proot distribution installed successfully");
    }

    /**
     * Download the official Debian rootfs for the device architecture:
     * first try the Docker Hub registry (debian:trixie), then the mirror.gcr.io fallback.
     */
    private static void downloadDebianRootfs(@NonNull File targetFile) throws IOException {
        String architecture = DebianProotConstants.getDockerArchitecture();
        IOException lastError = null;

        String[] registries = new String[]{
            DebianProotConstants.DOCKER_REGISTRY_URL,
            DebianProotConstants.DOCKER_MIRROR_REGISTRY_URL
        };

        for (String registry : registries) {
            try {
                Map<String, String> headers = new HashMap<>();
                headers.put("Accept", String.join(", ",
                    "application/vnd.docker.distribution.manifest.list.v2+json",
                    "application/vnd.oci.image.index.v1+json",
                    "application/vnd.docker.distribution.manifest.v2+json",
                    "application/vnd.oci.image.manifest.v1+json"));

                if (registry.equals(DebianProotConstants.DOCKER_REGISTRY_URL)) {
                    // Anonymous pull token for registry-1.docker.io.
                    String tokenResponse = DebianDownloadUtils.fetchText(DebianProotConstants.DOCKER_AUTH_URL);
                    Matcher matcher = Pattern.compile("\"token\"\\s*:\\s*\"([^\"]+)\"").matcher(tokenResponse);
                    if (!matcher.find())
                        throw new IOException("Failed to parse docker registry token response");
                    headers.put("Authorization", "Bearer " + matcher.group(1));
                }

                String manifestList = DebianDownloadUtils.fetchText(registry + "manifests/latest", headers);
                String manifestDigest = findManifestDigest(manifestList, architecture);
                if (manifestDigest == null)
                    throw new IOException("No linux/" + architecture + " manifest found for debian:trixie");

                headers.put("Accept", String.join(", ",
                    "application/vnd.docker.distribution.manifest.v2+json",
                    "application/vnd.oci.image.manifest.v1+json"));
                String manifest = DebianDownloadUtils.fetchText(registry + "manifests/" + manifestDigest, headers);
                String layerDigest = findLastLayerDigest(manifest);
                if (layerDigest == null)
                    throw new IOException("No layer found in the debian:trixie manifest");

                headers.put("Accept", String.join(", ",
                    "application/vnd.docker.distribution.layer.v1.tar+gzip",
                    "application/vnd.oci.image.layer.v1.tar+gzip",
                    "*/*"));
                DebianDownloadUtils.downloadToFile(registry + "blobs/" + layerDigest, headers,
                    targetFile, null);
                return;
            } catch (IOException e) {
                Logger.logWarn(LOG_TAG, "Registry \"" + registry + "\" failed: " + e.getMessage());
                lastError = e;
            }
        }
        throw lastError != null ? lastError : new IOException("Failed to download the Debian rootfs");
    }

    /** Find the manifest digest of the requested architecture inside a manifest list/index. */
    @Nullable
    private static String findManifestDigest(@NonNull String manifestListJson, @NonNull String architecture) {
        // Both docker manifest lists and OCI image indexes nest the platform object per manifest.
        Pattern manifestPattern = Pattern.compile("\\{[^{}]*?\"digest\"\\s*:\\s*\"([^\"]+)\"[^{}]*?\\}");
        Matcher matcher = manifestPattern.matcher(manifestListJson);
        String armFallback = null;
        while (matcher.find()) {
            String object = matcher.group(0);
            String digest = matcher.group(1);
            String arch = jsonField(object, "architecture");
            String variant = jsonField(object, "variant");
            String os = jsonField(object, "os");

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

    /** Return the digest of the (single) layer of a docker/OCI image manifest. */
    @Nullable
    private static String findLastLayerDigest(@NonNull String manifestJson) {
        Pattern layerPattern = Pattern.compile("\"digest\"\\s*:\\s*\"(sha256:[^\"]+)\"");
        Matcher matcher = layerPattern.matcher(manifestJson);
        String last = null;
        while (matcher.find())
            last = matcher.group(1);
        return last;
    }

    @Nullable
    private static String jsonField(@NonNull String json, @NonNull String field) {
        Matcher matcher = Pattern.compile("\"" + field + "\"\\s*:\\s*\"([^\"]*)\"").matcher(json);
        return matcher.find() ? matcher.group(1) : null;
    }

    /**
     * Download the newest proot and libtalloc2 packages from the Debian pool and unpack them
     * into the guest rootfs, so a recent Debian proot (5.4.x) is available inside the
     * distribution itself.
     */
    private static void installDebianProotIntoGuest(@NonNull File rootfsDir, @NonNull File downloadsDir) throws IOException {
        String architecture = DebianProotConstants.getDpkgArchitecture();

        String prootListing = DebianDownloadUtils.fetchText(DebianProotConstants.DEBIAN_POOL_PROOT_URL);
        DebianPackageUtils.PackageEntry proot = DebianPackageUtils.findNewestInPoolListing(
            prootListing, "proot", architecture);
        if (proot == null)
            throw new IOException("No proot package for " + architecture + " found in the Debian pool");

        String tallocListing = DebianDownloadUtils.fetchText(DebianProotConstants.DEBIAN_POOL_LIBTALLOC_URL);
        DebianPackageUtils.PackageEntry libtalloc = DebianPackageUtils.findNewestInPoolListing(
            tallocListing, "libtalloc2", architecture);
        if (libtalloc == null)
            throw new IOException("No libtalloc2 package for " + architecture + " found in the Debian pool");

        File prootDeb = new File(downloadsDir, proot.getBareFilename());
        File tallocDeb = new File(downloadsDir, libtalloc.getBareFilename());
        DebianDownloadUtils.downloadToFile(DebianProotConstants.DEBIAN_POOL_PROOT_URL + proot.getBareFilename(), prootDeb, null);
        DebianDownloadUtils.downloadToFile(DebianProotConstants.DEBIAN_POOL_LIBTALLOC_URL + libtalloc.getBareFilename(), tallocDeb, null);

        DebianPackageUtils.extractPackage(readAllBytes(tallocDeb), rootfsDir, null);
        DebianPackageUtils.extractPackage(readAllBytes(prootDeb), rootfsDir, null);

        prootDeb.delete();
        tallocDeb.delete();
        Logger.logInfo(LOG_TAG, "Installed " + proot.name + " " + proot.version + " and "
            + libtalloc.name + " " + libtalloc.version + " into the Debian rootfs");
    }

    /**
     * Download the newest Android/bionic proot build from the termux packages repository and
     * unpack it into the termux prefix. This binary is used on the host side to boot the guest,
     * since Debian's glibc proot binary can only run inside the distribution.
     */
    private static void installHostProot() throws IOException {
        String architecture = DebianProotConstants.getDpkgArchitecture();

        // Download the apt Packages index (gzip compressed) of the termux main repository.
        File downloadsDir = new File(DebianProotConstants.DEBIAN_DISTRO_DIR_PATH, "downloads");
        if (!downloadsDir.isDirectory() && !downloadsDir.mkdirs())
            throw new IOException("Failed to create " + downloadsDir.getAbsolutePath());
        File packagesIndexFile = new File(downloadsDir, "Packages-" + architecture + ".gz");
        DebianDownloadUtils.downloadToFile(DebianProotConstants.getTermuxPackagesIndexUrl(), packagesIndexFile, null);

        String packagesIndex;
        try (InputStream input = new FileInputStream(packagesIndexFile);
             GZIPInputStream gzip = new GZIPInputStream(input, 65536);
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[65536];
            int read;
            while ((read = gzip.read(buffer)) != -1)
                output.write(buffer, 0, read);
            packagesIndex = output.toString("UTF-8");
        }
        packagesIndexFile.delete();

        DebianPackageUtils.PackageEntry proot = DebianPackageUtils.findNewestInPackagesIndex(
            packagesIndex, "proot", architecture);
        DebianPackageUtils.PackageEntry libtalloc = DebianPackageUtils.findNewestInPackagesIndex(
            packagesIndex, "libtalloc", architecture);
        if (proot == null || libtalloc == null)
            throw new IOException("proot or libtalloc not found in the termux packages index for " + architecture);

        File prootDeb = new File(downloadsDir, proot.getBareFilename());
        File tallocDeb = new File(downloadsDir, libtalloc.getBareFilename());
        DebianDownloadUtils.downloadToFile(
            DebianProotConstants.TERMUX_PACKAGES_POOL_URL + proot.filename, prootDeb, null);
        DebianDownloadUtils.downloadToFile(
            DebianProotConstants.TERMUX_PACKAGES_POOL_URL + libtalloc.filename, tallocDeb, null);

        if (proot.sha256 != null)
            verifySha256(prootDeb, proot.sha256);
        if (libtalloc.sha256 != null)
            verifySha256(tallocDeb, libtalloc.sha256);

        // Termux packages ship their payload under data/data/com.termux/files/...; strip that
        // prefix so the binaries land directly in the termux prefix.
        String stripPrefix = "data/" + TermuxConstants.TERMUX_INTERNAL_PRIVATE_APP_DATA_DIR_PATH.substring(1) + "/files";
        DebianPackageUtils.extractPackage(readAllBytes(tallocDeb), new File(TERMUX_PREFIX_DIR_PATH), stripPrefix);
        DebianPackageUtils.extractPackage(readAllBytes(prootDeb), new File(TERMUX_PREFIX_DIR_PATH), stripPrefix);

        prootDeb.delete();
        tallocDeb.delete();
        Logger.logInfo(LOG_TAG, "Installed host proot " + proot.version + " into the termux prefix");
    }

    /** Write network config, guest tools, firstboot script and the guest /termux symlink. */
    private static void writeDistributionConfig(@NonNull Activity activity, @NonNull File rootfsDir) throws IOException {
        DebianSetupProfileManager.Profile profile = DebianSetupProfileManager.getProfile(activity);

        File etcDir = new File(DebianProotConstants.DEBIAN_DISTRO_DIR_PATH, "etc");
        if (!etcDir.isDirectory() && !etcDir.mkdirs())
            throw new IOException("Failed to create " + etcDir.getAbsolutePath());

        writeTextFile(new File(etcDir, "resolv.conf"), DebianScripts.generateResolvConf());
        writeTextFile(new File(etcDir, "hosts"), DebianScripts.generateHosts(profile.hostname));

        // Guest tools bind mounted into /usr/local/bin.
        File toolsDir = new File(DebianProotConstants.DEBIAN_TOOLS_BIN_DIR_PATH);
        if (!toolsDir.isDirectory() && !toolsDir.mkdirs())
            throw new IOException("Failed to create " + toolsDir.getAbsolutePath());
        for (Map.Entry<String, String> tool : DebianScripts.generateGuestTools().entrySet()) {
            File toolFile = new File(toolsDir, tool.getKey());
            writeTextFile(toolFile, tool.getValue());
            setExecutable(toolFile);
        }

        // Firstboot script written into the rootfs itself.
        File firstbootDir = new File(rootfsDir, "usr/local/share/termux");
        if (!firstbootDir.isDirectory() && !firstbootDir.mkdirs())
            throw new IOException("Failed to create " + firstbootDir.getAbsolutePath());
        File firstbootScript = new File(firstbootDir, "firstboot.sh");
        writeTextFile(firstbootScript, DebianScripts.generateFirstBootScript());
        setExecutable(firstbootScript);

        // Make the termux prefix reachable from inside the guest with its original absolute
        // path, so host scripts (shebangs like #!/data/data/com.termux/files/usr/bin/sh) work.
        File guestDataDir = new File(rootfsDir, "data/data/com.termux");
        if (!guestDataDir.exists()) {
            File[] parents = new File[]{guestDataDir.getParentFile(),
                guestDataDir.getParentFile() != null ? guestDataDir.getParentFile().getParentFile() : null};
            for (File parent : parents) {
                if (parent != null && !parent.isDirectory() && !parent.mkdirs())
                    throw new IOException("Failed to create " + parent.getAbsolutePath());
            }
            try {
                android.system.Os.symlink("/termux", guestDataDir.getAbsolutePath());
            } catch (android.system.ErrnoException e) {
                throw new IOException("Failed to create the guest /data/data/com.termux symlink: " + e.getMessage());
            }
        }

        // Shared cache directory (clipboard exchange with the guest tools).
        File cacheDir = new File(DebianProotConstants.DEBIAN_CACHE_DIR_PATH);
        if (!cacheDir.isDirectory() && !cacheDir.mkdirs())
            throw new IOException("Failed to create " + cacheDir.getAbsolutePath());
    }

    /** Run the firstboot provisioning script as fake root through proot. */
    private static void runFirstBoot(@NonNull Activity activity, @NonNull File rootfsDir) throws Exception {
        DebianSetupProfileManager.Profile profile = DebianSetupProfileManager.getProfile(activity);

        List<String> command = new ArrayList<>();
        command.add(DebianProotConstants.PROOT_HOST_BIN_PATH);
        command.addAll(DebianScripts.buildProotArguments(
            DebianProotConstants.DEBIAN_ROOTFS_DIR_PATH, "/root",
            DebianProotConstants.DEBIAN_DISTRO_DIR_PATH + "/etc/resolv.conf",
            DebianProotConstants.DEBIAN_DISTRO_DIR_PATH + "/etc/hosts", true));
        command.add("/bin/bash");
        command.add(DebianProotConstants.GUEST_FIRSTBOOT_SCRIPT_PATH);

        ProcessBuilder builder = new ProcessBuilder(command);
        Map<String, String> environment = builder.environment();
        environment.put("PROOT_TMP_DIR", DebianProotConstants.PROOT_TMP_DIR_PATH);
        environment.put("LD_LIBRARY_PATH", DebianProotConstants.PROOT_HOST_LIB_DIR_PATH);
        environment.put("HOME", "/root");
        environment.put("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
        environment.put("FB_USERNAME", profile.username);
        if (profile.fullName != null) environment.put("FB_FULL_NAME", profile.fullName);
        environment.put("FB_HOSTNAME", profile.hostname);
        if (profile.password != null && !profile.password.isEmpty())
            environment.put("FB_PASSWORD", profile.password);

        builder.redirectErrorStream(true);
        Process process = builder.start();

        ByteArrayOutputStream output = new ByteArrayOutputStream();
        InputStream processOutput = process.getInputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = processOutput.read(buffer)) != -1)
            output.write(buffer, 0, read);

        boolean finished = process.waitFor(FIRSTBOOT_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
        if (!finished) {
            process.destroyForcibly();
            throw new IOException("First boot provisioning timed out");
        }

        String outputString = output.toString("UTF-8");
        Logger.logInfo(LOG_TAG, "First boot output:\n" + outputString);

        int exitCode = process.exitValue();
        if (exitCode != 0)
            throw new IOException("First boot provisioning failed with exit code " + exitCode + ":\n" + outputString);

        if (!new File(DebianProotConstants.DEBIAN_FIRSTBOOT_MARKER_PATH).createNewFile())
            throw new IOException("Failed to write firstboot marker");

        // The password now lives in the guest /etc/shadow only.
        DebianSetupProfileManager.clearPassword(activity);
    }

    /** Install the login wrapper that replaces the classic termux login binary. */
    private static void writeLoginWrapper(@NonNull Activity activity, @NonNull File rootfsDir) throws IOException {
        boolean seccompWorks = testProotSeccomp(rootfsDir);
        String noSeccompLine = seccompWorks ? "" : "export PROOT_NO_SECCOMP=1\n";
        if (!seccompWorks)
            Logger.logInfo(LOG_TAG, "proot seccomp filters unavailable on this kernel; using PROOT_NO_SECCOMP=1");

        DebianSetupProfileManager.Profile profile = DebianSetupProfileManager.getProfile(activity);
        String wrapper = DebianScripts.generateLoginWrapper(profile.username, noSeccompLine);
        File wrapperFile = new File(DebianProotConstants.DEBIAN_LOGIN_WRAPPER_PATH);
        File oldWrapper = new File(DebianProotConstants.DEBIAN_LOGIN_WRAPPER_PATH + ".termux-backup");
        if (wrapperFile.exists() && !oldWrapper.exists()) {
            com.termux.shared.errors.Error moveError = com.termux.shared.file.FileUtils.moveRegularFile("login wrapper backup",
                DebianProotConstants.DEBIAN_LOGIN_WRAPPER_PATH, oldWrapper.getAbsolutePath(), true);
            if (moveError != null)
                Logger.logWarn(LOG_TAG, "Failed to back up the original login binary: " + moveError);
        }
        writeTextFile(wrapperFile, wrapper);
        setExecutable(wrapperFile);
    }

    /** Test whether proot can run a trivial guest command with seccomp filters enabled. */
    private static boolean testProotSeccomp(@NonNull File rootfsDir) {
        try {
            List<String> command = new ArrayList<>();
            command.add(DebianProotConstants.PROOT_HOST_BIN_PATH);
            command.addAll(DebianScripts.buildProotArguments(
                DebianProotConstants.DEBIAN_ROOTFS_DIR_PATH, "/",
                DebianProotConstants.DEBIAN_DISTRO_DIR_PATH + "/etc/resolv.conf",
                DebianProotConstants.DEBIAN_DISTRO_DIR_PATH + "/etc/hosts", true));
            command.add("/bin/true");

            ProcessBuilder builder = new ProcessBuilder(command);
            Map<String, String> environment = builder.environment();
            environment.put("PROOT_TMP_DIR", DebianProotConstants.PROOT_TMP_DIR_PATH);
            environment.put("LD_LIBRARY_PATH", DebianProotConstants.PROOT_HOST_LIB_DIR_PATH);
            builder.redirectErrorStream(true);

            Process process = builder.start();
            consumeStream(process.getInputStream());
            if (!process.waitFor(30, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                return false;
            }
            return process.exitValue() == 0;
        } catch (Exception e) {
            Logger.logWarn(LOG_TAG, "proot seccomp test failed: " + e.getMessage());
            return false;
        }
    }

    private static void consumeStream(@NonNull InputStream stream) throws IOException {
        byte[] buffer = new byte[8192];
        while (stream.read(buffer) != -1) {
            // Drain.
        }
        stream.close();
    }

    /** Best effort permission fixup of the extracted rootfs (the termux bootstrap equivalent). */
    private static void fixRootfsPermissions(@NonNull File rootfsDir) {
        for (String path : new String[]{"bin", "usr/bin", "usr/sbin", "usr/local/bin", "sbin"}) {
            File dir = new File(rootfsDir, path);
            File[] children = dir.listFiles();
            if (children == null) continue;
            for (File child : children) {
                try {
                    if (child.isFile()) {
                        com.termux.shared.file.filesystem.FileAttributes attributes =
                            com.termux.shared.file.filesystem.FileAttributes.get(child.getAbsolutePath(), false);
                        if (attributes.permissions().contains(
                            com.termux.shared.file.filesystem.FilePermission.OWNER_EXECUTE))
                            android.system.Os.chmod(child.getAbsolutePath(), 0755);
                    }
                } catch (Exception e) {
                    Logger.logWarn(LOG_TAG, "Permission fix failed for " + child.getAbsolutePath() + ": " + e.getMessage());
                }
            }
        }
    }

    private static void verifySha256(@NonNull File file, @NonNull String expectedSha256) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (Exception e) {
            throw new IOException("SHA-256 unavailable", e);
        }
        try (InputStream input = new FileInputStream(file)) {
            byte[] buffer = new byte[65536];
            int read;
            while ((read = input.read(buffer)) != -1)
                digest.update(buffer, 0, read);
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : digest.digest())
            hex.append(String.format("%02x", b));
        if (!hex.toString().equals(expectedSha256.toLowerCase()))
            throw new IOException("Checksum mismatch for " + file.getName()
                + " (expected " + expectedSha256 + ", got " + hex + ")");
    }

    @NonNull
    private static byte[] readAllBytes(@NonNull File file) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (InputStream input = new FileInputStream(file)) {
            byte[] buffer = new byte[65536];
            int read;
            while ((read = input.read(buffer)) != -1)
                output.write(buffer, 0, read);
        }
        return output.toByteArray();
    }

    private static void writeTextFile(@NonNull File file, @NonNull String content) throws IOException {
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs())
            throw new IOException("Failed to create " + parent.getAbsolutePath());
        try (FileOutputStream output = new FileOutputStream(file)) {
            output.write(content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    private static void setExecutable(@NonNull File file) throws IOException {
        try {
            android.system.Os.chmod(file.getAbsolutePath(), 0755);
        } catch (android.system.ErrnoException e) {
            if (!file.setExecutable(true, false))
                throw new IOException("Failed to make " + file.getAbsolutePath() + " executable");
        }
    }

    private static void setProgressMessage(@NonNull Activity activity, @NonNull ProgressDialog progress,
                                           final int messageId) {
        activity.runOnUiThread(() -> {
            try {
                progress.setMessage(activity.getString(messageId));
            } catch (RuntimeException ignored) {
                // Dialog already dismissed.
            }
        });
    }

    private static void showErrorDialog(@NonNull Activity activity, @NonNull String message,
                                        @NonNull Runnable whenDone) {
        if (activity.isFinishing()) return;
        try {
            new android.app.AlertDialog.Builder(activity)
                .setTitle(com.termux.R.string.debian_installer_error_title)
                .setMessage(message)
                .setNegativeButton(android.R.string.cancel, (dialog, which) -> {
                    dialog.dismiss();
                    activity.finish();
                })
                .setPositiveButton(com.termux.R.string.debian_installer_error_retry, (dialog, which) -> {
                    dialog.dismiss();
                    setupDebianProotDistro(activity, whenDone);
                })
                .show();
        } catch (android.view.WindowManager.BadTokenException ignored) {
            // Activity already dismissed.
        }
    }
}
