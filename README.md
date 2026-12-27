# AndroidWear-watch-app

This repository is the source code for a watch app for an Android Wear (Wear OS) watch app, that was developed by  @DylanGriffith.   

It is compatible with the AndroidWear Data Source in the OSD Android App Version 5.0 and 5.1 (https://github.com/OpenSeizureDetector/Android_Pebble_SD).

It is not packaged nicely - the way I run it is to build this repository using Android Studio and run it on the app via Wifi Debugging.    Note that to keep Wifi Debugging working, you have to prevent
the watch display going to sleep (at least you do on my Samsung Galaxy Watch 7) - you can set this in the developer actions so that it does not go to sleep when it is charging.

The initial results are disappointing - the battery drains in just over 6 hours, and the data transfer to the phone seems to not happen at regular intervals.   See the issues associated with this repository
and the discussion here:  https://github.com/orgs/OpenSeizureDetector/discussions/69


## Muting from the watch

"Mute alarms 10m/30m" on the watch always silences the watch's own alerts at once, even when the phone cannot be reached. The phone is asked to mute too, but only phone apps that handle `/osd/user_action` (the `feature/aw-mute-dismiss` branch of the OSD phone app) act on it. Against other phone apps, the watch mute does **not** mute the phone, and the watch shows "Paused m:ss (watch only)" while the phone has not confirmed the mute.


Graham (graham@openseizuredetector.org.uk)

Building from source on Linux, macOS or Windows: see [BUILDING.md](BUILDING.md).
