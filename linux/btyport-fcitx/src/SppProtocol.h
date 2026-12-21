#ifndef SRC_SPPPROTOCOL_H_
#define SRC_SPPPROTOCOL_H_

#include <chrono>
#include <cstddef>
#include <cstdint>
#include <string>
#include <utility>
#include <vector>

namespace BTyPort {
namespace SppWire {
// SPP frame：[Magic 0xAA][Type 1B][Length 2B big-endian][Payload N][Checksum 1B(payload XOR)]。
// 與 Android／Helper／IBus 共用的 wire fixture 契約一致。
constexpr uint8_t kMagic = 0xAA;
constexpr size_t kMaxPayload = 16 * 1024;
// 收訊緩衝硬上限：遠超單一 frame 還沒對齊出 frame，視為異常，斷線自保。
constexpr size_t kMaxBuffer = kMaxPayload * 4;

constexpr uint8_t kTypeText = 0x01;
constexpr uint8_t kTypePing = 0x05;
constexpr uint8_t kTypePong = 0x06;
constexpr uint8_t kTypeHello = 0x07;
constexpr uint8_t kTypeWelcome = 0x08;
constexpr uint8_t kTypeTextBegin = 0x09;
constexpr uint8_t kTypeTextChunk = 0x0A;
constexpr uint8_t kTypeTextCommit = 0x0B;
constexpr uint8_t kTypeTextResult = 0x0C;
constexpr uint8_t kTypeKeyAction = 0x0F;
constexpr uint8_t kTypeKeyActionResult = 0x10;
constexpr uint8_t kKeyActionBackspace = 1;
constexpr uint8_t kKeyActionEnter = 2;
constexpr uint16_t kMaxKeyActionCount = 1024;
constexpr uint16_t kDefaultCapabilities = 0x0021;
constexpr uint16_t kCapEditKeys = 0x0800;
constexpr size_t kMaxHelloNameBytes = 64;
constexpr size_t kMaxStagedText = 256 * 1024;

inline uint16_t read16(const uint8_t* p) {
  return static_cast<uint16_t>((uint16_t(p[0]) << 8) | uint16_t(p[1]));
}

inline uint32_t read32(const uint8_t* p) {
  return (uint32_t(p[0]) << 24) | (uint32_t(p[1]) << 16) |
         (uint32_t(p[2]) << 8) | uint32_t(p[3]);
}

inline uint64_t read64(const uint8_t* p) {
  return (uint64_t(read32(p)) << 32) | read32(p + 4);
}

inline uint64_t hashText(const std::string& text) {
  uint64_t value = 14695981039346656037ULL;
  for (unsigned char byte : text) value = (value ^ byte) * 1099511628211ULL;
  return value;
}

inline bool validUtf8(const std::string& text) {
  const auto* p = reinterpret_cast<const uint8_t*>(text.data());
  for (size_t i = 0; i < text.size();) {
    uint8_t a = p[i];
    if (a < 0x80) { ++i; continue; }
    size_t count = a >= 0xF0 && a <= 0xF4 ? 4 :
                   a >= 0xE0 && a <= 0xEF ? 3 :
                   a >= 0xC2 && a <= 0xDF ? 2 : 0;
    if (!count || i + count > text.size()) return false;
    for (size_t j = 1; j < count; ++j)
      if ((p[i + j] & 0xC0) != 0x80) return false;
    if ((a == 0xE0 && p[i + 1] < 0xA0) ||
        (a == 0xED && p[i + 1] >= 0xA0) ||
        (a == 0xF0 && p[i + 1] < 0x90) ||
        (a == 0xF4 && p[i + 1] > 0x8F)) return false;
    i += count;
  }
  return true;
}

inline uint8_t xorChecksum(const uint8_t* p, size_t n) {
  uint8_t c = 0;
  for (size_t i = 0; i < n; ++i) {
    c ^= p[i];
  }
  return c;
}

inline std::vector<uint8_t> buildFrame(uint8_t type, const uint8_t* payload, size_t len) {
  std::vector<uint8_t> out;
  out.reserve(5 + len);
  out.push_back(kMagic);
  out.push_back(type);
  out.push_back(static_cast<uint8_t>((len >> 8) & 0xFF));
  out.push_back(static_cast<uint8_t>(len & 0xFF));
  if (len > 0) {
    out.insert(out.end(), payload, payload + len);
  }
  out.push_back(xorChecksum(payload, len));

  return out;
}

inline bool validHello(const std::string& payload) {
  if (payload.size() < 3) return false;
  const auto* p = reinterpret_cast<const uint8_t*>(payload.data());
  const uint8_t major = p[0];
  const uint8_t minor = p[1];
  const size_t nameLen = p[2];
  if (major != 1 || minor != 0) return false;
  if (nameLen > kMaxHelloNameBytes || payload.size() != 3 + nameLen) return false;
  return nameLen == 0 || validUtf8(payload.substr(3));
}

inline bool isDisallowedCodepoint(uint32_t cp) {
  if (cp == '\n' || cp == '\t') return false;
  if (cp < 0x20) return true;
  if (cp < 0x7F) return false;
  if (cp <= 0x9F || cp == 0x00AD) return true;
  if (cp == 0x2028 || cp == 0x2029) return true;
  if ((cp >= 0x0600 && cp <= 0x0605) || cp == 0x061C || cp == 0x06DD ||
      cp == 0x070F || cp == 0x0890 || cp == 0x0891 || cp == 0x08E2 ||
      cp == 0x180E || cp == 0x200B || cp == 0x200E || cp == 0x200F ||
      (cp >= 0x202A && cp <= 0x202E) || (cp >= 0x2060 && cp <= 0x2064) ||
      (cp >= 0x2066 && cp <= 0x206F) || cp == 0xFEFF ||
      (cp >= 0xFFF9 && cp <= 0xFFFB) || cp == 0x110BD || cp == 0x110CD ||
      (cp >= 0x13430 && cp <= 0x1343F) || (cp >= 0x1BCA0 && cp <= 0x1BCA3) ||
      (cp >= 0x1D173 && cp <= 0x1D17A) || cp == 0xE0001) {
    return true;
  }
  return false;
}

// 過濾控制字元（Cc，保留 \n \t）、行/段分隔符（Zl/Zp）與高風險不可見格式字元（Cf，
// 保留 ZWNJ U+200C、ZWJ U+200D 與 emoji tag U+E0020..U+E007F）。
inline std::string sanitize(const std::string& in) {
  std::string out;
  out.reserve(in.size());
  const auto* p = reinterpret_cast<const uint8_t*>(in.data());
  for (size_t i = 0; i < in.size();) {
    uint8_t a = p[i];
    size_t count = a < 0x80 ? 1 :
                   (a >= 0xC2 && a <= 0xDF) ? 2 :
                   (a >= 0xE0 && a <= 0xEF) ? 3 :
                   (a >= 0xF0 && a <= 0xF4) ? 4 : 0;
    if (!count || i + count > in.size()) {
      ++i;
      continue;
    }
    uint32_t cp = count == 1 ? a : (a & (0x7F >> count));
    bool ok = true;
    for (size_t j = 1; j < count; ++j) {
      if ((p[i + j] & 0xC0) != 0x80) {
        ok = false;
        break;
      }
      cp = (cp << 6) | (p[i + j] & 0x3F);
    }
    if (!ok) {
      ++i;
      continue;
    }
    if (!isDisallowedCodepoint(cp)) {
      out.append(in.data() + i, count);
    }
    i += count;
  }
  return out;
}

struct Frame {
  uint8_t type;
  std::string payload;
};

// Validate a buffered batch before dispatch. Corruption cannot be skipped and
// followed by PONG: v1 would mistake that PONG for successful text injection.
inline bool takeFrames(std::vector<uint8_t>& buf, std::vector<Frame>& frames) {
  size_t pos = 0;
  while (true) {
    while (pos < buf.size() && buf[pos] != kMagic) ++pos;
    if (buf.size() - pos < 4) break;
    size_t length = (static_cast<size_t>(buf[pos + 2]) << 8) | buf[pos + 3];
    if (length > kMaxPayload) return false;
    size_t total = 5 + length;
    if (buf.size() - pos < total) break;
    if (xorChecksum(buf.data() + pos + 4, length) != buf[pos + 4 + length]) return false;
    frames.push_back({buf[pos + 1], std::string(reinterpret_cast<const char*>(buf.data() + pos + 4), length)});
    pos += total;
  }
  if (pos) buf.erase(buf.begin(), buf.begin() + pos);
  return true;
}
}  // namespace SppWire

// Production session logic shared by the Fcitx adapter and native tests.
// commit(text) is the platform acceptance boundary; reply preserves FIFO order.
class SppTextReceiver {
 public:
  explicit SppTextReceiver(uint16_t capabilities = SppWire::kDefaultCapabilities)
      : capabilities_(capabilities) {}

