# Protocol

```
 Watch (wear/)  ──Wear Data Layer──▶  Phone hub (mobile/)  ──BLE──▶  Photon 2 (firmware/photon/)
   tilt, HR, crown/tap  ◀── /state ──      settings, calibration, ambient     ◀── TX status ──
```

The watch never talks to the Photon. The phone app is the Photon's only BLE central.

## Watch ↔ phone (Wear Data Layer `MessageClient`)

The two apps must have the **same `applicationId` (`com.olive.controller`) and the same signing key**, or the
Data Layer silently drops everything. The phone advertises the capability `olive_hub`, the watch `olive_watch`.
Paths and codecs: `shared/src/main/java/com/olive/controller/shared/` (`HubPaths`, `Packets`). Payloads are
big-endian binary (`DataOutputStream`).

| Path | Direction | Payload | Notes |
|---|---|---|---|
| `/tilt` | watch → phone | `u16 seq, f32 x, f32 y` | Degrees, zeroed on the watch at stream start. 10 Hz while streaming. |
| `/stream` | watch → phone | `u8 on` | Watch tap. Only the watch starts a stream. |
| `/hr` | watch → phone | `u16 bpm, i64 epochMs` | Active reads every 20 s while the app is open; passive (batched) readings in the background. |
| `/crown` | watch → phone | `i16 detents` | Only while the phone is calibrating. One detent = 5 motor steps. |
| `/cal` | watch → phone | `u8` 0 = SET, 1 = CANCEL | Watch tap / long-press during calibration. |
| `/hello` | watch → phone | empty | Watch app opened; phone replies with `/state`. |
| `/state` | phone → watch | `u8 mode, bool photonConnected, UTF calTitle, f32 calValue, u16 hr, UTF error` | Sent on every change. Mode: 0 idle, 1 streaming, 2 calibrating, 3 ambient. |
| `/stop` | phone → watch | empty | Emergency stop, or a stream start the phone refused (ambient/calibration on). |

Safety: the phone centers the motors after **500 ms** without `/tilt` and drops the stream after 5 s. The
Photon's own failsafe (`timeoutMs`, default 1 s) is the backstop.

## Phone ↔ Photon (BLE GATT)

Service `6E400001-B5A3-F393-E0A9-E50E24DCCA9E`.

- **RX** `6E400002-…` (write / write without response): one JSON object per write.
- **TX** `6E400003-…` (notify): one JSON object per notification. The phone requests MTU 247.

### Commands (RX)

| JSON | Effect |
|---|---|
| `{"type":"pos","x":1.50,"y":-2.00}` | Tilt in degrees → target = deg × `stepsPerDeg`, clamped to the calibrated limits. Ignored in ambient. |
| `{"type":"goto","x":..,"y":..}` | Calibration jog, degrees, not clamped to limits. Failsafe window 3 s. |
| `{"type":"calibrate","dir":0,"point":"center"}` | `dir` 0 = left/right, 1 = up/down. `point` `center` zeroes the axis (and resets its limits); `min`/`max` record the current target as that edge. |
| `{"type":"center"}` / `{"type":"reset"}` | Both axes back to 0. Ignored in ambient. |
| `{"type":"ambient","enabled":true}` | Ambient sweep on/off. |
| `{"type":"health","heart_rate":72}` | Drives ambient sweep speed. |
| `{"type":"config","k":"maxSpeed","v":800}` | Set one tunable (validated, applied immediately, **not** persisted). The Photon echoes the full config back. |
| `{"type":"get"}` | Notify every config key. |
| `{"type":"save"}` | Persist config to EEPROM; replies `{"t":"saved"}`. |

Config keys (`firmware/photon/src/config.cpp`): `maxSpeed`, `accel`, `maxSpeedAmb`, `accelAmb` (steps/s, steps/s²),
`stepsPerDeg`, `ambRadPerBpm`, `timeoutMs`, `inactiveMs`.

Calibration limits are deliberately **not** persisted: after a power cycle the firmware can't know where a
stepper is, so limits saved against an old center would be wrong. Calibrate after power-up.

### Notifications (TX)

| JSON | When |
|---|---|
| `{"t":"st","lr":[pos,target,min,max],"ud":[...],"amb":0,"hr":72}` | Every 200 ms while connected. |
| `{"t":"cfg","k":"maxSpeed","v":800}` | One per key after `get` or `config`, 20 ms apart. |
| `{"t":"saved"}` | After `save`. |
