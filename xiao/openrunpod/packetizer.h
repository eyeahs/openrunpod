// Sample queue, packet assembly, indexing and timing.
// Portable C++ tested on the host by test/host_test.cpp.
#pragma once
#include <stdint.h>
#include <string.h>

#include "protocol.h"

namespace orp {

/**
 * Buffer IMU samples until transmission.
 * Keep indices contiguous within the queue so each packet represents an unbroken sequence.
 */
class SampleQueue {
 public:
  static const uint16_t CAPACITY = 1024;   // 1.23 seconds at 833 Hz, 12 KiB
  static const uint16_t DROP_CHUNK = 64;   // Number of oldest samples to discard when full

  /** Index to assign to the next sample */
  uint32_t nextIndex() const { return nextIndex_; }
  /** Index of the oldest queued sample */
  uint32_t firstIndex() const { return nextIndex_ - count_; }
  uint16_t count() const { return count_; }
  uint8_t pendingFlags() const { return flags_; }
  uint32_t droppedSamples() const { return dropped_; }

  void push(const int16_t s[SAMPLE_WORDS]) {
    if (count_ == CAPACITY) {
      // Drop the oldest samples and flag the next packet. The remaining samples are still contiguous.
      head_ = (uint16_t)((head_ + DROP_CHUNK) % CAPACITY);
      count_ -= DROP_CHUNK;
      dropped_ += DROP_CHUNK;
      flags_ |= FLAG_PACKET_DROP;
    }
    memcpy(buf_[(head_ + count_) % CAPACITY], s, sizeof(buf_[0]));
    count_++;
    nextIndex_++;
  }

  /**
   * Handle interruptions such as FIFO overruns and IMU power cycles.
   * Clear the queue and advance to newNextIndex, accounting for elapsed sample periods.
   * The app estimates ODR from the slope of sample index against time.
   * A zero flag advances the index silently, e.g. when powering up the IMU before streaming.
   */
  void discontinuity(uint32_t newNextIndex, uint8_t flag) {
    dropped_ += count_;
    head_ = 0;
    count_ = 0;
    if ((int32_t)(newNextIndex - nextIndex_) > 0) nextIndex_ = newNextIndex;
    flags_ |= flag;
  }

  /**
   * Build a packet from up to maxSamples at the head without consuming them. Return its byte count or zero if empty.
   * After a successful send, call sent(n) to consume the samples and clear the flags.
   */
  uint16_t buildPacket(uint8_t* out, uint16_t maxSamples, uint16_t seq, uint32_t syncTimeUs,
                       uint32_t syncSampleIndex, const int8_t* accelOffset = nullptr) const {
    uint16_t n = count_ < maxSamples ? count_ : maxSamples;
    if (n == 0) return 0;
    out[0] = PROTOCOL_VERSION;
    out[1] = flags_ | (accelOffset ? FLAG_ACCEL_OFFSET : 0);
    put16(out + 2, seq);
    put32(out + 4, firstIndex());
    put32(out + 8, syncTimeUs);
    put32(out + 12, syncSampleIndex);
    uint8_t* p = out + HEADER_LEN;
    for (uint16_t i = 0; i < n; i++) {
      const int16_t* s = buf_[(head_ + i) % CAPACITY];
      for (uint16_t k = 0; k < SAMPLE_WORDS; k++, p += 2) put16(p, (uint16_t)s[k]);
    }
    if (accelOffset) memcpy(p, accelOffset, ACCEL_OFFSET_TRAILER_LEN);
    return (uint16_t)(HEADER_LEN + n * SAMPLE_LEN + (accelOffset ? ACCEL_OFFSET_TRAILER_LEN : 0));
  }

  static uint16_t samplesInPacket(uint16_t packetLen) { return (uint16_t)((packetLen - HEADER_LEN) / SAMPLE_LEN); }

  void sent(uint16_t n) {
    if (n > count_) n = count_;
    head_ = (uint16_t)((head_ + n) % CAPACITY);
    count_ -= n;
    flags_ = 0;
  }

