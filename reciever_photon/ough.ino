// This #include statement was automatically added by the Particle IDE.
#include "Particle.h"
#include <ArduinoJson.h>   // ArduinoJson 7 (JsonDocument without a capacity)
#include <math.h>
#include <string.h>
#include "motorController.h"
#include "serialManager.h"

#define STATUS_PRINT_MS 150 //how often the serial status bars are printed.
#define INPUT_SCALING 100 //how much to scale inputs -> outputs for control mode.
// Ambient sweeps each motor edge to edge of its calibrated range (MotorController minLimit/maxLimit, default +-MAX_RANGE),
// but never with an amplitude whose peak speed would exceed this fraction of maxSpeedAmbient, so the motor can always keep up.
#define AMBIENT_MAX_SPEED_FRACTION 0.9f
#define AMBIENT_RAD_PER_BPM 0.005f //sweep speed per bpm: 60bpm = 0.3 rad/s, 100bpm = 0.5 rad/s (one cycle every 4pi s).
#define TWO_PI_F 6.2831853f
const BleUuid serviceUuid("6E400001-B5A3-F393-E0A9-E50E24DCCA9E");//random but static
const BleUuid rxUuid("6E400002-B5A3-F393-E0A9-E50E24DCCA9E");     //random but static

SYSTEM_THREAD(ENABLED);//despite being a ble device we have 2 stay connected.
SerialLogHandler logHandler(LOG_LEVEL_INFO);


//TODO: optimise pinouts. They're all over the place rn.
#define ENABLE_1 D0
#define STEP_1 D1
#define DIR_1 D2
#define ENABLE_2 D3
#define STEP_2 D4
#define DIR_2 D5

const pin_t pinsOut[] = {DIR_1, DIR_2, STEP_1, STEP_2, ENABLE_1, ENABLE_2};
const unsigned long TIMEOUT_MS = 1000;  // failsafe: stop motors if packets stop (not in ambient mode)
// Calibration jogs (goto) get a longer window: a slow BLE moment on the watch must not walk the motor back to center mid-jog.
const unsigned long JOG_TIMEOUT_MS = 3000;
volatile unsigned long failsafeMs = TIMEOUT_MS; // window in force: TIMEOUT_MS after pos, JOG_TIMEOUT_MS after goto
volatile unsigned long lastPacket = 0;

// Calibration directions sent by the watch ("dir" field of a calibrate packet). "point" is center, min or max:
// center zeroes the motor where it is, min/max record the current jog target as that edge (min < 0 < max).
#define CAL_LEFT_RIGHT 0
#define CAL_UP_DOWN    1

// Shared between the BLE callback thread and loop(), so volatile.
volatile bool ambient = false;//ambient mode switch. Ignores inputs and controls the motors with algorithms instead of inputs.
volatile int heartRate = 60;   // latest heart rate (bpm) reported by the watch; 0 = none yet. Drives ambient velocity.
volatile int pendingCalibrate = -1; // -1 none, else CAL_*. Calibration may block, so it runs from loop(), not the BLE callback.
volatile int pendingAmbient = -1;   // -1 none, else 0/1. setAmbient() touches driver pins, so it also runs from loop().

