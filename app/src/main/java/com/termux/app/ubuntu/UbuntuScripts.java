package com.termux.app.debian;

import androidx.annotation.NonNull;

import com.termux.shared.termux.TermuxConstants;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Generates the shell scripts used by the Debian proot distribution:
 *
 * - the login wrapper that replaces the Termux login binary and starts Debian through proot,
 * - the first boot provisioning script (user, password, basic info, storage),
 * - the termux helper tools (termux-setup-storage, termux-open-url, copy/paste, ...) that are
 *   bind mounted into /usr/local/bin of the guest.
 */
public final class DebianScripts {

    private DebianScripts() {
    }

    /**
     * Build the argument list (without the executable itself) used for every proot invocation.
     *
     * This is where the "corrections" applied on top of a plain chroot-like proot setup live:
     * SELinux friendly flags (--kill, --link2symlink), the host mounts that make Android usable
     * from the guest, the network configuration files and the guest/home/tmp bindings.
     */
    public static java.util.List<String> buildProotArguments(@NonNull String rootfsPath,
                                                             @NonNull String guestWorkingDirectory,
                                                             @NonNull String resolvConfHostPath,
                                                             @NonNull String hostsHostPath,
                                                             boolean fakeRoot) {
        java.util.List<String> args = new java.util.ArrayList<>();
        // SELinux / kernel hardening flags used by proot-distro:
        //  --kill          -> forward termination signals to guest processes so sessions die cleanly
        //  --link2symlink  -> transparently turn hard links into symlinks, which is required on
        //                     SELinux enforced storage where hard links are not permitted
        //  --sysvipc       -> share the host SysV IPC namespace so System V resources keep working
        args.add("--kill");
        args.add("--link2symlink");
        args.add("--sysvipc");

        if (fakeRoot)
            args.add("-0");

        args.add("-r");
        args.add(rootfsPath);

        args.add("-w");
        args.add(guestWorkingDirectory);

        // Essential device and kernel interfaces of Android.
        for (String bind : new String[]{"/dev", "/proc", "/sys"})
            addBind(args, bind, null);

        // System partitions: required to run /system/bin binaries (am, pm, settings, ...) from
        // inside the guest and to let the bionic linker resolve its libraries.
        for (String bind : new String[]{"/system", "/vendor", "/odm", "/product"}) {
            // Some devices/roms do not have all partitions; proot would still mount the
            // missing ones but only existing directories are useful.
            if (!new java.io.File(bind).exists())
                continue;
            addBind(args, bind, null);
        }

        // Shared storage (SD card) so termux-setup-storage can link ~/storage to it.
        addBind(args, "/storage", null);
        addBind(args, "/sdcard", null);

        // Guest /home is the termux home directory: shared with the host app and persisted
        // across distribution reinstalls.
        addBind(args, TermuxConstants.TERMUX_HOME_DIR_PATH, DebianProotConstants.GUEST_HOME_DIR_PATH);

        // Writable tmp directory of the termux prefix.
        addBind(args, TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH, DebianProotConstants.GUEST_TMP_DIR_PATH);

        // The termux prefix is available inside the guest at /termux so the guest tools can use
        // the host binaries (termux-am-socket, sh, ...) with their original absolute paths.
        addBind(args, TermuxConstants.TERMUX_PREFIX_DIR_PATH, "/termux");

        // The cache directory is shared with the guest for things like the clipboard exchange.
        addBind(args, DebianProotConstants.DEBIAN_CACHE_DIR_PATH, "/var/cache/termux");

        // Network fixes: Android provides no usable /etc/resolv.conf inside the rootfs, so bind
        // generated files with working DNS servers and a sane hosts file over the guest copies.
        addBind(args, resolvConfHostPath, "/etc/resolv.conf");
        addBind(args, hostsHostPath, "/etc/hosts");

        return args;
    }

    private static void addBind(@NonNull java.util.List<String> args, @NonNull String hostPath, String guestPath) {
        args.add("-b");
        if (guestPath == null || guestPath.equals(hostPath))
            args.add(hostPath);
        else
            args.add(hostPath + ":" + guestPath);
    }

