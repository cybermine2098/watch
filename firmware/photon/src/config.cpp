#include <math.h>
#include <string.h>
#include "config.h"

#define CONFIG_MAGIC 0x4F4C5645u // "OLVE"
#define CONFIG_VERSION 1
#define CONFIG_ADDR 0

Config cfg;

void defaultConfig(Config& c) {
    c.magic = CONFIG_MAGIC;
    c.version = CONFIG_VERSION;
    c.maxSpeed = 800;
    c.accel = 200;
    c.maxSpeedAmb = 150;
    c.accelAmb = 150;
    c.stepsPerDeg = 10;
    c.ambRadPerBpm = 0.005f; // 60bpm = 0.3 rad/s
    c.timeoutMs = 1000;
    c.inactiveMs = 10000;
}

void loadConfig() {
    Config c;
    EEPROM.get(CONFIG_ADDR, c);
    if (c.magic != CONFIG_MAGIC || c.version != CONFIG_VERSION) defaultConfig(c);
    cfg = c;
}

void saveConfig() {
    cfg.magic = CONFIG_MAGIC;
    cfg.version = CONFIG_VERSION;
    EEPROM.put(CONFIG_ADDR, cfg);
}

struct Key {
    const char* name;
    float Config::*field;
    float lo;
    float hi;
};

// Ranges are sanity bounds, not tuning advice: they stop a typo from launching the motor.
static const Key KEYS[] = {
    {"maxSpeed",     &Config::maxSpeed,     10,    5000},
    {"accel",        &Config::accel,        10,    20000},
    {"maxSpeedAmb",  &Config::maxSpeedAmb,  10,    5000},
    {"accelAmb",     &Config::accelAmb,     10,    20000},
    {"stepsPerDeg",  &Config::stepsPerDeg,  0.1f,  1000},
    {"ambRadPerBpm", &Config::ambRadPerBpm, 0.0001f, 0.1f},
    {"timeoutMs",    &Config::timeoutMs,    200,   10000},
    {"inactiveMs",   &Config::inactiveMs,   500,   600000},
};
static const int KEY_COUNT = sizeof(KEYS) / sizeof(KEYS[0]);

int configKeyCount() { return KEY_COUNT; }
const char* configKeyName(int i) { return (i >= 0 && i < KEY_COUNT) ? KEYS[i].name : ""; }
float configGet(int i) { return (i >= 0 && i < KEY_COUNT) ? cfg.*(KEYS[i].field) : NAN; }

bool configSet(const char* key, float value) {
    if (!isfinite(value)) return false;
    for (int i = 0; i < KEY_COUNT; i++) {
        if (strcmp(key, KEYS[i].name) != 0) continue;
        if (value < KEYS[i].lo || value > KEYS[i].hi) return false;
        cfg.*(KEYS[i].field) = value; // aligned 32-bit store: atomic on Cortex-M, safe from the BLE thread
        return true;
    }
    return false;
}
