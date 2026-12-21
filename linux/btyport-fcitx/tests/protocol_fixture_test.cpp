#include "SppProtocol.h"
#include "ProtocolFixtures.h"

#include <iostream>
#include <stdexcept>

using namespace BTyPort;

void check(bool condition, const std::string& message) {
  if (!condition) throw std::runtime_error(message);
}

std::string hex(const std::string& bytes) {
  constexpr char digits[] = "0123456789ABCDEF";
  std::string result;
  for (unsigned char byte : bytes) {
    result.push_back(digits[byte >> 4]);
    result.push_back(digits[byte & 15]);
  }
  return result;
}

struct Receiver {
  explicit Receiver(uint16_t capabilities = SppWire::kDefaultCapabilities)
      : text(capabilities) {}
  SppTextReceiver text;
  std::vector<uint8_t> buffered;
  std::vector<std::string> committed;
  std::vector<std::pair<uint8_t, uint16_t>> edits;
  std::vector<uint8_t> replies;
  bool open = true;
  bool focused = true;
  bool writable = true;
  std::chrono::steady_clock::time_point now{};

  bool feed(const std::vector<uint8_t>& bytes) {
    if (!open) return false;
    buffered.insert(buffered.end(), bytes.begin(), bytes.end());
    std::vector<SppWire::Frame> frames;
    if (!SppWire::takeFrames(buffered, frames)) return open = false;
    for (const auto& frame : frames) {
      if (!text.dispatch(frame.type, frame.payload,
          [&](const std::string& value) {
            if (!focused) return false;
            committed.push_back(hex(value));
            return true;
          }, [&](uint8_t action, uint16_t count) {
            if (!focused) return false;
            edits.emplace_back(action, count);
            return true;
          }, [&](uint8_t type, const uint8_t* payload, size_t length) {
            if (!writable) return false;
            const auto wire = SppWire::buildFrame(type, payload, length);
            replies.insert(replies.end(), wire.begin(), wire.end());
            return true;
          }, now)) return open = false;
    }
    return true;
  }
};

