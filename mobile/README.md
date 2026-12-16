# Android storage

[Русский](README.ru.md) | **English**

Companion app for Android 12+. Android Studio is optional; global Gradle and Kotlin installations are not needed. The Gradle Wrapper is committed to the repository and downloads the pinned Gradle distribution on first run. Automatic JDK and Android SDK installation by Gradle is disabled.

| Component | Version |
| --- | --- |
| Gradle Wrapper | 9.6.1 |
| Android Gradle Plugin | 9.3.3 |
| Kotlin Gradle Plugin | 2.4.21 |
| React Native | 0.88.1 |
| React | 19.3.1 |
| Compile SDK / Build Tools | 37.0 / 37.0.0 |
| Target SDK / Min Android | 36 / API 31 |
| NDK | 27.1.12297006 |

## Toolchain & SDK

Gradle 9.6.1 runs on Java 25, while the React Native Gradle Plugin sources require `jvmToolchain(17)` to compile. Install JDK 17 alongside Java 25 (no need to change the default system Java). The app targets Java/Kotlin bytecode 17. The bundled React Native Gradle Plugin uses its own Kotlin 2.2.0 independently from the app's Kotlin version. Gradle 9.6.1 ships Kotlin 2.3.21, whose metadata is compatible with that compiler (Gradle 9.7.1 ships incompatible Kotlin 2.4; Gradle 9.4.1 from the RN template does not satisfy AGP 9.3.3, which requires Gradle >= 9.5).

For AGP 9, `android.builtInKotlin=false` and `android.newDsl=false` remain enabled as in the official React Native 0.88.1 template. Do not remove them until the React Native Gradle Plugin and native dependencies migrate to the new DSL.

Install JDK 17 and SDK packages using the official Android SDK Command-Line Tools (`sdkmanager` is deprecated in newer versions; use `android sdk`):

```bash
sudo apt install openjdk-17-jdk
export ANDROID_HOME="$HOME/Android/Sdk"
"$ANDROID_HOME/cmdline-tools/latest/bin/android" --no-metrics --sdk="$ANDROID_HOME" sdk list --all
"$ANDROID_HOME/cmdline-tools/latest/bin/android" --no-metrics --sdk="$ANDROID_HOME" sdk install platform-tools platforms/android-37.0 build-tools/37.0.0 ndk/27.1.12297006 cmake/3.22.1
```

In Google's index, the base API 37 platform is named `platforms/android-37.0` (not `platforms/android-37`). Build Tools remains `37.0.0`. Gradle pins `compileSdk = 37` and `compileSdkMinor = 0`, applied across Android sub-libraries as well.

Review and accept licenses during installation. If the package list fails to load, stop and inspect the network error with `android --verbose --no-metrics --sdk="$ANDROID_HOME" sdk list --all` instead of continuing. Do not disable TLS verification.

`JAVA_HOME` may point to JDK 25; `ANDROID_HOME` should point to your SDK (typically `$HOME/Android/Sdk`). Gradle automatically detects JDK 17 under `/usr/lib/jvm`.

## Dependencies & Typecheck

From `mobile/`:

```bash
npm install
npm run typecheck
cd android
./gradlew --version
./gradlew javaToolchains
```

Node must satisfy React Native's requirement: `^22.13.0 || ^24.3.0 || >=26.0.0`. Keep `package-lock.json` in Git and use `npm ci` afterwards. Never commit local SDKs, `node_modules`, or credentials.

Current npm vulnerability status and audit notes are tracked in [SECURITY.md](SECURITY.md). Review proposed versions before running `npm audit fix --force`.

## Features & Behavior

- **Device media picker**: "Upload from device" opens an in-app photo/video picker with albums, thumbnails, multi-select up to 1,000 files, and 120-item pages. Respects Android partial photo access ("Change access" updates selection). Cloud-only items absent from local MediaStore are excluded. The "Files" tab uses Android's system document picker.
- **Native grid & gestures**: Both the server gallery and device picker share a native `RecyclerView` grid (2–6 columns via pinch-to-zoom or `− / +` buttons, preserving scroll position). Hold and drag to range-select with edge auto-scroll; repeat on an already-selected item to deselect.
- **Server actions**: Multi-select in the server gallery supports copying back to the device, returning to phone (downloads and verifies size + SHA-256 before moving the server original to the 30-day trash), trashing, and sharing (up to 100 files prepared in private app storage for 24 hours).
- **Background transfer queue**: All uploads/downloads run in a native Kotlin SQLite queue off the JS bridge. Finished and cancelled records are retained for 7 days (cleanup never deletes files). "Cancel all" stops pending transfers for the current account and server.
- **Move mode**: Requests persistent media management permission (`MANAGE_MEDIA`); if not granted, prompts with Android's system delete confirmation once the app is in the foreground after server-side SHA-256 verification.

## Debug & Release Builds

For a USB-connected device with debugging enabled, forward ports:

```bash
adb devices
adb reverse tcp:8081 tcp:8081
adb reverse tcp:7000 tcp:7000
```

Start Metro in one terminal from `mobile/` (`npm start`, bound to `127.0.0.1`), and install the debug APK in another with your server URL and Telegram bot username:

```bash
cd mobile/android
./gradlew :app:installDebug -PSTORAGE_SERVER_URL=http://127.0.0.1:7000 -PSTORAGE_BOT_USERNAME=your_bot_username
```

On the Android emulator, use `http://10.0.2.2:7000` instead of USB port forwarding. Cleartext HTTP is allowed in debug builds only for local addresses. Make sure API, Telegram bot, Garage, and worker are running (polling mode lets you test the bot without a public webhook).

Release builds require a trusted HTTPS `STORAGE_SERVER_URL` and `STORAGE_BOT_USERNAME` passed via `-P`; changing the server URL in-app is disabled, and bot tokens are never embedded in the APK.

The Gradle Wrapper JAR and distribution SHA-256 are pinned in `gradle-wrapper.properties`.

References: [React Native template 0.88.1](https://github.com/react-native-community/template/tree/0.88.1/template/android), [RN Gradle Plugin JDK 17 requirement](https://github.com/react/react-native/blob/v0.88.1/packages/gradle-plugin/react-native-gradle-plugin/build.gradle.kts), [Java/Gradle](https://docs.gradle.org/current/userguide/compatibility.html), [Kotlin/Gradle/AGP](https://kotlinlang.org/docs/gradle-configure-project.html).
