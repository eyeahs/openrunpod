# OpenRunPod for Android

**English** · [한국어](README.ko.md) · [Project overview](../README.md)

OpenRunPod estimates treadmill speed, grade, cadence and running dynamics from the raw IMU stream sent by a shoe-mounted XIAO nRF52840 Sense. The app and firmware share protocol v1 test fixtures. The Android test `ProtocolGoldenTest` checks that both sides read the same packet fields.

| Reading | Method |
| --- | --- |
| Speed | P66 combines a P24 speed estimate with frequency-band features and stride-level trends |
| Grade | E23-B4 |
| Step count, cadence and ground contact time (GCT) | Stride detection and zero-velocity updates (ZUPT) |

## Build and run

Open `openrunpod-android/` in Android Studio and run the `app` module on a phone running Android 12 or later (API 31+). The Kotlin Multiplatform project currently targets Android. For board setup, see the [firmware build, flashing and diagnostics guide](../xiao/README.md).

For a personal build, run the following commands from `openrunpod-android/`.

```sh
./gradlew :app:assembleDebug
./gradlew :shared:testDebugUnitTest
```

**Public release.** Run `./gradlew :shared:testReleaseUnitTest :app:assembleRelease`. The release variant has empty OAuth credentials and no browser callback, even on a machine configured for personal builds. Sign `app/build/outputs/apk/release/app-release-unsigned.apk` with your release key before distribution. Keep the key outside the repository and use the same key for updates. Never distribute your personal debug APK.

- `shared/src/commonMain` contains Compose screens, packet decoding, calibration, stride analysis and ML logic.
- `shared/src/androidMain` connects Android BLE, phone sensors, background services, recording, on-device ML and FIT export.
- `app` supplies the Android manifest and packages the APK.

## Connect the pod

