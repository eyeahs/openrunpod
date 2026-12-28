# OpenRunPod firmware for the XIAO nRF52840 Sense

**English** · [한국어](README.ko.md) · [Project overview](../README.md)

The firmware streams raw gyroscope and accelerometer readings from the onboard LSM6DS3TR-C at a nominal 833 Hz. It supports BLE notifications and USB serial. The [Android app](../openrunpod-android/README.md) estimates speed and grade.

Choose the **Seeed Studio XIAO nRF52840 Sense** with the onboard IMU. [Example board listing](https://www.aliexpress.com/item/1005006988944671.html)

## Build and test

Run these commands from `xiao/`. The examples use macOS and Homebrew.

```sh
brew install arduino-cli
./build.sh          # Compile to build/out/openrunpod.uf2
./build.sh test     # Run host tests without a board
```

The first build downloads the non-mbed Seeed nRF52 Boards core pinned to 1.1.13 in [sketch.yaml](openrunpod/sketch.yaml). In Arduino IDE, open [openrunpod.ino](openrunpod/openrunpod.ino) and select **Seeed XIAO nRF52840 Sense** under Seeed nRF52 Boards.

## Flash the board

- **UF2 (recommended)** — Connect the board over USB and quickly press reset twice. When the `XIAO-SENSE` drive appears, run `./build.sh uf2` or copy `build/out/openrunpod.uf2` onto the drive.
- **USB serial** — Run `./build.sh upload` to detect the port automatically. To specify the port, run `./build.sh upload /dev/cu.usbmodemXXXX` with your device path.

The firmware uses the factory bootloader and S140 SoftDevice. Restore the bootloader first if it has been erased.

## LED signals

| Pattern | Meaning |
| --- | --- |
| Blue flash every 1.5 s | Advertising and waiting for a connection |
| Short green flash every 2 s | Streaming |
| Rapid red flashes | IMU detection failed |
| Solid amber | Charging |
| Solid green | Charge completion detected while connected to USB |
| Two red flashes every 3 s | Low battery, estimated at 15% or less |

The firmware reports charge completion after three consecutive charging readings followed by five seconds without charging on the same USB connection. A battery that was already full at plug-in produces the same signal as an absent battery, so the pod uses the normal LED pattern in that case.

## First startup

1. Check for a flashing blue LED. Rapid red flashes indicate a problem communicating with the IMU. Check `who` in the next step.
2. Run `./build.sh monitor`. The serial console prints diagnostics every five seconds. For example, while streaming over BLE you might see a line like this one.

   ```text
   imu=ok who=0x6A read=burst stream=1 idx=83210 queue=7 odr=832.31 fifoMax=3 pkts=4379 overrun=0 realign=0 i2cErr=0 notifyFail=0 dropped=0
   ```

   - Expect `who=0x6A` (LSM6DS3TR-C) or `0x69`.
   - Normal operation uses `read=burst`. The driver switches to slower word reads if burst reads fail. Please report boards that show `read=word`.
   - After connecting, `odr` should settle within a few percent of 833 Hz. Check that `overrun`, `realign`, `i2cErr` and `dropped` stay at zero.
   - A `fifoMax` approaching 300 means the 341-sample IMU FIFO is close to overflowing. Check for BLE delays.
3. Connect from the app. Open **Live → Show details**. Wait for the ODR estimate to stabilize and check that packet loss and overruns are zero.
4. Record a short session with the pod resting on a desk. In `raw.csv`, the acceleration magnitude √(ax² + ay² + az²) should be about 2049 counts (1 g at 0.488 mg per count). Gyro values should be near zero. Tilt one axis at a time to check the `gx gy gz ax ay az` order.

## Streaming and power management

- Subscribing to BLE notifications or sending USB START powers up the IMU. Disconnecting powers it down.
- On battery power, two minutes without a BLE connection puts the pod into System OFF. The LEDs and advertising turn off while the low-power accelerometer watches for motion.
- Pick up or gently shake the pod to resume advertising. Reconnect to resume streaming with the stored zero calibration.
- USB power keeps the pod awake for charging and diagnostics.
- At 833 Hz the IMU FIFO holds about 0.41 s of samples and the RAM queue holds about 1.23 s. Both help absorb BLE delays.
- Packet flag `0x01` indicates IMU FIFO overflow or a read error. Flag `0x02` indicates that the pod dropped queued samples during a transmission backlog.
- The sample index starts at zero on boot. Across an interruption, the firmware advances it by elapsed time multiplied by the estimated output data rate (ODR). This preserves the timing relationship the app uses to estimate ODR from sync points.
- With BLE connected, **Devices → Connections** shows the estimated battery level and charging state. On USB power, the app shows the last estimate from battery operation. If the pod first starts on USB, the level appears after it runs on battery power.

## USB serial

In the Android app, choose **Devices → Connections → Connect via USB** (USB로 포드 연결) and grant USB access to the XIAO's CDC port. Only one transport can use the IMU stream at a time. Disconnect BLE before starting USB streaming. Desktop serial monitors can read diagnostic logs while USB streaming is idle.

| Frame field | Encoding |
| --- | --- |
| Magic | Four ASCII bytes, `ORPU` |
| Type | One byte |
| Payload length | Two bytes, little-endian |
| Payload | The specified number of bytes |
| CRC | Two bytes, little-endian, CRC-16/CCITT-FALSE over type through the end of the payload |

IMU frames carry the same v1 packets as BLE. The same flags report calibration results. Streaming ends on a stop command, cable removal or four seconds without a new START command.

## Source layout

| File | Role |
| --- | --- |
| `openrunpod/openrunpod.ino` | BLE setup, main loop, LEDs and diagnostics |
| `openrunpod/protocol.h` | Packet layout and UUIDs shared with Android's `protocol/StreamPacket.kt` |
| `openrunpod/usb_protocol.h` | USB frames and commands shared with `protocol/PodUsbFrames.kt` |
| `openrunpod/packetizer.h` | Sample queue, packet assembly and clock synchronization |
| `openrunpod/imu_pump.h` | FIFO draining and sample loss handling |
| `openrunpod/lsm6ds3.h` and `.cpp` | Register-level IMU driver with FIFO support |
| `openrunpod/sketch.yaml` | Arduino CLI profile and pinned core version |
| `test/host_test.cpp` | Simulated IMU tests for normal streaming, stalls, overflow, power cycles, clock wrap and read failures |
| `test/golden_packet.txt` | Firmware-generated packet checked by the app's `ProtocolGoldenTest` |
| `test/golden_usb_stream.txt` | USB framing of the same packet, checked on both sides |

The packetizer and IMU pump run in host tests without Arduino dependencies. When changing the protocol, update `protocol.h` and Android's `PodProtocol` together. Run `UPDATE_GOLDEN=1 ./build.sh test` from `xiao/` to refresh the fixtures. Update the Android test expectations and run `./gradlew :shared:testDebugUnitTest` from `openrunpod-android/`.
