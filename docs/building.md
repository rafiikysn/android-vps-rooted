# Building

## Requirements

- JDK 21
- Android SDK with platform 36 and build-tools 36
- Gradle 8.14.3 (the wrapper is included)
- An arm64 Android device or emulator for testing

`local.properties` must point at the SDK:

```properties
sdk.dir=C\:\\Users\\you\\AppData\\Local\\Android\\Sdk
```

## Debug build

PowerShell:

```powershell
$env:JAVA_HOME = "C:\path\to\jdk-21"
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
.\gradlew.bat assembleDebug
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

Bash:

```bash
export JAVA_HOME=/path/to/jdk-21
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The APK is about 74 MB because it bundles cloudflared.

## Release build

Create `keystore.properties` in the project root (gitignored):

```properties
storeFile=keystore/release.jks
storePassword=...
keyAlias=androidvps
keyPassword=...
```

Then:

```bash
./gradlew assembleRelease
```

`app/build.gradle.kts` reads `keystore.properties` from the project root. If any of the
four values are missing, the release build is unsigned. CI uses the same values passed as
`ANDROIDVPS_*` environment variables, so the local and CI APKs use the same certificate.
See `.github/workflows/release.yml`.

## Native binaries

The following file must exist:

```
app/src/main/jniLibs/arm64-v8a/libcloudflared.so
```

It comes from [cloudflared](https://github.com/cloudflare/cloudflared). It is a real executable
named `lib*.so` so Android extracts it to `nativeLibraryDir`.

## CI

`.github/workflows/ci.yml` builds a debug APK on every push and pull request, and uploads
it as an artifact.

`.github/workflows/release.yml` runs on tags matching `v*`:

- if signing secrets exist, it builds a signed release APK;
- otherwise it falls back to a debug APK;
- it creates a GitHub release and attaches the APK.

### Signing secrets

| Secret | Value |
| --- | --- |
| `KEYSTORE_BASE64` | Base64 of the keystore file |
| `KEYSTORE_PASSWORD` | Keystore password |
| `KEY_ALIAS` | Key alias |
| `KEY_PASSWORD` | Key password |

Generate a keystore (PKCS#12 uses the same password for the store and the key):

```bash
keytool -genkeypair -v \
  -keystore keystore/release.jks \
  -alias androidvps \
  -keyalg RSA -keysize 4096 -validity 10000 \
  -storetype PKCS12 -storepass "$STORE_PASSWORD" -keypass "$STORE_PASSWORD" \
  -dname "CN=AndroidVPS, OU=Mobile, O=Karuhun Developer, L=Jakarta, C=ID"
```

Base64 encode it:

```bash
base64 -w0 keystore/release.jks > keystore.b64
gh secret set KEYSTORE_BASE64 < keystore.b64
gh secret set KEYSTORE_PASSWORD
gh secret set KEY_ALIAS
gh secret set KEY_PASSWORD
```

Keep the keystore and passwords somewhere safe. Losing them means future releases cannot
update an installed app.

Verify a signed APK:

```bash
# Linux or macOS
"$ANDROID_HOME/build-tools/36.0.0/apksigner" verify --print-certs \
  app/build/outputs/apk/release/app-release.apk

# Windows
& "$env:ANDROID_HOME\build-tools\36.0.0\apksigner.bat" verify --print-certs `
  app\build\outputs\apk\release\app-release.apk
```

Changing the signing key forces every installed user to uninstall the old app first.

## Project layout

```
app/src/main/java/com/karuhundeveloper/androidvps/
├── core/
│   ├── Paths.kt              storage layout
│   ├── Chroot.kt             chroot command builder
│   ├── Rootfs.kt             download and unpack Debian
│   ├── Tar.kt                safe tar extractor
│   ├── Proc.kt               process-tree helpers
│   ├── TerminalSession.kt    PTY shell
│   ├── Metrics.kt            CPU/RAM/disk/network sampler
│   ├── Settings.kt           non-secret preferences
│   ├── RuntimeManager.kt     install/discover runtimes
│   └── ServerController.kt   state, services, supervision
├── service/ServerService.kt  foreground service
└── ui/                       Compose screens and components
```
