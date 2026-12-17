# AndroidVPS Rooted

![Android 10+](https://img.shields.io/badge/Android-10%2B-3ddc84) ![Root required](https://img.shields.io/badge/root-required-orange) ![License GPL-3.0](https://img.shields.io/badge/license-GPL--3.0-blue)

**Turn a rooted Android phone into a pocket Debian server.** Debian 12 arm64 in a native chroot, managed from a Kotlin and Jetpack Compose app.

> Modified version of [AndroidVPS](https://github.com/bayurifkialghifari/android-vps) by Bayu Rifki Alghifari (Karuhun Developer), based on v0.8.1, GPL-3.0. Maintained by **rafiikysn**; not affiliated with the original author.

**[Download the latest APK](https://github.com/rafiikysn/android-vps-rooted/releases/latest)**

<!-- Screenshots: replace docs/screenshots/*.png with your own, then add them here. -->

## Features

- **Native chroot** with mounts isolated in their own namespace
- **Rootfs adoption:** reuses an existing Debian install, or downloads a fresh one
- **Web stack:** nginx or Caddy, PHP-FPM, Node.js with PM2
- **Runtimes:** PHP, Node.js, Go and Python
- **Databases:** MariaDB and PostgreSQL
- **AI tools:** one-tap Hermes Agent and 9Router
- **Remote access:** SSH, terminal and Cloudflare Tunnel
- **Reliability:** per-service auto-start and boot autostart
- **Operations:** projects, scheduled jobs, backups and an optional MCP server

## What this fork changes

| | Original | This fork |
| --- | --- | --- |
| Engine | proot | Native chroot |
| Root | Not needed | Required |
| Mount isolation | proot, no real mounts | Private mount namespace (`unshare -m`) |
| Rootfs deletion | No mount check | Refused while anything is mounted inside |
| Rootfs location | App storage | `/data/local/debian` or an existing one |
| Hermes Agent, 9Router | No | Yes |
| Start on reboot | No service.d script | Magisk, KernelSU or APatch `service.d` |

## Requirements

- Android 10 or newer, arm64
- Root through Magisk, KernelSU or APatch
- At least 1.5 GB free storage (more for AI tools)

## Getting started

1. Install the APK from [Releases](https://github.com/rafiikysn/android-vps-rooted/releases) and grant root access.
2. Use the detected Debian rootfs, or download one.
3. Install the stack, then tap **Start server**.
4. Add runtimes under **Services → Runtimes**.
5. Optional: enable **Auto-start on reboot** in Settings.

## Default ports

| Service | Port |
| --- | --- |
| nginx / Caddy | 8080 |
| Node.js | 3000 |
| SSH | 2222 |
| MariaDB | 3306 |
| PostgreSQL | 5432 |
| Hermes Agent | 8642 |
| MCP server | 8790 |
| 9Router | 20128 |

## Security

> **Use at your own risk.** This app runs as root and can damage data if something goes wrong. It comes with no warranty. Back up your device first.

**Safeguards**

- Mounts are isolated in a private namespace.
- MariaDB and PostgreSQL listen on localhost only.
- The MCP server requires a token and is closed to the network by default.
- Deleting the rootfs is refused while anything is still mounted inside it.

**Risks**

- Services run as **real root**, and a chroot is not a sandbox.
- The MCP shell tool gives AI clients a root shell. Leave it off unless needed.
- 9Router is reachable from your local network and stores API keys. Set a password and avoid public Wi-Fi.
- Hermes Agent (port 8642) is reachable from your local network. Do not use it on public Wi-Fi.
- Back up an existing rootfs before adopting it.

## Troubleshooting

| Problem | Try |
| --- | --- |
| No root prompt | Allow the app in your root manager |
| Services stop with the screen off | Disable battery optimisation for the app |
| Nothing starts after reboot | Check `<rootfs>/etc/vps/boot.log` |
| Port already in use | Stop the other program using that port |

## Build and modify

Requires JDK 21 and Android SDK 36.

```bash
git clone https://github.com/rafiikysn/android-vps-rooted.git
cd android-vps-rooted
./gradlew assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/`.

| Folder | Contents |
| --- | --- |
| `app/src/main/java/.../core/` | Server, chroot and runtime logic |
| `app/src/main/java/.../service/` | Foreground service |
| `app/src/main/java/.../ui/` | Compose screens |
| `app/src/main/assets/scripts/` | Stack and runtime installers |
| `scripts/` | Supervisor, boot, Hermes and 9Router scripts |

Pull requests are welcome; see [CONTRIBUTING.md](CONTRIBUTING.md) and the [modification guide](docs/MODIFYING.md).

## Screenshots




| **Home** | **Services** |
| :---: | :---: |
| <img src="docs/screenshots/home.jpg" width="180" alt="Home screen showing server status, system metrics, and stack installer"> | <img src="docs/screenshots/proces.jpg" width="180" alt="Services tab showing supervised processes like Hermes AI and 9Router"> |

| **Runtimes** | **Terminal** |
| :---: | :---: |
| <img src="docs/screenshots/runtime.jpg" width="180" alt="Runtimes tab for managing Go, Python, Hermes AI, and 9Router installations"> | <img src="docs/screenshots/terminal.jpg" width="180" alt="Built-in Debian bash terminal displaying system info via neofetch"> |

| **Settings** | |
| :---: | :---: |
| <img src="docs/screenshots/setting.jpg" width="180" alt="Settings screen for root access, chroot filesystem path, and device optimizations"> | |

> Screenshots are from a rooted Redmi 10C running LineageOS (Android 17).




## Credits and license

- Original app: [AndroidVPS](https://github.com/bayurifkialghifari/android-vps), © 2026 Karuhun Developer
- [Homedroid](https://github.com/sudiptacmd/homedroid), [libsu](https://github.com/topjohnwu/libsu), [cloudflared](https://github.com/cloudflare/cloudflared)
- [Hermes Agent](https://github.com/NousResearch/hermes-agent) by Nous Research, and 9Router

Licensed under [GPL-3.0](LICENSE). Modifications © 2026 rafiikysn. No warranty. See [NOTICE](NOTICE) and [CHANGELOG.md](CHANGELOG.md).
