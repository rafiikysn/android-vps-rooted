# Modification guide

Paths below are relative to `app/src/main/java/com/karuhundeveloper/androidvps/`.

## Where things live

| Task | Start here |
| --- | --- |
| Service state and supervision | `core/ServerController.kt` |
| Foreground service | `service/ServerService.kt` |
| Chroot, mounts and root shell | `core/Chroot.kt`, `core/MountManager.kt`, `core/Root.kt` |
| Boot hook and service config | `core/VpsFiles.kt`, `scripts/` (repo root) |
| Runtime install and detection | `core/RuntimeManager.kt`, `app/src/main/assets/scripts/runtime.sh` |
| Screens | `ui/screens/` |

## Adding a runtime or service

1. Write an idempotent install script that prints its progress.
2. Register detection and install/remove in `RuntimeManager.kt`.
3. Register the process and port in `ServerController.kt`.
4. Add the card in `ui/screens/ServicesScreen.kt`.
5. Check that the port is free: 3000, 3306, 5432, 8080, 8642, 8790, 20128, 2222.

## Rules

- Mount only inside `unshare -m`, never in the host namespace.
- Read the rootfs path from `filesDir/rootfs_config.json`; do not hardcode it.
- Run root commands through libsu.
- Scripts use LF line endings. Host scripts use `#!/system/bin/sh`; scripts run inside Debian use `#!/bin/bash`.
- Never delete or overwrite an adopted rootfs without asking.

## If you publish your own fork

- Change `applicationId` in `app/build.gradle.kts`.
- Change the repository URLs in `core/Updater.kt` and `ui/screens/SettingsScreen.kt`, or in-app updates will pull the original app.
- Sign with your own keystore (see [building.md](building.md)).
- Keep `LICENSE` and the existing copyright notices, mark your changes with a date, and publish the source for every APK you release.
