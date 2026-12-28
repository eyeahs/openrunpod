# OpenRunPod 펌웨어 (XIAO nRF52840 Sense)

[English](README.md) · **한국어** · [프로젝트 소개](../README.ko.md)

[보드 구매 예시](https://ko.aliexpress.com/item/1005006988944671.html)

내장 IMU(LSM6DS3TR-C)의 자이로+가속도 원시값을 833 Hz로 읽어 BLE Notify 또는 USB 시리얼로 보냅니다.
속도·경사 계산은 전부 [Android 앱](../openrunpod-android/README.ko.md)이 합니다.

## 준비와 빌드
```
brew install arduino-cli
./build.sh          # 컴파일 → build/out/openrunpod.uf2
./build.sh test     # PC에서 펌웨어 로직 테스트 (하드웨어 불필요)
```
코어(Seeed nRF52 Boards 1.1.13, 비-mbed)는 `openrunpod/sketch.yaml`에 고정돼 있어 첫 빌드 때 자동으로 받습니다.
Arduino IDE로도 열 수 있습니다: `openrunpod/openrunpod.ino`, 보드 "Seeed XIAO nRF52840 Sense" (Seeed nRF52 Boards 쪽).

## 올리기
- **UF2 (권장)**: USB로 연결 → 리셋 버튼을 빠르게 두 번 → `XIAO-SENSE` 드라이브가 뜸 → `./build.sh uf2`
  (또는 `build/out/openrunpod.uf2`를 드라이브에 끌어다 놓기)
- **시리얼**: `./build.sh upload` (포트 자동 탐색. 안 되면 `./build.sh upload /dev/cu.usbmodemXXXX`)

출고 상태의 부트로더와 SoftDevice(S140)를 그대로 씁니다. 부트로더를 지운 보드는 먼저 복구해야 합니다.

## LED
| 표시 | 뜻 |
|---|---|
| 파랑이 1.5초마다 깜빡 | 연결 대기 (광고 중) |
| 초록이 2초마다 짧게 깜빡 | 스트리밍 중 |
| 빨강이 빠르게 깜빡 | IMU를 찾지 못함 |
| 주황이 계속 켜짐 | 충전 중 |
| 초록이 계속 켜짐 | USB 연결 중 충전 종료가 감지됨 |
| 빨강이 3초마다 두 번 깜빡 | 배터리 부족 (추정 잔량 15% 이하) |

충전 종료는 같은 USB 연결에서 충전 중 신호를 3회 연속 확인한 뒤, 5초 동안 충전이 멈춘 경우로 판단합니다. 이미 완충된 상태에서 USB를 연결하면 배터리 미장착과 충전 신호가 같아 평상시 LED 패턴을 사용합니다.

## 처음 켤 때 점검
1. 올린 뒤 파랑이 깜빡이는지. 빨강이 깜빡이면 IMU 통신 실패 → 2번의 `who=` 값을 확인.
2. `./build.sh monitor`로 5초마다 나오는 진단 줄을 봅니다. 아래는 BLE 스트리밍 중의 예시입니다.
   ```
   imu=ok who=0x6A read=burst stream=1 idx=83210 queue=7 odr=832.31 fifoMax=3 pkts=4379 overrun=0 realign=0 i2cErr=0 notifyFail=0 dropped=0
   ```
   - `who=0x6A`(LSM6DS3TR-C) 또는 `0x69`여야 합니다.
   - `read=burst`가 정상. `read=word`면 이 센서에서 묶음 읽기가 안 맞아 느린 방식으로 자동 전환한 것 (동작은 하지만 알려 주세요).
   - 연결 후 `odr`가 833 근처(±수 %)로 수렴하고, `overrun` `realign` `i2cErr` `dropped`가 0에 머물러야 합니다.
   - `fifoMax`가 300 가까이 가면 IMU FIFO(341)가 넘치기 직전: BLE 전송이 밀리는 것.
3. 앱에서 포드를 연결하고 **실시간 → 측정 상세 보기**에서 "ODR xxx Hz"가 "(추정 중)"에서 벗어나고 유실·오버런이 0인지.
4. 포드를 책상에 가만히 두고 기록 → `raw.csv`의 가속도 크기 √(ax²+ay²+az²)가 약 2049(= 1 g ÷ 0.488 mg)인지,
   자이로가 0 근처인지. 축 순서가 gx gy gz ax ay az인지는 한 축씩 기울여 확인.

## 동작
- 앱이 BLE Notify를 켜거나 USB 시작 명령을 보내면 IMU가 켜지고, 연결이 끝나면 꺼집니다.
- 배터리로 동작 중 BLE 연결 없이 2분이 지나면 깊은 절전(System OFF)에 들어갑니다. 절전 중에는 LED와 BLE 광고가 꺼지고 저전력 가속도계만 움직임을 감지합니다.
- 포드를 집어 들거나 가볍게 흔들어 깨우면 BLE 광고가 다시 시작됩니다. 앱에서 포드를 연결하면 스트리밍과 포드에 저장된 영점 보정을 재개합니다.
- USB 전원이 연결된 동안에는 충전과 USB 진단을 위해 깊은 절전에 들어가지 않습니다.
- IMU FIFO(약 0.41초 분량)와 RAM 큐(약 1.23초 분량)가 BLE 전송 지연을 흡수합니다.
- 샘플을 잃으면 패킷 플래그로 알립니다: `0x01` IMU FIFO 넘침·읽기 오류, `0x02` 전송이 밀려 큐에서 버림.
- 샘플 인덱스는 부팅 후 0부터 세고 절대 뒤로 가지 않습니다. 흐름이 끊긴 동안은 지나간 시간 × ODR만큼 건너뛰어
  인덱스가 시간에 계속 비례합니다 (앱이 인덱스-시각 직선으로 ODR을 구하기 때문).
- BLE 연결 시 **기기 → 연결**에서 배터리 잔량 추정치와 충전 상태를 확인할 수 있습니다. USB 전원 사용 중에는 전원 연결 전 마지막 추정치를 표시합니다. USB로 처음 켠 경우 배터리로 동작할 때까지 잔량을 표시하지 않습니다.

## USB 시리얼

Android 앱의 **기기 → 연결 → USB로 포드 연결**에서 USB 접근을 허용하면 XIAO의 USB CDC 포트를 통해 연결합니다.
한 번에 하나의 전송 방식이 IMU 스트림을 사용합니다. 이미 BLE로 전송 중이면 BLE를 먼저 해제합니다.
PC의 시리얼 모니터는 기존 진단 로그를 볼 수 있고, USB 스트리밍 중에는 진단 로그 출력을 멈춥니다.

USB 프레임은 `ORPU` 4바이트, 타입 1바이트, 리틀 엔디언 길이 2바이트, 페이로드, 리틀 엔디언
CRC‑16/CCITT‑FALSE 2바이트 순입니다. CRC 범위는 타입부터 페이로드 끝까지입니다.
IMU 프레임은 기존 v1 패킷을 그대로 담고, 보정 결과도 같은 패킷 플래그로 응답합니다.
연결 종료 명령, 케이블 분리 또는 마지막 시작 명령 이후 4초 경과 시 USB 스트리밍을 종료합니다.

## 구조
```
openrunpod/
  openrunpod.ino   BLE 설정, 메인 루프, LED·진단
  protocol.h       패킷 형식·UUID (앱의 protocol/StreamPacket.kt와 대응)
  usb_protocol.h   USB 프레임과 명령 (앱의 protocol/PodUsbFrames.kt와 대응)
  packetizer.h     샘플 큐, 패킷 조립, 동기 시각 관리   ┐ Arduino에 의존하지 않음
  imu_pump.h       FIFO → 큐, 유실 처리                 ┘ → PC에서 테스트
  lsm6ds3.h/.cpp   IMU 레지스터 드라이버 (FIFO)
  sketch.yaml      arduino-cli 빌드 프로필 (코어 버전 고정)
test/
  host_test.cpp    가짜 IMU로 로직 검증: 정상 스트림, 전송 막힘, FIFO 넘침, 껐다 켬, 시각 넘김, 읽기 실패
  golden_packet.txt  펌웨어가 만든 패킷. 앱 테스트(ProtocolGoldenTest)가 같은 파일을 해석해 형식 일치를 확인
  golden_usb_stream.txt  같은 패킷의 USB 프레임을 펌웨어와 앱 양쪽에서 검증
```

프로토콜을 바꿀 때: `protocol.h`와 앱의 `PodProtocol`을 같이 고치고, `UPDATE_GOLDEN=1 ./build.sh test`로 골든 파일을 갱신한 뒤
앱 테스트(`./gradlew testDebugUnitTest`)의 기대값도 맞춥니다.
