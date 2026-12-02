    #include <math.h>
    #include <stdlib.h>
    #include "Particle.h"
    #include "motorController.h"
    // Call every loop, never block. Returns true while the motor still has work to do
    // (when false disable the driver and drop holding current to conserve battery).
    bool stepMotor(MotorController& m){
        float currentSpeed = m.ambient ? m.maxSpeedAmbient : m.maxSpeed;        // check if the motor is in ambient mode and slow it down
        float currentAccel = m.ambient ? m.accelAmbient : m.accel;              // check if the motor is in ambient mode and accel it down
        unsigned long now = micros();                                           // self explanatory
        float dt = (now - m.lastUpdate) * 1e-6f;                                // derivatives yay
        m.lastUpdate = now;                                                     // touch the value
        if (dt > 0.05f) dt = 0.05f;                                             // ignore long gap and break code if such.
        long remaining = m.target - m.steps;                                   // how many steps are left until goal.
        if (remaining == 0) {                                                   // arrived, nothing to do.
            m.speed = 0;
            // keep holding torque until the motor has been idle for inactiveMs, so jittery targets don't toggle the driver.
            if (m.enabled && millis() - m.lastActive >= m.inactiveMs) disable(m);
            return false;
        }
        m.lastActive = millis();                                                // has work: restart the inactivity clock
        enable(m);                                                              // enable m if not already
        int8_t want = remaining > 0 ? 1 : -1;                                   // direction of acceleration
        if (m.speed == 0) { m.dir = want; m.nextStep = now; }                   // from standstill pick direction
        bool reversing = want != m.dir;                                         // target is behind us: stop first
        float brake = (m.speed * m.speed) / (2.0f * currentAccel);              // distance needed to stop from the CURRENT speed (not max speed)
        bool braking = reversing || (float)labs(remaining) <= brake;
        m.speed += (braking ? -currentAccel : currentAccel) * dt;               // change speed by derivative.
        if (m.speed > currentSpeed) m.speed = currentSpeed;                     // cap
        if (m.speed < m.minSpeed) {                                             // floor
            if (reversing) { m.speed = 0; return true; }                        // fully stopped; next call reverses
            m.speed = m.minSpeed;                                               // creep in / start up
        }
        if ((long)(now - m.nextStep) < 0) return true;                          // not time for a step yet
        digitalWrite(m.dirPin, m.dir > 0 ? HIGH : LOW);                         // directional based on the current direction.
        pulse(m.stepPin);
        m.steps += m.dir;
        m.nextStep = now + (unsigned long)(1e6f / m.speed);
        return true;
    }
    //subroutine functions
    void calibrate(MotorController& m){
        // The motor is wherever the user jogged it: that spot becomes 0. The target must be zeroed too, otherwise
        // the old jog target (still in the target field) is now measured from the new zero and the motor jumps there.
        // Don't toggle the driver here: de-energizing the coils lets the rotor snap to a detent and shifts the zero.
        m.steps = 0;
        m.target = 0;
        m.speed = 0;
        m.minLimit = -MAX_RANGE;    // the old edges were measured from the old center, so they are meaningless now.
        m.maxLimit = MAX_RANGE;
    }
    bool setLimit(MotorController& m, bool isMax){
        // The jog target is what the user sees and confirms; the motor may still be on its way there.
        long edge = m.target;
        if (isMax ? edge <= 0 : edge >= 0) return false; // edges must lie on their own side of the calibrated center.
        if (isMax) m.maxLimit = edge;
        else m.minLimit = edge;
        return true;
    }
    void powerSave(MotorController& m,bool saving){
        m.powerSaving = saving;
        if(!saving)enable(m);
    }
    void setAmbient(MotorController& m,bool ambient){
        m.ambient = ambient;
        powerSave(m,!ambient);
    }
    bool enable(MotorController& m){
        m.enabled = true;
        digitalWrite(m.enablePin,LOW);
        return false;
    }
    bool disable(MotorController& m){
        if(!m.powerSaving)return true;//don't disable the pin but pretend like you did. 
        m.enabled = false;
        digitalWrite(m.enablePin,HIGH);
        return true;
    }
    void pulse(pin_t pin){
        digitalWrite(pin, HIGH);
        delayMicroseconds(5);   // drivers want like 1-2us, 5 is supersafe. define maybe?
        digitalWrite(pin, LOW);
    }