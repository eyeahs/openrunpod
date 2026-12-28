// OpenRunPod BLE protocol v1.
// Matches PodProtocol and StreamPacket.parse in the Android app's protocol/StreamPacket.kt.
// Update both ends and bump VERSION together. Both implementations check test/golden_packet.txt.
#pragma once
#include <stdint.h>

namespace orp {

// Service 7a6b0001-3c1e-4b7d-9a4f-6f70656e7270, stream characteristic (Notify) 7a6b0002-...
// Bluefruit accepts 128-bit UUIDs least significant byte first, reversing the textual order.
#define ORP_SERVICE_UUID_STR "7a6b0001-3c1e-4b7d-9a4f-6f70656e7270"
#define ORP_STREAM_UUID_STR  "7a6b0002-3c1e-4b7d-9a4f-6f70656e7270"
#define ORP_CALIBRATION_UUID_STR "7a6b0003-3c1e-4b7d-9a4f-6f70656e7270"
#define ORP_STORED_ACCEL_OFFSET_UUID_STR "7a6b0004-3c1e-4b7d-9a4f-6f70656e7270"
static const uint8_t SERVICE_UUID_LE[16] = {
    0x70, 0x72, 0x6e, 0x65, 0x70, 0x6f, 0x4f, 0x9a, 0x7d, 0x4b, 0x1e, 0x3c, 0x01, 0x00, 0x6b, 0x7a};
static const uint8_t STREAM_UUID_LE[16] = {
    0x70, 0x72, 0x6e, 0x65, 0x70, 0x6f, 0x4f, 0x9a, 0x7d, 0x4b, 0x1e, 0x3c, 0x02, 0x00, 0x6b, 0x7a};
// Write 0x01 to request hardware accelerometer zeroing. The next stream packet flags report the result.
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

// A packet contains a 16-byte header and n × 12-byte samples. All fields are little-endian.
//   [0]     u8  version
//   [1]     u8  flags
//   [2..3]  u16 seq               Packet sequence number for loss detection
//   [4..7]  u32 firstSampleIndex  Index of the first sample in this packet, starting at zero on boot
//   [8..11] u32 syncTimeUs        32-bit micros() reading, wrapping every 71 minutes
//   [12..15]u32 syncSampleIndex   Index of the newest IMU sample at syncTimeUs
//   Each sample contains six raw i16 values in gx, gy, gz, ax, ay, az order.
// The app fits a line to (syncSampleIndex, syncTimeUs) pairs to estimate the actual IMU ODR.
static const uint16_t HEADER_LEN = 16;
static const uint16_t SAMPLE_LEN = 12;
static const uint16_t SAMPLE_WORDS = 6;

static const uint8_t FLAG_FIFO_OVERRUN = 0x01;  // IMU sample loss. Advance the index using elapsed time.
static const uint8_t FLAG_PACKET_DROP = 0x02;   // The pod dropped old samples from the queue due to a transmit backlog.
static const uint8_t FLAG_ACCEL_ZERO_APPLIED = 0x04;
static const uint8_t FLAG_ACCEL_ZERO_FAILED = 0x08;
// When flagged, append three signed bytes after the samples for the AX/AY/AZ offsets in units of two raw LSBs.
// The trailer is shorter than one sample, so older v1 receivers still read only complete samples.
static const uint8_t FLAG_ACCEL_OFFSET = 0x10;
static const uint8_t FLAG_ACCEL_STORE_APPLIED = 0x20;
static const uint8_t FLAG_ACCEL_STORE_FAILED = 0x40;
static const uint8_t FLAG_ACCEL_OFFSET_PERSISTENT = 0x80;
static const uint16_t ACCEL_OFFSET_TRAILER_LEN = 3;

// Sensor configuration determines the app's unit conversion factors.
static const float NOMINAL_ODR_HZ = 833.0f;     // Accelerometer ±16 g (0.488 mg/LSB), gyro ±2000 °/s (70 mdps/LSB)

// ATT MTU 247 → 244-byte payload → 19 samples (about 23 ms)
static const uint16_t ATT_MTU = 247;
static const uint16_t MAX_PAYLOAD = ATT_MTU - 3;
static const uint16_t MAX_SAMPLES_PER_PACKET = (MAX_PAYLOAD - HEADER_LEN) / SAMPLE_LEN;

}  // namespace orp
