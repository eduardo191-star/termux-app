package com.termux.app.debian;

import static com.termux.shared.termux.TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH;
import static com.termux.shared.termux.TermuxConstants.TERMUX_FILES_DIR_PATH;
import static com.termux.shared.termux.TermuxConstants.TERMUX_LIB_PREFIX_DIR_PATH;
import static com.termux.shared.termux.TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH;

import android.os.Build;

/**
 * Constants for the Debian proot distribution that replaces the default Termux bootstrap as the
 * user facing environment.
 *
 * How the default Termux bootstrap works (and what this distribution changes) is documented in
 * {@code docs/debian-proot-bootstrap.md}.
 */
public final class DebianProotConstants {

    private static final String LOG_TAG = "DebianProotConstants";

    /** Directory under the termux files directory that holds the whole proot distribution. */
    public static final String DEBIAN_DISTRO_DIR_PATH = TERMUX_FILES_DIR_PATH + "/debian";

    /** Rootfs of the Debian distribution (the "/" seen by the guest). */
    public static final String DEBIAN_ROOTFS_DIR_PATH = DEBIAN_DISTRO_DIR_PATH + "/rootfs";

    /** Host side directory that is bind mounted at /usr/local/bin inside the guest. */
    public static final String DEBIAN_TOOLS_BIN_DIR_PATH = DEBIAN_DISTRO_DIR_PATH + "/tools/bin";

    /** Host side directory that holds the firstboot script mounted inside the guest. */
    public static final String DEBIAN_TOOLS_SHARE_DIR_PATH = DEBIAN_DISTRO_DIR_PATH + "/tools/share";

    /** Host side cache directory shared with the guest (clipboard exchange, markers, ...). */
    public static final String DEBIAN_CACHE_DIR_PATH = DEBIAN_DISTRO_DIR_PATH + "/cache";

    /** Marker file written after a successful distribution installation. */
    public static final String DEBIAN_INSTALLED_MARKER_PATH = DEBIAN_DISTRO_DIR_PATH + "/.termux-debian-installed";

    /** Marker file written after the first boot configuration (user, password, ...) succeeded. */
    public static final String DEBIAN_FIRSTBOOT_MARKER_PATH = DEBIAN_DISTRO_DIR_PATH + "/.termux-debian-firstboot";

    /** Host side proot executable (Android/bionic build from the termux packages repository). */
    public static final String PROOT_HOST_BIN_PATH = TERMUX_BIN_PREFIX_DIR_PATH + "/proot";

    /** Host side library directory used to locate libtalloc for the host proot binary. */
    public static final String PROOT_HOST_LIB_DIR_PATH = TERMUX_LIB_PREFIX_DIR_PATH;

    /** Path of the login wrapper that replaces the Termux login binary. */
    public static final String DEBIAN_LOGIN_WRAPPER_PATH = TERMUX_BIN_PREFIX_DIR_PATH + "/login";

    /** tmp dir used by proot itself (it must be writable and local). */
    public static final String PROOT_TMP_DIR_PATH = TERMUX_TMP_PREFIX_DIR_PATH;

    /**
     * Latest stable Debian release shipped as the user facing distribution.
     * Debian 13 (trixie) is the current stable release.
     */
    public static final String DEBIAN_SUITE = "trixie";

    /** Debian suite used when downloading .deb packages (Debian 12 bookworm has .xz data tars). */
    public static final String DEBIAN_PACKAGE_SUITE = "bookworm";

    /**
     * Debian mirror that provides the most recent proot and libtalloc2 packages.
     * Debian currently ships proot 5.4.x, which is newer than any other prebuilt proot.
     */
    public static final String DEBIAN_POOL_PROOT_URL = "https://deb.debian.org/debian/pool/main/p/proot/";
    public static final String DEBIAN_POOL_LIBTALLOC_URL = "https://deb.debian.org/debian/pool/main/t/talloc/";

    /** Termux packages repository, source of the Android/bionic proot build used on the host side. */
    public static final String TERMUX_PACKAGES_INDEX_URL =
        "https://packages.termux.dev/apt/termux-main/dists/stable/main/binary-%arch%/Packages.gz";
    public static final String TERMUX_PACKAGES_POOL_URL = "https://packages.termux.dev/apt/termux-main/";

    /** Docker registry hosting the official Debian rootfs layers (debian:trixie). */
    public static final String DOCKER_AUTH_URL =
        "https://auth.docker.io/token?service=registry.docker.io&scope=repository:library/debian:pull";
    public static final String DOCKER_REGISTRY_URL = "https://registry-1.docker.io/v2/library/debian/";
    /** Anonymous fallback mirror for the same image (no auth token required). */
    public static final String DOCKER_MIRROR_REGISTRY_URL = "https://mirror.gcr.io/v2/library/debian/";

    /** Guest side paths inside the Debian rootfs. */
    public static final String GUEST_HOME_DIR_PATH = "/home";
    public static final String GUEST_TMP_DIR_PATH = "/tmp";
    public static final String GUEST_TOOLS_BIN_DIR_PATH = "/usr/local/bin";
    public static final String GUEST_FIRSTBOOT_SCRIPT_PATH = "/usr/local/share/termux/firstboot.sh";

    /** Default profile values used when the user skips the setup activity. */
    public static final String DEFAULT_DEBIAN_USER = "termux";
    public static final String DEFAULT_DEBIAN_HOSTNAME = "localhost";

    /** Termux:API and Termux:API-like broadcast actions handled by TermuxClipboardReceiver. */
    public static final String CLIPBOARD_SET_ACTION = "com.termux.app.SET_CLIPBOARD";
    public static final String CLIPBOARD_GET_ACTION = "com.termux.app.GET_CLIPBOARD";

    private DebianProotConstants() {
    }

    /** Map the Android ABI of the running device to the Debian/docker architecture tuple. */
    public static String getDockerArchitecture() {
        switch (Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "") {
            case "arm64-v8a":
                return "arm64";
            case "armeabi-v7a":
                return "arm";
            case "x86_64":
                return "amd64";
            case "x86":
                return "386";
            default:
                return "arm64";
        }
    }

    /** Map the Android ABI to the dpkg architecture used by Debian and termux packages. */
    public static String getDpkgArchitecture() {
        switch (Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "") {
            case "arm64-v8a":
                return "aarch64";
            case "armeabi-v7a":
                return "arm";
            case "x86_64":
                return "x86_64";
            case "x86":
                return "i686";
            default:
                return "aarch64";
        }
    }

    /** Guest triplet used for multiarch library paths, e.g. "aarch64-linux-gnu". */
    public static String getGuestMultiarchTriplet() {
        switch (Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "") {
            case "arm64-v8a":
                return "aarch64-linux-gnu";
            case "armeabi-v7a":
                return "arm-linux-gnueabihf";
            case "x86_64":
                return "x86_64-linux-gnu";
            case "x86":
                return "i386-linux-gnu";
            default:
                return "aarch64-linux-gnu";
        }
    }

    /** Termux packages repository index URL for the architecture of the device. */
    public static String getTermuxPackagesIndexUrl() {
        return TERMUX_PACKAGES_INDEX_URL.replace("%arch%", getDpkgArchitecture());
    }
}
