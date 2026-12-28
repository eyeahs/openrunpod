// 샘플 큐, 패킷 조립, 인덱스·시각 관리.
// Arduino에 의존하지 않는 순수 C++ → PC에서 test/host_test.cpp로 검증한다.
#pragma once
#include <stdint.h>
#include <string.h>

#include "protocol.h"

namespace orp {

/**
 * IMU에서 읽은 샘플을 BLE로 보낼 때까지 담아 두는 큐.
 * 큐 안의 샘플은 항상 인덱스가 연속이다 (패킷 하나가 연속 구간이어야 하므로).
 */
class SampleQueue {
 public:
  static const uint16_t CAPACITY = 1024;   // 1.23초 분량 @833 Hz, 12 KB
  static const uint16_t DROP_CHUNK = 64;   // 가득 차면 가장 오래된 것부터 이만큼 버림

  /** 다음에 들어올 샘플이 받을 인덱스 */
  uint32_t nextIndex() const { return nextIndex_; }
  /** 큐에서 가장 오래된 샘플의 인덱스 */
  uint32_t firstIndex() const { return nextIndex_ - count_; }
  uint16_t count() const { return count_; }
  uint8_t pendingFlags() const { return flags_; }
  uint32_t droppedSamples() const { return dropped_; }

  void push(const int16_t s[SAMPLE_WORDS]) {
    if (count_ == CAPACITY) {
      // 전송이 2초 넘게 밀림: 오래된 샘플을 버리고 다음 패킷에 표시. 앞에서 버리므로 남은 구간은 여전히 연속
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
   * 샘플 흐름이 끊김 (IMU FIFO 오버런, IMU를 껐다 켬).
   * 큐를 비우고 다음 샘플의 인덱스를 newNextIndex로 건너뛴다. 끊긴 동안 지나간 샘플 수만큼 건너뛰어
   * 인덱스가 시간에 계속 비례해야 앱의 ODR 추정(인덱스-시각 직선)이 깨지지 않는다.
   * flag가 0이면 표시 없이 건너뛰기만 한다 (연결 전 IMU를 켤 때).
   */
  void discontinuity(uint32_t newNextIndex, uint8_t flag) {
    dropped_ += count_;
    head_ = 0;
    count_ = 0;
    if ((int32_t)(newNextIndex - nextIndex_) > 0) nextIndex_ = newNextIndex;
    flags_ |= flag;
  }

  /**
   * 큐 앞에서 최대 maxSamples개로 패킷을 만든다 (큐에서 빼지는 않음). 반환: 바이트 수, 보낼 게 없으면 0.
   * 전송에 성공하면 sent(n)을 불러 큐에서 빼고 플래그를 지운다.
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

  /** 협상된 ATT MTU에서 패킷 하나에 담을 수 있는 샘플 수 (MTU가 작으면 0) */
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
 * (샘플 인덱스, 시각) 동기 쌍 관리.
 * - 가장 최근 쌍을 패킷 헤더에 싣는다.
 * - 포드 쪽에서도 ODR을 대략 추정해 둔다: 샘플 흐름이 끊겼을 때 그동안 지나간 샘플 수를 계산하는 데 쓴다.
 *
 * 시각은 32비트 micros()로 받지만 안에서는 64비트로 이어 붙인다. 그러려면 71분(32비트가 한 바퀴 도는 시간)
 * 안에 한 번은 observe/update가 불려야 한다. 메인 루프가 IMU를 꺼 둔 동안에도 observe를 부른다.
 */
class SyncTracker {
 public:
  bool valid() const { return valid_; }
  uint32_t syncIndex() const { return index_; }
  uint32_t syncTimeUs() const { return timeUs32_; }
  float odrHz() const { return odrHz_; }

  /** 시계만 이어 붙임 (IMU가 꺼져 있을 때) */
  void observe(uint32_t nowUs) { extend(nowUs); }

  /** index번 샘플이 timeUs 시점에 IMU FIFO의 가장 새 샘플이었다 */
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
      // 공칭에서 10% 넘게 벗어난 값은 믿지 않음 (IMU 발진기 오차는 수 % 이내)
      if (hz > NOMINAL_ODR_HZ * 0.9f && hz < NOMINAL_ODR_HZ * 1.1f) odrHz_ = hz;
    }
  }

  /**
   * 샘플 흐름이 끊겼다가 nowUs에 다시 시작할 때, 다음 샘플이 받아야 할 인덱스.
   * = 마지막 동기 샘플 + 그 뒤로 지나간 샘플 수(시간 × ODR 추정) + 1.
   * 동기 쌍이 아직 없으면 fallback을 그대로 돌려준다.
   */
  uint32_t resumeIndex(uint32_t nowUs, uint32_t fallback) {
    uint64_t t = extend(nowUs);
    if (!valid_) return fallback;
    double dt = (double)(t - time64_) / 1e6;
    uint32_t resumed = index_ + (uint32_t)(dt * odrHz_ + 0.5) + 1;
    // 인덱스는 절대 뒤로 가지 않는다 (앱이 재부팅으로 오해함)
    return (int32_t)(resumed - fallback) > 0 ? resumed : fallback;
  }

  /** 샘플 흐름이 끊긴 뒤: ODR 추정값은 유지하고 기준점만 새로 잡는다 (건너뛴 인덱스는 추정이라 직선에 넣지 않음) */
  void rebase() { baseSet_ = false; }

 private:
  static const uint64_t MIN_SPAN_US = 5000000;  // 5초 이상 쌓인 뒤부터 추정값 사용

  uint64_t extend(uint32_t us) {
    if (clockStarted_) clock64_ += (uint32_t)(us - lastUs_);  // uint32 뺄셈은 한 바퀴 돌아가도 올바른 차이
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
