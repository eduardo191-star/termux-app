# Debian proot bootstrap (issue #6)

This document explains how the classic Termux bootstrap works, which corrections it applies
(permissions, SELinux, networking, environment) and how the new Debian proot distribution
replaces it automatically.

## How the classic Termux bootstrap works

`TermuxInstaller.setupBootstrapIfNeeded()` (app module) performs the following steps:

1. **Files directory check** – Termux can only run as the primary Android user and needs an
   accessible internal private directory (`/data/data/com.termux/files`).
2. **Staging extraction** – the bootstrap zip is embedded in the APK (native shared library
   `libtermux-bootstrap.so`) and extracted into `$HOME/usr-staging`. Binary paths (`bin/`,
   `libexec/`, apt helpers, ...) get `0700` permissions while they are written.
3. **Symlinks** – `SYMLINKS.txt` entries are replayed so `usr/bin` programs find their dynamic
   libraries and companion executables.
4. **Second stage** – `$PREFIX/etc/termux/bootstrap/termux-bootstrap-second-stage.sh` runs and
   fixes ownership-like concerns that the app uid can control (file modes, shebang rewriting,
   apt setup), after which the staging directory becomes `$PREFIX` (`.../files/usr`).
5. **SELinux** – Termux does not relabel files (impossible without `root`). Instead it relies on:
   - targeting SDK 28 so the app keeps the `untrusted_app` SELinux domain that is allowed to
     `exec()` ELF files from its own app data directory,
   - `--link2symlink`-style workarounds in proot for hard links on shared storage,
   - the `termux-am` socket client because Android >= 12 SELinux policy blocks direct
     `/system/bin/am` calls from app processes.
6. **Networking** – the termux binaries use the Android DNS resolver; `$PREFIX/etc/resolv.conf`
   is only a fallback, and name resolution works through bionic `libresolv`/`getprop`.
7. **Environment** – `TermuxShellEnvironment` writes `$PREFIX/etc/termux.env` and exports
   `PREFIX`, `HOME`, `PATH=$PREFIX/bin`, `LD_LIBRARY_PATH` (android 5 variant only), `TMPDIR`.

## What the Debian proot distribution changes

The new `com.termux.app.debian` package installs a full Debian distribution and boots every
terminal session inside it through proot. The classic bootstrap remains installed (bundled in
the APK, zero extra download) purely as host side tooling required to download and boot the
distribution — it is no longer the environment the user lands in.

### Installation (`DebianProotDistroInstaller`)

1. On first launch `DebianSetupActivity` collects the basic profile: **user name, password,
   full name and host name** (skipping falls back to a default `termux` profile). The password
   is stored only until the guest account was provisioned, afterwards it lives in the guest
   `/etc/shadow` alone.
2. The **latest stable Debian rootfs** (Debian 13 "trixie") for the device architecture is
   downloaded from the official Docker registry (`debian:trixie` layer, with
   `mirror.gcr.io` fallback) and extracted with the built in tar/gzip reader into
   `$HOME/debian/rootfs`.
3. **proot** is downloaded from two places:
   - the **newest proot packages from Debian** (`proot` 5.4.x and `libtalloc2` from
     `deb.debian.org`) are unpacked *into the guest*, and
   - the newest Android/bionic proot build from the termux packages repository (with SHA256
     verification against the apt index) is installed into `$PREFIX/bin` as the host side
     launcher, because Debian's glibc proot binary can only run *inside* the distribution.
4. The login wrapper is installed at `$PREFIX/bin/login`, replacing the classic termux login
   binary. Every new terminal session therefore boots Debian automatically — no manual
   `proot-distro` step.

The registry documents are read with the small built in JSON parser (`DebianJsonUtils`,
`DebianImageManifest`) instead of regular expressions: the official `debian` image is
published as an OCI image index whose entries nest the `platform` object (plus `annotations`),
which flat object matching cannot handle. Blob downloads follow redirects manually; both
absolute locations (registry-1.docker.io redirects to its CDN) and path absolute locations
(mirror.gcr.io redirects to `/artifacts-downloads/...`) are resolved per RFC 3986.

### Corrections applied on top of a plain proot setup

| Area | Correction |
| --- | --- |
| Permissions | Extracted binaries get their tar modes re-applied; login wrapper and guest tools are `0755`; `/tmp` is `1777`; host termux home is reused as guest `/home` so permissions never need to change. |
| SELinux | `--kill` (clean signal forwarding), `--link2symlink` (SELinux storage forbids hard links), `--sysvipc`, automatic `PROOT_NO_SECCOMP=1` fallback when the kernel/policy rejects proot's seccomp filters (detected during install). |
| Environment | Guest `PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin`, `HOME`, `USER`, `LOGNAME`, `SHELL`, `LANG=C.UTF-8`, `LD_PRELOAD` unset, `PROOT_TMP_DIR` on the private app storage. |
| Networking | Generated `resolv.conf` (1.1.1.1/8.8.8.8/...) and `hosts` files are bind mounted over the guest copies, since Android provides no usable resolver file inside a rootfs. |
| Android integration | `/dev`, `/proc`, `/sys`, `/system`, `/vendor`, `/odm`, `/product`, `/storage` and `/sdcard` are bind mounted; the termux prefix is available inside the guest both at `/termux` and via a symlink at its original absolute path, so host tools (and shebangs) keep working. |

### Termux functions inside Debian

The guest tools mounted at `/usr/local/bin` provide the termux command surface:

- `termux-setup-storage` – creates `~/storage/{shared,downloads,dcim,pictures,music,movies,
  podcasts,audiobooks,documents}` links to the bound shared storage,
- `termux-open-url`, `termux-open` (URLs and local files through the `TermuxOpenReceiver`
  content provider),
- `termux-clipboard-set` / `termux-copy` and `termux-clipboard-get` / `termux-paste` through
  the new `TermuxClipboardReceiver` broadcast of the app,
- `termux-am` wrapper that falls back from `/system/bin/am` to the termux `am` socket client
  on Android >= 12 (SELinux),
- `termux-info`, `termux-reload-settings`.

`login --root` (or `-r`) opens a root shell; the default session logs in as the configured user
with `setpriv` after `proot -0`.

## File layout

```
$HOME/debian/rootfs          Debian rootfs (guest "/")
$HOME/debian/etc             resolv.conf / hosts bind mounted into the guest
$HOME/debian/tools/bin       guest tools bind mounted at /usr/local/bin
$HOME/debian/cache           clipboard cache shared with the guest
$PREFIX/bin/proot            Android/bionic proot launcher
$PREFIX/bin/login            Debian login wrapper (replaces the termux login binary)
```
