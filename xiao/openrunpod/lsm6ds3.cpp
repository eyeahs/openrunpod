#include "lsm6ds3.h"

#include <Wire.h>

namespace {
const uint8_t ADDR = 0x6A;
const uint32_t I2C_CLOCK_HZ = 400000;
const uint32_t I2C_TIMEOUT_US = 5000;

// Registers from the LSM6DS3TR-C datasheet
const uint8_t FIFO_CTRL1 = 0x06;
const uint8_t FIFO_CTRL2 = 0x07;
const uint8_t FIFO_CTRL3 = 0x08;
const uint8_t FIFO_CTRL4 = 0x09;
const uint8_t FIFO_CTRL5 = 0x0A;
const uint8_t WHO_AM_I = 0x0F;
const uint8_t CTRL1_XL = 0x10;
const uint8_t CTRL2_G = 0x11;
const uint8_t CTRL3_C = 0x12;
const uint8_t CTRL6_C = 0x15;
const uint8_t WAKE_UP_SRC = 0x1B;
const uint8_t FIFO_STATUS1 = 0x3A;
const uint8_t FIFO_DATA_OUT_L = 0x3E;
const uint8_t TAP_CFG = 0x58;
const uint8_t WAKE_UP_THS = 0x5B;
const uint8_t WAKE_UP_DUR = 0x5C;
const uint8_t MD1_CFG = 0x5E;
const uint8_t X_OFS_USR = 0x73;
const uint8_t USR_OFF_W = 0x08;
const uint8_t XL_HM_MODE = 0x10;
const int16_t ACCEL_COUNTS_PER_G = 2048;  // ±16g / signed 16-bit
const int16_t ACCEL_COUNTS_PER_OFFSET = 2;  // 2^-10 g per register step

const uint8_t WHO_AM_I_LSM6DS3 = 0x69;
const uint8_t WHO_AM_I_LSM6DS3TR_C = 0x6A;

// CTRL1_XL: ODR 833 Hz (0111) | ±16 g (01)  → 0.488 mg/LSB
const uint8_t XL_833HZ_16G = 0x74;
const uint8_t XL_26HZ_2G = 0x20;
const uint8_t WAKE_THRESHOLD_62_5_MG = 0x02;
const uint8_t LATCHED_SLOPE_INTERRUPT = 0x81;
const uint8_t INT1_WAKE_UP = 0x20;
// CTRL2_G: ODR 833 Hz (0111) | ±2000 °/s (11) → 70 m°/s/LSB
const uint8_t G_833HZ_2000DPS = 0x7C;
// CTRL3_C: BDU holds values during reads. IF_INC increments addresses during sequential reads.
const uint8_t CTRL3_BDU_IFINC = 0x44;
const uint8_t CTRL3_SW_RESET = 0x01;
// FIFO_CTRL3 stores both sensors without decimation, gyro XYZ followed by accelerometer XYZ.
const uint8_t FIFO_GYRO_XL_NO_DECIMATION = 0x09;
// FIFO_CTRL5 combines the 833 Hz FIFO ODR (0111) with the mode bits.
const uint8_t FIFO_BYPASS = 0x00;           // Disable and clear the FIFO.
const uint8_t FIFO_CONTINUOUS_833HZ = 0x3E; // Overwrite the oldest entries when full.
}  // namespace