    /**
     * Generate the login wrapper that is installed at $PREFIX/bin/login. Every new terminal
     * session therefore boots straight into the Debian distribution instead of the termux
     * bootstrap shell.
     */
    @NonNull
    public static String generateLoginWrapper(@NonNull String username,
                                              @NonNull String noSeccompEnvLine) {
        String filesDir = TermuxConstants.TERMUX_FILES_DIR_PATH;
        return "#!/system/bin/sh\n" +
            "# Termux Debian proot login wrapper.\n" +
            "# Auto-generated by DebianProotDistroInstaller; edits will be overwritten.\n" +
            "# Failsafe sessions bypass this script and use /system/bin/sh directly.\n" +
            "\n" +
            "ROOTFS=\"" + DebianProotConstants.DEBIAN_ROOTFS_DIR_PATH + "\"\n" +
            "PROOT=\"" + DebianProotConstants.PROOT_HOST_BIN_PATH + "\"\n" +
            "PROOT_LIB=\"" + DebianProotConstants.PROOT_HOST_LIB_DIR_PATH + "\"\n" +
            "PROOT_TMP=\"" + DebianProotConstants.PROOT_TMP_DIR_PATH + "\"\n" +
            "RESOLV=\"" + DebianProotConstants.DEBIAN_DISTRO_DIR_PATH + "/etc/resolv.conf\"\n" +
            "HOSTS=\"" + DebianProotConstants.DEBIAN_DISTRO_DIR_PATH + "/etc/hosts\"\n" +
            "DEBIAN_USER=\"" + escape(username) + "\"\n" +
            "\n" +
            "if [ ! -x \"$PROOT\" ] || [ ! -f \"$ROOTFS/etc/os-release\" ]; then\n" +
            "    echo \"The Debian proot distribution is not installed.\"" + " >&2\n" +
            "    echo \"Start Termux again to install it, or run 'pkg reinstall termux-tools' to use the classic bootstrap.\" >&2\n" +
            "    exec /system/bin/sh\n" +
            "fi\n" +
            "\n" +
            "# Resolve the uid/gid of the configured user from the guest /etc/passwd.\n" +
            "DEBIAN_UID=$(grep \"^$DEBIAN_USER:\" \"$ROOTFS/etc/passwd\" 2>/dev/null | cut -d: -f3)\n" +
            "DEBIAN_GID=$(grep \"^$DEBIAN_USER:\" \"$ROOTFS/etc/passwd\" 2>/dev/null | cut -d: -f4)\n" +
            "[ -n \"$DEBIAN_UID\" ] || DEBIAN_UID=0\n" +
            "[ -n \"$DEBIAN_GID\" ] || DEBIAN_GID=100\n" +
            "\n" +
            "# 'login --root' (or -r) starts a root shell instead of the configured user.\n" +
            "AS_ROOT=0\n" +
            "if [ \"$1\" = \"--root\" ] || [ \"$1\" = \"-r\" ]; then\n" +
            "    shift\n" +
            "    AS_ROOT=1\n" +
            "fi\n" +
            "\n" +
            "if [ \"$AS_ROOT\" = \"1\" ]; then\n" +
            "    HOME_DIR=/root\n" +
            "    EXEC_ARGS=\"/bin/bash --login\"\n" +
            "else\n" +
            "    HOME_DIR=/home/$DEBIAN_USER\n" +
            "    EXEC_ARGS=\"setpriv --reuid=$DEBIAN_UID --regid=$DEBIAN_GID --init-groups /bin/bash --login\"\n" +
            "fi\n" +
            "\n" +
            "# Environment corrections for the guest (PATH, HOME, USER, LANG, ...).\n" +
            "export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin\n" +
            "export HOME=\"$HOME_DIR\"\n" +
            "export USER=\"$DEBIAN_USER\"\n" +
            "export LOGNAME=\"$DEBIAN_USER\"\n" +
            "export SHELL=/bin/bash\n" +
            "export LANG=C.UTF-8\n" +
            "export TERM=${TERM:-xterm-256color}\n" +
            "export PROOT_TMP_DIR=\"$PROOT_TMP\"\n" +
            "export LD_LIBRARY_PATH=\"$PROOT_LIB\"\n" +
            "unset LD_PRELOAD\n" +
            noSeccompEnvLine +
            "\n" +
            "PROOT_ARGS=" + buildProotArgumentLiteral("$HOME_DIR") + "\n" +
            "\n" +
            "eval \"exec \\\"$PROOT\\\" $PROOT_ARGS $EXEC_ARGS\"\n";
    }

