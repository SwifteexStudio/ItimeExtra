# iTimeExtra

Independent Android BLE inspector for the iTime smartwatch.

## Current capabilities
- Scan for nearby iTime devices.
- Connect to the saved watch address configured in the app.
- Discover and display GATT services and characteristic properties.
- Read characteristics that advertise READ.
- Subscribe to NOTIFY and INDICATE characteristics and display incoming bytes as hex and ASCII.
- Disconnect cleanly.

## Safety and protocol status
This initial build is intentionally read-only. It does not write characteristic values, send undocumented commands, install firmware, or modify the watch. The supplied GATT inventory identifies the vendor service family and available characteristics, but does not document the vendor packet format. Vendor-specific controls require verified protocol captures before implementation.

The original iTime APK and JADX decompilation are not included in this repository. This project is an independent implementation and does not redistribute the original app's proprietary code.

## Build
GitHub Actions builds a debug APK on every push to `main` and supports manual runs through the Actions tab. Download the `iTimeExtra-debug-apk` artifact from a successful run.