bool Lsm6ds3::begin() {
  // P1.08 supplies the IMU directly. Standard drive guarantees only 0.5 mA, so use high drive
  // as in the Seeed_Arduino_LSM6DS3 library.
  pinMode(PIN_LSM6DS3TR_C_POWER, OUTPUT);
  NRF_P1->PIN_CNF[8] = ((uint32_t)NRF_GPIO_PIN_DIR_OUTPUT << GPIO_PIN_CNF_DIR_Pos) |
                       ((uint32_t)NRF_GPIO_PIN_INPUT_DISCONNECT << GPIO_PIN_CNF_INPUT_Pos) |
                       ((uint32_t)NRF_GPIO_PIN_NOPULL << GPIO_PIN_CNF_PULL_Pos) |
                       ((uint32_t)NRF_GPIO_PIN_H0H1 << GPIO_PIN_CNF_DRIVE_Pos) |
                       ((uint32_t)NRF_GPIO_PIN_NOSENSE << GPIO_PIN_CNF_SENSE_Pos);
  digitalWrite(PIN_LSM6DS3TR_C_POWER, HIGH);
  delay(50);  // Allow power to settle and the sensor to boot (15 ms per datasheet).

  Wire1.begin();
  Wire1.setClock(I2C_CLOCK_HZ);

  if (!read(WHO_AM_I, &whoAmI_, 1)) return false;
  if (whoAmI_ != WHO_AM_I_LSM6DS3TR_C && whoAmI_ != WHO_AM_I_LSM6DS3) return false;

  if (!write8(CTRL3_C, CTRL3_SW_RESET)) return false;
  delay(20);
  if (!write8(CTRL3_C, CTRL3_BDU_IFINC)) return false;
  return stop();
}

bool Lsm6ds3::start() {
  uint8_t ctrl6;
  if (!read(CTRL6_C, &ctrl6, 1) ||
      ((ctrl6 & XL_HM_MODE) && !write8(CTRL6_C, ctrl6 & ~XL_HM_MODE))) return false;
  bool ok = write8(FIFO_CTRL5, FIFO_BYPASS);
  ok &= write8(CTRL1_XL, XL_833HZ_16G);
  ok &= write8(CTRL2_G, G_833HZ_2000DPS);
  // Wait for gyro startup (70 ms) and discard early samples before enabling the FIFO.
  delay(200);
  ok &= write8(FIFO_CTRL1, 0x00);  // Poll the FIFO without a watermark.
  ok &= write8(FIFO_CTRL2, 0x00);
  ok &= write8(FIFO_CTRL3, FIFO_GYRO_XL_NO_DECIMATION);
  ok &= write8(FIFO_CTRL4, 0x00);
  ok &= write8(FIFO_CTRL5, FIFO_CONTINUOUS_833HZ);
  if (ok && burst_) {
    switch (checkBurstRead()) {
      case BURST_OK:
        break;
      case BURST_UNSUPPORTED:  // Fall back to word reads if the sensor cannot handle burst reads.
        burst_ = false;
        ok = resetFifo();
        break;
      case BURST_IO_ERROR:     // Report startup failure on communication errors or missing samples regardless of read mode.
        ok = false;
        break;
    }
  }
  return ok;
}

// Probe burst read support on the actual sensor.
// Reading two samples (12 words) in one transfer should leave the FIFO on a sample boundary.
// Without address wrap, only the first word comes from the FIFO. Other registers throw off alignment.
Lsm6ds3::BurstCheck Lsm6ds3::checkBurstRead() {
  FifoStatus st;
  st.words = 0;
  st.pattern = 0;
  for (int i = 0; i < 20; i++) {  // Wait for four samples (about 5 ms).
    delay(5);
    if (!readStatus(st)) return BURST_IO_ERROR;
    if (st.words >= 4 * 6) break;
  }
  if (st.words < 4 * 6) return BURST_IO_ERROR;  // The sensor is producing no samples.
  if (st.pattern != 0) return BURST_IO_ERROR;   // Misalignment before the first read indicates a configuration problem.
  int16_t tmp[2 * 6];
  if (!readSets(tmp, 2)) return BURST_IO_ERROR;
  FifoStatus after;
  if (!readStatus(after)) return BURST_IO_ERROR;
  // New samples may have arrived. Check alignment by counting whole samples.
  const int diff = (int)after.words - ((int)st.words - 12);
  return (after.pattern == 0 && diff >= 0 && diff % 6 == 0) ? BURST_OK : BURST_UNSUPPORTED;
}

bool Lsm6ds3::stop() {
  bool ok = write8(FIFO_CTRL5, FIFO_BYPASS);
  ok &= write8(CTRL1_XL, 0x00);  // Power-down mode
  ok &= write8(CTRL2_G, 0x00);
  return ok;
}

