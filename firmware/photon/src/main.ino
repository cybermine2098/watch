#include "Particle.h"
#include <ArduinoJson.h>   // ArduinoJson 7 (JsonDocument without a capacity)
#include <math.h>
#include <string.h>
#include "config.h"
#include "motorController.h"
#include "serialManager.h"

// Protocol: docs/PROTOCOL.md. The phone app is the only BLE central; it writes JSON commands to RX and
// receives status / config JSON as notifications on TX.

#define STATUS_PRINT_MS 150 //how often the serial status bars are printed.
#define STATUS_NOTIFY_MS 200 //how often a status notification goes to the phone.
#define CONFIG_NOTIFY_GAP_MS 20 //spacing between the config notifications of one "get" so none are dropped.
// Ambient sweeps each motor edge to edge of its calibrated range (MotorController minLimit/maxLimit, default +-MAX_RANGE),
// but never with an amplitude whose peak speed would exceed this fraction of maxSpeedAmbient, so the motor can always keep up.
#define AMBIENT_MAX_SPEED_FRACTION 0.9f
#define TWO_PI_F 6.2831853f
const BleUuid serviceUuid("6E400001-B5A3-F393-E0A9-E50E24DCCA9E");//random but static
const BleUuid rxUuid("6E400002-B5A3-F393-E0A9-E50E24DCCA9E");     //phone -> photon commands
const BleUuid txUuid("6E400003-B5A3-F393-E0A9-E50E24DCCA9E");     //photon -> phone status (notify)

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
// Calibration jogs (goto) get a longer window: a slow BLE moment must not walk the motor back to center mid-jog.
const unsigned long JOG_TIMEOUT_MS = 3000;
volatile bool jogWindow = false;      // true after goto (JOG_TIMEOUT_MS applies), false after pos (cfg.timeoutMs)
volatile unsigned long lastPacket = 0;

// Calibration directions ("dir" field of a calibrate packet). "point" is center, min or max:
// center zeroes the motor where it is, min/max record the current jog target as that edge (min < 0 < max).
#define CAL_LEFT_RIGHT 0
#define CAL_UP_DOWN    1

// Shared between the BLE callback thread and loop(), so volatile.
volatile bool ambient = false;//ambient mode switch. Ignores inputs and controls the motors with algorithms instead of inputs.
volatile int heartRate = 60;   // latest heart rate (bpm) reported by the phone. Drives ambient velocity.
volatile int pendingCalibrate = -1; // -1 none, else CAL_*. Calibration may block, so it runs from loop(), not the BLE callback.
volatile int pendingAmbient = -1;   // -1 none, else 0/1. setAmbient() touches driver pins, so it also runs from loop().
volatile bool pendingApply = false; // config changed: copy it into the motors from loop()
volatile bool pendingSave = false;  // persist config (EEPROM write blocks, so loop() only)
volatile int pendingGet = -1;       // -1 none, else index of the next config key to notify

MotorController upDown;
MotorController leftRight;

static float clampf(float v, float lo, float hi) { return v < lo ? lo : v > hi ? hi : v; }

// Degrees from the phone -> target inside the motor's calibrated limits. Rejects NaN/inf.
static long scaleInput(const MotorController& m, float deg) {
    if (!isfinite(deg)) return 0;
    return (long)clampf(deg * cfg.stepsPerDeg, (float)m.minLimit, (float)m.maxLimit);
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
static long scaleGoto(float deg) {
    if (!isfinite(deg)) return 0;
    return (long)clampf(deg * cfg.stepsPerDeg, -GOTO_LIMIT, GOTO_LIMIT);
}
static void stopMotors() {
    upDown.target = 0;
    leftRight.target = 0;
}
static void applyConfig() {
    MotorController* ms[] = {&upDown, &leftRight};
    for (MotorController* m : ms) {
        m->maxSpeed = cfg.maxSpeed;
        m->accel = cfg.accel;
        m->maxSpeedAmbient = cfg.maxSpeedAmb;
        m->accelAmbient = cfg.accelAmb;
        m->inactiveMs = (unsigned long)cfg.inactiveMs;
    }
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
            // x = tilt left/right, y = tilt forward/back, in degrees.
            jogWindow = false;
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
        // x/y arrive as decimals ("0.50"), which ArduinoJson does not count as an int,
        // so test is<float>() (true for both integer and decimal numbers).
        } else if (!doc["x"].is<float>() || !doc["y"].is<float>()) {
            Log.warn("goto ignored: missing x/y");
        } else {
            jogWindow = true;
            leftRight.target = scaleGoto(doc["x"].as<float>());
            upDown.target = scaleGoto(doc["y"].as<float>());
        }
    } else if (strcmp(type, "center") == 0 || strcmp(type, "reset") == 0) { // "reset": same thing, go back to center.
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
    } else if (strcmp(type, "config") == 0) {
        const char *k = doc["k"] | "";
        if (!doc["v"].is<float>() || !configSet(k, doc["v"].as<float>())) {
            Log.warn("config ignored: bad key/value '%s'", k);
        } else {
            pendingApply = true;
        }
        pendingGet = 0; // echo the whole config back so the phone shows what actually stuck
    } else if (strcmp(type, "get") == 0) {
        pendingGet = 0;
    } else if (strcmp(type, "save") == 0) {
        pendingSave = true;
    } else {
        Log.warn("Unknown command '%s'", type);
    }
    lastPacket = millis();
}

