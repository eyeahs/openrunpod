// LSM6DS3TR-C on the XIAO nRF52840 Sense (internal I2C bus Wire1, address 0x6A).
// Collect gyro and accelerometer samples at 833 Hz in continuous FIFO mode and read in batches.
// Access registers directly for FIFO support missing from the Seeed library.
#pragma once
#include <Arduino.h>

class Lsm6ds3 {
 public:
  struct AccelOffset {
    int8_t effective[3] = {};  // FIFO output change in 2-LSB steps
    int8_t registers[3] = {};
  };

  struct FifoStatus {
    uint16_t words;    // Unread 16-bit words (six per sample)
    uint16_t pattern;  // Position of the next word within a sample (zero at a sample boundary)
    bool overrun;      // FIFO overflow with data loss
  };

  /** Power up and probe the sensor. On failure, inspect whoAmI(). Call start() to begin sampling. */
  bool begin();
  uint8_t whoAmI() const { return whoAmI_; }

  /** Start 833 Hz acquisition in continuous FIFO mode and wait about 0.2 s for the gyro to settle. */
  bool start();
  /** Stop sampling and enter low-power mode. */
  bool stop();
  /** Enable only the low-power accelerometer and route motion interrupts to INT1. */
  bool armMotionWake();
  /** Disable INT1 and the accelerometer if sleep is canceled. */
  void disarmMotionWake();
  /** Flush and restart the FIFO after an overrun or misalignment. */
  bool resetFifo();

  bool readStatus(FifoStatus& st);
  /** Read up to MAX_SETS_PER_READ samples of six words each (gyro XYZ, accelerometer XYZ). */
  bool readSets(int16_t* dst, uint16_t nSets);
  /** Discard individual words to realign the FIFO with a sample boundary. */
  bool discardWords(uint16_t nWords);

  /** Set accelerometer offsets from stationary FIFO averages and verify them with fresh samples. */
  bool calibrateAccelOffset(const int8_t* requested = nullptr, bool diagnostics = true);
  bool restoreAccelOffset(const AccelOffset& offset, bool valid, bool running);
  const AccelOffset& accelOffsetSettings() const { return accelOffset_; }
  const int8_t* accelOffset() const { return accelOffset_.effective; }
  bool hasAccelOffset() const { return accelOffsetValid_; }

  /**
   * FIFO read modes
   * Burst reads fetch multiple words per I2C transaction and require address wrap between 0x3E and 0x3F.
   * Word reads fetch two bytes per transaction. Six transactions per sample work without address wrap.
   * start() probes burst mode and falls back to word reads if needed.
   */
  bool burstMode() const { return burst_; }
  void useWordMode() { burst_ = false; }

  // The 64-byte I2C buffer fits five complete samples (60 bytes) per transfer.
  static const uint16_t MAX_SETS_PER_READ = 5;

 private:
  bool write8(uint8_t reg, uint8_t value);
  bool read(uint8_t reg, uint8_t* dst, uint8_t n);
  bool writeAccelOffset(const int8_t offset[3], bool running = true);
  bool averageStationaryFifo(int16_t mean[3], uint16_t samples, bool diagnostics);

  enum BurstCheck { BURST_OK, BURST_UNSUPPORTED, BURST_IO_ERROR };
  BurstCheck checkBurstRead();

  uint8_t whoAmI_ = 0;
  bool burst_ = true;
  AccelOffset accelOffset_;
  bool accelOffsetValid_ = false;
};