The app follows the phone language and supports English and Korean. On Android 13 and later, you can also choose the app language in Android settings. See [Quick Start](../README.md#quick-start) for the first workout.

- **Bluetooth** — Under **Devices → Connections**, tap **Connect via BLE** (BLE로 포드 연결). Check for six axes of incoming sensor data.
- **USB** — Flash USB-capable firmware, then use a data cable to connect the XIAO to an Android phone with USB host (OTG) support. Under **Devices → Connections**, tap **Connect via USB** (USB로 포드 연결) and grant USB access. The connected status (USB 연결됨) appears when samples arrive.

Both connections support live readings, raw recording, ML training and pod calibration. To switch transports, first tap **Disconnect** (포드 해제).

The app opens **Devices → Connections** when disconnected and **Live** when connected. Connect a pod for treadmill programs. You can check **Training → Models**, browse **History → Activities** and **History → Training records**, or use **Devices → Level** without a pod.


## Background recording

A `connectedDevice` foreground service keeps the connection and recording alive when you switch apps or turn off the screen. A partial wake lock keeps IMU processing active. Tapping the notification returns to the measurement screen.

The notification shows speed, grade, cadence and recording status. Expand it to see step count, packet loss and connection status. Readings update silently at most once per second. A disconnect replaces stale values with `—`. On Android 13 and later, the service can run even if you decline notification permission.

The service continues recording across a disconnect and releases the wake lock when all work ends. Removing the app from Recents leaves the service running. A force stop, reboot, low-memory kill or vendor battery policy can terminate the process. After a process kill, start a new recording manually.

### Check background operation on a phone

1. Connect the pod and start an interval under **Workout → Intervals**. Switch apps for at least two minutes. On return, check that the step count and recording have advanced.
2. Turn off the screen for at least two minutes. Check timestamps in `raw.csv` and the packet loss count.
3. Remove the app from Recents and return through its notification. Check the session ID.
4. Finish recording and disconnect. The ongoing notification should disappear.
5. On Android 13 or later, repeat steps 1–3 with notification permission denied. Reopen the app from the launcher if the notification is hidden.
6. Compare the collapsed and expanded readings with the measurement screen. Disconnect the pod and check that old readings disappear and the reconnection status appears.

## Workouts and live readings

- Use **Devices → Connections** to connect the pod and heart rate monitor and set the belt angle at 0% incline.
- Open **Live** to see speed, grade, cadence, activity classification and heart rate.
- Start a scheduled run in **Workout → Intervals.icu** or record a local workout under **Workout → Intervals**.
- Use **Workout → Stairs** for stairs and stepmills. A model trained on stair motion can display direction and cadence live.

### Treadmill speed and grade

P66 and E23-B4 start after eight continuous seconds of IMU data and update once per second. The app aggregates the roughly 833 Hz stream into 416 time-weighted cells per second and supplies six channels of saturation masks alongside the six sensor axes.

Treadmill programs and local intervals record P66 speed and E23-B4 grade. The FIT grade includes the slope corresponding to the belt's base angle. Intervals.icu uploads use this FIT file.

**P24 baseline.** The app integrates motion between low-motion stance points on the same foot. A temporal convolutional network (TCN) and ridge regression each correct the distance estimate per stride. If the primary detector finds fewer than two cycles, a second pass searches for cycles lasting 0.43–1.35 seconds.

P24 averages the baseline path (P07) and a confidence-weighted combination of three paths (P08). It adjusts that estimate using the difference between recent two- and four-second speeds and, with at least six primary cycles, the observed speed change across cycles. A transition detector compares IMU statistics from the first and last two seconds. History correction uses up to seven non-overlapping eight-second summaries, including the current window. A data gap clears the history. If the second pass still yields fewer than two valid cycles, transition correction uses the history-based speed.

**P66 correction.** P66 receives the P24 estimate and the recent two-second speed. It combines frequency-specific gated recurrent units (GRUs) with stride-level speed trends. When each half of the window has a complete cycle and at least five cycles qualify in total, P66 assesses confidence in the trend. With less coverage, it estimates speed change between the two halves. The correction moves toward the two-second estimate by at most 0.8 km/h.

The app loads `mamba-speed.onnx` and `p66.onnx` together using manifest schema 6 and phone training layout revision 4. It preserves older model files when switching to the bundled P66 model. Retraining updates the P24 and grade weights while keeping the bundled P66 correction fixed. The correction uses seed 42 from the December 23 evaluation split. Historical evaluations use the most recent eligible split on or before the evaluation date and the corresponding seed.

### Manage models

Open **Training → Models** to see the model names, ONNX sizes and architecture diagram. Both training modes run locally in ONNX Runtime. The APK bundles the training graphs, gradient graphs and initial weights. A phone can retrain offline. Building the APK and retraining on the phone require no Python installation.

| Mode | Data and initialization |
| --- | --- |
| Full retraining (완전 재학습) | Resets trainable weights and uses approved eight-second windows from completed steady-state sessions and stable local intervals. |
| Train on recent data (최근 데이터 추가 학습) | Starts with current weights and combines the latest four days of recordings, measured from the most recent recording date, with a sample of older data. |

The Models screen counts usable eight-second windows for each recorded speed and grade. It shows what each training mode still needs. You can focus on settings you actually use.

After an update, open **Training → Models** once you have new training records. The app compares the previous and current models on the same eligible windows recorded after the update. Lower mean absolute error (MAE) means closer agreement with the treadmill settings. Speed error is in km/h and grade error is in percentage points. These windows remain eligible for retraining. No separate validation workout is required.

WorkManager runs training as a foreground job. Follow progress or cancel from the Models screen or ongoing notification, even after switching apps. Training continues with the screen off. The app verifies the files and runs inference before activating a new model. During a workout, activation waits until the workout ends. WorkManager may restart training from the beginning after process death.

The phone trains the speed backbone and P24 correction layers together. Both P24 speed and E23-B4 grade use Smooth L1 loss and batched Adam updates. Speed loss weights each treadmill setting by the inverse square root of its frequency.

Full retraining estimates ridge coefficients and cycle statistics from primary detections and standardizes prediction differences between the three paths. It requires at least one window with two valid primary cycles. Incremental updates reuse the existing statistics and ridge coefficients.

The transition detector trains on pairs of windows from the same day whose speeds differ by at least 1 km/h. Without suitable pairs, full retraining disables the detector and incremental training retains its current state. New pairs allow the app to recompute the statistics of a disabled detector.

### Collect treadmill training data

Under **Training**, select a program and the foot wearing the pod. Review the planned durations, speeds and inclines. You control the treadmill manually. When the screen border flashes, adjust the setting highlighted in red.

- **Training → Running** uses earlier speed and incline coverage to plan the session. The default is 12 minutes. Other durations are 10, 15, 20, 30, 40 and 50 minutes. The program starts with walking at 3–5 km/h on several grades. Optional 30-second strides near the end use 0–1% grade. Choose a speed manually or use automatic selection, 13.6–13.9 km/h for the easier option or 14.0–14.3 km/h for the regular option. The first 15 seconds of each block allow for treadmill adjustments. During preparation, tap the walking or running label below the target speed to change the activity.
- **Training → Walking** uses previous walking sessions to plan a 10- or 12-minute workout. It defaults to 12 minutes, targets 3.0–5.9 km/h and alternates speed and incline adjustments in 30-second blocks.

The running program collects training data while you exercise. Use it as a short workout or as a warm-up, then start **Workout → Intervals** to collect steady segments at faster speeds.

The stop menu lets you continue, save the completed blocks and activity, or delete the results created by the current program.

## Live readings and heart rate

**Live** puts speed above pace, grade, heart rate and cadence. It shows the initial eight-second collection period and reports signal loss. Tap **Show details** for activity classification, step count, sample rate and packet loss. The two-minute heart rate chart is under **Devices → Connections**.

Tap **Connect heart rate monitor** (심박계 연결) and choose a device supporting the [Bluetooth Heart Rate Service](https://www.bluetooth.com/wp-content/uploads/Files/Specification/HTML/HRS_v1.0/out/en/index-en.html) (`0x180D`). The monitor and pod can connect simultaneously. After a disconnect the app retries the selected monitor up to three times.

Poor contact or a gap of more than five seconds produces a blank chart interval and a `—` reading. The session's `heart_rate.csv` stores reception time and elapsed time in milliseconds, bpm and contact status.

## Connect to Intervals.icu

Under **History → Activities**, select **Manage** and **Upload to Intervals.icu**. In the public release, select **Use API key** and enter your own Athlete ID and API key from Intervals.icu Developer Settings. Return to the recording to upload it. To keep files local, select **Save FIT file** without connecting an account.

Personal debug builds with OAuth configured offer browser sign-in. With the shared IntervalsGym client, the authorization screen and list of connected apps show **IntervalsGym**. OpenRunPod stores its tokens and pending OAuth state in its own app preferences. If Android asks which app should handle the shared callback, choose **OpenRunPod**.

Upload IDs use `openrunpod-<session-id>`. A completion record prevents repeated uploads to the current account. If an upload fails, the recording stays on the phone. Reconnect the account to resolve expired credentials or missing permissions.

### Personal debug builds with OAuth

The Android build reads `../../private_settings/intervalsgym_oauth.properties` relative to the Android project by default. Supply a different local file with `-Popenrunpod.oauth.properties=/path/to/file`. Keep credentials outside the repository. The file uses these keys.

- `intervals.clientId`
- `intervals.clientSecret`
- `intervals.redirectScheme`
- `intervals.redirectHost`

## Export FIT files

After recording, select **Save FIT file** (FIT 파일 저장) in the recording menu and choose a destination. Import the `.fit` file into Intervals.icu or upload directly from the app. The Garmin FIT SDK writes running or treadmill activities, timer events, laps, session summaries and one-second samples, then verifies the CRC.

| Metric | FIT representation |
| --- | --- |
| Stride length | Distance from one landing to the next on the same foot, in meters, in `stride_length_m` |
| Step length | Half the stride length assuming symmetry, in millimeters, in `step_length` |
| Cadence | The app displays steps per minute for both feet. FIT `cadence` and its fractional component store cycles per minute for one foot, half the app value. |
| Pace | Standard speed and the developer field `pace_seconds_per_km` in seconds per kilometer |
| Ground contact time | Estimated low-motion stance duration in milliseconds in `stance_time` and `gct_estimate_ms` |
| Vertical foot excursion | Vertical range after removing belt slope, in millimeters, in `foot_vertical_excursion` |
| Vertical foot ratio | Excursion divided by estimated step length × 100 in `foot_vertical_ratio` (%) |
| Heart rate | `heart_rate` in bpm, omitted during poor contact or signal gaps of five seconds or more |
| Grade | Foot pod ML grade when available, otherwise the IMU estimate. Both `grade` and `footpod_grade_pct` store percent grade. |

The standard `vertical_oscillation` and `vertical_ratio` fields describe torso motion, so the app stores foot motion in dedicated fields. Ground contact time is an estimate. Its coverage of impact and toe-off still needs validation against direct measurements.

For stride-based recordings, speed and distance come from the original ZUPT measurements. The exporter keeps these separate from calibrated speeds, ML estimates and treadmill labels. Reprocessing `strides.csv` preserves the live results in `running_metrics.csv`. For older recordings, the exporter reconstructs time from sample indices and includes the available stride length, cadence and speed. Missing contact, vertical and heart rate metrics stay empty.

To plot developer fields, register their names in [Intervals.icu custom activity streams](https://forum.intervals.icu/t/custom-activity-streams/44237).

## Manage running sessions

The app stores raw pod recordings from treadmill programs and Intervals running workouts in app-specific storage. **History → Activities** lists recordings newest first with step counts, speed labels and grade.

**Rename** (이름 변경) saves a display name of 1–80 characters in `name.txt`. Until you rename a recording, its session ID serves as its name. The directory ID stays stable so training and replay can keep using it. Finish an active recording before reprocessing or deleting it.

## Grade and belt calibration

**Live** shows the estimated treadmill grade. Open **Show details** to see activity classification.

### Phone level

Open **Devices → Level**. The level uses the phone's gravity sensor or, if unavailable, its accelerometer. It works independently of the pod. Lay the phone flat for two axes or stand it on an edge for one axis along the supported surface.

The display follows screen rotation and shows both degrees and grade (`100 × tan(angle)`). The bubble turns green when centered within ±0.2°. The bubble scale spans ±10° and the numerical reading shows the actual angle.

Place the phone on a level reference surface and hold it still for at least one second. Tap **Calibrate current position** (현재 자세 보정) or **Calibrate this edge** (이 면의 한 축 보정). The app stores a separate zero for the front, back and each of the four edges. An edge calibration applies to one axis on that edge. Values persist across app restarts and follow the physical face during screen rotation. **Reset this face** (이 면 초기화) clears its calibration.

Motion or loss of sensor data disables calibration. Leaving the tab or sending the app to the background releases the sensors. These offsets apply only to the phone level. The pod has a separate accelerometer calibration.

### Base angle at 0% incline

Many treadmills have a slight tilt at 0%. We recommend checking each machine. Set the incline to 0%, stop the belt and use **Devices → Level** to measure the front-to-back angle at the center. Save the angle in degrees under **Devices → Connections → Treadmill base grade**. The app adds `100 × tan(angle)` to the displayed grade when calculating grade labels. For example, +0.5° adds about 0.87 percentage points.

## Weekly workouts in Intervals

Connect your account in **Workout → Intervals.icu** to see the week's scheduled workouts and completed activities by date. If an existing connection lacks calendar read permission, reconnect from this tab. The workout charts on running and cycling cards show the plan. The vertical axis on running charts represents target speed.

Open a scheduled run and tap **Start workout** (운동 시작). Select **Skip warm-up** (웜업 건너뛰기) to begin the main set. Blocks advance by elapsed time or foot pod distance. You can return to the previous block or skip the current one.

With **Display over other apps** enabled in Android settings, a floating window appears when you switch apps. Drag the window to move it, tap its body to return to the workout or use its bottom button to skip the warmup, advance a block or save the last block.

The app saves completed workouts locally before uploading them automatically. Retry failed uploads from the completed workout in the weekly view. Each performed block gets a named FIT lap, and the app applies the same boundaries to analysis intervals on Intervals.icu. Workout FIT files use measured speed, grade and single-foot cadence from the pod. Fields stay empty when measurements are missing. Planned targets appear on the workout screen.

### Use local intervals for training

**Train with target speeds** (트레드밀 목표 속도로 학습) uses recorded target speeds and confirmed grade settings as labels. It skips at least the first 20 seconds of each block, allows extra settling time for large speed changes and skips the last five seconds.

The app checks continuous eight-second windows against outputs recorded during the workout. Initial limits are a speed range of 1 km/h, a grade range of one percentage point and a maximum output gap of two seconds. Missing or rapidly varying output can disqualify a window. Absolute prediction error does not affect selection. Training uses per-setting sample limits and balances samples across blocks.

### Stair and stepmill activities

Start under **Workout → Stairs** and tap **Finish and save** (종료 및 저장) when done. The app records duration and available heart rate samples. FIT field `footpod_stair_direction` uses 1 for ascent and 2 for descent.

- **Real stairs** (실제 계단) combine the classified direction with vertical displacement between successive landings on the same foot. Estimated ascent and descent appear in the activity and the corresponding FIT totals.
- **Stepmill** (스텝밀) records workout duration, heart rate and motion. Elevation estimates are disabled in this mode.

With a connected Intervals.icu account, the app uploads the workout as a StairStepper activity. You can upload offline recordings later from the stair activity list.

### Stationary sampling

At the start of a training program, stop the belt and stand still for 10 continuous seconds. Moving restarts the timer. If the app cannot collect the stationary sample within 30 seconds, it ends the attempt and you can restart. The activity recording begins after this step.

The app keeps older outdoor recordings and raw data from `motion-training/`. Existing activity classification data supports stair and treadmill measurements.

## Offline analysis and replay

Under **History → Training records**, select a workout to replay speed, grade and single-foot cadence. P66 and E23-B4 use the latest eight seconds of six-axis IMU readings and saturation masks. Grade includes the base angle saved with the recording. Stride analysis supplies cadence and running dynamics. Saved sessions can also support offline training.

### Compare estimates

To evaluate how the earlier landing classifier reproduces estimated labels and how the ZUPT speed correction performs, run the following command.

```sh
./gradlew :shared:testDebugUnitTest --tests '*OfflineImuEvaluationTest.evaluateLandingAndZupt' -PlandingEvaluation=/path/to/records
```

To compare speed models, put whole session directories containing `raw.csv`, `labels.txt` and `training_windows.csv` in `train/` and `validation/` under the evaluation directory. Include at least two training speeds. Keep every window from a given run in the same split. Ideally, validate on a separate day after remounting the pod.

```sh
./gradlew :shared:testDebugUnitTest --tests '*OfflineImuEvaluationTest.compareSpeedModels' -PspeedEvaluation=/path/to/evaluation
```

The comparison fits ridge regression on the original six-axis features and on an expanded set that adds temporal features from fixed 1D convolution filters. Both use the same windows. The report gives overall and per-recording bias, mean absolute error and 95th percentile absolute error in km/h. With console speed labels, these errors measure agreement with the console. The comparison runs independently of the deployed app models.

### Compare endpoint corrections

For movements that start and end at rest, put measured displacement in `endpoint_reference.csv` in the session directory.

```csv
start_idx,end_idx,dx_m,dy_m,dz_m
1000,1400,0.10,0,0
```

Use displacement from start to end in the gravity-aligned coordinate frame of the starting pose. Start with the pod level and align its axes with a ruler or video reference. Mark the movement boundaries by sample index and include at least 0.25 seconds of continuous stationary data on each side. The measured coordinates serve only to score direct integration, zero end-velocity correction and combined gravity and velocity correction.

```sh
./gradlew :shared:testDebugUnitTest --tests '*OfflineImuEvaluationTest.compareEndpointCorrections' -PendpointEvaluation=/path/to/session
```

### Reprocess a session

In **History → Activities**, select **Reprocess** (재처리). The app rebuilds `strides.csv` from `raw.csv` with the current algorithm and the calibration recorded at the time. The first replay saves the original live results as `strides_live.csv`. Replay estimates the output data rate (ODR) from sync points across the full session before processing the first stride.

To analyze a session on a computer, copy the session directory and run the following command with its path or its parent directory.

```sh
./gradlew :shared:testDebugUnitTest --tests '*OfflineSessionTest*' -Psession=/path/to/session
```

The test reads the recording and reports stride count, label count and ODR without modifying the files. It uses accelerometer calibration from `meta.txt`. Add `-PnoAccelCal=1` for a comparison with calibration disabled.

### Algorithm notes

- Orientation, velocity and position use trapezoidal integration. In simulation at 416 Hz, left-endpoint integration lagged orientation by half a sample during swing and produced a grade offset of +0.35 percentage points. The trapezoidal method averaged +0.04 ± 0.03 percentage points.
- Simulated grade noise was about 0.9 percentage points per stride. The estimate varies with the timing of sharp acceleration and rotation changes at landing and toe-off relative to the sampling grid. Averaging reduced the variation to about ±0.14 percentage points over 30 seconds and ±0.1 over 60 seconds. The ± value on the live grade display represents this variation. Longer averages reduce it further. At 833 Hz the simulation showed roughly half the variation.
- After more than 1.5 seconds at rest, the estimator clears the stride buffer and uses the stationary samples to refine gyro bias and gravity magnitude.
- After more than five seconds without a stride, the display clears speed and grade.
- The stride regression model clamps auxiliary features from the fifth onward, including `vert_m`, to ±4 standard deviations of the training distribution. This limits errors when a model trained on level ground encounters an incline.
- Manual labels include displayed grade plus the deck offset in the `label_grade_pct` column of `strides.csv`.

## Session files

Sessions live under `/sdcard/Android/data/com.openrunpod/files/sessions/<session-id>/`. Use Android Studio's Device Explorer or `adb pull` to copy them to your computer.

| File | Contents |
| --- | --- |
| `running_metrics.csv` | Live stride length, cadence, speed, estimated GCT, vertical foot metrics and elapsed time |
| `activity.fit` | Activity file generated for FIT export or upload |
| `intervals_upload.json` | Account, completion time and remote activity ID for the upload |
| `heart_rate.csv` | Heart rate samples and reception times when a monitor is connected |
| `raw.csv` | Raw IMU samples for replay. In six-axis training sessions this contains the accepted samples. |
| `raw_all.csv` | All six-axis training samples after the countdown, including accepted and rejected windows, per-sample `dt_sec` and the mounting foot (`foot`) |
| `sync.csv` | Synchronization points used to estimate ODR |
| `strides.csv` | Stride features and training labels |
| `labels.txt` | Changes in time, sample index, measured and displayed speeds, actual and displayed grades and settling time in milliseconds. A `time,void,start,end` row invalidates labels in a discarded interval. |
| `meta.txt` | ODR, deck offset, legacy calibration metadata for replay and mounting foot (`foot=left` or `foot=right`) for six-axis training |

## Source layout

| Package | Responsibility |
| --- | --- |
| `protocol/` | BLE packet parsing, matching the firmware's `protocol.h` |
| `algo/` | Platform-independent ODR estimation and ZUPT stride analysis |
| `ml/` | Platform-independent ridge regression, training and cross-validation |
| `data/` | Session recording, loading and model storage |
| `pipeline/` | Single-threaded packet processing, analysis, prediction and recording |
| `ble/` | Scanning, connection and notifications |
| `ui/` | Compose screens |
