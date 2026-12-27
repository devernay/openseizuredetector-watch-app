# Building the watch app (Linux, macOS, Windows)

You can build with Android Studio (§4) or from the command line alone (§1–3). Either way you need:

| Component | Version | Notes |
|---|---|---|
| **Target devices** | `minSdk 36`: **Wear OS 6 or newer** | The app does not install on Wear OS 5 or older watches (`INSTALL_FAILED_OLDER_SDK`). |
| **JDK** | 17 or newer to *launch* Gradle | The build itself runs on a **JetBrains JDK 21**, which Gradle downloads automatically the first time (about 1 GB unpacked). That choice is pinned in `gradle/gradle-daemon-jvm.properties`. Another vendor's JDK 21 does not satisfy the pin (see Troubleshooting). |
| **Gradle** | 9.4.1 | Comes with the wrapper (`./gradlew`). Do not install Gradle separately. |
| **Android SDK** | platform `android-36`, `build-tools;36.0.0`, `platform-tools` | Android Studio installs these, or use the command-line tools. |
| Disk / network | about 3 GB; internet on the first build | Gradle downloads the Android Gradle Plugin (AGP 9.2.1), the dependencies and the JDK. An emulator and one Wear OS 6 image add about 3 GB. |

The first build takes a few minutes (about 100 s on an Apple Silicon Mac with a fast connection). Later builds take seconds. The first build prints deprecation warnings about `android.*` options in `gradle.properties` and about `app/build.gradle.kts`, and lint reports warnings. These are expected and do not stop the build.

## 1. Install a JDK and the Android command-line tools

Add the `export` lines (or, on Windows, the `SetEnvironmentVariable` lines) to your shell start-up file so that they survive a new terminal.

### Linux (Debian/Ubuntu; other distributions are similar)

```bash
sudo apt update
sudo apt install openjdk-21-jdk unzip        # any JDK >= 17 works; Debian 12 has only openjdk-17-jdk
export ANDROID_HOME=$HOME/Android/Sdk
mkdir -p $ANDROID_HOME/cmdline-tools
# Download "Command line tools only" for Linux from
#   https://developer.android.com/studio#command-line-tools-only
unzip ~/Downloads/commandlinetools-linux-*_latest.zip -d $ANDROID_HOME/cmdline-tools
mv $ANDROID_HOME/cmdline-tools/cmdline-tools $ANDROID_HOME/cmdline-tools/latest
export PATH=$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$PATH
```

