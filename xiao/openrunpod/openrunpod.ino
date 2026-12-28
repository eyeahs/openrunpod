// OpenRunPod firmware for Seeed XIAO nRF52840 Sense (Seeed nRF52 Boards, non-mbed core)
//
// Stream raw gyro and accelerometer samples from the onboard LSM6DS3TR-C at 833 Hz over BLE or USB.
// The pod preserves sample order, indices and timestamps. The app estimates speed and grade.
//
// Operation
//   - Start streaming on BLE notification subscription or USB START. Power down the IMU on disconnect.
//   - After two minutes on battery without a BLE connection, enter System OFF. Wake on IMU motion.
//   - The IMU FIFO and RAM queue absorb short BLE delays.
//   - Flag FIFO overruns and queue drops in the packet and advance indices to account for elapsed time.
//
// Active-low LEDs
//   Amber indicates charging, solid green indicates charge completion and a red double flash indicates low battery.
//   Blue flashes while advertising, green pulses while streaming and rapid red flashes indicate an IMU error.
#include <Arduino.h>
#include <bluefruit.h>
#include <nrf_gpio.h>

#include "imu_pump.h"
#include "accel_offset_store.h"
#include "lsm6ds3.h"
#include "packetizer.h"
#include "protocol.h"
#include "usb_protocol.h"

static const uint8_t LED_ON = LOW;  // The board defines LED_STATE_ON as 1, but the physical LEDs turn on at LOW.
static const uint8_t LED_OFF = HIGH;
static const uint32_t DEEP_SLEEP_IDLE_MS = 120000;

static BLEService podService(orp::SERVICE_UUID_LE);
static BLECharacteristic streamChr(orp::STREAM_UUID_LE);
static BLECharacteristic calibrationChr(orp::CALIBRATION_UUID_LE);
static BLECharacteristic storedOffsetChr(orp::STORED_ACCEL_OFFSET_UUID_LE);
static BLECharacteristic batteryStatusChr(orp::BATTERY_STATUS_UUID_LE);

static const uint32_t batteryDividerPin = 14;  // P0.14, active low
static const uint32_t chargerStatusPin = 17;   // P0.17, active low
static uint8_t batteryStatus[] = {255, 0};
static bool chargeComplete = false;
static bool batteryLow = false;

static uint32_t nowUs() { return micros(); }

static Lsm6ds3 imu;
static orp::AccelOffsetStore offsetStore;
static Lsm6ds3::AccelOffset savedOffset;
static bool hasSavedOffset = false;
static bool savedOffsetActive = false;
static orp::SampleQueue queue;
static orp::SyncTracker syncTracker;
static orp::ImuPump<Lsm6ds3> pump(imu, queue, syncTracker, nowUs);

static bool imuFound = false;
static bool imuRunning = false;
static uint32_t lastConnectedOrPoweredMs = 0;
static volatile bool wantStream = false;  // Connected with notifications enabled. Updated by the BLE callback task.
static volatile uint16_t connHandle = BLE_CONN_HANDLE_INVALID;
struct CalibrationRequest {
  uint16_t handle;
  bool store;
  int8_t steps[3];
};
static QueueHandle_t calibrationRequests;

static uint16_t seq = 0;
static const uint32_t USB_LEASE_MS = 4000;
static bool usbStreaming = false;
static uint32_t usbLastStartMs = 0;
static orp::UsbCommandReader usbReader;
static orp::UsbCommand usbCalibration = {};
static uint8_t usbFrame[orp::USB_MAX_FRAME];
static uint16_t usbFrameLength = 0;
static uint16_t usbFrameSent = 0;

// USB serial diagnostics every five seconds. See pump.stats for IMU counters.
static uint32_t statPackets = 0;
static uint32_t statNotifyFails = 0;
static uint32_t statImuStartFails = 0;

// ---------------------------------------------------------------- BLE

static void onConnect(uint16_t handle) {
  connHandle = handle;
  BLEConnection* conn = Bluefruit.Connection(handle);
  if (conn) {
    // Use the 2M PHY and long link-layer packets for throughput. The app requests MTU 247.
    conn->requestPHY();
    conn->requestDataLengthUpdate();
  }
}