bool Lsm6ds3::armMotionWake() {
  if (whoAmI_ != WHO_AM_I_LSM6DS3TR_C) return false;
  uint8_t ctrl6;
  if (!stop() || !write8(MD1_CFG, 0) ||
      !read(CTRL6_C, &ctrl6, 1) || !write8(CTRL6_C, ctrl6 | XL_HM_MODE) ||
      !write8(WAKE_UP_THS, WAKE_THRESHOLD_62_5_MG) || !write8(WAKE_UP_DUR, 0) ||
      !write8(TAP_CFG, LATCHED_SLOPE_INTERRUPT) || !write8(CTRL1_XL, XL_26HZ_2G)) return false;

  // AN5130 §5.3: let the slope filter settle before routing the interrupt.
  delay(160);
  uint8_t wakeUpSource;
  return read(WAKE_UP_SRC, &wakeUpSource, 1) && write8(MD1_CFG, INT1_WAKE_UP);
}

void Lsm6ds3::disarmMotionWake() {
  write8(MD1_CFG, 0);
  write8(TAP_CFG, 0);
  stop();
}

bool Lsm6ds3::resetFifo() {
  // Switching to BYPASS clears the FIFO.
  return write8(FIFO_CTRL5, FIFO_BYPASS) && write8(FIFO_CTRL5, FIFO_CONTINUOUS_833HZ);
}

bool Lsm6ds3::writeAccelOffset(const int8_t offset[3], bool running) {
  if (!write8(FIFO_CTRL5, FIFO_BYPASS)) return false;
  for (uint8_t axis = 0; axis < 3; ++axis) {
    if (!write8(X_OFS_USR + axis, static_cast<uint8_t>(offset[axis]))) return false;
  }
  uint8_t verified[3];
  if (!read(X_OFS_USR, verified, sizeof(verified))) return false;
  for (uint8_t axis = 0; axis < 3; ++axis) {
    if (verified[axis] != static_cast<uint8_t>(offset[axis])) return false;
  }
  delay(30);  // Keep only samples collected with the new offsets.
  return !running || write8(FIFO_CTRL5, FIFO_CONTINUOUS_833HZ);
}

bool Lsm6ds3::restoreAccelOffset(const AccelOffset& offset, bool valid, bool running) {
  uint8_t ctrl6 = 0;
  if (whoAmI_ != WHO_AM_I_LSM6DS3TR_C || !read(CTRL6_C, &ctrl6, 1) ||
      !write8(CTRL6_C, ctrl6 & ~USR_OFF_W) ||
      !writeAccelOffset(offset.registers, running)) return false;
  accelOffset_ = offset;
  accelOffsetValid_ = valid;
  return true;
}

bool Lsm6ds3::averageStationaryFifo(int16_t mean[3], uint16_t samples, bool diagnostics) {
  int16_t first[6] = {};
  int32_t total[3] = {};
  uint16_t count = 0;
  uint16_t rejected = 0;
  const uint32_t started = millis();
  while (count < samples && millis() - started < 1200) {
    FifoStatus status;
    if (!readStatus(status) || status.overrun) return false;
    uint16_t batch = status.words / 6;
    if (batch == 0) {
      delay(3);
      continue;
    }
    if (status.pattern != 0) {
      if (diagnostics && Serial) Serial.printf("accelZero FIFO pattern=%u words=%u\n", status.pattern, status.words);
      return false;
    }
    if (batch > MAX_SETS_PER_READ) batch = MAX_SETS_PER_READ;
    if (batch > samples - count) batch = samples - count;
    int16_t values[MAX_SETS_PER_READ * 6];
    if (!readSets(values, batch)) return false;
    for (uint16_t i = 0; i < batch; ++i) {
      const int16_t* sample = values + i * 6;
      if (count == 0) memcpy(first, sample, sizeof(first));
      bool still = true;
      for (uint8_t axis = 0; axis < 3; ++axis) {
        if (abs(sample[axis]) > 210 || abs(sample[axis] - first[axis]) > 60 ||
            abs(sample[axis + 3] - first[axis + 3]) > 48) still = false;
      }
      if (!still) {
        ++rejected;
        count = 0;
        memset(total, 0, sizeof(total));
        continue;
      }
      for (uint8_t axis = 0; axis < 3; ++axis) total[axis] += sample[axis + 3];
      ++count;
    }
  }
  if (count != samples) {
    if (diagnostics && Serial) Serial.printf("accelZero stationary=%u/%u rejected=%u\n", count, samples, rejected);
    return false;
  }
  for (uint8_t axis = 0; axis < 3; ++axis) {
    mean[axis] = static_cast<int16_t>(lroundf(static_cast<float>(total[axis]) / samples));
  }
  return true;
}

