# Building the watch app (Linux, macOS, Windows)

You can build with Android Studio (§4) or from the command line alone (§1–3). Either way you need:

| Component | Version | Notes |
|---|---|---|
| **JDK** | 17 or newer to *launch* Gradle | The build itself runs on a **JetBrains JDK 21**, which Gradle downloads automatically the first time. That choice is pinned in `gradle/gradle-daemon-jvm.properties`. |
| **Gradle** | 9.4.1 | Comes with the wrapper (`./gradlew`). Do not install Gradle separately. |
| **Android SDK** | platform `android-36`, `build-tools;36.0.0`, `platform-tools` | Android Studio installs these, or use the command-line tools. |
| Disk / network | about 4 GB; internet on the first build | Gradle downloads the Android Gradle Plugin (AGP 9.2.1), the dependencies and the JDK. |

The first build takes 2–5 minutes. Later builds take seconds.

## 1. Install a JDK and the Android command-line tools

### Linux (Debian/Ubuntu; other distributions are similar)

```bash
sudo apt install openjdk-21-jdk unzip        # any JDK >= 17 works
export ANDROID_HOME=$HOME/Android/Sdk
mkdir -p $ANDROID_HOME/cmdline-tools
# Download "Command line tools only" for Linux from
#   https://developer.android.com/studio#command-line-tools-only
unzip commandlinetools-linux-*_latest.zip -d $ANDROID_HOME/cmdline-tools
mv $ANDROID_HOME/cmdline-tools/cmdline-tools $ANDROID_HOME/cmdline-tools/latest
export PATH=$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$PATH
```

To run `adb` against a watch over USB, add udev rules: `sudo apt install android-sdk-platform-tools-common`, or the equivalent on your distribution.

### macOS (Intel or Apple Silicon, with Homebrew)

```bash
brew install openjdk@21
brew install --cask android-commandlinetools
export JAVA_HOME=$(brew --prefix openjdk@21)/libexec/openjdk.jdk/Contents/Home
export ANDROID_HOME=$HOME/Library/Android/sdk
export PATH=$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$PATH
alias sdkmanager="$(brew --prefix)/share/android-commandlinetools/cmdline-tools/latest/bin/sdkmanager --sdk_root=$ANDROID_HOME"
```

### Windows 10/11 (PowerShell)

```powershell
winget install EclipseAdoptium.Temurin.21.JDK
# Download "Command line tools only" for Windows from
#   https://developer.android.com/studio#command-line-tools-only
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
New-Item -ItemType Directory -Force "$env:ANDROID_HOME\cmdline-tools" | Out-Null
Expand-Archive commandlinetools-win-*_latest.zip "$env:ANDROID_HOME\cmdline-tools"
Rename-Item "$env:ANDROID_HOME\cmdline-tools\cmdline-tools" latest
$env:Path = "$env:ANDROID_HOME\cmdline-tools\latest\bin;$env:ANDROID_HOME\platform-tools;$env:Path"
# To make the variables permanent:
[Environment]::SetEnvironmentVariable("ANDROID_HOME", $env:ANDROID_HOME, "User")
```

On Windows, use `gradlew.bat` (or `.\gradlew`) instead of `./gradlew`, and `sdkmanager.bat` instead of `sdkmanager`.

## 2. Install the SDK packages and accept the licences (all platforms)

```bash
yes | sdkmanager --licenses            # Windows: run "sdkmanager --licenses" and answer y
sdkmanager "platform-tools" "platforms;android-36" "build-tools;36.0.0"
```

Point the project at the SDK, either with `ANDROID_HOME` as above or with a `local.properties` file in the repository root. `local.properties` is git-ignored.

```properties
sdk.dir=/home/you/Android/Sdk
# Windows: sdk.dir=C\:\\Users\\you\\AppData\\Local\\Android\\Sdk
```

## 3. Build, check, install

```bash
./gradlew :app:assembleDebug           # APK: app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:lintDebug               # report: app/build/reports/lint-results-debug.html
./gradlew :app:testDebugUnitTest       # JVM unit tests
./gradlew :app:testDebugUnitTest --tests 'uk.org.openseizuredetector.SomeTest.someMethod'
./gradlew :app:installDebug            # install on the connected watch (see below)
```

CI (`.github/workflows/build.yml`, where present) runs `assembleDebug`, `lintDebug` and `testDebugUnitTest` on every pull request, and uploads the debug APK as an artifact.

### Connecting a watch

Enable developer options on the watch: Settings → System → About (→ Versions on Wear OS 3+) → tap **Build number** 7 times. Then connect over Wi-Fi:
- **Wear OS 2** (for example Huawei Watch 1 and 2): Developer options → **ADB debugging** and **Debug over Wi-Fi**, then `adb connect <ip>:5555`.
- **Wear OS 3+** (for example Pixel Watch): Developer options → **ADB debugging** and **Wireless debugging** → Pair new device. Run `adb pair <ip>:<pair-port>`, then `adb connect <ip>:<port>`.

Keep the watch on its charger while debugging, because Wi-Fi turns off when the screen sleeps. To see the app's logs:

```bash
adb logcat | grep -E "SensorDataService|Alerter|MainActivity|BootReceiver"
```

### Signing

- Debug builds use the per-user debug key in `~/.android/debug.keystore` (on Windows, `%USERPROFILE%\.android`). It is created automatically.
- An APK built on another machine has a different key. Installing it over yours fails with `INSTALL_FAILED_UPDATE_INCOMPATIBLE`, so uninstall first.
- The Wear OS Data Layer only connects a watch app and a phone app that share the **same package name and signing key**. To test end to end with the OSD phone app (`Android_Pebble_SD`), build the phone app on the same machine.

## 4. Android Studio (alternative)

Install a current Android Studio, open the repository folder and let the Gradle sync finish. Android Studio bundles a JDK and the SDK Manager. Then pick the `app` run configuration and a connected watch or an emulator, and press Run.

## 5. Emulators

Create a Wear OS AVD: in Android Studio use Device Manager → Wear OS, or from the command line:

```bash
sdkmanager "emulator" "system-images;android-30;android-wear;arm64-v8a"     # x86 hosts: ...;x86
avdmanager create avd -n wear30 -k "system-images;android-30;android-wear;arm64-v8a" -d wearos_large_round
emulator -avd wear30
```

| Host | Wear OS images that run |
|---|---|
| Linux / Windows on x86-64 | All, including **API 25 (Android Wear 2.0), 26 and 28** as `x86` images. This needs KVM on Linux, or WHPX/Hyper-V on Windows. Use these to test the Wear OS 2 code paths. |
| macOS on Apple Silicon | Only arm64 images, so **API 30 (Wear OS 3) and newer**. The API 25–28 images exist only for x86 and 32-bit ARM. |

The emulators do not reproduce real-watch Bluetooth LE advertising, sensor timing or battery behaviour. Check those on hardware.

## Troubleshooting

| Symptom | Fix |
|---|---|
| `SDK location not found` | Set `ANDROID_HOME`, or create `local.properties` with `sdk.dir`. |
| `Failed to install the following Android SDK packages … licences not accepted` | Run `sdkmanager --licenses`. |
| Gradle stalls on "Provisioning toolchain" | The first run downloads a JetBrains JDK 21 from `api.foojay.io`. Allow it through your proxy, or install a JDK 21 and set `JAVA_HOME`. |
| `Unsupported class file major version` or Gradle refuses to start | `JAVA_HOME` points at a JDK older than 17. |
| `INSTALL_FAILED_OLDER_SDK` | The watch's API level is below the app's `minSdk`. Check it with `adb shell getprop ro.build.version.sdk`. |
