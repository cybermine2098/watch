#pragma once //keep ts compiler from loading this multiple times.
#include "Particle.h" // pin_t, int8_t: don't rely on whoever includes us having done this first.
// Trapefoid type ramping. _/***\_
#define MAX_RANGE 100 //100 steps in either direction.
#define INACTIVE_MS 10000 //how long a motor must sit with nothing to do before its driver is disabled (power saving).
struct MotorController {
    pin_t dirPin;
    pin_t enablePin;
    pin_t stepPin;
    long target = 0;                // absolute target in steps (can be - or +)
    long steps = 0;                 // current position; set to 0 when calibrated
    float speed = 0;                // current speed, steps/s (>= 0)
    int8_t dir = 1;                 // direction currently moving (+1 / -1)
    unsigned long nextStep = 0;     // micros() when the next step is due per motor
    unsigned long lastUpdate = 0;   // micros() of last speed update per motor
    unsigned long lastActive = 0;   // millis() when the motor last had somewhere to go; drives INACTIVE_MS
    bool enabled = true;            // is this motor currently powered? (timeout from inactive_ms)
    bool ambient = false;           // is it in ambient mode?
    bool powerSaving = true;        // is the motor in power saving mode?
    
    long minLimit = -MAX_RANGE;     // lowest allowed target (steps from center). Calibration will set this per motor.
    long maxLimit = MAX_RANGE;      // highest allowed target (steps from center).

    unsigned long inactiveMs = INACTIVE_MS; // idle time before the driver is disabled (set from Config)

    float maxSpeedAmbient = 150;    // steps/s cruise limit in ambient mode
    float accelAmbient = 150;       // steps/s^2 ramp rate in ambient mode
    float maxSpeed = 800;           // steps/s cruise limit
    float accel    = 200;          // steps/s^2 ramp rate (smoothing values)
    float minSpeed = 10;            // steps/s avoid stalling. This is as slow as the motor can go b4 stopping.
};

bool enable(MotorController& m);
bool disable(MotorController& m);

void setAmbient(MotorController& m, bool ambient);
void powerSave(MotorController& m, bool saving);

void calibrate(MotorController& m); //re-centers a motor (and resets its limits to +-MAX_RANGE, they were measured from the old center).
bool setLimit(MotorController& m, bool isMax); //records the current target as the max (or min) edge. false if it is on the wrong side of center.
void pulse(pin_t pin);              //pulses a motor.
bool stepMotor(MotorController& m); //moves a motor.