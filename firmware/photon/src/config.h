#pragma once
#include "Particle.h"

// Tunables the phone can change at runtime ({"type":"config","k":<key>,"v":<value>}) and persist to EEPROM
// ({"type":"save"}). Calibration limits are deliberately NOT here: a stepper's position is unknown after a power
// cycle, so limits saved from an old center would be meaningless.
struct Config {
    uint32_t magic;
    uint16_t version;
    float maxSpeed;      // steps/s cruise limit while following input
    float accel;         // steps/s^2 ramp while following input
    float maxSpeedAmb;   // steps/s cruise limit in ambient mode
    float accelAmb;      // steps/s^2 ramp in ambient mode
    float stepsPerDeg;   // motor steps per degree of pos/goto input
    float ambRadPerBpm;  // ambient sweep speed (rad/s) per bpm
    float timeoutMs;     // failsafe: center the motors after this long without a pos packet
    float inactiveMs;    // disable an idle driver after this long
};

extern Config cfg;

void loadConfig();      // EEPROM -> cfg (defaults when empty or from an older layout)
void saveConfig();      // cfg -> EEPROM. Blocks for a few ms: call from loop() only.
void defaultConfig(Config& c);

// Key table for set/get by name.
int configKeyCount();
const char* configKeyName(int i);
float configGet(int i);
// Validates and stores. Returns false for an unknown key or an out-of-range / non-finite value.
bool configSet(const char* key, float value);
