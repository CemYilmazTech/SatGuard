// Transparent USB <-> GNSS UART bridge for an ESP32 devkit (Arduino-ESP32).
//
// Wiring (classic ESP32 devkit, change the pins below if you use others):
//   GNSS TX -> GPIO16 (GNSS_RX)      GNSS RX -> GPIO17 (GNSS_TX)
//   GNSS VCC -> 3V3                  GNSS GND -> GND
//
// BAUD is used on BOTH sides: ESP32 <-> module, and ESP32 <-> phone (through the devkit's
// UART-to-USB chip). Set it to the module's output baud (u-blox default is 9600). The app
// sweeps 9600 / 115200 / 38400 / 57600 / 230400 / 460800 and remembers the one that works.
//
// Do NOT print debug text on Serial: everything on it goes to the phone as GNSS data.
// (On ESP32-S2/S3/C3 with native USB, Serial is USB-CDC and the baud value is ignored.)

#include <Arduino.h>

static const uint32_t BAUD = 115200;
static const int GNSS_RX = 16;
static const int GNSS_TX = 17;

void setup() {
  Serial.setRxBufferSize(2048);
  Serial.begin(BAUD);
  Serial2.setRxBufferSize(4096);
  Serial2.begin(BAUD, SERIAL_8N1, GNSS_RX, GNSS_TX);
}

void loop() {
  uint8_t buf[256];
  bool moved = false;

  size_t n = Serial2.available();            // module -> phone
  if (n) {
    n = Serial2.readBytes(buf, min(n, sizeof(buf)));
    Serial.write(buf, n);
    moved = true;
  }

  n = Serial.available();                    // phone -> module (configuration commands)
  if (n) {
    n = Serial.readBytes(buf, min(n, sizeof(buf)));
    Serial2.write(buf, n);
    moved = true;
  }

  if (!moved) delay(1);
}
