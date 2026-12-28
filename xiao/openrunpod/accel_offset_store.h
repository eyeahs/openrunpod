#pragma once
#include <InternalFileSystem.h>

#include "lsm6ds3.h"

namespace orp {

class AccelOffsetStore {
 public:
  bool begin() {
    mounted_ = InternalFS.begin();
    return mounted_;
  }

  bool load(Lsm6ds3::AccelOffset& offset) {
    return mounted_ && read(StoredPath, offset);
  }

  bool save(const Lsm6ds3::AccelOffset& offset) {
    if (!mounted_) return false;
    Lsm6ds3::AccelOffset existing;
    if (read(StoredPath, existing) && equal(existing, offset)) return true;

    if (InternalFS.exists(TempPath) && !InternalFS.remove(TempPath)) return false;
    Adafruit_LittleFS_Namespace::File file(InternalFS);
    if (!file.open(TempPath, Adafruit_LittleFS_Namespace::FILE_O_WRITE)) return false;
    uint8_t bytes[8] = {1};
    memcpy(bytes + 1, offset.effective, 3);
    memcpy(bytes + 4, offset.registers, 3);
    bytes[7] = checksum(bytes);
    const bool wrote = file.write(bytes, sizeof(bytes)) == sizeof(bytes);
    file.close();
    Lsm6ds3::AccelOffset verified;
    return wrote && read(TempPath, verified) && equal(offset, verified) &&
        InternalFS.rename(TempPath, StoredPath);
  }

 private:
  static constexpr const char* StoredPath = "/accel-bias";
  static constexpr const char* TempPath = "/accel-bias.tmp";
  bool mounted_ = false;

  static uint8_t checksum(const uint8_t* bytes) {
    uint8_t check = 0;
    for (uint8_t i = 0; i < 7; ++i) check ^= bytes[i];
    return check;
  }

  static bool equal(const Lsm6ds3::AccelOffset& a, const Lsm6ds3::AccelOffset& b) {
    return memcmp(a.effective, b.effective, 3) == 0 && memcmp(a.registers, b.registers, 3) == 0;
  }

  static bool read(const char* path, Lsm6ds3::AccelOffset& offset) {
    Adafruit_LittleFS_Namespace::File file(InternalFS);
    uint8_t bytes[8];
    if (!file.open(path, Adafruit_LittleFS_Namespace::FILE_O_READ)) return false;
    const bool readAll = file.size() == sizeof(bytes) && file.read(bytes, sizeof(bytes)) == sizeof(bytes);
    file.close();
    if (!readAll || bytes[0] != 1 || bytes[7] != checksum(bytes)) return false;
    Lsm6ds3::AccelOffset decoded;
    memcpy(decoded.effective, bytes + 1, 3);
    memcpy(decoded.registers, bytes + 4, 3);
    for (uint8_t axis = 0; axis < 3; ++axis) {
      if (decoded.effective[axis] == -128 || abs(decoded.effective[axis]) != abs(decoded.registers[axis])) return false;
    }
    offset = decoded;
    return true;
  }
};

}  // namespace orp
