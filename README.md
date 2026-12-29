# OpenRunPod

**English** · [한국어](README.ko.md)

**v0.1.0-beta.1** · [Android APK](https://github.com/eyeahs/openrunpod/releases/download/v0.1.0-beta.1/OpenRunPod-0.1.0-beta.1.apk) · [XIAO nRF52840 Sense firmware (UF2)](https://github.com/eyeahs/openrunpod/releases/download/v0.1.0-beta.1/OpenRunPod-XIAO-nRF52840-Sense-0.1.0-beta.1.uf2) · [Release notes and checksums](https://github.com/eyeahs/openrunpod/releases/tag/v0.1.0-beta.1)

OpenRunPod is a DIY foot pod and Android app for treadmill workouts. A small sensor clipped to your shoelaces streams foot motion over Bluetooth. Your phone estimates speed, incline and cadence, records workouts and can export FIT files to Intervals.icu.

**You'll need Android 12 or later.** The app supports English and Korean and includes pretrained models, so you can start measuring as soon as you connect the pod. To personalize the estimates, collect a few short sessions over **3–5 training days** and retrain on your phone.

[Android app and build guide](openrunpod-android/README.md) · [Firmware and troubleshooting](xiao/README.md)

## Quick Start

Once you have the pod and app ready, follow these steps. Older menu paths appear in parentheses.

1. **Save the treadmill's base grade.** Many treadmills sit slightly off level, even when the console reads 0%. We recommend measuring each treadmill before you use it. Set the incline to **0%**, stop the belt completely and open **Devices → Level** (Other → Level). Measure the front-to-back angle at the center of the belt. Save the **angle in degrees (°)** under **Devices → Connections → Treadmill base grade** (Devices → Treadmill base grade). A raised front end gives a positive angle.
2. **Connect your pod.** Open **Devices → Connections** (Devices), tap **Connect via BLE** and check that all six sensor axes show readings.
3. **Connect to Intervals.icu (optional).** Open **History → Activities** (Activity → Results). The public APK uses your own Athlete ID and API key. Personal builds with OAuth support browser sign-in. You can also save FIT files without an account. [Connection and export instructions](openrunpod-android/README.md#connect-to-intervalsicu)
4. **Run a treadmill training program.** Open **Training → Running** (ML Training → Treadmill running). Follow the speed and grade prompts to collect data for your personal model. The default 12-minute program works well as a short workout on its own or as a warm-up for intervals.
5. **Add faster intervals if you like.** After the warm-up, open **Workout → Intervals** (Activity → Intervals). Running some blocks at a faster pace gives the model examples at higher speeds. The app skips at least the first 20 seconds and the last 5 seconds of each block, then looks for stable 8-second windows to use for training.
6. **Update your model.** Open **Training → Models** (ML → ML) to check the available training windows and the speeds and grades they cover. Once you have enough data, choose **Full retraining** or **Train on recent data**.

## 1. Build the foot pod

<img width="575" height="368" alt="OpenRunPod hardware" src="https://github.com/user-attachments/assets/d4c6b5a5-0ee9-4dce-b55f-bbd075416b9c" />

1. **Choose the board.** Select the **Seeed Studio XIAO nRF52840 Sense**. Check for the **Sense** designation before ordering. This version includes the accelerometer and gyroscope. [Example AliExpress listing](https://www.aliexpress.com/item/1005006988944671.html)
2. **Flash the firmware.** Download the UF2 above and connect the board with a USB-C data cable. Press reset twice quickly, then copy the UF2 to the `XIAO-SENSE` drive. The board restarts and the blue LED should flash. See the [XIAO firmware guide](xiao/README.md) for troubleshooting.
3. **Connect the battery.** Use a protected, single-cell 3.7 V rechargeable Li-ion battery with leads. Disconnect USB and verify polarity against the [board layout, page 5](https://www.seeedstudio.com/blog/wp-content/uploads/2022/08/Seeed-Studio-XIAO-Series-Package-and-PCB-Design.pdf#page=5). Solder one wire at a time to the pads on the back of the board, positive to `BAT+` and negative to `BAT-`.
4. **Mount it on your shoe.** Put the board and battery in a case and secure it to the **laces near your toes, at the front of the instep**. Walk a few steps to check that it stays firmly in place. Use the same foot, position and orientation for training and workouts.

<img width="502" height="559" alt="Foot pod assembly, first view" src="https://github.com/user-attachments/assets/dc4b26d2-55d5-4465-a4fa-41d41743282e" />
<img width="522" height="431" alt="Foot pod assembly, second view" src="https://github.com/user-attachments/assets/061900be-b37c-4ca1-8f05-79c6e7c7eb8e" />
<img width="536" height="473" alt="Foot pod mounting example" src="https://github.com/user-attachments/assets/6fd45f93-7c7f-40f6-8631-2bb074fd1d50" />

> [!CAUTION]
> Never solder directly to the battery cell. Keep the two leads apart, insulate the joints and protect the battery from bending or pressure from the laces. See the [board power specifications, page 19](https://files.seeedstudio.com/wiki/XIAO/Seeed-Studio-XIAO-Series-SOM-Datasheet.pdf#page=19) and [battery protection guide](https://learn.adafruit.com/li-ion-and-lipoly-batteries/protection-circuitry).

## 2. Connect the Android app

1. Download the Android APK above and open it on your phone to install. To build from source, follow the [Android guide](openrunpod-android/README.md).
2. Follow steps 1–2 in [Quick Start](#quick-start) to save the base grade and connect your pod. Look for a brief green flash on the pod.
3. Open **Live**. Speed and grade estimates appear after eight continuous seconds of sensor data.

## 3. Personalize the model

On each training day, complete one program under **Training**. The days can be spread out.

| Your workouts | Program in the app | Suggested first set of recordings |
| --- | --- | --- |
| Running | **Training → Running** | 12 minutes a day for 3 days |
| Walking | **Training → Walking** | 10 or 12 minutes a day for 3 days |
| Both | Alternate the two programs | 3 running days and 2 walking days |

**Try your first update after 3–5 training days.** How much data you need depends on your range of speeds and inclines. The app uses previous recordings to plan the next program. Check that the plan covers the settings you use most often.

- **Before starting**, select the foot wearing the pod (장착 발) and review the plan. When prompted for a stationary sample (정지 학습), stop the belt and stand still for 10 seconds.
- **During the program**, a flashing border signals a change. Adjust the speed or incline highlighted in red on the treadmill console, then hold those settings until the next prompt.
- **After the workout**, check **History → Training records**. Under **Training → Models**, review how many windows you recorded at each speed and grade. Focus on the settings you normally use. You can skip combinations of high speed and steep incline that you rarely run.

Retraining requires at least **12 valid eight-second windows, two distinct speeds and two distinct grades**. Full retraining (완전 재학습) resets the trainable weights and uses the full training history. It also needs at least one window with two valid gait cycles detected by the primary detector.

**Train on recent data** starts with the current weights and uses the last four days up to your latest recording plus a sample of older data. After the update, record your next workout as usual. Open **Training → Models** to compare the two models' mean absolute errors on the same new segments. The reference is the treadmill setting. Actual belt speed requires an independent measurement. Those segments remain available for the next training run.

## P66 model architecture

Every second, the [Android app](openrunpod-android/shared/src/androidMain/kotlin/com/openrunpod/pipeline/MambaE23Model.kt) processes the last eight seconds of foot motion. P24 (`mamba-speed.onnx`) produces a baseline speed **B** and a short-term estimate **L** from the last two seconds. On-device training personalizes P24. The P66 correction model (`p66.onnx`) keeps its pretrained weights. A separate model, E23-B4, estimates incline.

P66 uses six frequency bands and [individual strides](openrunpod-android/shared/src/androidMain/kotlin/com/openrunpod/pipeline/P05Features.kt) to detect changes in speed. If there are too few complete strides to fit a trend, it compares the two four-second halves instead. Both paths can move **B** toward **L** by up to **0.8 km/h**. If the evidence is weak or the direction disagrees with **L**, the output stays at **B**.

[![P66 speed estimation from six-axis IMU data through P24, the P43 frequency encoder, P52 stride estimates and P57 change detection to the final bounded correction](docs/p66-architecture.svg)](docs/p66-architecture.svg)