  /** Samples per packet at the negotiated ATT MTU, or zero if the MTU is too small */
  static uint16_t samplesForMtu(uint16_t attMtu, bool hasOffset = false) {
    const uint16_t overhead = (uint16_t)(3 + HEADER_LEN + (hasOffset ? ACCEL_OFFSET_TRAILER_LEN : 0));
    if (attMtu < overhead + SAMPLE_LEN) return 0;
    uint16_t n = (uint16_t)((attMtu - overhead) / SAMPLE_LEN);
    return n > MAX_SAMPLES_PER_PACKET ? MAX_SAMPLES_PER_PACKET : n;
  }

 private:
  static void put16(uint8_t* p, uint16_t v) {
    p[0] = (uint8_t)v;
    p[1] = (uint8_t)(v >> 8);
  }
  static void put32(uint8_t* p, uint32_t v) {
    p[0] = (uint8_t)v;
    p[1] = (uint8_t)(v >> 8);
    p[2] = (uint8_t)(v >> 16);
    p[3] = (uint8_t)(v >> 24);
  }

  int16_t buf_[CAPACITY][SAMPLE_WORDS];
  uint16_t head_ = 0;
  uint16_t count_ = 0;
  uint32_t nextIndex_ = 0;
  uint32_t dropped_ = 0;
  uint8_t flags_ = 0;
};

/**
 * Manage sample index and timestamp pairs.
 * - Include the most recent pair in the packet header.
 * - Estimate ODR on the pod to count elapsed samples across interruptions.
 *
 * Extend 32-bit micros() readings to 64 bits. Call observe or update at least once per 71-minute
 * wrap period. The main loop keeps calling observe even while the IMU is off.
 */
class SyncTracker {
 public:
  bool valid() const { return valid_; }
  uint32_t syncIndex() const { return index_; }
  uint32_t syncTimeUs() const { return timeUs32_; }
  float odrHz() const { return odrHz_; }

  /** Extend the clock while the IMU is off. */
  void observe(uint32_t nowUs) { extend(nowUs); }

  /** At timeUs, index was the newest sample in the IMU FIFO. */
  void update(uint32_t index, uint32_t timeUs) {
    uint64_t t = extend(timeUs);
    index_ = index;
    timeUs32_ = timeUs;
    time64_ = t;
    valid_ = true;
    if (!baseSet_) {
      baseIndex_ = index;
      baseTime64_ = t;
      baseSet_ = true;
      return;
    }
    uint64_t span = t - baseTime64_;
    if (span >= MIN_SPAN_US) {
      float hz = (float)((double)(uint32_t)(index - baseIndex_) * 1e6 / (double)span);
      // Reject deviations over 10% from nominal. Oscillator drift is typically a few percent.
      if (hz > NOMINAL_ODR_HZ * 0.9f && hz < NOMINAL_ODR_HZ * 1.1f) odrHz_ = hz;
    }
  }

  /**
   * Next sample index when the stream resumes at nowUs.
   * Add elapsed time × estimated ODR plus one to the last sync index.
   * Return fallback until a sync pair is available.
   */
  uint32_t resumeIndex(uint32_t nowUs, uint32_t fallback) {
    uint64_t t = extend(nowUs);
    if (!valid_) return fallback;
    double dt = (double)(t - time64_) / 1e6;
    uint32_t resumed = index_ + (uint32_t)(dt * odrHz_ + 0.5) + 1;
    // Never move the index backward. The app would interpret that as a reboot.
    return (int32_t)(resumed - fallback) > 0 ? resumed : fallback;
  }

  /** Keep the ODR estimate but restart the fit after a gap to exclude estimated index jumps. */
  void rebase() { baseSet_ = false; }

 private:
  static const uint64_t MIN_SPAN_US = 5000000;  // Use the estimate after at least five seconds of observations.

  uint64_t extend(uint32_t us) {
    if (clockStarted_) clock64_ += (uint32_t)(us - lastUs_);  // Unsigned subtraction handles a single wrap.
    lastUs_ = us;
    clockStarted_ = true;
    return clock64_;
  }

  bool clockStarted_ = false;
  uint32_t lastUs_ = 0;
  uint64_t clock64_ = 0;

  bool valid_ = false;
  bool baseSet_ = false;
  uint32_t index_ = 0;
  uint32_t timeUs32_ = 0;
  uint64_t time64_ = 0;
  uint32_t baseIndex_ = 0;
  uint64_t baseTime64_ = 0;
  float odrHz_ = NOMINAL_ODR_HZ;
};

}  // namespace orp
