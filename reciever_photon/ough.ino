// This #include statement was automatically added by the Particle IDE.
#include "Particle.h"
#include <ArduinoJson.h>   // ArduinoJson 7 (JsonDocument without a capacity)
#include <math.h>
#include <string.h>
#include "motorController.h"

#define INPUT_SCALING 10 //how much to scale inputs
#define MAX_INPUT 100
#define AMBIENT_SCALE 30 //how far the ambience can go (steps).
#define AMBIENT_RAD_PER_BPM 0.005f //sweep speed per bpm: 60bpm = 0.3 rad/s, 100bpm = 0.5 rad/s (one cycle every 4pi s).
#define TWO_PI_F 6.2831853f
const BleUuid serviceUuid("6E400001-B5A3-F393-E0A9-E50E24DCCA9E");//random but static
const BleUuid rxUuid("6E400002-B5A3-F393-E0A9-E50E24DCCA9E");     //random but static

SYSTEM_THREAD(ENABLED);//despite being a ble device we have 2 stay connected.
SerialLogHandler logHandler(LOG_LEVEL_INFO);

#define DIR_1 D0
#define STEP_1 D1
#define M2_1 D2
#define M1_1 D3
#define DIR_2 D4
#define STEP_2 D5
#define M2_2 D6
#define M1_2 D7
#define ENABLE_1 D8
#define ENABLE_2 D9

const pin_t pinsOut[] = {DIR_1, DIR_2, STEP_1, STEP_2, M2_1, M2_2, M1_1, M1_2, ENABLE_1, ENABLE_2};
const unsigned long TIMEOUT_MS = 1000;  // failsafe: stop motors if packets stop (not in ambient mode)
volatile unsigned long lastPacket = 0;

// Calibration directions sent by the watch ("dir" field of a calibrate packet).
#define CAL_LEFT_RIGHT 0
#define CAL_UP_DOWN    1

// Shared between the BLE callback thread and loop(), so volatile.
volatile bool ambient = false;//ambient mode switch. Ignores inputs and controls the motors with algorithms instead of inputs.
volatile int heartRate = 60;   // latest heart rate (bpm) reported by the watch; 0 = none yet. Drives ambient velocity.
volatile int pendingCalibrate = -1; // -1 none, else CAL_*. Calibration may block, so it runs from loop(), not the BLE callback.

MotorController upDown;
MotorController leftRight;
// Clamp a degrees value from the watch into a motor target. Rejects NaN/inf.
static long scaleInput(float v) {
    if (!isfinite(v)) return 0;
    float t = v * INPUT_SCALING;
    if (t > MAX_INPUT) t = MAX_INPUT;
    if (t < -MAX_INPUT) t = -MAX_INPUT;
    return (long) t;
}
// goto is a fine-tuned jog target, so it is not limited to the +-MAX_INPUT range used by pos.
// GOTO_LIMIT only exists to stop the float -> 32-bit long cast from overflowing.
#define GOTO_LIMIT 1000000000.0f
static long scaleGoto(float v) {
    if (!isfinite(v)) return 0;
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
            leftRight.target = scaleInput(doc["x"] | 0.0f);
            upDown.target = scaleInput(doc["y"] | 0.0f);
        }
    } else if (strcmp(type, "calibrate") == 0) {
        if (ambient) {
            Log.warn("calibrate ignored: ambient mode is on");
        } else if (!doc["dir"].is<int>()) {
            Log.warn("calibrate ignored: missing dir");
        } else {
            int dir = doc["dir"];
            if (dir == CAL_LEFT_RIGHT || dir == CAL_UP_DOWN) {
                pendingCalibrate = dir; // handled in loop()
            } else {
                Log.warn("calibrate ignored: bad dir %d", dir);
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
            leftRight.target = scaleGoto(doc["x"].as<float>());
            upDown.target = scaleGoto(doc["y"].as<float>());
        }
    } else if (strcmp(type, "center") == 0) {
        if (!ambient) { //ambient mode has higher priority here. Disable it to calibrate.
            stopMotors();
        }
    } else if (strcmp(type, "ambient") == 0) {
        if (doc["enabled"].is<bool>()) {
            bool enabled = doc["enabled"];
            if (enabled != ambient) {
                ambient = enabled; // flip first so loop() can't write another ambient target after the stop
                stopMotors(); // hand the motors over cleanly in either direction
                setAmbient(leftRight,enabled);
                setAmbient(upDown,enabled);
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
    for (pin_t p: pinsOut) pinMode(p, OUTPUT);//i found this on the line.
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
        if (!wasConnected) lastPacket = millis(); // fresh connection, restart the failsafe clock
        // Ambient mode only gets a heart rate about once a minute, so it is exempt from the packet timeout.
        if (!ambient && millis() - lastPacket > TIMEOUT_MS) {
            stopMotors();
        }
    }
    wasConnected = connected;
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
        // Scale BEFORE truncating: (int)sin() is always 0, which is why the motors never moved.
        leftRight.target = (long)(sinf(phase) * AMBIENT_SCALE);
        upDown.target = (long)(sinf(phase) * cosf(phase) * AMBIENT_SCALE);
    }
    stepMotor(upDown);
    stepMotor(leftRight);
}
