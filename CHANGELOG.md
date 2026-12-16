# Changelog

All notable changes to AndroidVPS are documented here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and the project uses
[Semantic Versioning](https://semver.org/).

## [1.0.0] - 2026-12-16

First release of the rooted fork by rafiikysn, modified from AndroidVPS v0.8.1. Entries
below 1.0.0 are the original project's history.

Rooted-only release. The proot engine is gone: Debian now runs in a native chroot with real
root from Magisk/KernelSU/APatch, on the tree you already have.

### Changed

- **proot → chroot.** `Proot.kt`, `libproot.so` and `libproot-loader.so` are removed.
  `core/Chroot.kt` builds `chroot` commands, `core/Root.kt` wraps libsu
  (`requestRoot`/`exec`/`killTree`), `core/MountManager.kt` mounts `proc`/`sys`/`dev`/`dev/pts`
  inside `unshare -m`, and `core/ServiceLock.kt` owns `chroot.pid`.
- **Rootfs is adopted, not downloaded.** The path lives in `filesDir/rootfs_config.json`
  (`rootfs_path`). `/data/local/debian` is adopted silently when valid; other candidates
  (`/data/local/ubuntu`, `/data/local/arch`, `chroot-distro`, Termux proot-distro roots, the
  old app-private tree) are offered in a dialog. Downloading only happens when nothing exists.
  Nothing is ever created under `/data/local/vps`.
- **One supervisor instead of per-service runners.** `ServerService` starts
  `unshare -m` → mounts → `chroot … /etc/vps/start-all.sh`, which starts the services marked
  `=1` in `services.conf`, writes `run/<id>.pid`, and stays alive to keep the namespace (and
  therefore the mounts) up. Stop kills the whole process group and clears the pid files.
- **Status comes from the device, not from preferences.** `core/Probe.kt` reads the tree,
  `/proc/<pid>` and listening ports on every refresh; the UI shows Not installed /
  Installed-stopped / Running from that. A tree started by `/data/adb/service.d` is detected
  as Running and is not started twice.
- **Python runtime** now installs Debian's `python3` + `python3-venv` + `python3-pip` and is
  marked in `/root/.avps/python.version`, with Set default / Remove wired up.

### Added

- **Hermes AI (Nous Research)** runtime card and `scripts/install_hermes.sh`: python3 + venv
  + pip + build tools, checkout in `/opt/hermes`, venv at `/opt/hermes/venv`, version marker,
  `hermes=1` in `services.conf`, supervised entry on port 8642
  (`hermes serve --host 0.0.0.0 --port 8642`).
- **9Router** runtime card and `scripts/install_9router.sh`: Node.js/npm prepared when missing
  (nvm PATH included), `npm install -g 9router`, binary + version verified, data kept in
  `/opt/9router/data`, listens on `0.0.0.0:20128`, supervised entry + copyable endpoint in the
  Processes tab.
- **Per-service Auto-start switches** in Processes, written straight to
  `$ROOTFS/etc/vps/services.conf`.
- **Boot autostart** in Settings: writes `/data/adb/service.d/vps_autostart.sh` with the active
  rootfs path baked in, waits out file-based encryption, checks `chroot.pid`, then mounts and
  launches the supervisor; OFF removes the hook and the flag.
- **Streaming install dialog** with a progress bar and the chroot log for every runtime
  install.
- `scripts/start-all.sh`, `scripts/ctl.sh`, `scripts/vps_autostart.sh` — bundled as assets by
  a Gradle copy task and installed into `/etc/vps` on every start.

### Security

- Deleting or replacing the rootfs is refused while anything is still mounted inside it, so
  shared storage cannot be wiped by accident.

### Notes

- Android-side scripts (`vps_autostart.sh`) use `#!/system/bin/sh`; the scripts that run
  *inside* Debian (`start-all.sh`, `ctl.sh`, the installers) use `#!/bin/bash`, because
  `/system/bin/sh` does not exist in the chroot and they need bash features.
- The terminal tab drives a real PTY through the granted `su` binary (libsu 5's core module
  has no duplex stream); every other command goes through libsu.

## [0.8.1] - 2026-12-15

### Fixed

- **Python venv on shared storage.** `python3 -m venv .venv` failed with
  `[Errno 13] Permission denied: 'lib' -> '.venv/lib64'` because Android shared storage does
  not support symlinks. For shared projects, `.venv` and `venv` now live in app storage and
  are bind-mounted into the project, so venv works without moving the project.
- **npm install on shared storage.** `npm install` failed with `EACCES` while creating
  `node_modules/.bin` symlinks. `node_modules` for shared projects is now kept in app
  storage and bind-mounted into the project.
- Removing a project also removes its internal dependency folder; backups skip `.venv` and
  `venv` like they already skipped `node_modules`.

### Added

- **Project terminal.** Each project card has a **Terminal** action that opens a PTY shell
  in the project folder with the same `PATH`, `PORT`, `HOST`, `NODE_ENV`, and `PHP_BIN` as
  the project process. Use it for `npm install`, creating a venv, or entering a bot token
  interactively. Closing it kills only that project shell.

### Changed

- App version is now 0.8.1 (versionCode 12).
- Project cards on shared storage note that dependency folders are kept in app storage.

## [0.8.0] - 2026-12-12

### Added

- **MCP server.** Settings → MCP server exposes a Model Context Protocol endpoint over
  HTTP at `POST /mcp` using JSON-RPC 2.0. It is off by default, binds to loopback unless
  **Allow LAN access** is on, and requires a bearer token stored in EncryptedSharedPreferences.
- Tools cover server status, supervised services, projects and their logs, scheduled jobs,
  and start/stop actions for services, projects, and the whole stack. **Shell command tool**
  adds a `run_command` tool that executes as root inside Debian; it is hidden until enabled.
- Settings → MCP server shows the endpoint, port (1024–65535), LAN and shell toggles, and
  buttons to copy or rotate the token.
- Docs: [docs/mcp.md](docs/mcp.md) covers transport, client setup, the tool table, and
  security limits.

### Changed

- MCP restarts automatically when the port, LAN mode, or enabled state changes, and resumes
  on app start when it is enabled.
- App version is now 0.8.0 (versionCode 11).

### Notes

- The MCP transport is plain HTTP. Do not publish the port through Cloudflare Tunnel or a
  public reverse proxy; enable LAN access only on a network you trust.
- Connected clients have the same privileges as the app, with no per-call confirmation
  dialog. Treat the token like an SSH key.

## [0.7.0] - 2026-12-12

### Added

- **Projects on shared storage.** New projects can be created at
  `/storage/emulated/0/AndroidVPS/projects/<slug>` instead of app-private storage. The folder
  is bind-mounted into Debian at `/mnt/projects/<slug>` and both paths are shown on the
  project card. Android 11+ uses the All files access permission; the project dialog offers
  the system grant when it is missing.
- Backups include shared projects, and restore moves them back into `/mnt/projects` after
  importing the manifest. The manifest now records each project's storage location.
- **Terminal ANSI rendering.** Colours, bold, dim, italic, underline, inverse, and
  strikethrough are rendered instead of stripped. 16, 256, and true-colour SGR sequences are
  supported.
- Terminal toolbar actions: copy the whole transcript, hide the keyboard, and restart the
  session. Output is selectable for partial copies.
- Terminal key row adds Ctrl D, Ctrl Z, Ctrl L, Home, End, PgUp, PgDn, Paste, A−, and A+.
  The font size is configurable from 9–22 sp and persisted.
- The terminal follows new output only while it is scrolled to the bottom.

### Changed

- Progress output that uses `\r` now rewrites the current line; `\b` deletes a character.
- Project manifest import validates slugs and only accepts `/root/projects/<slug>` or
  `/mnt/projects/<slug>` paths.
- App version is now 0.7.0 (versionCode 10).

### Notes

- Shared storage is opt-in at creation time. The location cannot be changed in place; create
  a new project to move files between app and shared storage.
- See [docs/projects.md](docs/projects.md), [docs/terminal.md](docs/terminal.md), and
  [docs/backup.md](docs/backup.md) for details.

## [0.6.0] - 2026-12-02

### Added

- **Signed release APK.** The release workflow now decodes the release keystore from
  GitHub secrets and builds `androidvps-v<version>.apk` with a dedicated 4096-bit RSA key
  instead of publishing a debug-signed fallback.
- Local release builds read the gitignored `keystore.properties`, so
  `./gradlew assembleRelease` produces the same signed APK outside CI.
- The signing certificate SHA-256 fingerprint is
  `2F:7D:A9:80:3A:74:D9:88:C6:4B:51:F5:EF:44:92:6F:0C:EB:99:F0:C8:E8:1B:E8:66:47:09:38:5F:0E:E7:BD`.

### Changed

- App version is now 0.6.0 (versionCode 9).

### Notes

- This is the first signed build. Installs from v0.5.0 or older are debug-signed, so they
  cannot be upgraded in place. Export diagnostics and a project backup, uninstall the old
  app, then install v0.6.0. Uninstalling deletes Debian, projects, and databases.
- Back up `keystore/release.jks` and `keystore.properties` somewhere safe. Losing them
  prevents future updates to the installed app.

## [0.5.0] - 2026-12-02

### Added

- **PostgreSQL is now supervised** like the rest of the stack. Install it from Runtimes and
  it starts and stops with the server on `127.0.0.1:5432`.
- The installer initializes the cluster directly with `initdb` as the `postgres` user,
  writes the loopback configuration, starts PostgreSQL once to create an `avps` superuser,
  and stores its credentials in `/root/.avps/postgres.cnf` (mode 600). `/root/.pgpass`
  lets `psql` connect without a password prompt.
- proot now runs with `--sysvipc`, which provides the System V shared memory and semaphores
  PostgreSQL needs on Android.
- PHP installs bundle `php-pgsql`, so PDO can reach PostgreSQL from projects.
- Diagnostics export now includes MariaDB/PostgreSQL install and cluster state.

### Changed

- PostgreSQL shows as **Working** instead of beta in the runtime list and documentation.
- Accessibility: segmented tabs expose a tab role, icon buttons and toggles have
  descriptive labels for TalkBack, primary touch targets are at least 48 dp, and tab
  labels no longer clip at larger system font sizes.
- App version is now 0.5.0 (versionCode 8).

### Notes

- MySQL 8 was evaluated and deferred: Oracle's MySQL APT repository publishes only
  `amd64`/`i386` packages for Debian, so there is no supported arm64 install path for
  Android devices. MariaDB remains the MySQL-compatible option.
- Releases stay debug-signed for now. The signing pipeline is deferred until a release
  keystore is available, because changing signatures forces a reinstall.

## [0.4.1] - 2026-12-02

### Added

- **Scheduled jobs**: a new Services → Schedules tab runs cron commands inside Debian.
  Each job has a name, a five-field cron schedule, a command, and a working directory.
  Presets cover every minute, every five minutes, hourly, daily, weekly, and monthly.
- Jobs can be paused, run on demand, and inspected through a per-job output log.
- Debian's `cron` package is installed on demand and supervised with the rest of the stack;
  it starts and stops with the server and rereads `/etc/cron.d` automatically.
- `cron` is part of the stack installer for new installs.

### Changed

- App version is now 0.4.1 (versionCode 7).

## [0.4.0] - 2026-12-02

### Added

- Disk usage per project, measured with `du` inside Debian, plus a total on the Projects
  header.
- Size-based log rotation for worker and nginx logs (2 MB per file, one previous file kept).
- Project manifest export and import in Settings → Projects.
- Backup and restore in Settings → Backups: one `.tar.gz` with project folders, the manifest,
  and MariaDB dumps. `node_modules`, `vendor`, and `.git` are skipped; restore merges files and
  reimports the manifest.

### Fixed

- SSH key authentication failed with `Permission denied (publickey)` because sshd's
  `StrictModes` check rejects an `authorized_keys` owned by the Android app uid under proot.
  sshd now runs with `StrictModes=no`.

### Changed

- App version is now 0.4.0 (versionCode 6).

## [0.3.1] - 2026-12-02

### Added

- PHP installs now bundle Composer: every `php<version>` install runs the checksum-verified
  Composer installer, so `composer` is ready for Laravel and other projects.
- **Use this tunnel for the connector** reads the selected tunnel's token through the Cloudflare
  API and restarts `cloudflared` with it, instead of copying the token from the dashboard.
- The tunnel list refreshes every 15 seconds while the Tunnel screen is open, so connector
  status no longer stays stuck on an old `down` snapshot.

### Changed

- App version is now 0.3.1 (versionCode 5).

## [0.3.0] - 2026-12-02

### Added

- Cloudflare route management from the app: connect a scoped API token, pick the tunnel,
  and edit hostname → local port routes without opening the dashboard.
- Tunnel ingress is read from Cloudflare and written back on **Apply routes**, so existing
  dashboard routes appear in the app and are preserved.
- DNS CNAME records are created, updated, and removed automatically for each route.
- Per-route **Test** probes the local port and the public HTTPS hostname.
- Multiple hostnames can point at the same project port.
- The API token is stored in EncryptedSharedPreferences and is never written to logs.

### Changed

- The Tunnel screen now has a connector-token panel and a separate route-management panel.
- Removed routes delete their Cloudflare DNS record on the next apply.
- Database and admin ports (`2019`, `3306`, `5432`) are rejected by route validation.
- App version is now 0.3.0 (versionCode 4).

## [0.2.1] - 2026-12-02

### Added

- Base CLI tools in the stack: `sudo`, `curl`, `wget`, `nano`, `git`, `unzip`, `zip`,
  `xz`, `less`, and `procps`.
- Screenshots of every main screen in `README.md`.

### Changed

- App version is now 0.2.1 (versionCode 3).

## [0.2.0] - 2026-12-02

### Added

- Runtime manager UI with install, remove, and default selection.
- PHP multi-version support through the Sury repository.
- Node versions through nvm, with PM2 installed on the first version.
- Go through official arm64 tarballs in a GVM-style layout.
- Optional Python through uv.
- Caddy as an alternative web server.
- MariaDB, PostgreSQL, OpenSSH, and Supervisor installers.
- SSH server toggle, configurable port, and optional password authentication.
- System metrics: CPU, RAM, swap, storage, network rates and totals.
- 60-second CPU sparkline and process count.
- Project manager: create PHP, static, Node, Python, Go, and worker projects with a
  runtime version, port, and process mode.
- Generated nginx and Caddy vhosts per site project, reloaded without restarting.
- Direct process mode for Node, Python, and Go projects.
- PM2 mode for Node projects using the versioned `pm2-runtime`.
- Supervisor mode for workers, with generated program blocks, restart policy, and logs.
- Project editing: change name, version, mode, port, web root, and start command in place.
  Saving stops the old process tree and starts the new configuration; workers are
  restarted through `supervisorctl` so the new command takes effect immediately.
- Custom project commands with `{port}`, `{host}`, `{webroot}`, and `PHP_BIN`, including
  `npm run dev`, `pnpm run dev`, and `php artisan serve`.
- Runtime installs scroll to the live operation log and show which version is installing.
- PHP 8.5 and 8.6 in the version catalog.
- Depth-1 `git clone` into a new project folder.
- Six-tab layout with a dedicated Projects screen.
- In-app update check against GitHub Releases, with APK size, progress, SHA-256
  verification, and a system installer hand-off.
- Changelog viewer in Settings, fetched from GitHub with a bundled offline fallback.
- MariaDB database manager: create and drop databases and app users, generate passwords,
  and copy connection URLs.
- HTTP health probes on project cards, showing the status code and latency.
- MariaDB local admin bootstrap, because Debian's `unix_socket` root login cannot work
  through proot's uid mapping.
- English product, design, Android, terminal, runtime, project, tunnel, build, and
  troubleshooting documentation.
- GitHub Actions CI and tag-release workflows.

### Changed

- nginx now reaches PHP through a stable socket symlink, so switching the default PHP
  version does not require editing nginx.
- PHP-FPM runs with `-R` because proot reports uid 0.
- The terminal hides the bottom navigation bar while the keyboard is open.
- The terminal input uses a single `imePadding()` and brings itself into view on focus.
- The About screen now states the correct proot license (GPL-2.0-or-later).
- Services now has Processes, Runtimes, and Databases segments.
- Removing MariaDB or PostgreSQL no longer runs `apt-get autoremove`, which could delete
  unrelated packages such as PHP extensions.
- App version is now 0.2.0 (versionCode 2).

### Fixed

- Keyboard dead space in the terminal.
- Stale PHP socket after changing the default version.
- Services not stopping their whole process tree.
- Orphan processes surviving a force-stop, including proot tracees whose `/proc` status is
  hidden.
- A stopped project leaving its port bound by an old process.
- PHP-FPM refusing to start as root.
- CPU and network metrics being unavailable because Android blocks `/proc/stat` and
  `/proc/net/dev`.
- MariaDB `Access denied for user 'root'@'localhost'` under proot.
- MariaDB installs not appearing in Services until the app restarted.

## [0.1.0] - 2026-12-02

### Added

- Initial public release.
- Debian 12 arm64 installation.
- nginx, PHP 8.2, Node.js, SQLite stack.
- Optional MariaDB.
- Foreground service with wake locks.
- Terminal with a real PTY.
- Cloudflare Tunnel token mode.
- Diagnostics export.
- GPL-3.0 license and third-party notices.

[Unreleased]: https://github.com/bayurifkialghifari/android-vps/compare/v0.2.1...HEAD
[0.2.1]: https://github.com/bayurifkialghifari/android-vps/releases/tag/v0.2.1
[0.2.0]: https://github.com/bayurifkialghifari/android-vps/releases/tag/v0.2.0
[0.1.0]: https://github.com/bayurifkialghifari/android-vps/releases/tag/v0.1.0