Put the `export` lines in `~/.bashrc` (or your shell's equivalent). If `cmdline-tools/latest` already exists, delete it before the `mv`, or `mv` puts the new copy inside it.

For `adb` over USB, install the udev rules: `sudo apt install android-sdk-platform-tools-common`. Some distributions also need you in the `plugdev` group. You do not need this for Wi-Fi debugging.

### macOS (Intel or Apple Silicon, with Homebrew)

```bash
brew install openjdk@21
brew install --cask android-commandlinetools
export JAVA_HOME=$(brew --prefix openjdk@21)/libexec/openjdk.jdk/Contents/Home
export ANDROID_HOME=$HOME/Library/Android/sdk
# One-time: use the Homebrew tools to install a copy of the tools inside $ANDROID_HOME
yes | $(brew --prefix)/bin/sdkmanager --sdk_root=$ANDROID_HOME --licenses
$(brew --prefix)/bin/sdkmanager --sdk_root=$ANDROID_HOME "cmdline-tools;latest"
export PATH=$JAVA_HOME/bin:$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$PATH
```

Put the three `export` lines in `~/.zshrc`. The SDK-local tools must come first on `PATH`. The Homebrew `sdkmanager` and `avdmanager` in `$(brew --prefix)/bin` use Homebrew's own SDK directory and ignore `ANDROID_HOME`, so `avdmanager` from there cannot find system images in your SDK.

### Windows 10/11 (PowerShell)

```powershell
winget install EclipseAdoptium.Temurin.21.JDK
# Open a new PowerShell window so that java is on Path.
# Download "Command line tools only" for Windows from
#   https://developer.android.com/studio#command-line-tools-only
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
New-Item -ItemType Directory -Force "$env:ANDROID_HOME\cmdline-tools" | Out-Null
Expand-Archive "$HOME\Downloads\commandlinetools-win-*_latest.zip" "$env:ANDROID_HOME\cmdline-tools"
Rename-Item "$env:ANDROID_HOME\cmdline-tools\cmdline-tools" latest
$sdkPath = "$env:ANDROID_HOME\cmdline-tools\latest\bin;$env:ANDROID_HOME\platform-tools;$env:ANDROID_HOME\emulator"
$env:Path = "$sdkPath;$env:Path"
# Make ANDROID_HOME and the Path entries permanent for new windows:
[Environment]::SetEnvironmentVariable("ANDROID_HOME", $env:ANDROID_HOME, "User")
[Environment]::SetEnvironmentVariable("Path", "$sdkPath;" + [Environment]::GetEnvironmentVariable("Path", "User"), "User")
```

If `cmdline-tools\latest` already exists, delete it before `Rename-Item`. On Windows, use `.\gradlew` (or `gradlew.bat`) instead of `./gradlew`.

## 2. Install the SDK packages and accept the licences (all platforms)

```bash
yes | sdkmanager --licenses            # Windows: run "sdkmanager --licenses" and answer y
sdkmanager "platform-tools" "platforms;android-36" "build-tools;36.0.0"
```

Recent command-line tools print `WARNING: The SDK Manager CLI tool (sdkmanager) is deprecated` on every call, and may say that `--licenses` is no longer needed. Both messages are harmless; `sdkmanager` still installs the packages.

Point the project at the SDK, either with `ANDROID_HOME` as above or with a `local.properties` file in the repository root. If both are set, `local.properties` wins. Android Studio writes this file for you. It is git-ignored.

```properties
sdk.dir=/home/you/Android/Sdk
# macOS:   sdk.dir=/Users/you/Library/Android/sdk
# Windows: sdk.dir=C\:\\Users\\you\\AppData\\Local\\Android\\Sdk   (or C:/Users/you/AppData/Local/Android/Sdk)
```

## 3. Build, check, install

```bash
./gradlew :app:assembleDebug           # APK: app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:lintDebug               # report: app/build/reports/lint-results-debug.html
./gradlew :app:testDebugUnitTest       # JVM unit tests (none yet, see below)
./gradlew :app:installDebug            # install on the connected watch (see below)
```

There are no JVM unit tests yet: `app/src/test` does not exist, so `testDebugUnitTest` reports `NO-SOURCE` and succeeds without running anything. To add one, add a JUnit dependency such as `testImplementation("junit:junit:4.13.2")` to the `dependencies` block of `app/build.gradle.kts`, and put the test under `app/src/test/java/uk/org/openseizuredetector/`. You can then run a single test with `--tests 'uk.org.openseizuredetector.<TestClass>.<method>'`.

### Connecting a watch

Turn on developer options on the watch. On a Pixel Watch: Settings → System → About → Versions → tap **Build number** 7 times. Other brands use a different path; look for **Build number** or **Software version** under About.

Then connect over Wi-Fi:

1. Put the watch and the computer on the same Wi-Fi network. Some networks (often office networks) block traffic between devices; if so, use a phone hotspot.
2. On the watch: Settings → Developer options → turn on **ADB debugging** and **Wireless debugging**.
3. Wireless debugging → **Pair new device**. The watch shows a pairing code, an IP address and a port. Run `adb pair <ip>:<pairing-port>` and type the pairing code when asked. You only need to pair once.
4. The **Wireless debugging** screen shows another IP address and port for the connection; this port is usually different from the pairing port. Run `adb connect <ip>:<port>`, then check with `adb devices`.

You must run `adb connect` again each time you turn wireless debugging off and on, or change Wi-Fi network, because the port changes. If the connection keeps dropping, keep the watch on its charger. If the watch still drops Wi-Fi while it is connected to its phone over Bluetooth, turn off Bluetooth on the watch while you use adb. This also cuts the watch's Bluetooth link to the phone, so turn it back on to test the phone connection. (These two tips are not in Google's documentation and have not been tested on a Wear OS 6 watch.)

To see the app's logs, including crashes:

```bash
adb logcat -s SensorDataService Alerter MainActivity BootReceiver AndroidRuntime:E
```

### Signing

