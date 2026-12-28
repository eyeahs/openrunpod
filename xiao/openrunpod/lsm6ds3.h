// XIAO nRF52840 Sense에 내장된 LSM6DS3TR-C (내부 I2C = Wire1, 주소 0x6A).
// FIFO 연속 모드로 자이로+가속도 833 Hz를 모아 한꺼번에 읽는다.
// Seeed 라이브러리는 FIFO를 지원하지 않아서 레지스터를 직접 다룬다.
#pragma once
#include <Arduino.h>

class Lsm6ds3 {
 public:
  struct AccelOffset {
    int8_t effective[3] = {};  // FIFO output change in 2-LSB steps
    int8_t registers[3] = {};
  };

  struct FifoStatus {
    uint16_t words;    // 읽지 않은 16비트 워드 수 (샘플 하나 = 6워드)
    uint16_t pattern;  // 다음에 읽을 워드가 샘플 안에서 몇 번째인지 (0 = 샘플 경계)
    bool overrun;      // FIFO가 가득 차 샘플이 사라짐
  };

  /** 전원을 넣고 센서를 확인한다. 측정은 start()를 불러야 시작. 실패 시 false, whoAmI()로 읽은 값 확인 */
  bool begin();
  uint8_t whoAmI() const { return whoAmI_; }

  /** 833 Hz 측정 시작 + FIFO 연속 모드. 자이로가 안정될 때까지 기다린 뒤 돌아온다 (약 0.2초) */
  bool start();
  /** 측정을 멈추고 저전력 상태로 */
  bool stop();
  /** 저전력 가속도계만 켜고 움직임 인터럽트를 INT1에 연결한다. */
  bool armMotionWake();
  /** 절전 진입이 취소되면 INT1과 가속도계를 다시 끈다. */
  void disarmMotionWake();
  /** FIFO를 비우고 다시 시작 (오버런·정렬 어긋남 복구) */
  bool resetFifo();

  bool readStatus(FifoStatus& st);
  /** FIFO에서 샘플 nSets개(각 6워드: 자이로 XYZ, 가속도 XYZ)를 읽는다. nSets는 MAX_SETS_PER_READ 이하 */
  bool readSets(int16_t* dst, uint16_t nSets);
  /** 워드를 하나씩 읽어 버린다 (정렬이 어긋났을 때 샘플 경계까지 맞추는 용도) */
  bool discardWords(uint16_t nWords);

  /** 정지 FIFO 평균으로 사용자 가속도 오프셋을 설정하고, 다음 FIFO 값으로 실제 보정을 확인한다. */
  bool calibrateAccelOffset(const int8_t* requested = nullptr, bool diagnostics = true);
  bool restoreAccelOffset(const AccelOffset& offset, bool valid, bool running);
  const AccelOffset& accelOffsetSettings() const { return accelOffset_; }
  const int8_t* accelOffset() const { return accelOffset_.effective; }
  bool hasAccelOffset() const { return accelOffsetValid_; }

  /**
   * 읽기 방식.
   * 묶음(기본): 한 번의 I2C 읽기로 여러 워드. 센서가 FIFO 출력 주소(0x3E, 0x3F)를 자동으로 되감아야 한다.
   * 워드 단위: 2바이트씩 따로 읽음. 느리지만(샘플당 I2C 6회) 주소 되감기에 의존하지 않는다.
   * start()가 묶음 읽기를 실제로 시험해 보고, 안 되면 워드 단위로 바꾼다.
   */
  bool burstMode() const { return burst_; }
  void useWordMode() { burst_ = false; }

  // I2C 수신 버퍼가 64바이트라 한 번에 60바이트(샘플 5개)까지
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