static void onDisconnect(uint16_t handle, uint8_t reason) {
  (void)handle;
  (void)reason;
  connHandle = BLE_CONN_HANDLE_INVALID;
  if (calibrationRequests) xQueueReset(calibrationRequests);
  wantStream = false;
}

static void onCccdWrite(uint16_t handle, BLECharacteristic* chr, uint16_t value) {
  (void)value;
  if (chr->uuid == streamChr.uuid) wantStream = chr->notifyEnabled(handle);
}

static void onCalibrationWrite(uint16_t handle, BLECharacteristic* chr, uint8_t* data, uint16_t length) {
  if (handle != connHandle || !calibrationRequests) return;
  CalibrationRequest request = {handle, chr == &storedOffsetChr, {}};
  if (request.store) {
    if (length != sizeof(request.steps)) return;
    memcpy(request.steps, data, sizeof(request.steps));
  } else if (length != 1 || data[0] != orp::CALIBRATE_ACCEL_ZERO) {
    return;
  }
  xQueueSend(calibrationRequests, &request, 0);
}

static uint8_t estimateBatteryPercent(uint16_t millivolts) {
  // Approximate single-cell LiPo discharge curve under light load.
  static const uint16_t voltage[] = {3300, 3650, 3730, 3790, 3860, 3960, 4090, 4200};
  static const uint8_t percent[] = {0, 10, 20, 40, 60, 80, 95, 100};
  for (size_t i = 1; i < sizeof(percent); ++i) {
    if (millivolts <= voltage[i]) {
      if (millivolts <= voltage[0]) return 0;
      return percent[i - 1] + (millivolts - voltage[i - 1]) * (percent[i] - percent[i - 1])
          / (voltage[i] - voltage[i - 1]);
    }
  }
  return 100;
}

static void updateBatteryStatus(uint32_t nowMs) {
  static uint32_t lastUpdateMs = 0;
  static uint32_t lastUsbMs = 0;
  static uint8_t chargingSamples = 0;
  static uint8_t stoppedSamples = 0;
  static bool chargingObserved = false;
  if (nowMs - lastUpdateMs < 1000) return;
  lastUpdateMs = nowMs;
  const bool usbPowered = NRF_POWER->USBREGSTATUS & POWER_USBREGSTATUS_VBUSDETECT_Msk;
  const bool charging = usbPowered && !nrf_gpio_pin_read(chargerStatusPin);
  if (usbPowered) {
    lastUsbMs = nowMs;
    if (charging) {
      stoppedSamples = 0;
      chargeComplete = false;
      if (chargingSamples < 3) ++chargingSamples;
      if (chargingSamples == 3) chargingObserved = true;
    } else {
      chargingSamples = 0;
      if (chargingObserved && stoppedSamples < 5) ++stoppedSamples;
      chargeComplete = stoppedSamples == 5;
    }
  } else {
    chargingSamples = stoppedSamples = 0;
    chargingObserved = chargeComplete = false;
    if (lastUsbMs == 0 || nowMs - lastUsbMs >= 5000) {
      const uint32_t adc = analogRead(PIN_VBAT);
      const uint16_t mv = adc * 2400ULL * 1510ULL / (4096ULL * 510ULL);
      batteryStatus[0] = mv >= 2500 && mv <= 4300 ? estimateBatteryPercent(mv) : 255;
      batteryLow = batteryStatus[0] <= (batteryLow ? 20 : 15);
    }
  }
  batteryStatus[1] = (usbPowered ? 1 : 0) | (charging ? 2 : 0);
  batteryStatusChr.write(batteryStatus, sizeof(batteryStatus));
}