//main functions and threads
BleCharacteristic rxChar("rx", BleCharacteristicProperty::WRITE_WO_RSP | BleCharacteristicProperty::WRITE,
        rxUuid, serviceUuid, onWrite, nullptr);
BleCharacteristic txChar("tx", BleCharacteristicProperty::NOTIFY, txUuid, serviceUuid);

// The 128-bit UUID alone nearly fills the 31 byte advertising packet, so the name goes in the scan response.
static void startAdvertising() {
    BleAdvertisingData adv;
    adv.appendServiceUUID(serviceUuid);
    BleAdvertisingData scanResponse;
    scanResponse.appendLocalName("Olive's Photon 2");
    BLE.advertise(&adv, &scanResponse);
}

static void notifyJson(const char* json) {
    txChar.setValue((const uint8_t*)json, strlen(json));
}

// ~100 bytes: needs the larger MTU the phone requests (247). At the 23 byte default it would be truncated.
static void sendStatus() {
    char buf[160];
    snprintf(buf, sizeof(buf),
             "{\"t\":\"st\",\"lr\":[%ld,%ld,%ld,%ld],\"ud\":[%ld,%ld,%ld,%ld],\"amb\":%d,\"hr\":%d}",
             leftRight.steps, leftRight.target, leftRight.minLimit, leftRight.maxLimit,
             upDown.steps, upDown.target, upDown.minLimit, upDown.maxLimit,
             ambient ? 1 : 0, heartRate);
    notifyJson(buf);
}

static void sendConfigKey(int i) {
    char buf[80];
    snprintf(buf, sizeof(buf), "{\"t\":\"cfg\",\"k\":\"%s\",\"v\":%g}", configKeyName(i), (double)configGet(i));
    notifyJson(buf);
}

void setup() {
    startSerial();
    loadConfig();
    //init controllers.
    upDown = {DIR_1, ENABLE_1, STEP_1};
    leftRight = {DIR_2, ENABLE_2, STEP_2};
    applyConfig();
    for (pin_t p: pinsOut) {
        pinMode(p, OUTPUT);//i found this on the line.
        digitalWrite(p, LOW); // defined start state: driver enabled (matches MotorController.enabled), full-step mode, no step/dir.
    }
    disable(upDown);
    disable(leftRight);
    BLE.setDesiredAttMtu(247);
    BLE.addCharacteristic(rxChar);
    BLE.addCharacteristic(txChar);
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
            jogWindow = false;
            lastPacket = millis();
        }
        // Read lastPacket BEFORE millis(): the BLE thread updates it at any moment, and if it lands between the two
        // reads then lastPacket > now, the unsigned subtraction wraps to ~4 billion and the failsafe fires spuriously.
        unsigned long last = lastPacket;
        unsigned long now = millis();
        unsigned long window = jogWindow ? JOG_TIMEOUT_MS : (unsigned long)cfg.timeoutMs;
        // Ambient mode only gets a heart rate now and then, so it is exempt from the packet timeout.
        if (!ambient && now - last > window) {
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
    if (pendingApply) {
        pendingApply = false;
        applyConfig();
    }
    if (pendingSave) {
        pendingSave = false;
        saveConfig();
        if (connected) notifyJson("{\"t\":\"saved\"}");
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
        float omega = hr * cfg.ambRadPerBpm;
        phase += omega * dt;
        if (phase > TWO_PI_F) phase -= TWO_PI_F;
        // Peak target speed is amplitude * angular speed (sin*cos is a double-frequency half-height wave, same peak speed),
        // so cap the amplitude at what the ambient speed limit can follow.
        float maxAmp = AMBIENT_MAX_SPEED_FRACTION * leftRight.maxSpeedAmbient / omega;
        // Scale BEFORE truncating: (int)sin() is always 0, which is why the motors never moved.
        leftRight.target = ambientTarget(leftRight, sinf(phase), maxAmp);
        upDown.target = ambientTarget(upDown, sinf(phase) * cosf(phase), maxAmp);
    }
    stepMotor(upDown);
    stepMotor(leftRight);
    if (connected) {
        // Config readback first (one key per notification, spaced out), then the periodic status.
        static unsigned long lastCfgMs = 0;
        int g = pendingGet;
        if (g >= 0 && millis() - lastCfgMs >= CONFIG_NOTIFY_GAP_MS) {
            lastCfgMs = millis();
            sendConfigKey(g);
            pendingGet = g + 1 < configKeyCount() ? g + 1 : -1;
        }
        static unsigned long lastStatusMs = 0;
        if (millis() - lastStatusMs >= STATUS_NOTIFY_MS) {
            lastStatusMs = millis();
            sendStatus();
        }
    }
    // Live status bars over USB serial so printing never disturbs step timing.
    static unsigned long lastPrintMs = 0;
    if (millis() - lastPrintMs >= STATUS_PRINT_MS) {
        lastPrintMs = millis();
        printMotor("LR", leftRight);
        printMotor("UD", upDown);
        commit();
    }
}
