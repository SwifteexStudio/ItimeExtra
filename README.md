# iTimeExtra

An independent Android companion app for the iTime smartwatch.

## Music system
- Pick one or multiple MP3 files using Android's system file picker.
- Transfer tracks through the watch's Jieli RCSP Bluetooth service.
- Use Jieli's transfer tasks, including progress, cancellation, and multi-file batch handling.
- Send play/pause and music-status requests to the watch.
- The watch's built-in Music screen is used to browse and play stored tracks.

## Watch dashboard
- Connect to the saved iTime BLE address.
- Read battery level and battery notifications.
- Subscribe to heart-rate measurements.
- Read manufacturer, firmware, software, and serial information.
- Inspect BLE notifications and characteristic values.

## Protocol and SDK
The original app's decompiled source and the supplied GATT map identify the Jieli RCSP service:
- Service: 0000AE00-0000-1000-8000-00805F9B34FB
- Command write: 0000AE01-0000-1000-8000-00805F9B34FB
- Command notify: 0000AE02-0000-1000-8000-00805F9B34FB

The app integrates the official Jieli Android Health SDK from Jieli-Tech/Android-JL_Health, pinned to commit bf90d5193638a0c3e1e1710a9694466b0d1472dd. The build downloads the required AAR libraries at build time rather than committing binary SDK files.

The Jieli SDK is Apache-2.0 licensed. Its license and attribution are retained in this repository.

## Important device limitation
The phone app can transfer music and request playback, but it cannot install a new watch firmware player UI. Playback uses the music player already provided by the watch firmware. The watch must expose writable storage and support music playback for those features to work.

## Build
GitHub Actions builds a debug APK on pushes to main. Open the Actions tab and download the iTimeExtra-debug-apk artifact from a successful run.