static void setupBle() {
  // Configure MTU 247 and long connection events before begin().
  Bluefruit.configPrphBandwidth(BANDWIDTH_MAX);
  Bluefruit.begin();
  Bluefruit.autoConnLed(false);  // Control the LEDs directly.
  Bluefruit.setTxPower(4);
  Bluefruit.setName("OpenRunPod");
  Bluefruit.Periph.setConnectCallback(onConnect);
  Bluefruit.Periph.setDisconnectCallback(onDisconnect);
  Bluefruit.Periph.setConnInterval(6, 12);  // 7.5–15 ms in 1.25 ms units

  podService.begin();
  streamChr.setProperties(CHR_PROPS_NOTIFY);
  streamChr.setPermission(SECMODE_OPEN, SECMODE_NO_ACCESS);
  streamChr.setMaxLen(orp::MAX_PAYLOAD);
  streamChr.setCccdWriteCallback(onCccdWrite);
  streamChr.begin();

  calibrationChr.setProperties(CHR_PROPS_WRITE);
  calibrationChr.setPermission(SECMODE_NO_ACCESS, SECMODE_OPEN);
  calibrationChr.setFixedLen(1);
  calibrationChr.setWriteCallback(onCalibrationWrite);
  calibrationChr.begin();

  storedOffsetChr.setProperties(CHR_PROPS_WRITE);
  storedOffsetChr.setPermission(SECMODE_NO_ACCESS, SECMODE_OPEN);
  storedOffsetChr.setFixedLen(3);
  storedOffsetChr.setWriteCallback(onCalibrationWrite);
  storedOffsetChr.begin();

  batteryStatusChr.setProperties(CHR_PROPS_READ);
  batteryStatusChr.setPermission(SECMODE_OPEN, SECMODE_NO_ACCESS);
  batteryStatusChr.setFixedLen(sizeof(batteryStatus));
  batteryStatusChr.begin();
  batteryStatusChr.write(batteryStatus, sizeof(batteryStatus));

  // The app filters by service UUID. Reserve 18 advertising bytes for the 128-bit UUID and put the name in the scan response.
  Bluefruit.Advertising.addFlags(BLE_GAP_ADV_FLAGS_LE_ONLY_GENERAL_DISC_MODE);
  Bluefruit.Advertising.addTxPower();
  Bluefruit.Advertising.addService(podService);
  Bluefruit.ScanResponse.addName();
  Bluefruit.Advertising.restartOnDisconnect(true);
  Bluefruit.Advertising.setInterval(32, 244);  // Advertise every 20 ms for 30 seconds, then every 152.5 ms (0.625 ms units).
  Bluefruit.Advertising.setFastTimeout(30);
  Bluefruit.Advertising.start(0);  // Advertise indefinitely.
}

// ---------------------------------------------------------------- IMU
// imu_pump.h handles FIFO reads, indexing and sync timestamps. Host tests use a simulated IMU.

static void startImu() {
  if (hasSavedOffset && !savedOffsetActive) {
    savedOffsetActive = imu.restoreAccelOffset(savedOffset, true, false);
    if (!savedOffsetActive) {
      statImuStartFails++;
      return;
    }
  }
  if (!imu.start()) {
    statImuStartFails++;
    return;
  }
  imuRunning = true;
  pump.onImuStarted();
}

static void stopImu() {
  imu.stop();
  imuRunning = false;
  pump.onImuStopped();
}

static void stopUsbStream() {
  usbStreaming = false;
  usbCalibration = {};
  usbFrameLength = usbFrameSent = 0;
  if (imuRunning) stopImu();
}

static void replyUsb(orp::UsbType type) {
  uint8_t reply[orp::USB_FRAME_OVERHEAD];
  if (Serial.availableForWrite() < int(sizeof(reply))) return;
  Serial.write(reply, orp::buildUsbFrame(reply, type, nullptr, 0));
  Serial.flush();
}