bool Lsm6ds3::calibrateAccelOffset(const int8_t* requested, bool diagnostics) {
  if (whoAmI_ != WHO_AM_I_LSM6DS3TR_C) return false;
  int8_t previous[3];
  uint8_t ctrl6 = 0;
  if (!read(X_OFS_USR, reinterpret_cast<uint8_t*>(previous), sizeof(previous)) ||
      !read(CTRL6_C, &ctrl6, 1) || !write8(CTRL6_C, ctrl6 & ~USR_OFF_W)) return false;

  int16_t before[3] = {}, probed[3] = {}, after[3] = {};
  AccelOffset next;
  const char* phase = "baseline";
  const bool applied = [&]() {
    const int8_t zero[3] = {};
    if (!writeAccelOffset(zero)) return false;
    phase = "stationary";
    if (!averageStationaryFifo(before, requested ? 64 : 192, diagnostics)) return false;
    phase = "range";
    if (!requested && abs(before[2]) < ACCEL_COUNTS_PER_G - 254) return false;
    int16_t target[3] = {0, 0, static_cast<int16_t>(before[2] > 0 ? ACCEL_COUNTS_PER_G : -ACCEL_COUNTS_PER_G)};
    for (uint8_t axis = 0; axis < 3; ++axis) {
      const long step = requested ? requested[axis]
          : lroundf(static_cast<float>(target[axis] - before[axis]) / ACCEL_COUNTS_PER_OFFSET);
      if (step < -127 || step > 127) return false;
      next.effective[axis] = static_cast<int8_t>(step);
      if (requested) target[axis] = static_cast<int16_t>(before[axis] + step * ACCEL_COUNTS_PER_OFFSET);
    }

    // Verify the sign and magnitude of each offset against actual FIFO readings.
    phase = "probe";
    const int8_t probe[3] = {32, 32, 32};
    if (!writeAccelOffset(probe) || !averageStationaryFifo(probed, 32, diagnostics)) return false;
    for (uint8_t axis = 0; axis < 3; ++axis) {
      const int16_t change = probed[axis] - before[axis];
      if (abs(abs(change) - 32 * ACCEL_COUNTS_PER_OFFSET) > 16) return false;
      next.registers[axis] = change > 0 ? next.effective[axis] : -next.effective[axis];
    }
    phase = "verify";
    if (!writeAccelOffset(next.registers) || !averageStationaryFifo(after, 64, diagnostics)) return false;
    for (uint8_t axis = 0; axis < 3; ++axis) {
      if (abs(after[axis] - target[axis]) > 12) return false;
    }
    return resetFifo();
  }();

  if (applied) {
    accelOffset_ = next;
    accelOffsetValid_ = true;
  } else {
    write8(CTRL6_C, ctrl6);
    if (!writeAccelOffset(previous)) resetFifo();
  }
  if (diagnostics && Serial) {
    Serial.printf("accelZero=%s phase=%s before=%d,%d,%d probe=%d,%d,%d after=%d,%d,%d steps=%d,%d,%d\n",
                  applied ? "ok" : "failed", phase, before[0], before[1], before[2],
                  probed[0], probed[1], probed[2], after[0], after[1], after[2],
                  accelOffset_.effective[0], accelOffset_.effective[1], accelOffset_.effective[2]);
  }
  return applied;
}

bool Lsm6ds3::readStatus(FifoStatus& st) {
  uint8_t b[4];
  if (!read(FIFO_STATUS1, b, 4)) return false;
  // STATUS1: DIFF_FIFO[7:0], STATUS2: [6] OVER_RUN, [2:0] DIFF_FIFO[10:8], STATUS3/4: FIFO_PATTERN[9:0]
  st.words = (uint16_t)(b[0] | ((b[1] & 0x07) << 8));
  st.overrun = (b[1] & 0x40) != 0;
  st.pattern = (uint16_t)(b[2] | ((b[3] & 0x03) << 8));
  return true;
}