MotorController upDown;
MotorController leftRight;
// Clamp a degrees value from the watch into a target inside the motor's calibrated limits. Rejects NaN/inf.
static long scaleInput(const MotorController& m, float v) {
    if (!isfinite(v)) return 0;
    float t = (float)v/INPUT_SCALING * m.;
    if (t > (float)m.maxLimit) t = (float)m.maxLimit;
    if (t < (float)m.minLimit) t = (float)m.minLimit;
    return (long) t;
}
// Ambient target for a sweep value s in [-1, 1]: edge to edge of the motor's limits, amplitude capped to maxAmp steps.
static long ambientTarget(const MotorController& m, float s, float maxAmp) {
    float side = s >= 0 ? (float)m.maxLimit : (float)-m.minLimit;
    if (side > maxAmp) side = maxAmp;
    return (long)(s * side);
}
// goto is a fine-tuned jog target used to find the limits during calibration, so it is NOT limited to minLimit/maxLimit.
// GOTO_LIMIT only exists to stop the float -> 32-bit long cast from overflowing.
#define GOTO_LIMIT 1000000000.0f
static long scaleGoto(float v) {
    if (!isfinite(v)) return 0;
    float t;
    if(v>0)
    float t = v * INPUT_SCALING;
    if (t > GOTO_LIMIT) t = GOTO_LIMIT;
    if (t < -GOTO_LIMIT) t = -GOTO_LIMIT;
    return (long) t;
}
static void stopMotors() {
    upDown.target = 0;
    leftRight.target = 0;
}
//evil function that thinks harder than I ever do.
void onWrite(const uint8_t *data, size_t len, const BlePeerDevice &peer, void *ctx) {
    JsonDocument doc;
    DeserializationError error = deserializeJson(doc, data, len);
    if (error) {
        Log.warn("deserializeJson() failed: %s", error.c_str());
        return;
    }
    const char *type = doc["type"] | "";//incoming instruction.
    if (strcmp(type, "pos") == 0) {
        if (!ambient) { //Don't overwrite ambient mode when recieving inputs for any reason.
            // x = tilt left/right, y = tilt forward/back.
            failsafeMs = TIMEOUT_MS;
            leftRight.target = scaleInput(leftRight, doc["x"] | 0.0f);
            upDown.target = scaleInput(upDown, doc["y"] | 0.0f);
        }
    } else if (strcmp(type, "calibrate") == 0) {
        if (ambient) {
            Log.warn("calibrate ignored: ambient mode is on");
        } else if (!doc["dir"].is<int>()) {
            Log.warn("calibrate ignored: missing dir");
        } else {
            int dir = doc["dir"];
            // A watch build that predates edge calibration sends no point: that was a plain center calibration.
            const char *point = doc["point"] | "center";
            MotorController *m = dir == CAL_LEFT_RIGHT ? &leftRight : dir == CAL_UP_DOWN ? &upDown : nullptr;
            if (m == nullptr) {
                Log.warn("calibrate ignored: bad dir %d", dir);
            } else if (strcmp(point, "center") == 0) {
                pendingCalibrate = dir; // handled in loop()
            } else if (strcmp(point, "min") == 0 || strcmp(point, "max") == 0) {
                // Only reads the target and writes one limit, so it is safe (and race-free against the follow-up jog) right here.
                if (!setLimit(*m, point[1] == 'a')) Log.warn("calibrate %s ignored: target is on the wrong side of center", point);
            } else {
                Log.warn("calibrate ignored: bad point '%s'", point);
            }
        }
    } else if (strcmp(type, "goto") == 0) {
        if (ambient) {
            Log.warn("goto ignored: ambient mode is on");
        // The watch sends x/y as decimals ("0.50"), which ArduinoJson does not count as an int,
        // so test is<float>() (true for both integer and decimal numbers).
        } else if (!doc["x"].is<float>() || !doc["y"].is<float>()) {
            Log.warn("goto ignored: missing x/y");
        } else {
            failsafeMs = JOG_TIMEOUT_MS;
            leftRight.target = scaleGoto(doc["x"].as<float>());
            upDown.target = scaleGoto(doc["y"].as<float>());
        }
    } else if (strcmp(type, "center") == 0 || strcmp(type, "reset") == 0) { // the watch's Reset tab sends "reset": same thing, go back to center.
        if (!ambient) { //ambient mode has higher priority here. Disable it to calibrate.
            stopMotors();
        }
    } else if (strcmp(type, "ambient") == 0) {
        if (doc["enabled"].is<bool>()) {
            bool enabled = doc["enabled"];
            if (enabled != ambient) {
                ambient = enabled; // flip first so loop() can't write another ambient target after the stop
                pendingAmbient = enabled ? 1 : 0; // motor flags/driver pins are updated from loop()
            }
        } else {
            Log.warn("ambient ignored: missing enabled");
        }
    } else if (strcmp(type, "health") == 0) {
        int hr = doc["heart_rate"] | 0;//velocity for ambient
        if (hr > 0 && hr < 300) heartRate = hr;
        //int blood_oxygen = doc["blood_oxygen"];//range for ambient
        // ambient algorithm consumes heartRate in loop().
    } else {
        Log.warn("Unknown command '%s'", type);
    }
    lastPacket = millis();
}

//main functions and threads
BleCharacteristic rxChar("rx", BleCharacteristicProperty::WRITE_WO_RSP | BleCharacteristicProperty::WRITE,
        rxUuid, serviceUuid, onWrite, nullptr);