static void updateUsb(uint32_t nowMs) {
  if (!Serial.dtr()) {
    usbReader.reset();
    if (usbStreaming) stopUsbStream();
    return;
  }
  if (usbStreaming && nowMs - usbLastStartMs >= USB_LEASE_MS) stopUsbStream();

  // Limit work per loop, even if a serial terminal sends more than a command.
  for (int count = 0; count < 64; ++count) {
    const int byte = Serial.read();
    if (byte < 0) break;
    orp::UsbCommand command = {};
    if (!usbReader.push(uint8_t(byte), command)) continue;
    if (command.type == orp::USB_START) {
      if (!imuFound) {
        replyUsb(orp::USB_IMU_MISSING);
      } else if (!usbStreaming && wantStream) {
        replyUsb(orp::USB_BUSY);
      } else {
        if (!usbStreaming && imuRunning) stopImu();
        usbStreaming = true;
        usbLastStartMs = nowMs;
      }
    } else if (usbStreaming && command.type == orp::USB_STOP) {
      stopUsbStream();
    } else if (usbStreaming && usbCalibration.type == 0) {
      usbCalibration = command;
    }
  }
}

static bool canDeepSleep() {
  if (imuRunning || wantStream || connHandle != BLE_CONN_HANDLE_INVALID || Bluefruit.connected()) return false;
  uint32_t usbStatus;
  return sd_power_usbregstatus_get(&usbStatus) == NRF_SUCCESS &&
      !(usbStatus & POWER_USBREGSTATUS_VBUSDETECT_Msk);
}

static void updateDeepSleep(uint32_t nowMs) {
  if (!canDeepSleep()) {
    lastConnectedOrPoweredMs = nowMs;
    return;
  }
  if (nowMs - lastConnectedOrPoweredMs < DEEP_SLEEP_IDLE_MS) return;
  lastConnectedOrPoweredMs = nowMs;

  pinMode(PIN_LSM6DS3TR_C_INT1, INPUT_PULLDOWN);
  const bool armed = imu.armMotionWake();
  if (armed) delay(80);  // Do not sleep if motion is already triggering a wake.
  if (armed && digitalRead(PIN_LSM6DS3TR_C_INT1) == LOW && canDeepSleep() &&
      Bluefruit.Advertising.stop()) {
    if (canDeepSleep() && digitalRead(PIN_LSM6DS3TR_C_INT1) == LOW) {
      digitalWrite(LED_RED, LED_OFF);
      digitalWrite(LED_GREEN, LED_OFF);
      digitalWrite(LED_BLUE, LED_OFF);
      const uint32_t wakePin = g_ADigitalPinMap[PIN_LSM6DS3TR_C_INT1];
      nrf_gpio_cfg_sense_input(wakePin, NRF_GPIO_PIN_PULLDOWN, NRF_GPIO_PIN_SENSE_HIGH);
      sd_power_system_off();
      for (;;) __WFE();  // System OFF only returns if emulated by a debugger.
    }
    if (!Bluefruit.connected()) Bluefruit.Advertising.start(0);
  }
  pinMode(PIN_LSM6DS3TR_C_INT1, INPUT);
  imu.disarmMotionWake();
}

// ---------------------------------------------------------------- Transmission

static void sendPackets() {
  const uint16_t handle = connHandle;
  if (handle == BLE_CONN_HANDLE_INVALID) return;
  BLEConnection* conn = Bluefruit.Connection(handle);
  if (!conn) return;
  // Wait for a larger ATT MTU and fit each packet within it. The app cannot parse Bluefruit fragments.
  const int8_t* offset = imu.hasAccelOffset() ? imu.accelOffset() : nullptr;
  const uint16_t perPacket = orp::SampleQueue::samplesForMtu(conn->getMtu(), offset != nullptr);
  if (perPacket == 0) return;

  uint8_t pkt[orp::MAX_PAYLOAD];
  // Send full packets (19 samples, about 23 ms) in batches of up to eight to catch up without starving IMU polling.
  for (int i = 0; i < 8 && queue.count() >= perPacket; i++) {
    const uint16_t len = queue.buildPacket(pkt, perPacket, seq, syncTracker.syncTimeUs(), syncTracker.syncIndex(), offset);
    if (len == 0) break;
    if (savedOffsetActive && offset) pkt[1] |= orp::FLAG_ACCEL_OFFSET_PERSISTENT;
    if (!streamChr.notify(handle, pkt, len)) {  // Wait up to 100 ms for space in the transmit queue.
      statNotifyFails++;
      break;
    }
    queue.sent(orp::SampleQueue::samplesInPacket(len));
    seq++;
    statPackets++;
  }
}

