// USB CDC framing for the OpenRunPod v1 payload and control commands.
#pragma once
#include <stdint.h>
#include <string.h>
#include "protocol.h"

namespace orp {

static const uint8_t USB_MAGIC[] = {'O', 'R', 'P', 'U'};
static const uint16_t USB_HEADER_LEN = sizeof(USB_MAGIC) + 3;
static const uint16_t USB_FRAME_OVERHEAD = USB_HEADER_LEN + 2;
static const uint16_t USB_MAX_FRAME = MAX_PAYLOAD + USB_FRAME_OVERHEAD;

enum UsbType : uint8_t {
  USB_START = 1, USB_STOP = 2, USB_ACCEL_ZERO = 3, USB_STORE_OFFSET = 4,
  USB_STREAM = 0x81, USB_BUSY = 0x82, USB_IMU_MISSING = 0x83,
};

inline uint16_t usbCrc(const uint8_t* data, uint16_t length) {
  uint16_t crc = 0xffff;
  while (length--) {
    crc ^= uint16_t(*data++) << 8;
    for (uint8_t bit = 0; bit < 8; ++bit) crc = uint16_t((crc << 1) ^ ((crc & 0x8000) ? 0x1021 : 0));
  }
  return crc;
}

inline uint16_t buildUsbFrame(uint8_t* frame, uint8_t type, const uint8_t* payload, uint16_t length) {
  memcpy(frame, USB_MAGIC, sizeof(USB_MAGIC));
  frame[4] = type;
  frame[5] = uint8_t(length);
  frame[6] = uint8_t(length >> 8);
  if (length) memcpy(frame + USB_HEADER_LEN, payload, length);
  const uint16_t crcAt = USB_HEADER_LEN + length;
  const uint16_t crc = usbCrc(frame + sizeof(USB_MAGIC), crcAt - sizeof(USB_MAGIC));
  frame[crcAt] = uint8_t(crc);
  frame[crcAt + 1] = uint8_t(crc >> 8);
  return crcAt + 2;
}

struct UsbCommand {
  uint8_t type;
  int8_t steps[3];
};

class UsbCommandReader {
 public:
  void reset() { size_ = 0; }

  bool push(uint8_t byte, UsbCommand& command) {
    bytes_[size_++] = byte;
    while (size_ > 0) {
      const uint16_t prefix = size_ < sizeof(USB_MAGIC) ? size_ : sizeof(USB_MAGIC);
      if (memcmp(bytes_, USB_MAGIC, prefix) == 0) {
        if (size_ < USB_HEADER_LEN) return false;
        const uint8_t type = bytes_[4];
        const uint16_t length = uint16_t(bytes_[5]) | uint16_t(bytes_[6] << 8);
        if (type >= USB_START && type <= USB_STORE_OFFSET && length == (type == USB_STORE_OFFSET ? 3 : 0)) {
          const uint16_t total = USB_FRAME_OVERHEAD + length;
          if (size_ < total) return false;
          const uint16_t crc = usbCrc(bytes_ + sizeof(USB_MAGIC), total - sizeof(USB_MAGIC) - 2);
          if (bytes_[total - 2] == uint8_t(crc) && bytes_[total - 1] == uint8_t(crc >> 8)) {
            command.type = type;
            if (length) memcpy(command.steps, bytes_ + USB_HEADER_LEN, length);
            discard(total);
            return true;
          }
        }
      }
      discard(1);
    }
    return false;
  }

 private:
  void discard(uint16_t count) {
    size_ -= count;
    memmove(bytes_, bytes_ + count, size_);
  }

  uint8_t bytes_[USB_FRAME_OVERHEAD + 3];
  uint16_t size_ = 0;
};

}  // namespace orp
