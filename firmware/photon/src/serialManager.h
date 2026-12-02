#pragma once
#include "motorController.h"
#define PROGRESS_SIZE 100 //bar is 2*this+1 units long.
void startSerial();
void printMotor(const char* label, MotorController& m); //appends one status line (label, progress bar, position, target) to the frame.
void commit();                       //draws the frame in place at the top of the terminal (ANSI clear/home), then empties it.