  template <typename Commit, typename Reply>
  bool dispatch(uint8_t type, const std::string& payload, Commit commit, Reply reply,
                std::chrono::steady_clock::time_point now = std::chrono::steady_clock::now()) {
    return dispatch(type, payload, std::move(commit),
                    [](uint8_t, uint16_t) { return false; }, std::move(reply), now);
  }

  template <typename Commit, typename EditKey, typename Reply>
  bool dispatch(uint8_t type, const std::string& payload, Commit commit, EditKey editKey,
                Reply reply,
                std::chrono::steady_clock::time_point now = std::chrono::steady_clock::now()) {
    using namespace SppWire;

    if (!handshakeComplete) {
      if (type == kTypeHello) {
        if (!validHello(payload)) return false;
        // WELCOME payload = [major=1, minor=0, caps_hi, caps_lo, maxRecv_hi,
        // maxRecv_lo]。caps=0x0021 宣告 text（bit 0）與 staged text（bit 5），
        // maxRecv=16384(0x4000)。kTypeKeyAction 已實作，待真實桌面驗證後再宣告 bit 11。
        const uint8_t welcome[6] = {
            1, 0,
            static_cast<uint8_t>(capabilities_ >> 8),
            static_cast<uint8_t>(capabilities_ & 0xFF),
            0x40, 0x00};
        if (!reply(kTypeWelcome, welcome, sizeof(welcome))) return false;
        handshakeComplete = true;
        return true;
      }
      if (type == kTypePing) {
        return reply(kTypePong, nullptr, 0);
      }
      return false;
    }

    if (staging && now >= stageDeadline) {
      staging = false;
      stagedText.clear();
    }
    switch (type) {
      case kTypeHello:
        return false;
      case kTypePing:
        return reply(kTypePong, nullptr, 0);
      case kTypeText:
        // v1 TEXT has no receipt and is below the protocol baseline.
        return false;
      case kTypeTextBegin: {
        if (payload.size() != 16 || staging) return false;
        const auto* p = reinterpret_cast<const uint8_t*>(payload.data());
        auto length = read32(p + 4);
        if (length == 0 || length > kMaxStagedText) return false;
        textId = read32(p);
        textLength = length;
        textHash = read64(p + 8);
        stagedText.clear();
        staging = true;
        stageDeadline = now + std::chrono::seconds(15);
        break;
      }
      case kTypeTextChunk: {
        if (!staging || payload.size() <= 8) return false;
        const auto* p = reinterpret_cast<const uint8_t*>(payload.data());
        if (read32(p) != textId || read32(p + 4) != stagedText.size() ||
            payload.size() - 8 > textLength - stagedText.size()) return false;
        stagedText.append(payload.data() + 8, payload.size() - 8);
        stageDeadline = now + std::chrono::seconds(15);
        break;
      }
      case kTypeTextCommit: {
        if (!staging || payload.size() != 4 ||
            read32(reinterpret_cast<const uint8_t*>(payload.data())) != textId ||
            stagedText.size() != textLength) return false;
        staging = false;
        std::string text = std::move(stagedText);
        stagedText.clear();
        if (hashText(text) != textHash || !validUtf8(text) ||
            sanitize(text) != text) return false;
        if (!commit(text)) return false;
        const uint8_t result[5] = {
            static_cast<uint8_t>(textId >> 24),
            static_cast<uint8_t>(textId >> 16),
            static_cast<uint8_t>(textId >> 8),
            static_cast<uint8_t>(textId), 0};
        return reply(kTypeTextResult, result, sizeof(result));
      }
      case kTypeKeyAction: {
        if ((capabilities_ & kCapEditKeys) == 0) return false;
        if (staging || payload.size() != 7) return false;
        const auto* p = reinterpret_cast<const uint8_t*>(payload.data());
        const uint32_t id = read32(p);
        const uint8_t action = p[4];
        const uint16_t count = read16(p + 5);
        if (id == 0 ||
            (action != kKeyActionBackspace && action != kKeyActionEnter) ||
            count == 0 || count > kMaxKeyActionCount) {
          return false;
        }
        if (!editKey(action, count)) return false;
        const uint8_t result[5] = {
            static_cast<uint8_t>(id >> 24),
            static_cast<uint8_t>(id >> 16),
            static_cast<uint8_t>(id >> 8),
            static_cast<uint8_t>(id), 0};
        return reply(kTypeKeyActionResult, result, sizeof(result));
      }
      default:
        // TOUCH / CONTROL / 其餘：滑鼠走 HID，這裡一律忽略。
        break;
    }
    return true;
  }

 private:
  uint16_t capabilities_ = SppWire::kDefaultCapabilities;
  bool handshakeComplete = false;
  bool staging = false;
  uint32_t textId = 0;
  uint32_t textLength = 0;
  uint64_t textHash = 0;
  std::string stagedText;
  std::chrono::steady_clock::time_point stageDeadline;
};
}  // namespace BTyPort

#endif
