// Drain the IMU FIFO into the sample queue. Manage indices, sync timestamps and stream interruptions.
// Inject the IMU type and clock function so test/host_test.cpp can exercise the pump on a desktop.
#pragma once
#include <stdint.h>

#include "packetizer.h"

namespace orp {

struct PumpStats {
  uint32_t overruns = 0;    // IMU FIFO overflows
  uint32_t realigns = 0;    // FIFO sample alignment errors
  uint32_t ioErrors = 0;    // I2C read failures
  uint16_t maxFifoSets = 0; // Peak FIFO occupancy at poll time (341 samples is near overflow)
};

/**
 * Required IMU interface
 *   struct FifoStatus { uint16_t words; uint16_t pattern; bool overrun; };
 *   bool readStatus(FifoStatus&); bool readSets(int16_t*, uint16_t nSets); bool discardWords(uint16_t);
 *   bool resetFifo(); bool burstMode() const; void useWordMode(); static const uint16_t MAX_SETS_PER_READ;
 */
template <class Imu>
class ImuPump {
 public:
  typedef uint32_t (*NowUsFn)();

  ImuPump(Imu& imu, SampleQueue& queue, SyncTracker& sync, NowUsFn nowUs)
      : imu_(imu), queue_(queue), sync_(sync), nowUs_(nowUs) {}

  PumpStats stats;

  /** Advance the index across time spent powered down. An intentional stop carries no loss flag. */
  void onImuStarted(uint8_t flag = 0) {
    recentRealigns_ = 0;
    goodPolls_ = 0;
    markDiscontinuity(flag);
  }

  /** Discard unsent samples when switching off the IMU. */
  void onImuStopped() { queue_.discontinuity(queue_.nextIndex(), 0); }

  /** Call periodically while the IMU is off to extend the clock to 64 bits. */
  void idle() { sync_.observe(nowUs_()); }

  /** Move all available FIFO samples into the queue. */
  void poll() {
    typename Imu::FifoStatus st;
    if (!imu_.readStatus(st)) {
      stats.ioErrors++;
      return;
    }
    // Treat the newest FIFO sample as having just arrived.
    // Its actual age is less than one sample period. A constant mean error leaves the app's ODR slope unbiased.
    const uint32_t tStatus = nowUs_();

    if (st.overrun) {
      stats.overruns++;
      recoverFifo();
      return;
    }
    if (st.pattern != 0) {
      // A partial read or unsupported burst mode can leave the FIFO between sample boundaries.
      stats.realigns++;
      goodPolls_ = 0;
      // Switch to word reads if misalignment recurs within a short interval.
      // Count recent events because incompatible burst reads alternate between misalignment and realignment.
      if (++recentRealigns_ >= REALIGNS_BEFORE_WORD_MODE && imu_.burstMode()) imu_.useWordMode();
      if (st.pattern < SAMPLE_WORDS && imu_.discardWords((uint16_t)(SAMPLE_WORDS - st.pattern))) {
        markDiscontinuity(FLAG_FIFO_OVERRUN);  // Discarding words to reach the next boundary costs one sample.
      } else {
        recoverFifo();
      }
      return;
    }

    uint16_t sets = (uint16_t)(st.words / SAMPLE_WORDS);
    if (sets == 0) return;
    if (sets > stats.maxFifoSets) stats.maxFifoSets = sets;
    if (++goodPolls_ >= GOOD_POLLS_TO_FORGET) recentRealigns_ = 0;  // Forget earlier misalignments after a long clean run.

    // Last FIFO sample index = next index to assign + sets − 1.
    sync_.update(queue_.nextIndex() + sets - 1, tStatus);

    int16_t buf[Imu::MAX_SETS_PER_READ * SAMPLE_WORDS];
    while (sets > 0) {
      const uint16_t n = sets < Imu::MAX_SETS_PER_READ ? sets : Imu::MAX_SETS_PER_READ;
      if (!imu_.readSets(buf, n)) {
        stats.ioErrors++;
        recoverFifo();  // The number of words consumed is unknown. Flush the FIFO and restart.
        return;
      }
      for (uint16_t i = 0; i < n; i++) queue_.push(buf + i * SAMPLE_WORDS);
      sets -= n;
    }
  }

 private:
  /** Skip the estimated number of missing samples to preserve the index-to-time relationship. */
  void markDiscontinuity(uint8_t flag) {
    queue_.discontinuity(sync_.resumeIndex(nowUs_(), queue_.nextIndex()), flag);
    sync_.rebase();
  }

  void recoverFifo() {
    if (!imu_.resetFifo()) stats.ioErrors++;
    markDiscontinuity(FLAG_FIFO_OVERRUN);
  }

  Imu& imu_;
  SampleQueue& queue_;
  SyncTracker& sync_;
  NowUsFn nowUs_;
  static const uint8_t REALIGNS_BEFORE_WORD_MODE = 3;
  static const uint16_t GOOD_POLLS_TO_FORGET = 500;  // About two seconds

  uint8_t recentRealigns_ = 0;
  uint16_t goodPolls_ = 0;
};

}  // namespace orp