static bool flushUsbFrame() {
  if (usbFrameSent == usbFrameLength) return true;
  if (!Serial.dtr()) return false;
  const int writable = Serial.availableForWrite();
  if (writable <= 0) return false;
  const uint16_t remaining = usbFrameLength - usbFrameSent;
  const uint16_t chunk = writable < remaining ? uint16_t(writable) : remaining;
  usbFrameSent += uint16_t(Serial.write(usbFrame + usbFrameSent, chunk));
  Serial.flush();
  return usbFrameSent == usbFrameLength;
}

static void sendUsbPackets() {
  if (!flushUsbFrame()) return;
  const int8_t* offset = imu.hasAccelOffset() ? imu.accelOffset() : nullptr;
  const uint16_t perPacket = orp::SampleQueue::samplesForMtu(orp::ATT_MTU, offset != nullptr);
  if (queue.count() < perPacket) return;
  uint8_t packet[orp::MAX_PAYLOAD];
  const uint16_t length = queue.buildPacket(packet, perPacket, seq, syncTracker.syncTimeUs(), syncTracker.syncIndex(), offset);
  if (length == 0) return;
  if (savedOffsetActive && offset) packet[1] |= orp::FLAG_ACCEL_OFFSET_PERSISTENT;
  usbFrameLength = orp::buildUsbFrame(usbFrame, orp::USB_STREAM, packet, length);
  usbFrameSent = 0;
  queue.sent(orp::SampleQueue::samplesInPacket(length));
  seq++;
  statPackets++;
  flushUsbFrame();
}

// ---------------------------------------------------------------- Status indicators

static void updateLeds(uint32_t nowMs) {
  bool red = false;
  bool green = false;
  bool blue = false;
  if (!imuFound) {
    red = (nowMs / 100) % 2 != 0;
  } else if (batteryStatus[1] & 2) {
    red = green = true;  // Amber while charging
  } else if (chargeComplete) {
    green = true;
  } else if (!(batteryStatus[1] & 1) && batteryLow) {
    const uint32_t phase = nowMs % 3000;
    red = phase < 150 || (phase >= 300 && phase < 450);
  } else if (imuRunning) {
    green = (nowMs % 2000) < 30;
  } else {
    blue = (nowMs % 1500) < 60;
  }
  digitalWrite(LED_RED, red ? LED_ON : LED_OFF);
  digitalWrite(LED_GREEN, green ? LED_ON : LED_OFF);
  digitalWrite(LED_BLUE, blue ? LED_ON : LED_OFF);
}

static void printStats(uint32_t nowMs) {
  static uint32_t last = 0;
  if (nowMs - last < 5000) return;
  last = nowMs;
  if (usbStreaming || !Serial) return;
  // Print integer ODR because some builds of this core omit printf support for %f.
  const unsigned long odrCentiHz = (unsigned long)(syncTracker.odrHz() * 100.0f + 0.5f);
  Serial.printf(
      "imu=%s who=0x%02X read=%s stream=%d idx=%lu queue=%u odr=%lu.%02lu fifoMax=%u pkts=%lu "
      "overrun=%lu realign=%lu i2cErr=%lu notifyFail=%lu dropped=%lu accelOffset=%d,%d,%d reset=0x%lX\n",
      imuFound ? "ok" : "MISSING", imu.whoAmI(), imu.burstMode() ? "burst" : "word", (int)imuRunning,
      (unsigned long)queue.nextIndex(), queue.count(), odrCentiHz / 100, odrCentiHz % 100, pump.stats.maxFifoSets,
      (unsigned long)statPackets, (unsigned long)pump.stats.overruns, (unsigned long)pump.stats.realigns,
      (unsigned long)(pump.stats.ioErrors + statImuStartFails), (unsigned long)statNotifyFails,
      (unsigned long)queue.droppedSamples(), imu.accelOffset()[0], imu.accelOffset()[1], imu.accelOffset()[2],
      (unsigned long)readResetReason());
  pump.stats.maxFifoSets = 0;
}

// ---------------------------------------------------------------- Main loop