    /** Join the proot arguments into a single shell word list (all paths are space free). */
    @NonNull
    private static String buildProotArgumentLiteral(@NonNull String workingDirectory) {
        java.util.List<String> args = buildProotArguments(
            DebianProotConstants.DEBIAN_ROOTFS_DIR_PATH,
            workingDirectory,
            DebianProotConstants.DEBIAN_DISTRO_DIR_PATH + "/etc/resolv.conf",
            DebianProotConstants.DEBIAN_DISTRO_DIR_PATH + "/etc/hosts",
            true);
        StringBuilder builder = new StringBuilder("\"");
        for (int i = 0; i < args.size(); i++) {
            builder.append(escape(args.get(i)));
            if (i < args.size() - 1)
                builder.append(" ");
        }
        return builder.append("\"").toString();
    }

    /**
     * Generate the first boot script executed as fake-root inside the guest after extraction.
     * It provisions the account configured in the setup activity (user, password, basic info),
     * sudo and the termux storage layout.
     */
    @NonNull
    public static String generateFirstBootScript() {
        return "#!/bin/bash\n" +
            "# First boot provisioning of the Termux Debian proot distribution.\n" +
            "# Runs once as fake root through proot; environment provided by the installer.\n" +
            "\n" +
            "log() { echo \"[termux-debian-firstboot] $*\"; }\n" +
            "\n" +
            "setup_storage_link() {\n" +
            "    local name=\"$1\" target=\"$2\"\n" +
            "    [ -d \"$target\" ] || return 0\n" +
            "    ln -sfn \"$target\" \"/home/$USERNAME/storage/$name\"\n" +
            "}\n" +
            "\n" +
            "USERNAME=\"${FB_USERNAME:-" + DebianProotConstants.DEFAULT_DEBIAN_USER + "}\"\n" +
            "FULLNAME=\"${FB_FULL_NAME:-}\"\n" +
            "HOSTNAME_VALUE=\"${FB_HOSTNAME:-" + DebianProotConstants.DEFAULT_DEBIAN_HOSTNAME + "}\"\n" +
            "PASSWORD=\"${FB_PASSWORD:-}\"\n" +
            "\n" +
            "# 1) User account\n" +
            "if ! id \"$USERNAME\" >/dev/null 2>&1; then\n" +
            "    if [ -n \"$FULLNAME\" ]; then\n" +
            "        useradd -m -s /bin/bash -c \"$FULLNAME\" \"$USERNAME\"\n" +
            "    else\n" +
            "        useradd -m -s /bin/bash \"$USERNAME\"\n" +
            "    fi\n" +
            "    log \"created user '$USERNAME'\"\n" +
            "else\n" +
            "    log \"user '$USERNAME' already exists\"\n" +
            "fi\n" +
            "\n" +
            "# 2) Password\n" +
            "if [ -n \"$PASSWORD\" ]; then\n" +
            "    echo \"$USERNAME:$PASSWORD\" | chpasswd\n" +
            "    log \"password configured for '$USERNAME'\"\n" +
            "fi\n" +
            "\n" +
            "# 3) Basic information: host name, gecos and machine identification\n" +
            "echo \"$HOSTNAME_VALUE\" > /etc/hostname\n" +
            "sed -i \"/127.0.1.1/d\" /etc/hosts 2>/dev/null || true\n" +
            "echo \"127.0.1.1 $HOSTNAME_VALUE $USERNAME\" >> /etc/hosts\n" +
            "if [ -n \"$FULLNAME\" ]; then\n" +
            "    chfn -f \"$FULLNAME\" \"$USERNAME\" >/dev/null 2>&1 || true\n" +
            "fi\n" +
            "\n" +
            "# 4) sudo access for the configured user (password required, as configured)\n" +
            "if [ ! -e /usr/bin/sudo ]; then\n" +
            "    apt-get install -y sudo >/dev/null 2>&1 || log \"could not install sudo automatically\"\n" +
            "fi\n" +
            "usermod -aG sudo \"$USERNAME\" 2>/dev/null || true\n" +
            "echo \"$USERNAME ALL=(ALL:ALL) ALL\" > /etc/sudoers.d/termux-user\n" +
            "chmod 440 /etc/sudoers.d/termux-user\n" +
            "\n" +
            "# 5) termux storage layout: ~/storage/{shared,downloads,...} -> /sdcard/...\n" +
            "mkdir -p \"/home/$USERNAME/storage\"\n" +
            "setup_storage_link \"shared\"     \"/sdcard\"\n" +
            "setup_storage_link \"downloads\"  \"/sdcard/Download\"\n" +
            "setup_storage_link \"dcim\"       \"/sdcard/DCIM\"\n" +
            "setup_storage_link \"pictures\"   \"/sdcard/Pictures\"\n" +
            "setup_storage_link \"music\"      \"/sdcard/Music\"\n" +
            "setup_storage_link \"movies\"     \"/sdcard/Movies\"\n" +
            "setup_storage_link \"podcasts\"   \"/sdcard/Podcasts\"\n" +
            "setup_storage_link \"audiobooks\" \"/sdcard/Audiobooks\"\n" +
            "setup_storage_link \"documents\"  \"/sdcard/Documents\"\n" +
            "chown -R \"$USERNAME:$USERNAME\" \"/home/$USERNAME\" 2>/dev/null || true\n" +
            "\n" +
            "# 6) Assorted fixes so the base rootfs behaves like a proper installation\n" +
            "chmod 1777 /tmp /var/tmp 2>/dev/null || true\n" +
            "touch /var/log/wtmp /var/log/lastlog 2>/dev/null || true\n" +
            "\n" +
            "log \"first boot provisioning finished\"\n" +
            "exit 0\n";
    }