int main() {
  try {
    const auto frames = sharedProtocolFrames();
    const auto vectors = sharedProtocolRows("frames.tsv");
    for (const auto& row : vectors) {
      const auto payload = fixtureHex(row[3]);
      const auto type = static_cast<uint8_t>(std::stoul(row[2], nullptr, 16));
      check(SppWire::buildFrame(type, payload.data(), payload.size()) == frames.at(row[0]), row[0] + ": encode");
      std::vector<uint8_t> buffered;
      std::vector<SppWire::Frame> decoded;
      for (auto byte : frames.at(row[0])) {
        buffered.push_back(byte);
        check(SppWire::takeFrames(buffered, decoded), row[0] + ": fragmented decode");
      }
      check(decoded.size() == 1 && decoded[0].type == type &&
            hex(decoded[0].payload) == (row[3] == "-" ? "" : row[3]) && buffered.empty(), row[0] + ": decoded bytes");
    }
    const auto sessions = sharedProtocolRows("sessions.tsv");
    for (const auto& row : sessions) {
      check(row.size() == 8, "Session fixture schema");
      Receiver receiver;
      for (const auto& name : fixtureNames(row[1])) {
        for (auto byte : frames.at(name)) {
          if (!receiver.feed({byte})) break;
        }
        if (!receiver.open) break;
      }
      std::vector<uint8_t> expected;
      for (const auto& name : fixtureNames(row[6])) {
        const auto& wire = frames.at(name == "welcome" ? "welcome_linux" : name);
        expected.insert(expected.end(), wire.begin(), wire.end());
      }
      check(receiver.open == (row[7] == "open") && receiver.replies == expected &&
            receiver.committed == fixtureNames(row[5]), row[0] + ": commit/reply/rejection");
    }
    const auto errors = sharedProtocolRows("wire-errors.tsv");
    for (const auto& row : errors) {
      Receiver receiver;
      check(receiver.feed(fixtureHex(row[1])) == (row[2] == "pending"), row[0] + ": malformed frame");
      check(receiver.replies.empty() && receiver.committed.empty(), row[0] + ": false acknowledgement");
    }
    // A corrupt batch must be rejected before any complete prefix is dispatched.
    auto damaged = frames.at("begin");
    damaged.back() ^= 1;
    const auto& ping = frames.at("ping");
    damaged.insert(damaged.end(), ping.begin(), ping.end());
    auto batch = frames.at("begin");
    batch.insert(batch.end(), damaged.begin(), damaged.end());
    Receiver rejected;
    check(!rejected.feed(batch) && rejected.committed.empty() && rejected.replies.empty(), "Atomic corrupt batch");

    Receiver noisy;
    check(noisy.feed(frames.at("hello")), "Handshake before noisy stream");
    noisy.feed({0, 1});
    for (const auto& name : {"begin", "chunk_first", "chunk_last", "commit"})
      for (auto byte : frames.at(name)) check(noisy.feed({byte}), "Partial valid frame");
    auto welcomeResultThenPong = frames.at("welcome_linux");
    const auto& resultSuccess = frames.at("result_success");
    const auto& pong = frames.at("pong");
    welcomeResultThenPong.insert(welcomeResultThenPong.end(), resultSuccess.begin(), resultSuccess.end());
    welcomeResultThenPong.insert(welcomeResultThenPong.end(), pong.begin(), pong.end());
    check(noisy.feed({0}) && noisy.feed(ping) && noisy.committed.size() == 1 &&
          noisy.replies == welcomeResultThenPong, "Noise, staged result and ordered PONG");

    for (const auto& name : {"staged_unicode"}) {
      Receiver noFocus;
      noFocus.focused = false;
      for (const auto& row : sessions) if (row[0] == name) {
        for (const auto& frame : fixtureNames(row[1])) if (!noFocus.feed(frames.at(frame))) break;
      }
      check(!noFocus.open && noFocus.committed.empty() && noFocus.replies == frames.at("welcome_linux"), "No focus must not acknowledge");
    }
    Receiver failedReply;
    failedReply.writable = false;
    check(!failedReply.feed(frames.at("hello")), "Failed WELCOME stops session");

    Receiver expired;
    check(expired.feed(frames.at("hello")), "Handshake before expired stage");
    check(expired.feed(frames.at("begin")), "Stage begin");
    expired.now += std::chrono::seconds(14);
    check(expired.feed(frames.at("chunk_first")) && expired.feed(frames.at("chunk_last")), "Chunk refreshes deadline");
    expired.now += std::chrono::seconds(15);
    check(!expired.feed(frames.at("commit")) && expired.committed.empty() &&
          expired.replies == frames.at("welcome_linux"), "Expired stage cannot commit");

    // One staged transaction carrying [text] whole, with a matching hash.
    auto staged = [](const std::string& text) {
      std::vector<uint8_t> wire;
      auto append = [&](uint8_t type, const std::vector<uint8_t>& payload) {
        const auto frame = SppWire::buildFrame(type, payload.data(), payload.size());
        wire.insert(wire.end(), frame.begin(), frame.end());
      };
      auto be = [](std::vector<uint8_t>& out, uint64_t value, int bytes) {
        for (int shift = (bytes - 1) * 8; shift >= 0; shift -= 8) out.push_back(static_cast<uint8_t>(value >> shift));
      };
      std::vector<uint8_t> begin, chunk, commit;
      be(begin, 1, 4); be(begin, text.size(), 4); be(begin, SppWire::hashText(text), 8);
      be(chunk, 1, 4); be(chunk, 0, 4); chunk.insert(chunk.end(), text.begin(), text.end());
      be(commit, 1, 4);
      append(SppWire::kTypeTextBegin, begin);
      append(SppWire::kTypeTextChunk, chunk);
      append(SppWire::kTypeTextCommit, commit);
      return wire;
    };
    for (const auto& invalid : {"EDA080", "F4908080", "E08080", "F09F99", "80"}) {
      Receiver receiver;
      check(receiver.feed(frames.at("hello")), "Handshake before invalid UTF-8");
      const auto bytes = fixtureHex(invalid);
      check(!receiver.feed(staged(std::string(bytes.begin(), bytes.end()))) &&
            receiver.committed.empty(), "Invalid UTF-8 must not reach Fcitx");
    }

    Receiver unadvertisedKey;
    check(unadvertisedKey.feed(frames.at("hello")) &&
          !unadvertisedKey.feed(frames.at("key_action_backspaces")) &&
          !unadvertisedKey.open && unadvertisedKey.edits.empty() &&
          unadvertisedKey.replies == frames.at("welcome_linux"),
          "Unadvertised KEY_ACTION must be rejected");

    constexpr uint16_t kEditKeysCaps = SppWire::kDefaultCapabilities | SppWire::kCapEditKeys;
    const uint8_t welcomeEditKeysPayload[6] = {
        1, 0,
        static_cast<uint8_t>(kEditKeysCaps >> 8),
        static_cast<uint8_t>(kEditKeysCaps & 0xFF),
        0x40, 0x00};
    const auto welcomeEditKeys =
        SppWire::buildFrame(SppWire::kTypeWelcome, welcomeEditKeysPayload, sizeof(welcomeEditKeysPayload));

    Receiver keyActions(kEditKeysCaps);
    check(keyActions.feed(frames.at("hello")) &&
          keyActions.feed(frames.at("key_action_backspaces")) &&
          keyActions.feed(frames.at("key_action_enter")) &&
          keyActions.open, "KEY_ACTION valid roundtrip");
    check(keyActions.edits == std::vector<std::pair<uint8_t, uint16_t>>({{1, 2}, {2, 1}}), "KEY_ACTION edits differ");
    auto expectedKeys = welcomeEditKeys;
    for (const auto& name : {"key_action_result_success", "key_action_result_success"}) {
      const auto& w = frames.at(name);
      expectedKeys.insert(expectedKeys.end(), w.begin(), w.end());
    }
    check(keyActions.replies == expectedKeys, "KEY_ACTION replies differ");

    Receiver interleaved(kEditKeysCaps);
    check(interleaved.feed(frames.at("hello")) &&
          (!interleaved.feed(frames.at("begin")) || !interleaved.feed(frames.at("key_action_backspaces"))),
          "KEY_ACTION during staged must fail");
    check(!interleaved.open && interleaved.edits.empty(), "Interleaved KEY_ACTION executed");

    Receiver noFocusKey(kEditKeysCaps);
    noFocusKey.focused = false;
    check(noFocusKey.feed(frames.at("hello")) && !noFocusKey.feed(frames.at("key_action_backspaces")) &&
          !noFocusKey.open && noFocusKey.replies == welcomeEditKeys,
          "Unfocused KEY_ACTION must close without ack");

    // Pre-HELLO non-PING frames, malformed initial HELLO, and repeated HELLO must fail.
    Receiver preHelloBegin;
    check(!preHelloBegin.feed(frames.at("begin")) && !preHelloBegin.open && preHelloBegin.replies.empty(),
          "Pre-HELLO TEXT_BEGIN was not rejected");
    Receiver preHelloKey;
    check(!preHelloKey.feed(frames.at("key_action_backspaces")) && !preHelloKey.open && preHelloKey.replies.empty(),
          "Pre-HELLO KEY_ACTION was not rejected");
    std::vector<uint8_t> longHello = {1, 0, 65};
    longHello.insert(longHello.end(), 65, 'A');
    for (const auto& badHello : std::vector<std::vector<uint8_t>>{
             {1, 0}, {2, 0, 0}, {1, 1, 0}, {1, 0, 4}, longHello, {1, 0, 1, 0xFF}}) {
      Receiver bad;
      const auto frame = SppWire::buildFrame(SppWire::kTypeHello, badHello.data(), badHello.size());
      check(!bad.feed(frame) && !bad.open && bad.replies.empty(), "Malformed initial HELLO was accepted");
    }
    Receiver repeatedHello;
    check(repeatedHello.feed(frames.at("hello")) && !repeatedHello.feed(frames.at("hello")) &&
          !repeatedHello.open && repeatedHello.replies == frames.at("welcome_linux"),
          "Repeated HELLO was accepted");

    // Unicode control/format filter must block dangerous scalars and preserve safe ones.
    check(SppWire::sanitize("a\nb\tc") == "a\nb\tc", "LF and TAB must remain allowed");
    check(SppWire::sanitize("a\rb") == "ab", "CR must be stripped");
    check(SppWire::sanitize("a\xC2\x85" "b") == "ab", "C1 control U+0085 must be stripped");
    check(SppWire::sanitize("a\xE2\x80\xA8" "b") == "ab", "Line separator U+2028 must be stripped");
    check(SppWire::sanitize("a\xE2\x80\xAE" "b") == "ab", "BiDi override U+202E must be stripped");
    check(SppWire::sanitize("a\xEF\xBB\xBF" "b") == "ab", "BOM U+FEFF must be stripped");
    check(SppWire::sanitize("\xE2\x80\x8C\xE2\x80\x8D") == "\xE2\x80\x8C\xE2\x80\x8D", "ZWNJ/ZWJ must be preserved");
    const std::string flag = "\xF0\x9F\x8F\xB4\xF3\xA0\x81\xA7\xF3\xA0\x81\xA2\xF3\xA0\x81\xBF";
    check(SppWire::sanitize(flag) == flag, "Emoji tag sequence must be preserved");

    std::cout << "PASS " << vectors.size() << " wire vectors, " << sessions.size()
              << " sessions, " << errors.size() << " wire errors; corruption, fragmentation, focus, reply failure, expiry and UTF-8\n";
    return 0;
  } catch (const std::exception& ex) {
    std::cerr << "FAIL " << ex.what() << '\n';
    return 1;
  }
}
