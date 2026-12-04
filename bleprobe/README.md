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
   - After every disconnect the probe restarts advertising and logs `advertising restarted after disconnect #n: OK`. If that line appears and the phone still does not reconnect, the cause is on the phone side: it reconnects only to the stored MAC address, and the probe does not bond, so a rotated private address is not recognised.
   - If that line does not appear, the watch is no longer advertising and the test says nothing about address rotation.

## Limitations

- **Packet size.** Each acceleration notification carries at most 3 frames (18 bytes), as a PineTime does, whatever MTU is negotiated. The phone's BLE2 data source discards the rest of a notification when its 125-sample buffer fills (Android_Pebble_SD `SdDataSourceBLE2.java`, loop variable `i` reused). With 3 frames per notification that costs 1 frame per 5 s window; with MTU-sized packets (30 frames at MTU 185) it would cost 25 frames, 1 s in every 6 s, without any visible error.
- **Screen on only.** The probe keeps the screen on (`FLAG_KEEP_SCREEN_ON`), so the accelerometer rate and BLE behaviour it reports are for an awake CPU. It cannot show whether streaming survives screen-off / CPU suspend.
- **Battery.** The battery level is answered on read but never notified. The phone clears its "have settings" flag every 60 s and only sets it on a battery update, so if the phone is still on its startup screen it can stall at "Waiting for seizure detector settings".

Please send the full log (`adb logcat -d -s OsdBleProbe > probe-<model>.txt`) with any report.

## Known results

| Device | API | Peripheral | Accelerometer rate at 25 Hz request | Notes |
|---|---|---|---|---|
| Wear OS 3 emulator (arm64) | 30 | no (no advertising callback) | 25.0–25.1 Hz | the emulator's Bluetooth is not representative |