// The 128-bit UUID alone nearly fills the 31 byte advertising packet, so the name goes in the scan response.
static void startAdvertising() {
    BleAdvertisingData adv;
    adv.appendServiceUUID(serviceUuid);
    BleAdvertisingData scanResponse;
    scanResponse.appendLocalName("Olive's Photon 2");
    BLE.advertise(&adv, &scanResponse);
}

void setup() {
    //init controllers.
    upDown = {DIR_1, ENABLE_1, STEP_1};
    leftRight = {DIR_2, ENABLE_2, STEP_2};
    for (pin_t p: pinsOut) {
        pinMode(p, OUTPUT);//i found this on the line.
        digitalWrite(p, LOW); // defined start state: driver enabled (matches MotorController.enabled), full-step mode, no step/dir.
    }
    disable(upDown);
    disable(leftRight);
    BLE.addCharacteristic(rxChar);
    startAdvertising();
}

void loop() {
    static bool wasConnected = false;
    bool connected = BLE.connected();
    if (!connected) {
        if (!BLE.advertising()) {
            startAdvertising();
        }
        // Link is gone: nobody is steering. Ambient mode is device-side, so it keeps running.
        if (!ambient) stopMotors();
    } else {
        if (!wasConnected) { // fresh connection, restart the failsafe clock
            failsafeMs = TIMEOUT_MS;
            lastPacket = millis();
        }
        // Read lastPacket BEFORE millis(): the BLE thread updates it at any moment, and if it lands between the two
        // reads then lastPacket > now, the unsigned subtraction wraps to ~4 billion and the failsafe fires spuriously
        // (target -> 0, the motor starts walking back to center until the next packet arrives).
        unsigned long last = lastPacket;
        unsigned long now = millis();
        // Ambient mode only gets a heart rate about once a minute, so it is exempt from the packet timeout.
        if (!ambient && now - last > failsafeMs) {
            stopMotors();
        }
    }
    wasConnected = connected;
    // Apply the ambient switch to the motors here so the BLE thread never touches motor state or driver pins.
    int amb = pendingAmbient;
    if (amb != -1) {
        pendingAmbient = -1;
        setAmbient(leftRight, amb == 1);
        setAmbient(upDown, amb == 1);
    }
    // Calibration can block, so it runs here rather than in the BLE callback.
    int cal = pendingCalibrate;
    if (cal != -1) {
        pendingCalibrate = -1;
        if (!ambient) {
            if (cal == CAL_LEFT_RIGHT) calibrate(leftRight);
            else calibrate(upDown);
        }
    }
    //ran thru motorController
    if (ambient) {
        // Integrate the phase instead of computing it from millis(): a heart-rate update then only changes
        // the speed of the sweep, it never teleports the target.
        static float phase = 0;
        static unsigned long lastAmbientUs = 0;
        unsigned long nowUs = micros();
        float dt = (nowUs - lastAmbientUs) * 1e-6f;
        lastAmbientUs = nowUs;
        if (dt > 0.05f) dt = 0.05f; // first pass after enabling, or a long gap
        int hr = heartRate;
        if (hr <= 0) hr = 60;
        phase += hr * AMBIENT_RAD_PER_BPM * dt;
        if (phase > TWO_PI_F) phase -= TWO_PI_F;
        // Peak target speed is amplitude * angular speed (sin*cos is a double-frequency half-height wave, same peak speed),
        // so cap the amplitude at what the ambient speed limit can follow.
        float omega = hr * AMBIENT_RAD_PER_BPM;
        float maxAmp = AMBIENT_MAX_SPEED_FRACTION * leftRight.maxSpeedAmbient / omega;
        // Scale BEFORE truncating: (int)sin() is always 0, which is why the motors never moved.
        leftRight.target = ambientTarget(leftRight, sinf(phase), maxAmp);
        upDown.target = ambientTarget(upDown, sinf(phase) * cosf(phase), maxAmp);
    }
    stepMotor(upDown);
    stepMotor(leftRight);
    // Live status bars over USB serial, 5 times a second so printing never disturbs step timing.
    static unsigned long lastPrintMs = 0;
    if (millis() - lastPrintMs >= STATUS_PRINT_MS) {
        lastPrintMs = millis();
        printMotor("LR", leftRight);
        printMotor("UD", upDown);
        commit();
    }
}