void setup() {
  Serial.begin(115200);  // Start USB serial without blocking battery-powered operation.

  pinMode(PIN_LSM6DS3TR_C_INT1, INPUT);
  nrf_gpio_pin_clear(batteryDividerPin);
  nrf_gpio_cfg_output(batteryDividerPin);
  nrf_gpio_cfg_input(chargerStatusPin, NRF_GPIO_PIN_NOPULL);
  analogReference(AR_INTERNAL_2_4);
  analogReadResolution(12);
  const uint8_t ledPins[] = {LED_RED, LED_GREEN, LED_BLUE};
  for (const uint8_t pin : ledPins) {
    pinMode(pin, OUTPUT);
    digitalWrite(pin, LED_OFF);
  }
  imuFound = imu.begin();
  calibrationRequests = xQueueCreate(1, sizeof(CalibrationRequest));
  if (imuFound && offsetStore.begin()) hasSavedOffset = offsetStore.load(savedOffset);
  setupBle();  // Advertise even on IMU failure so the app can discover the pod and serial diagnostics remain available.
  lastConnectedOrPoweredMs = millis();
}

void loop() {
  const uint32_t nowMs = millis();
  updateBatteryStatus(nowMs);
  updateUsb(nowMs);
  updateLeds(nowMs);
  printStats(nowMs);

  if (!imuFound) {
    delay(50);
    return;
  }

  if (usbStreaming && wantStream && connHandle != BLE_CONN_HANDLE_INVALID) {
    Bluefruit.disconnect(connHandle);
  }
  const bool want = usbStreaming || wantStream;
  if (want && !imuRunning) startImu();
  if (!want && imuRunning) stopImu();
  updateDeepSleep(nowMs);

  if (!imuRunning) {
    pump.idle();  // Extend the clock while the IMU is off.
    delay(50);
    return;
  }

  CalibrationRequest request = {};
  const bool calibrateUsb = usbStreaming && usbCalibration.type != 0;
  if (calibrateUsb) {
    request.store = usbCalibration.type == orp::USB_STORE_OFFSET;
    memcpy(request.steps, usbCalibration.steps, sizeof(request.steps));
    usbCalibration = {};
  }
  const bool calibrateBle = !usbStreaming && calibrationRequests &&
      xQueueReceive(calibrationRequests, &request, 0) == pdTRUE && request.handle == connHandle && wantStream;
  if (calibrateUsb || calibrateBle) {
    pump.onImuStopped();
    delay(250);  // Wait for vibrations from tapping the phone screen to settle.
    const Lsm6ds3::AccelOffset previous = imu.accelOffsetSettings();
    const bool previousValid = imu.hasAccelOffset();
    bool applied = imu.calibrateAccelOffset(request.store ? request.steps : nullptr, !calibrateUsb);
    if (applied && request.store) {
      const Lsm6ds3::AccelOffset next = imu.accelOffsetSettings();
      applied = offsetStore.save(next);
      if (applied) {
        savedOffset = next;
        hasSavedOffset = savedOffsetActive = true;
      } else if (!imu.restoreAccelOffset(previous, previousValid, true)) {
        if (calibrateUsb) stopUsbStream();
        else stopImu();
        imuFound = false;
        return;
      }
    } else if (applied) {
      savedOffsetActive = false;  // The single-pose zero lasts until the next stream.
    }
    // Flash writes can take longer than the FIFO can buffer.
    if (request.store && !imu.resetFifo()) {
      statImuStartFails++;
      stopImu();
    }
    const uint8_t flag = request.store
        ? (applied ? orp::FLAG_ACCEL_STORE_APPLIED : orp::FLAG_ACCEL_STORE_FAILED)
        : (applied ? orp::FLAG_ACCEL_ZERO_APPLIED : orp::FLAG_ACCEL_ZERO_FAILED);
    pump.onImuStarted((calibrateUsb || request.handle == connHandle) ? flag : 0);
  }

  pump.poll();
  if (usbStreaming) sendUsbPackets();
  else sendPackets();
  delay(4);  // Let FreeRTOS sleep for about three sample periods.
}
