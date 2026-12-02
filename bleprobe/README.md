# OSD BLE probe

The probe is a small diagnostic app. It answers three questions:

1. **Can this watch act as a BLE peripheral?** If it can, a Wear OS watch could talk to the OSD phone app the same way a PineTime does (the "BLE2" data source), without the Wear OS companion app, Google Play services, or a shared signing key.
2. **What are the watch's sensors like?** It reports the accelerometer and heart-rate name, range and resolution, the FIFO size, and the **actual** accelerometer rate when 25 Hz is requested.
3. **Does the stock OSD phone app accept the data?** The probe runs a GATT server implementing the BLE2 protocol from `Android_Pebble_SD/doc/BLE_Datasource_Specification.md`:
   - service `0x85E9` with 3D int16 milli-g acceleration data, the format value (3), status, battery, watch ID and firmware version;
   - the standard Heart Rate service `0x180D`.

It has no AndroidX dependencies and needs minSdk 23.

## Use

```bash
./gradlew :bleprobe:assembleDebug
adb install -r bleprobe/build/outputs/apk/debug/bleprobe-debug.apk
adb logcat -s OsdBleProbe     # everything shown on screen is also logged here
```

1. Start "OSD BLE Probe" on the watch and grant the permissions. The screen stays on while it runs.
2. Look for the `RESULT:` line:
   - `advertising OSD service 0x85E9 OK`: peripheral mode works.
   - `getBluetoothLeAdvertiser() == null`, `advertising FAILED` or `no advertising callback`: BLE2 is not possible on this watch.
3. If advertising works, open the OSD phone app and select the data source **BLE2**. Scan, and pick the watch. It is listed under the watch's Bluetooth name, not sorted to the top like a PineTime.
   - The probe logs `phone read ACC_FMT`, the subscriptions, and `phone STATUS write #n: alarmState=…` after every 5 s analysis window.
4. Leave it running for more than 20 min and check whether the phone reconnects after the advertising address rotates. Turning the phone's Bluetooth off and on forces a reconnect.

Please send the full log (`adb logcat -d -s OsdBleProbe > probe-<model>.txt`) with any report.

## Known results

| Device | API | Peripheral | Accelerometer rate at 25 Hz request | Notes |
|---|---|---|---|---|
| Wear OS 3 emulator (arm64) | 30 | no (no advertising callback) | 25.0–25.1 Hz | the emulator's Bluetooth is not representative |
