# Contributing

Thanks for helping. This fork targets rooted arm64 Android devices and runs Debian in a
native chroot, without systemd or Docker. See [docs/MODIFYING.md](docs/MODIFYING.md).

## Before you start

- Read `docs/MODIFYING.md`.
- Check open issues; say what you plan to change.
- Keep changes focused. One feature or fix per pull request.

## Development setup

```bash
export JAVA_HOME=/path/to/jdk-21
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The app needs an arm64 device or emulator with API 29+. Testing on a real phone is strongly
preferred; emulators hide Android's process killer and battery behaviour.

## Code style

- Kotlin, Compose, Material 3.
- Match the existing structure: `core/` for logic, `ui/` for screens, `service/` for the
  foreground service.
- Keep `ServerController` as the single source of truth for service state.
- Do not block the main thread. File and process work belongs on `Dispatchers.IO`.
- Prefer small, testable functions over large composables.

## Shell scripts

`app/src/main/assets/scripts/` runs inside Debian as root.

- Use POSIX `sh`, not bash-only syntax, unless the script explicitly runs bash.
- Set `DEBIAN_FRONTEND=noninteractive`.
- Keep `policy-rc.d` in place so apt does not try to start daemons.
- Quote paths.
- Print progress; the app streams it to the UI.

## Testing

At minimum:

1. Build a debug APK.
2. Install it on an arm64 device.
3. Install Debian and the stack on a clean install.
4. Start and stop the server; confirm ports close.
5. Force-stop the app; reopen it; confirm orphan cleanup.
6. Exercise the screen you changed.

For runtime changes, test install, default selection, restart, and uninstall.

## Commits

- Use the imperative mood: `Fix PHP socket after version switch`.
- Explain why, not just what.
- Reference issues when relevant.

## License

By contributing, you agree that your work is licensed under GPL-3.0.
