// Test firmware logic on a host computer without hardware.
//   ./build.sh test
//
// The simulated IMU fills its FIFO with samples carrying their true sequence numbers.
// Compare pod indices with those numbers, allowing a few samples of error after interruptions.
// The receiver parses packets the same way as StreamPacket.parse in the app.
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <deque>
#include <fstream>
#include <string>
#include <vector>

#include "../openrunpod/imu_pump.h"
#include "../openrunpod/packetizer.h"
#include "../openrunpod/protocol.h"
#include "../openrunpod/usb_protocol.h"

using namespace orp;

static int g_failures = 0;
#define CHECK(cond, ...)                                              \
  do {                                                                \
    if (!(cond)) {                                                    \
      g_failures++;                                                   \
      std::printf("  FAIL %s:%d  %s  ", __FILE__, __LINE__, #cond);   \
      std::printf(__VA_ARGS__);                                       \
      std::printf("\n");                                              \
    }                                                                 \
  } while (0)

// ---------------------------------------------------------------- Simulated clock and IMU

static double g_nowUs = 0;          // Ground-truth time
static double g_clockStartUs = 0;   // Initial micros() value for 32-bit wrap tests
static const double TICK_US = 1e6 / 1024;  // This core quantizes micros() to FreeRTOS ticks of 1/1024 s.

static uint32_t fakeMicros() {
  double t = std::floor((g_clockStartUs + g_nowUs) / TICK_US) * TICK_US;
  return (uint32_t)(uint64_t)t;  // Wrap at 2^32.
}

struct FakeImu {
  struct FifoStatus {
    uint16_t words;
    uint16_t pattern;
    bool overrun;
  };
  static const uint16_t MAX_SETS_PER_READ = 5;
  static const size_t FIFO_WORDS = 2046;  // The physical 4096-byte FIFO holds 341 samples.

  double odrHz = 819.3;       // Simulated ODR differing from the nominal 833 Hz
  bool running = false;
  bool burst = true;
  bool rolloverWorks = true;  // Set to false to emulate a sensor without FIFO address wrap during burst reads.
  int failReads = 0;          // Fail the next n calls to readSets.
  std::deque<uint16_t> fifo;
  bool overrunFlag = false;
  uint64_t nextN = 0;         // True number of the next sample = floor(t × ODR)
  uint16_t patternPos = 0;

  void advance(double us) {
    g_nowUs += us;
    if (!running) return;
    while ((double)nextN / odrHz * 1e6 <= g_nowUs) {
      if (fifo.size() + 6 > FIFO_WORDS) {  // Continuous mode overwrites the oldest samples and sets the overrun flag.
        for (int i = 0; i < 6; i++) fifo.pop_front();
        overrunFlag = true;
      }
      fifo.push_back((uint16_t)(nextN & 0xFFFF));
      fifo.push_back((uint16_t)((nextN >> 16) & 0xFFFF));
      fifo.push_back(0x1111);
      fifo.push_back(0x2222);
      fifo.push_back(0x3333);
      fifo.push_back(0x4444);
      nextN++;
    }
  }
  void start() {
    running = true;
    fifo.clear();
    overrunFlag = false;
    patternPos = 0;
    nextN = (uint64_t)std::ceil(g_nowUs * odrHz / 1e6);
  }
  void stop() { running = false; fifo.clear(); }

  uint16_t pop() {
    uint16_t w = fifo.empty() ? 0 : fifo.front();
    if (!fifo.empty()) fifo.pop_front();
    patternPos = (uint16_t)((patternPos + 1) % 6);
    return w;
  }
  bool readStatus(FifoStatus& st) {
    advance(150);
    st.words = (uint16_t)fifo.size();
    st.pattern = patternPos;
    st.overrun = overrunFlag;
    return true;
  }
  bool readSets(int16_t* dst, uint16_t nSets) {
    if (failReads > 0) {
      failReads--;
      advance(200);
      pop(); pop(); pop();  // Simulate an interrupted read that consumed only three words.
      return false;
    }
    const uint16_t nWords = (uint16_t)(nSets * 6);
    if (burst) {
      advance(100 + nWords * 2 * 25.0);
      if (rolloverWorks) {
        for (uint16_t i = 0; i < nWords; i++) dst[i] = (int16_t)pop();
      } else {
        dst[0] = (int16_t)pop();  // Only the first word comes from the FIFO. The rest come from unrelated registers.
        for (uint16_t i = 1; i < nWords; i++) dst[i] = (int16_t)0x5A5A;
      }
    } else {
      for (uint16_t i = 0; i < nWords; i++) {
        advance(150);
        dst[i] = (int16_t)pop();
      }
    }
    return true;
  }
  bool discardWords(uint16_t n) {
    for (uint16_t i = 0; i < n; i++) { advance(150); pop(); }
    return true;
  }
  bool resetFifo() {
    advance(300);
    fifo.clear();
    overrunFlag = false;
    patternPos = 0;
    return true;
  }
  bool burstMode() const { return burst; }
  void useWordMode() { burst = false; }
};

// ---------------------------------------------------------------- Receiver (app side)

struct Receiver {
  struct Pkt {
    uint8_t flags;
    uint16_t seq;
    uint32_t first, syncT, syncIdx;
    uint16_t n;
    int64_t offset;  // Pod index minus true sequence number for the first sample of the packet
  };
  std::vector<Pkt> pkts;
  bool payloadOk = true;
  bool contiguousInPacket = true;

  static uint16_t u16(const uint8_t* p) { return (uint16_t)(p[0] | (p[1] << 8)); }
  static uint32_t u32(const uint8_t* p) { return (uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24); }

  void receive(const uint8_t* b, uint16_t len) {
    Pkt p;
    CHECK(len >= HEADER_LEN && (len - HEADER_LEN) % SAMPLE_LEN == 0, "len %u", len);
    CHECK(b[0] == PROTOCOL_VERSION, "version %u", b[0]);
    p.flags = b[1];
    p.seq = u16(b + 2);
    p.first = u32(b + 4);
    p.syncT = u32(b + 8);
    p.syncIdx = u32(b + 12);
    p.n = (uint16_t)((len - HEADER_LEN) / SAMPLE_LEN);
    p.offset = 0;
    for (uint16_t i = 0; i < p.n; i++) {
      const uint8_t* s = b + HEADER_LEN + i * SAMPLE_LEN;
      uint64_t trueN = (uint64_t)u16(s) | ((uint64_t)u16(s + 2) << 16);
      if (u16(s + 4) != 0x1111 || u16(s + 6) != 0x2222 || u16(s + 8) != 0x3333 || u16(s + 10) != 0x4444) payloadOk = false;
      int64_t off = (int64_t)(uint32_t)(p.first + i) - (int64_t)trueN;
      if (i == 0) p.offset = off;
      else if (off != p.offset) contiguousInPacket = false;
    }
    pkts.push_back(p);
  }
};

struct Rig {
  FakeImu imu;
  SampleQueue queue;
  SyncTracker sync;
  ImuPump<FakeImu> pump;
  Receiver rx;
  uint16_t seq = 0;
  bool sending = true;
  bool polling = true;

  explicit Rig(double clockStartUs = 0) : pump(imu, queue, sync, fakeMicros) {
    g_nowUs = 0;
    g_clockStartUs = clockStartUs;
  }
  void startImu() {
    imu.start();
    imu.advance(200000);  // Driver settling delay
    imu.fifo.clear();
    imu.patternPos = 0;
    pump.onImuStarted();
  }
  void stopImu() {
    imu.stop();
    pump.onImuStopped();
  }
  void send() {
    uint8_t pkt[MAX_PAYLOAD];
    for (int i = 0; i < 8 && queue.count() >= MAX_SAMPLES_PER_PACKET; i++) {
      uint16_t len = queue.buildPacket(pkt, MAX_SAMPLES_PER_PACKET, seq, sync.syncTimeUs(), sync.syncIndex());
      rx.receive(pkt, len);
      queue.sent(SampleQueue::samplesInPacket(len));
      seq++;
    }
  }
  void run(double seconds) {
    const double end = g_nowUs + seconds * 1e6;
    while (g_nowUs < end) {
      if (imu.running && polling) pump.poll();
      else pump.idle();
      if (sending) send();
      imu.advance(imu.running ? 4000 : 50000);
    }
  }
  /** Fit ODR to (syncIdx, syncT) pairs as the app does, starting at packet from. */
  double estimateOdr(size_t from = 0) const {
    double sx = 0, sy = 0, sxx = 0, sxy = 0, n = 0;
    uint64_t tOff = 0;
    uint32_t last = 0;
    bool have = false;
    double x0 = 0, y0 = 0;
    for (size_t i = from; i < rx.pkts.size(); i++) {
      const Receiver::Pkt& p = rx.pkts[i];
      if (have && p.syncT < last) tOff += (1ULL << 32);
      last = p.syncT;
      double x = (double)p.syncIdx, y = (double)(p.syncT + tOff) / 1e6;
      if (!have) { x0 = x; y0 = y; have = true; }
      x -= x0; y -= y0;
      n++; sx += x; sy += y; sxx += x * x; sxy += x * y;
    }
    return 1.0 / ((n * sxy - sx * sy) / (n * sxx - sx * sx));
  }
};

// ---------------------------------------------------------------- Tests

static void testConstantsAndUuids() {
  std::printf("constants & UUIDs\n");
  CHECK(MAX_SAMPLES_PER_PACKET == 19, "%u", MAX_SAMPLES_PER_PACKET);
  CHECK(SampleQueue::samplesForMtu(247) == 19, "mtu 247");
  CHECK(SampleQueue::samplesForMtu(23) == 0, "MTU 23 cannot fit a complete header and sample");
  CHECK(SampleQueue::samplesForMtu(185) == 13, "mtu 185");
  CHECK(SampleQueue::samplesForMtu(517) == 19, "MTU 517 must cap the packet at 19 samples");
  // Verify that the byte array reverses the UUID's textual order.
  auto check = [](const char* str, const uint8_t* le) {
    std::string hex;
    for (const char* c = str; *c; c++) if (*c != '-') hex += *c;
    CHECK(hex.size() == 32, "uuid length");
    for (int i = 0; i < 16; i++) {
      uint8_t b = (uint8_t)std::strtoul(hex.substr((size_t)i * 2, 2).c_str(), nullptr, 16);
      CHECK(le[15 - i] == b, "uuid byte %d", i);
    }
  };
  check(ORP_SERVICE_UUID_STR, SERVICE_UUID_LE);
  check(ORP_STREAM_UUID_STR, STREAM_UUID_LE);
}

static std::string toHex(const uint8_t* b, size_t n) {
  static const char* d = "0123456789abcdef";
  std::string s;
  for (size_t i = 0; i < n; i++) { s += d[b[i] >> 4]; s += d[b[i] & 15]; }
  return s;
}

/** The app's ProtocolGoldenTest parses the same file to verify wire compatibility. */
static void testGoldenPacket(const char* goldenPath, const char* usbGoldenPath) {
  std::printf("golden packet\n");
  static SampleQueue q;
  q = SampleQueue();
  // Keep these values in sync with ProtocolGoldenTest.kt.
  q.discontinuity(0x789ABCDEu, FLAG_FIFO_OVERRUN);
  const int16_t a[6] = {-1, 2, -32768, 32767, 1000, -1000};
  const int16_t b[6] = {100, -200, 300, -400, 500, -600};
  q.push(a);
  q.push(b);
  uint8_t pkt[MAX_PAYLOAD];
  uint16_t len = q.buildPacket(pkt, MAX_SAMPLES_PER_PACKET, 0xFFFE, 0xFEDCBA98u, 0x789ABCE4u);
  CHECK(len == 16 + 24, "len %u", len);
  // Check generated fields directly before comparing against the golden file.
  // This program also updates the fixture, so comparison alone could miss an incorrect field.
  CHECK(pkt[0] == 1 && pkt[1] == FLAG_FIFO_OVERRUN, "version/flags %u %u", pkt[0], pkt[1]);
  CHECK(Receiver::u16(pkt + 2) == 0xFFFE, "seq");
  CHECK(Receiver::u32(pkt + 4) == 0x789ABCDEu, "firstSampleIndex %08x", Receiver::u32(pkt + 4));
  CHECK(Receiver::u32(pkt + 8) == 0xFEDCBA98u, "syncTimeUs");
  CHECK(Receiver::u32(pkt + 12) == 0x789ABCE4u, "syncSampleIndex");
  for (int k = 0; k < 6; k++) {
    CHECK((int16_t)Receiver::u16(pkt + 16 + 2 * k) == a[k], "sample 0 word %d", k);
    CHECK((int16_t)Receiver::u16(pkt + 28 + 2 * k) == b[k], "sample 1 word %d", k);
  }
  std::string hex = toHex(pkt, len);
  if (std::getenv("UPDATE_GOLDEN")) {
    std::ofstream(goldenPath) << hex << "\n";
    std::printf("  golden updated: %s\n", goldenPath);
  }
  std::ifstream f(goldenPath);
  std::string expect;
  std::getline(f, expect);
  CHECK(hex == expect, "packet %s != golden %s", hex.c_str(), expect.c_str());
  uint8_t frame[USB_MAX_FRAME];
  const uint16_t frameLength = buildUsbFrame(frame, USB_STREAM, pkt, len);
  const std::string usbHex = toHex(frame, frameLength);
  if (std::getenv("UPDATE_GOLDEN")) {
    std::ofstream(usbGoldenPath) << usbHex << "\n";
    std::printf("  golden updated: %s\n", usbGoldenPath);
  }
  std::ifstream usbGolden(usbGoldenPath);
  std::getline(usbGolden, expect);
  CHECK(usbHex == expect, "USB stream frame: %s", usbHex.c_str());
}

static void testUsbCommands() {
  std::printf("USB command framing\n");
  const uint8_t start[] = {0x4f, 0x52, 0x50, 0x55, 1, 0, 0, 0xac, 0xfb};
  const uint8_t store[] = {0x4f, 0x52, 0x50, 0x55, 4, 3, 0, 0x81, 0, 0x7f, 0x71, 0x65};
  UsbCommandReader parser;
  UsbCommand command = {};
  // Missing CRC bytes in a previous command and an overlapping prefix must not consume the next start.
  for (size_t i = 0; i < sizeof(start) - 2; ++i) CHECK(!parser.push(start[i], command), "truncated start");
  for (size_t i = 0; i < sizeof(start); ++i) {
    CHECK(parser.push(start[i], command) == (i + 1 == sizeof(start)), "start byte %zu", i);
  }
  CHECK(command.type == USB_START, "start type %d", command.type);
  for (size_t i = 0; i < sizeof(store); ++i) {
    CHECK(parser.push(store[i], command) == (i + 1 == sizeof(store)), "store byte %zu", i);
  }
  CHECK(command.type == USB_STORE_OFFSET && command.steps[0] == -127 &&
        command.steps[1] == 0 && command.steps[2] == 127, "signed offset steps");
}

static void testQueueOverflow() {
  std::printf("queue overflow\n");
  static SampleQueue q;
  q = SampleQueue();
  for (uint32_t i = 0; i < SampleQueue::CAPACITY + 10u; i++) {
    int16_t s[6] = {(int16_t)(i & 0x7FFF), 0, 0, 0, 0, 0};
    q.push(s);
  }
  CHECK(q.count() == SampleQueue::CAPACITY - SampleQueue::DROP_CHUNK + 10, "count %u", q.count());
  CHECK(q.firstIndex() == SampleQueue::DROP_CHUNK, "first %u", (unsigned)q.firstIndex());
  CHECK(q.pendingFlags() == FLAG_PACKET_DROP, "flags %u", q.pendingFlags());
  uint8_t pkt[MAX_PAYLOAD];
  uint16_t len = q.buildPacket(pkt, 19, 0, 0, 0);
  CHECK(Receiver::u32(pkt + 4) == SampleQueue::DROP_CHUNK, "packet first index");
  CHECK(Receiver::u16(pkt + 16) == SampleQueue::DROP_CHUNK, "First sample value must match its index");
  q.sent(SampleQueue::samplesInPacket(len));
  CHECK(q.pendingFlags() == 0, "Clear flags after transmission");
  // Indices must never move backward.
  uint32_t before = q.nextIndex();
  q.discontinuity(before - 100, FLAG_FIFO_OVERRUN);
  CHECK(q.nextIndex() == before && q.count() == 0, "discontinuity backwards");
  q.discontinuity(before + 500, 0);
  CHECK(q.nextIndex() == before + 500, "discontinuity forwards");
  // Check forward progress across a 32-bit index wrap.
  static SampleQueue w;
  w = SampleQueue();
  // Ignore jumps of 2^31 or more because they are indistinguishable from backward motion.
  w.discontinuity(0x7FFFFFF0u, 0);
  w.discontinuity(0xC0000000u, 0);
  w.discontinuity(0xFFFFFFF0u, 0);
  w.discontinuity(0x00000010u, 0);
  CHECK(w.nextIndex() == 0x10u, "wrap forward %08x", (unsigned)w.nextIndex());
}

static void testAccelOffsetPacket() {
  std::printf("IMU hardware offset packet\n");
  static SampleQueue q;
  q.discontinuity(100, FLAG_ACCEL_ZERO_APPLIED);
  const int16_t sample[SAMPLE_WORDS] = {1, 2, 3, 0, 0, 2048};
  const int8_t offset[3] = {5, -90, -18};
  const uint16_t perPacket = SampleQueue::samplesForMtu(ATT_MTU, true);
  CHECK(perPacket == 18, "offset packet capacity %u", perPacket);
  for (uint16_t i = 0; i < perPacket; ++i) q.push(sample);
  uint8_t pkt[MAX_PAYLOAD];
  const uint16_t len = q.buildPacket(pkt, perPacket, 0, 0, 0, offset);
  CHECK(len == HEADER_LEN + perPacket * SAMPLE_LEN + ACCEL_OFFSET_TRAILER_LEN, "offset packet length %u", len);
  CHECK(pkt[1] == (FLAG_ACCEL_OFFSET | FLAG_ACCEL_ZERO_APPLIED), "offset flags %u", pkt[1]);
  CHECK(memcmp(pkt + len - ACCEL_OFFSET_TRAILER_LEN, offset, sizeof(offset)) == 0, "offset trailer");
  CHECK(SampleQueue::samplesInPacket(len) == perPacket, "sample count with offset trailer");
}

static void checkStream(const Rig& r, const char* what) {
  CHECK(r.rx.payloadOk, "%s: sample payload misaligned at a word boundary", what);
  CHECK(r.rx.contiguousInPacket, "%s: noncontiguous indices within packet", what);
  for (size_t i = 1; i < r.rx.pkts.size(); i++)
    CHECK((uint16_t)(r.rx.pkts[i].seq - r.rx.pkts[i - 1].seq) == 1, "%s: seq", what);
}

static void testNormalStream(double clockStartUs, const char* name) {
  std::printf("normal stream (%s)\n", name);
  Rig r(clockStartUs);
  r.startImu();
  r.run(60);
  checkStream(r, name);
  CHECK(r.rx.pkts.size() > 1200, "packets %zu", r.rx.pkts.size());
  const int64_t off = r.rx.pkts.front().offset;
  for (const auto& p : r.rx.pkts) {
    CHECK(p.flags == 0, "flags %u", p.flags);
    CHECK(p.offset == off, "Sample index differs from true sequence number: %lld vs %lld", (long long)p.offset, (long long)off);
  }
  // Sync timing error ranges from −1 ms (tick rounding) to one sample period plus read time.
  uint64_t tOff = 0;
  uint32_t last = 0;
  double minD = 1e9, maxD = -1e9;
  for (const auto& p : r.rx.pkts) {
    if (p.syncT < last) tOff += (1ULL << 32);
    last = p.syncT;
    double trueUs = (double)((int64_t)p.syncIdx - off) / r.imu.odrHz * 1e6;
    double d = (double)(p.syncT + tOff) - clockStartUs - trueUs;
    minD = d < minD ? d : minD;
    maxD = d > maxD ? d : maxD;
  }
  CHECK(minD > -1100 && maxD < 1e6 / r.imu.odrHz + 400, "Sync timing error range [%.0f, %.0f] us", minD, maxD);
  double est = r.estimateOdr();
  std::printf("  packets %zu, sync error [%.0f, %.0f] us, app ODR %.4f (actual %.4f), pod ODR %.3f, peak FIFO %u\n",
              r.rx.pkts.size(), minD, maxD, est, r.imu.odrHz, r.sync.odrHz(), r.pump.stats.maxFifoSets);
  CHECK(std::fabs(est - r.imu.odrHz) / r.imu.odrHz < 5e-5, "ODR est %.4f", est);
  CHECK(std::fabs(r.sync.odrHz() - r.imu.odrHz) < 0.2, "pod ODR %.3f", r.sync.odrHz());
  CHECK(r.pump.stats.overruns == 0 && r.pump.stats.realigns == 0 && r.pump.stats.ioErrors == 0, "stats");
}

static void testBleStall() {
  std::printf("BLE stall for 4 s (queue overflow)\n");
  Rig r;
  r.startImu();
  r.run(10);
  const size_t before = r.rx.pkts.size();
  const int64_t off = r.rx.pkts.front().offset;
  r.sending = false;
  r.run(4);  // Block transmission while continuing to poll the IMU.
  r.sending = true;
  r.run(10);
  checkStream(r, "ble stall");
  CHECK(r.pump.stats.overruns == 0, "Unexpected IMU FIFO overflow");
  CHECK(r.queue.droppedSamples() > 0, "dropped %u", (unsigned)r.queue.droppedSamples());
  int flagged = 0;
  for (size_t i = before; i < r.rx.pkts.size(); i++) {
    const auto& p = r.rx.pkts[i];
    if (p.flags & FLAG_PACKET_DROP) flagged++;
    CHECK(p.offset == off, "Indices must still match true sample numbers after a queue drop");
  }
  CHECK(flagged == 1, "Expected one PACKET_DROP flag, got %d", flagged);
  // The gap in indices equals the number of dropped samples.
  uint32_t gap = 0;
  for (size_t i = 1; i < r.rx.pkts.size(); i++) gap += r.rx.pkts[i].first - (r.rx.pkts[i - 1].first + r.rx.pkts[i - 1].n);
  CHECK(gap == r.queue.droppedSamples(), "gap %u dropped %u", gap, (unsigned)r.queue.droppedSamples());
  std::printf("  dropped %u samples, flagged packets %d\n", (unsigned)r.queue.droppedSamples(), flagged);
}

static void testFifoOverrun() {
  std::printf("Polling paused for 1.5 s (IMU FIFO overrun)\n");
  Rig r;
  r.startImu();
  r.run(20);
  const int64_t off = r.rx.pkts.front().offset;
  const size_t before = r.rx.pkts.size();
  r.polling = false;
  r.run(1.5);
  r.polling = true;
  r.run(20);
  checkStream(r, "overrun");
  CHECK(r.pump.stats.overruns == 1, "overruns %u", (unsigned)r.pump.stats.overruns);
  int flagged = 0;
  int64_t worst = 0;
  for (size_t i = before; i < r.rx.pkts.size(); i++) {
    const auto& p = r.rx.pkts[i];
    if (p.flags & FLAG_FIFO_OVERRUN) flagged++;
    int64_t d = p.offset - off;
    if (std::llabs(d) > std::llabs(worst)) worst = d;
  }
  CHECK(flagged == 1, "Expected one FIFO_OVERRUN flag, got %d", flagged);
  CHECK(std::llabs(worst) <= 3, "Index error after overrun: %lld samples", (long long)worst);
  double est = r.estimateOdr();
  CHECK(std::fabs(est - r.imu.odrHz) / r.imu.odrHz < 1e-4, "ODR estimate including the overrun: %.4f", est);
  std::printf("  index error %lld samples, full-session ODR %.4f (actual %.4f)\n", (long long)worst, est, r.imu.odrHz);
}

static void testStopStart(double idleSec, double clockStartUs, const char* name) {
  std::printf("IMU power cycle (%s)\n", name);
  Rig r(clockStartUs);
  r.startImu();
  r.run(30);
  const int64_t off = r.rx.pkts.front().offset;
  const size_t before = r.rx.pkts.size();
  r.stopImu();
  r.run(idleSec);
  r.startImu();
  r.run(30);
  checkStream(r, name);
  int64_t worst = 0;
  for (size_t i = before; i < r.rx.pkts.size(); i++) {
    CHECK(r.rx.pkts[i].flags == 0, "An intentional power cycle must leave loss flags clear");
    int64_t d = r.rx.pkts[i].offset - off;
    if (std::llabs(d) > std::llabs(worst)) worst = d;
  }
  // The pod uses its ODR estimate to count samples during downtime, so error scales with duration.
  const double tol = 3 + idleSec * r.imu.odrHz * 2e-4;
  CHECK((double)std::llabs(worst) <= tol, "Index error %lld samples (tolerance %.0f)", (long long)worst, tol);
  CHECK(r.rx.pkts[before].first > r.rx.pkts[before - 1].first, "Sample index moved backward");
  std::printf("  off for %.0f s (%.0f samples), index error %lld samples (pod ODR %.5f, last index %u, first resumed index %u)\n",
              idleSec, idleSec * r.imu.odrHz, (long long)worst, r.sync.odrHz(), r.rx.pkts[before - 1].first, r.rx.pkts[before].first);
}

static void testNoRolloverSensor() {
  std::printf("Burst reads unsupported, switching to word reads\n");
  Rig r;
  r.imu.rolloverWorks = false;
  r.startImu();
  r.run(5);
  CHECK(!r.imu.burstMode(), "Expected fallback to word reads");
  // Check only packets received after the switch.
  r.rx = Receiver();
  r.run(20);
  checkStream(r, "word mode");
  CHECK(r.rx.pkts.size() > 300, "packets %zu", r.rx.pkts.size());
  const int64_t off = r.rx.pkts.front().offset;
  for (const auto& p : r.rx.pkts) CHECK(p.offset == off && p.flags == 0, "word mode stream");
  std::printf("  realignments %u, valid packets after switch %zu\n", (unsigned)r.pump.stats.realigns, r.rx.pkts.size());
}

static void testReadFailure() {
  std::printf("Recovery from an I2C read failure\n");
  Rig r;
  r.startImu();
  r.run(10);
  const int64_t off = r.rx.pkts.front().offset;
  r.imu.failReads = 1;
  r.run(10);
  checkStream(r, "read failure");
  CHECK(r.pump.stats.ioErrors == 1, "ioErrors %u", (unsigned)r.pump.stats.ioErrors);
  CHECK(r.imu.burstMode(), "A single failure must preserve the read mode");
  int flagged = 0;
  for (const auto& p : r.rx.pkts) {
    if (p.flags & FLAG_FIFO_OVERRUN) flagged++;
    CHECK(std::llabs(p.offset - off) <= 3, "Index error after recovery: %lld", (long long)(p.offset - off));
  }
  CHECK(flagged == 1, "flagged %d", flagged);
}

int main(int argc, char** argv) {
  const char* golden = argc > 1 ? argv[1] : "golden_packet.txt";
  testConstantsAndUuids();
  testGoldenPacket(golden, argc > 2 ? argv[2] : "golden_usb_stream.txt");
  testUsbCommands();
  testQueueOverflow();
  testAccelOffsetPacket();
  testNormalStream(0, "clock 0");
  testNormalStream(4294967296.0 - 20e6, "micros wraps at 2^32 after 20 seconds");
  testBleStall();
  testFifoOverrun();
  testStopStart(30, 0, "30 seconds");
  testStopStart(2.5 * 3600, 4294967296.0 - 600e6, "2.5 hours with two micros wraps");
  testNoRolloverSensor();
  testReadFailure();
  if (g_failures) {
    std::printf("\n%d FAILED\n", g_failures);
    return 1;
  }
  std::printf("\nALL PASSED\n");
  return 0;
}
