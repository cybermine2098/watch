# Olive controller

Tilt a Wear OS watch to steer two stepper motors on a Particle Photon 2. The phone is the hub.

```
wear/              Wear OS app: streams tilt, reports heart rate, crown/tap during calibration
mobile/            Phone app "Olive Hub": Photon BLE link, settings, calibration wizard, ambient mode
shared/            Data Layer paths + binary message codecs used by both apps
firmware/photon/   Photon 2 firmware (Particle project: project.properties + src/)
docs/PROTOCOL.md   Every message between the three devices
```

## Install

Both apps **must be built on the same machine** (same debug keystore) with the same `applicationId`, or the watch
and phone can't hear each other.

```bash
./gradlew :mobile:assembleDebug :wear:assembleDebug
```

```bash
adb -s <phone> install -r mobile/build/outputs/apk/debug/mobile-debug.apk
```

```bash
adb -s <watch> install -r wear/build/outputs/apk/debug/wear-debug.apk
```

1. Open **Olive Hub** on the phone once and grant Nearby devices + notifications. It starts a foreground
   service ("Quit" in its notification stops it) and connects to the Photon.
2. Open the watch app and grant the heart-rate permissions (including "all the time", which feeds ambient
   mode in the background).
3. Tap the watch to stream. Calibrate, ambient and all settings are on the phone.

## Firmware

Open `firmware/photon` in Particle Workbench (or `particle compile p2 firmware/photon`) and flash.
It depends on the ArduinoJson 7 library (`project.properties`). Motor tunables can be changed from the phone's
Settings tab and saved to the Photon's EEPROM.

## Tests

```bash
./gradlew :shared:test :mobile:testDebugUnitTest
```