- Debug builds use the per-user debug key in `~/.android/debug.keystore` (on Windows, `%USERPROFILE%\.android`; `ANDROID_USER_HOME` moves it). It is created automatically.
- An APK built with a different debug key (for example on another machine) cannot be installed over yours: you get `INSTALL_FAILED_UPDATE_INCOMPATIBLE`. Uninstall first with `adb uninstall uk.org.openseizuredetector`. This deletes the app's settings on the watch.
- The Wear OS Data Layer only connects a watch app and a phone app that have the **same package name and signing key**. To test end to end with the OSD phone app (`Android_Pebble_SD`), build both apps with the same `debug.keystore` (copy it between machines if needed). The phone app from the Play Store is release-signed and will not talk to a debug build of the watch app.

## 4. Android Studio (alternative)

Install Android Studio **Panda 4 (2025.3.4) or newer**; older versions do not support AGP 9.2. Open the repository folder and let the Gradle sync finish. Android Studio includes the SDK Manager and a JDK. Then pick the `app` run configuration and a connected watch or an emulator, and press Run.

## 5. Emulators

Create a Wear OS 6 AVD: in Android Studio use Device Manager → Wear OS, or from the command line:

```bash
sdkmanager "emulator" "system-images;android-36;android-wear-signed;arm64-v8a"   # x86-64 hosts: ...;x86_64
avdmanager create avd -n wear36 -k "system-images;android-36;android-wear-signed;arm64-v8a" -d wearos_large_round
emulator -avd wear36
```

From API 36 the Wear OS image tag is `android-wear-signed`, not `android-wear`. `avdmanager list device` shows the other Wear OS device shapes (`wearos_small_round`, `wearos_square` and so on).

| Host | Wear OS 6 image ABI | Acceleration |
|---|---|---|
| Linux, Windows or Intel Mac on x86-64 | `x86_64` | Linux: KVM (add yourself to the `kvm` group: `sudo usermod -aG kvm $USER`, then log in again). Windows: Windows Hypervisor Platform (WHPX). macOS: built in. |
| Mac with Apple Silicon | `arm64-v8a` | Built in. |
| Windows or Linux on ARM | not tested | |

`emulator -accel-check` tells you whether acceleration works.

The emulators do not reproduce real-watch Bluetooth LE advertising, sensor timing or battery behaviour. Check those on hardware.

## Troubleshooting

| Symptom | Fix |
|---|---|
| `SDK location not found` | Set `ANDROID_HOME`, or create `local.properties` with `sdk.dir`. |
| `Failed to install the following Android SDK packages … licences not accepted` | Run `sdkmanager --licenses`. |
| The first build hangs while downloading the JetBrains JDK | Gradle fetches it from `api.foojay.io`, which redirects to `cache-redirector.jetbrains.com`. Allow both hosts through your proxy. Gradle reads the proxy from `systemProp.https.proxyHost` and `systemProp.https.proxyPort` in `~/.gradle/gradle.properties`. |
| `Cannot find a Java installation on your machine … matching: {languageVersion=21, vendor=JetBrains, …}. Toolchain auto-provisioning is not enabled.` | Gradle needs a **JetBrains** JDK 21; Temurin, Homebrew and other JDK 21 builds are rejected. Either allow the download (row above), or install a JetBrains Runtime 21 and add `org.gradle.java.installations.paths=<JBR home>` to `~/.gradle/gradle.properties`. Android Studio's bundled `jbr` directory may do: use it if its `release` file contains `JAVA_VERSION="21` and `IMPLEMENTOR="JetBrains s.r.o."` (not tested). |
| `Gradle requires JVM 17 or later to run` | `JAVA_HOME`, or the `java` on `PATH`, is older than 17. |
| `avdmanager`: `Package path is not valid. Valid system image paths are: null` | On macOS you are running Homebrew's `avdmanager`. Put `$ANDROID_HOME/cmdline-tools/latest/bin` first on `PATH` (§1). |
| `emulator: command not found` | Add `$ANDROID_HOME/emulator` to `PATH`. |
| `INSTALL_FAILED_OLDER_SDK` | The watch runs an API level below the app's `minSdk` (36, Wear OS 6). Check it with `adb shell getprop ro.build.version.sdk`. |
