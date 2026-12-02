#include "Particle.h"
#include "serialManager.h"

// One frame of status lines, drawn in place with ANSI codes so the terminal reads like a live dashboard.
static String frame;

void startSerial() {
    Serial.begin(115200);
}

void printMotor(const char* label, MotorController& m) {
    long lo = m.minLimit < 0 ? m.minLimit : -1;
    long hi = m.maxLimit > 0 ? m.maxLimit : 1;
    // Map position into [-PROGRESS_SIZE, PROGRESS_SIZE] relative to each side's limit.
    long cell = m.steps >= 0 ? (m.steps * PROGRESS_SIZE) / hi : -(m.steps * PROGRESS_SIZE) / lo;
    if (cell > PROGRESS_SIZE) cell = PROGRESS_SIZE;
    if (cell < -PROGRESS_SIZE) cell = -PROGRESS_SIZE;
    String bar;
    bar.reserve(2 * PROGRESS_SIZE + 3);
    bar += '[';
    for (long i = -PROGRESS_SIZE; i <= PROGRESS_SIZE; i++) {
        bar += i == cell ? '#' : i == 0 ? '|' : '-';
    }
    bar += ']';
    frame += String::format("%s %s pos %6ld tgt %6ld lim [%ld,%ld]%s\r\n", label, bar.c_str(), m.steps, m.target,
                            m.minLimit, m.maxLimit, m.enabled ? "" : " (off)");
}

void commit() {
    if (!Serial.isConnected()) {
        frame = "";
        return;
    }
    Serial.print("\x1b[H\x1b[2J");
    Serial.print(frame);
    frame = "";
}
