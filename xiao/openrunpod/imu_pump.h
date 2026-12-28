// IMU FIFO → 샘플 큐. 인덱스와 동기 시각을 관리하고, 샘플 흐름이 끊기는 모든 경우를 여기서 처리한다.
// IMU와 시계를 템플릿·함수 포인터로 받아서 PC에서 가짜 IMU로 검증할 수 있다 (test/host_test.cpp).
#pragma once
#include <stdint.h>

#include "packetizer.h"

namespace orp {

struct PumpStats {
  uint32_t overruns = 0;    // IMU FIFO가 넘침
  uint32_t realigns = 0;    // FIFO가 샘플 경계에서 어긋나 있었음
  uint32_t ioErrors = 0;    // I2C 읽기 실패
  uint16_t maxFifoSets = 0; // 폴링 때 FIFO에 쌓여 있던 최대 샘플 수 (341이면 넘치기 직전)
};

/**
 * Imu가 갖춰야 할 것:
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

  /** IMU를 막 켰을 때: 꺼져 있던 시간만큼 인덱스를 건너뛴다 (샘플을 잃은 것은 아니므로 플래그 없음) */
  void onImuStarted(uint8_t flag = 0) {
    recentRealigns_ = 0;
    goodPolls_ = 0;
    markDiscontinuity(flag);
  }

  /** IMU를 껐을 때: 보내지 못한 샘플은 버린다 */
  void onImuStopped() { queue_.discontinuity(queue_.nextIndex(), 0); }

  /** IMU가 꺼져 있는 동안 주기적으로 호출: 64비트 시계를 이어 붙인다 */
  void idle() { sync_.observe(nowUs_()); }

  /** FIFO에 쌓인 샘플을 모두 큐로 옮긴다 */
  void poll() {
    typename Imu::FifoStatus st;
    if (!imu_.readStatus(st)) {
      stats.ioErrors++;
      return;
    }
    // 이 시점에 FIFO의 가장 새 샘플이 막 만들어졌다고 본다.
    // 실제로는 0~1샘플 간격 전에 만들어졌지만, 그 오차는 평균이 일정해서 앱의 ODR 직선 기울기에 영향이 없다.
    const uint32_t tStatus = nowUs_();

    if (st.overrun) {
      stats.overruns++;
      recoverFifo();
      return;
    }
    if (st.pattern != 0) {
      // 샘플 경계가 아님: 읽기가 도중에 실패했거나 묶음 읽기가 이 센서와 맞지 않는 경우
      stats.realigns++;
      goodPolls_ = 0;
      // 짧은 시간에 반복되면 묶음 읽기가 이 센서와 맞지 않는 것 → 워드 단위 읽기로.
      // (묶음 읽기가 안 맞으면 "어긋남 → 맞춤 → 다시 어긋남"이 번갈아 나오므로 연속 횟수가 아니라 최근 횟수를 센다)
      if (++recentRealigns_ >= REALIGNS_BEFORE_WORD_MODE && imu_.burstMode()) imu_.useWordMode();
      if (st.pattern < SAMPLE_WORDS && imu_.discardWords((uint16_t)(SAMPLE_WORDS - st.pattern))) {
        markDiscontinuity(FLAG_FIFO_OVERRUN);  // 경계까지 버렸으니 샘플 하나를 잃음
      } else {
        recoverFifo();
      }
      return;
    }

    uint16_t sets = (uint16_t)(st.words / SAMPLE_WORDS);
    if (sets == 0) return;
    if (sets > stats.maxFifoSets) stats.maxFifoSets = sets;
    if (++goodPolls_ >= GOOD_POLLS_TO_FORGET) recentRealigns_ = 0;  // 한참 문제없었으면 예전 어긋남은 잊음

    // 지금 FIFO에 있는 마지막 샘플의 인덱스 = (다음에 부여할 인덱스) + sets − 1
    sync_.update(queue_.nextIndex() + sets - 1, tStatus);

    int16_t buf[Imu::MAX_SETS_PER_READ * SAMPLE_WORDS];
    while (sets > 0) {
      const uint16_t n = sets < Imu::MAX_SETS_PER_READ ? sets : Imu::MAX_SETS_PER_READ;
      if (!imu_.readSets(buf, n)) {
        stats.ioErrors++;
        recoverFifo();  // 어디까지 읽혔는지 알 수 없으므로 FIFO를 비우고 다시
        return;
      }
      for (uint16_t i = 0; i < n; i++) queue_.push(buf + i * SAMPLE_WORDS);
      sets -= n;
    }
  }

 private:
  /** 샘플 흐름이 끊김: 그동안 지나간 샘플 수만큼 인덱스를 건너뛰어 인덱스-시각 관계를 유지한다 */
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
  static const uint16_t GOOD_POLLS_TO_FORGET = 500;  // 약 2초

  uint8_t recentRealigns_ = 0;
  uint16_t goodPolls_ = 0;
};

}  // namespace orp
