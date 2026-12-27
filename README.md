# iTime Music

A small Android companion for sending MP3 files from your phone to the local music storage on your iTime watch.

## What it does

- Connects to the saved iTime watch over its Jieli BLE connection.
- Waits for RCSP authentication and watch-system initialization.
- Selects one or more MP3 files using Android's system file picker.
- Transfers tracks sequentially to the watch using Jieli's file-transfer tasks.
- Shows transfer progress and reports device-side failures.

No account, cloud service, health dashboard, or unrelated watch controls.

## Build

GitHub Actions downloads the Jieli Health SDK AARs and builds the debug APK with Gradle.

Open **Actions → Android APK Build → latest successful run → Artifacts** and download `iTime-Music-debug-apk`.

## Compatibility

The watch must expose the Jieli RCSP service and a writable online storage device. The app does not report success unless the SDK transfer tasks finish successfully.