    /**
     * Generate the termux helper tools that are bind mounted into /usr/local/bin of the guest,
     * keyed by the tool name.
     */
    @NonNull
    public static Map<String, String> generateGuestTools() {
        Map<String, String> tools = new LinkedHashMap<>();

        tools.put("termux-am", "#!/bin/bash\n" +
            "# Run the Android activity manager. On Android >= 12 SELinux usually blocks direct\n" +
            "# /system/bin/am calls from app processes, so fall back to the Termux am socket\n" +
            "# client shipped with the app.\n" +
            "if /system/bin/am \"$@\" 2>/dev/null; then\n" +
            "    exit 0\n" +
            "fi\n" +
            "if [ -x /termux/bin/termux-am ]; then\n" +
            "    exec /termux/bin/termux-am \"$@\"\n" +
            "elif [ -x /termux/bin/termux-am-socket ]; then\n" +
            "    exec /termux/bin/termux-am-socket \"$@\"\n" +
            "fi\n" +
            "/system/bin/am \"$@\"\n" +
            "exit $?\n");

        tools.put("termux-setup-storage", "#!/bin/bash\n" +
            "# Create the termux storage layout: ~/storage/{shared,downloads,dcim,...} symlinks\n" +
            "# pointing at the Android shared storage that proot bind mounts at /sdcard.\n" +
            "HOME_DIR=\"${HOME:-/root}\"\n" +
            "STORAGE_DIR=\"$HOME_DIR/storage\"\n" +
            "mkdir -p \"$STORAGE_DIR\"\n" +
            "link_dir() {\n" +
            "    local name=\"$1\" target=\"$2\"\n" +
            "    if [ -d \"$target\" ]; then\n" +
            "        ln -sfn \"$target\" \"$STORAGE_DIR/$name\"\n" +
            "    fi\n" +
            "}\n" +
            "link_dir shared     /sdcard\n" +
            "link_dir downloads  /sdcard/Download\n" +
            "link_dir dcim       /sdcard/DCIM\n" +
            "link_dir pictures   /sdcard/Pictures\n" +
            "link_dir music      /sdcard/Music\n" +
            "link_dir movies     /sdcard/Movies\n" +
            "link_dir podcasts   /sdcard/Podcasts\n" +
            "link_dir audiobooks /sdcard/Audiobooks\n" +
            "link_dir documents  /sdcard/Documents\n" +
            "link_dir external-1 /storage/emulated/1\n" +
            "echo \"Storage links created at $STORAGE_DIR\"\n" +
            "exit 0\n");

        tools.put("termux-open-url", "#!/bin/bash\n" +
            "# Open a URL in the Android browser/default handler.\n" +
            "if [ -z \"$1\" ]; then\n" +
            "    echo \"Usage: termux-open-url <url>\" >&2\n" +
            "    exit 1\n" +
            "fi\n" +
            "exec termux-am start -a android.intent.action.VIEW -d \"$1\"\n");

        tools.put("termux-open", "#!/bin/bash\n" +
            "# Open a URL or a file with the Android handlers, like the original termux-open.\n" +
            "#   termux-open [--chooser] [--content-type <type>] <url-or-file>\n" +
            "CHOOSER=0\n" +
            "CONTENT_TYPE=\n" +
            "while [ \"$#\" -gt 0 ]; do\n" +
            "    case \"$1\" in\n" +
            "        --chooser|-c) CHOOSER=1; shift ;;\n" +
            "        --content-type|--content-type=*)\n" +
            "            if [ \"$1\" = \"--content-type\" ]; then CONTENT_TYPE=\"$2\"; shift 2;\n" +
            "            else CONTENT_TYPE=\"${1#--content-type=}\"; shift; fi ;;\n" +
            "        --send|-s) ACTION=android.intent.action.SEND; shift ;;\n" +
            "        --view|-v) ACTION=android.intent.action.VIEW; shift ;;\n" +
            "        -*) echo \"Unknown option: $1\" >&2; exit 1 ;;\n" +
            "        *) URL=\"$1\"; shift ;;\n" +
            "    esac\n" +
            "done\n" +
            "ACTION=${ACTION:-android.intent.action.VIEW}\n" +
            "if [ -z \"${URL:-}\" ]; then\n" +
            "    echo \"Usage: termux-open [--chooser] [--content-type <type>] <url-or-file>\" >&2\n" +
            "    exit 1\n" +
            "fi\n" +
            "case \"$URL\" in\n" +
            "    /*)\n" +
            "        # Guest file path: rewrite to the host path served by the Termux content provider.\n" +
            "        case \"$URL\" in\n" +
            "            /home/*) HOST_PATH=\"/data/data/com.termux/files/home/${URL#/home/}\" ;;\n" +
            "            /termux/*) HOST_PATH=\"/data/data/com.termux/files/usr/${URL#/termux/}\" ;;\n" +
            "            *) HOST_PATH=\"$URL\" ;;\n" +
            "        esac\n" +
            "        HOST_PATH=$(cd \"$(dirname \"$HOST_PATH\")\" 2>/dev/null && pwd)/$(basename \"$URL\")\n" +
            "        [ -d \"$HOST_PATH\" ] && HOST_PATH=\"$HOST_PATH/\"\n" +
            "        URL=\"file://$HOST_PATH\" ;;\n" +
            "esac\n" +
            "EXTRA_ARGS=\"\"\n" +
            "[ -n \"$CONTENT_TYPE\" ] && EXTRA_ARGS=\"$EXTRA_ARGS --es content-type '$CONTENT_TYPE'\"\n" +
            "[ \"$CHOOSER\" = \"1\" ] && EXTRA_ARGS=\"$EXTRA_ARGS --ez chooser true\"\n" +
            "eval \"termux-am broadcast --user 0 -a '$ACTION' -n com.termux/.app.TermuxOpenReceiver -d '$URL' $EXTRA_ARGS\"\n");

        tools.put("termux-clipboard-set", "#!/bin/bash\n" +
            "# Write the arguments (or stdin) to the Android clipboard through the Termux app.\n" +
            "if [ \"$#\" -gt 0 ]; then TEXT=\"$*\"; else TEXT=\"$(cat)\"; fi\n" +
            "termux-am broadcast --user 0 -a com.termux.app.SET_CLIPBOARD -n com.termux/.app.TermuxClipboardReceiver --es text \"$TEXT\" >/dev/null\n" +
            "exit $?\n");

        tools.put("termux-clipboard-get", "#!/bin/bash\n" +
            "# Read the Android clipboard through the Termux app. The receiver writes the current\n" +
            " # clipboard content into the shared cache directory, which this script then prints.\n" +
            "CACHE_FILE=/var/cache/termux/clipboard.txt\n" +
            "rm -f \"$CACHE_FILE\"\n" +
            "termux-am broadcast --user 0 -a com.termux.app.GET_CLIPBOARD -n com.termux/.app.TermuxClipboardReceiver >/dev/null\n" +
            "for _ in 1 2 3 4 5 6 7 8 9 10; do\n" +
            "    [ -f \"$CACHE_FILE\" ] && break\n" +
            "    sleep 0.2\n" +
            "done\n" +
            "[ -f \"$CACHE_FILE\" ] && cat \"$CACHE_FILE\"\n" +
            "exit 0\n");

        tools.put("termux-copy", "#!/bin/bash\n" +
            "# Alias of termux-clipboard-set kept for termux compatibility.\n" +
            "exec termux-clipboard-set \"$@\"\n");

        tools.put("termux-paste", "#!/bin/bash\n" +
            "# Alias of termux-clipboard-get kept for termux compatibility.\n" +
            "exec termux-clipboard-get\n");

        tools.put("termux-info", "#!/bin/bash\n" +
            "# Display information about the Debian proot distribution and the Termux app.\n" +
            "echo \"Termux Debian proot distribution\"\n" +
            "echo \"--------------------------------\"\n" +
            "echo \"Distribution rootfs: /data/data/com.termux/files/debian/rootfs\"\n" +
            "if [ -f /etc/os-release ]; then\n" +
            "    . /etc/os-release\n" +
            "    echo \"Distribution:       $PRETTY_NAME\"\n" +
            "fi\n" +
            "echo \"User:               $(id -un) (uid $(id -u))\"\n" +
            "echo \"Home:               $HOME\"\n" +
            "echo \"Proot:              $(proot --version 2>/dev/null | head -n 1 || echo unknown)\"\n" +
            "echo \"Kernel:             $(uname -sr)\"\n" +
            "echo \"Storage:            $(df -h /sdcard 2>/dev/null | tail -n 1 || echo unavailable)\"\n" +
            "exit 0\n");

        tools.put("termux-reload-settings", "#!/bin/bash\n" +
            "# Termux styling properties are applied by the app; restarting the activity applies\n" +
            "# them again. Kept as a command for termux compatibility.\n" +
            "echo \"termux-reload-settings: settings are reloaded when the Termux activity restarts.\"\n" +
            "exit 0\n");

        return tools;
    }

    /** Generate /etc/resolv.conf content with reliable DNS servers (the network fix). */
    @NonNull
    public static String generateResolvConf() {
        return "# Generated by Termux Debian proot bootstrap\n" +
            "# Android does not provide a usable resolv.conf inside the distribution rootfs.\n" +
            "nameserver 8.8.8.8\n" +
            "nameserver 8.8.4.4\n" +
            "nameserver 1.1.1.1\n" +
            "nameserver 9.9.9.9\n" +
            "options timeout:2 attempts:4\n";
    }

    /** Generate /etc/hosts content for the guest. */
    @NonNull
    public static String generateHosts(@NonNull String hostname) {
        return "# Generated by Termux Debian proot bootstrap\n" +
            "127.0.0.1 localhost\n" +
            "::1 localhost ip6-localhost ip6-loopback\n" +
            "127.0.1.1 " + hostname + "\n";
    }

    @NonNull
    private static String escape(@NonNull String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
