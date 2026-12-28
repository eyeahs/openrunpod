// OpenRunPod BLE 프로토콜 v1.
// Android 앱의 protocol/StreamPacket.kt (PodProtocol, StreamPacket.parse)와 1:1로 대응한다.
// 여기 값을 바꾸면 앱도 같이 바꾸고 VERSION을 올릴 것. test/golden_packet.txt가 두 쪽을 함께 검증한다.
#pragma once
#include <stdint.h>

namespace orp {

// 서비스 7a6b0001-3c1e-4b7d-9a4f-6f70656e7270, 스트림 특성(Notify) 7a6b0002-...
// Bluefruit는 128비트 UUID를 낮은 바이트부터 받는다 (문자열 표기의 역순).
#define ORP_SERVICE_UUID_STR "7a6b0001-3c1e-4b7d-9a4f-6f70656e7270"
#define ORP_STREAM_UUID_STR  "7a6b0002-3c1e-4b7d-9a4f-6f70656e7270"
#define ORP_CALIBRATION_UUID_STR "7a6b0003-3c1e-4b7d-9a4f-6f70656e7270"
#define ORP_STORED_ACCEL_OFFSET_UUID_STR "7a6b0004-3c1e-4b7d-9a4f-6f70656e7270"
static const uint8_t SERVICE_UUID_LE[16] = {
    0x70, 0x72, 0x6e, 0x65, 0x70, 0x6f, 0x4f, 0x9a, 0x7d, 0x4b, 0x1e, 0x3c, 0x01, 0x00, 0x6b, 0x7a};
static const uint8_t STREAM_UUID_LE[16] = {
    0x70, 0x72, 0x6e, 0x65, 0x70, 0x6f, 0x4f, 0x9a, 0x7d, 0x4b, 0x1e, 0x3c, 0x02, 0x00, 0x6b, 0x7a};
// 가속도계 하드웨어 영점 요청: WRITE 0x01. 결과는 다음 스트림 패킷 플래그로 전달한다.
static const uint8_t CALIBRATION_UUID_LE[16] = {
    0x70, 0x72, 0x6e, 0x65, 0x70, 0x6f, 0x4f, 0x9a, 0x7d, 0x4b, 0x1e, 0x3c, 0x03, 0x00, 0x6b, 0x7a};
static const uint8_t CALIBRATE_ACCEL_ZERO = 0x01;
// Three signed, effective offset steps. Separate UUID allows the app to detect support.
static const uint8_t STORED_ACCEL_OFFSET_UUID_LE[16] = {
    0x70, 0x72, 0x6e, 0x65, 0x70, 0x6f, 0x4f, 0x9a, 0x7d, 0x4b, 0x1e, 0x3c, 0x04, 0x00, 0x6b, 0x7a};

// Read-only BLE battery status: percent (0..100, 255 unknown), flags (USB = 1, charging = 2).
static const uint8_t BATTERY_STATUS_UUID_LE[16] = {
    0x70, 0x72, 0x6e, 0x65, 0x70, 0x6f, 0x4f, 0x9a, 0x7d, 0x4b, 0x1e, 0x3c, 0x05, 0x00, 0x6b, 0x7a};

static const uint8_t PROTOCOL_VERSION = 1;

// 패킷 = 헤더 16바이트 + 샘플 n개 × 12바이트. 모두 리틀 엔디언.
//   [0]     u8  version
//   [1]     u8  flags
//   [2..3]  u16 seq               패킷 순번 (유실 검출)
//   [4..7]  u32 firstSampleIndex  이 패킷 첫 샘플의 인덱스 (부팅 후 0부터)
//   [8..11] u32 syncTimeUs        micros() 값 (32비트, 71분마다 돌아감)
//   [12..15]u32 syncSampleIndex   syncTimeUs 시점에 IMU가 막 만든 샘플의 인덱스
//   샘플: i16 gx, gy, gz, ax, ay, az (센서 원시값)
// 앱은 (syncSampleIndex, syncTimeUs) 쌍들을 직선으로 맞춰 IMU의 실제 ODR을 구한다.
static const uint16_t HEADER_LEN = 16;
static const uint16_t SAMPLE_LEN = 12;
static const uint16_t SAMPLE_WORDS = 6;

static const uint8_t FLAG_FIFO_OVERRUN = 0x01;  // IMU 안에서 샘플이 사라짐 (인덱스는 시간으로 추정해 건너뜀)
static const uint8_t FLAG_PACKET_DROP = 0x02;   // 전송이 밀려 포드가 큐의 오래된 샘플을 버림
static const uint8_t FLAG_ACCEL_ZERO_APPLIED = 0x04;
static const uint8_t FLAG_ACCEL_ZERO_FAILED = 0x08;
// 플래그가 켜지면 샘플 뒤에 3바이트 추가: 센서가 AX/AY/AZ에 더한 값 (signed, 2 raw LSB 단위).
// 트레일러는 샘플 1개보다 짧아 이전 v1 수신기는 완전한 샘플만 그대로 읽는다.
static const uint8_t FLAG_ACCEL_OFFSET = 0x10;
static const uint8_t FLAG_ACCEL_STORE_APPLIED = 0x20;
static const uint8_t FLAG_ACCEL_STORE_FAILED = 0x40;
static const uint8_t FLAG_ACCEL_OFFSET_PERSISTENT = 0x80;
static const uint16_t ACCEL_OFFSET_TRAILER_LEN = 3;

// 센서 설정. 앱의 단위 변환 계수가 이 값에 맞춰져 있다.
static const float NOMINAL_ODR_HZ = 833.0f;     // 가속도 ±16 g (0.488 mg/LSB), 자이로 ±2000 °/s (70 m°/s/LSB)

// ATT MTU 247 → 페이로드 244바이트 → 샘플 19개 (약 23 ms 분량)
static const uint16_t ATT_MTU = 247;
static const uint16_t MAX_PAYLOAD = ATT_MTU - 3;
static const uint16_t MAX_SAMPLES_PER_PACKET = (MAX_PAYLOAD - HEADER_LEN) / SAMPLE_LEN;

}  // namespace orp
