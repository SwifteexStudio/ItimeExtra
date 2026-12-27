# iTime Music

A focused Android companion for transferring MP3 files to the local music storage of supported Jieli RCSP watches, targeting the iTime ITA 4908.

## Features

- Connect to the saved iTime watch over the Jieli Bluetooth transport.
- Run one RCSP authentication flow and wait for watch-system initialization.
- Select one or multiple MP3 files using Android's document picker.
- Select the online watch storage using Jieli's FileBrowseManager and DeviceChoseUtil.
- Transfer files with Jieli's UriTransferTask / TransferTask pipeline and the official multi-file BatchCmd sequence.
- Show per-file progress and transfer errors.

The app intentionally does not include health dashboards, watch controls, firmware updates, or unrelated features.

## Build

GitHub Actions downloads the official Jieli Health SDK AAR dependencies and runs:

```bat
gradle --no-daemon assembleDebug
```

The debug APK is published as the `iTimeExtra-debug-apk` workflow artifact.

## Device compatibility

The watch must expose Jieli RCSP and an online writable storage device. The app reports when Jieli does not expose a target storage device; it does not pretend a transfer succeeded.

The default saved watch address is configured in `MainActivity.java`.