bool Lsm6ds3::readSets(int16_t* dst, uint16_t nSets) {
  if (nSets == 0 || nSets > MAX_SETS_PER_READ) return false;
  const uint16_t nWords = (uint16_t)(nSets * 6);
  if (burst_) {
    // Sequential FIFO_DATA_OUT_L/H reads wrap from 0x3F to 0x3E to deliver successive words.
    uint8_t b[MAX_SETS_PER_READ * 12];
    if (!read(FIFO_DATA_OUT_L, b, (uint8_t)(nWords * 2))) return false;
    for (uint16_t i = 0; i < nWords; i++) dst[i] = (int16_t)(b[2 * i] | (b[2 * i + 1] << 8));
    return true;
  }
  for (uint16_t i = 0; i < nWords; i++) {
    uint8_t b[2];
    if (!read(FIFO_DATA_OUT_L, b, 2)) return false;
    dst[i] = (int16_t)(b[0] | (b[1] << 8));
  }
  return true;
}

bool Lsm6ds3::discardWords(uint16_t nWords) {
  for (uint16_t i = 0; i < nWords; i++) {
    uint8_t b[2];
    if (!read(FIFO_DATA_OUT_L, b, 2)) return false;
  }
  return true;
}

bool Lsm6ds3::write8(uint8_t reg, uint8_t value) {
  Wire1.beginTransmission(ADDR);
  Wire1.write(reg);
  Wire1.write(value);
  return Wire1.endTransmission() == 0;
}

bool Lsm6ds3::read(uint8_t reg, uint8_t* dst, uint8_t n) {
  // Wire1 initializes TWIM1 for the XIAO's internal IMU. The core's requestFrom issues a software
  // STOP after LASTRX, so a BLE interrupt can cause extra FIFO reads.
  // Chain the register address, repeated START and final byte NACK/STOP in hardware.
  NRF_TWIM_Type& bus = *NRF_TWIM1;
  bus.ADDRESS = ADDR;
  bus.TXD.PTR = reinterpret_cast<uintptr_t>(&reg);
  bus.TXD.MAXCNT = 1;
  bus.RXD.PTR = reinterpret_cast<uintptr_t>(dst);
  bus.RXD.MAXCNT = n;
  bus.EVENTS_STOPPED = 0;
  bus.EVENTS_ERROR = 0;
  bus.ERRORSRC = bus.ERRORSRC;
  bus.SHORTS = TWIM_SHORTS_LASTTX_STARTRX_Msk | TWIM_SHORTS_LASTRX_STOP_Msk;

  const uint32_t start = micros();
  __DMB();
  bus.TASKS_STARTTX = 1;
  while (!bus.EVENTS_STOPPED && !bus.EVENTS_ERROR && micros() - start < I2C_TIMEOUT_US) {}
  __DMB();
  const bool ok = bus.EVENTS_STOPPED && !bus.EVENTS_ERROR && bus.RXD.AMOUNT == n;
  bus.SHORTS = 0;
  if (!bus.EVENTS_STOPPED) {
    bus.TASKS_STOP = 1;
    const uint32_t stopStarted = micros();
    while (!bus.EVENTS_STOPPED && micros() - stopStarted < I2C_TIMEOUT_US) {}
    if (!bus.EVENTS_STOPPED) {
      Wire1.end();
      Wire1.begin();
      Wire1.setClock(I2C_CLOCK_HZ);
    }
  }

  // Clear transfer events before Wire1 resumes register writes.
  bus.EVENTS_STOPPED = 0;
  bus.EVENTS_ERROR = 0;
  bus.EVENTS_TXSTARTED = 0;
  bus.EVENTS_RXSTARTED = 0;
  bus.EVENTS_LASTTX = 0;
  bus.EVENTS_LASTRX = 0;
  bus.ERRORSRC = bus.ERRORSRC;
  return ok;
}
