// Real Fcitx event loop + production adapter; only BlueZ and the frontend are test peers.
#include "BTyPortSpp.h"
#include "ProtocolFixtures.h"
#include <fcitx-utils/dbus/objectvtable.h>
#include <fcitx-utils/dbus/variant.h>
#include <fcitx/addonmanager.h>
#include <fcitx/inputcontext.h>
#include <sys/socket.h>
#include <unistd.h>
#include <algorithm>
#include <array>
#include <cerrno>
#include <cstdlib>
#include <functional>
#include <iostream>
#include <stdexcept>

namespace {
using Bytes = std::vector<uint8_t>;
using Properties = std::vector<fcitx::dbus::DictEntry<std::string, fcitx::dbus::Variant>>;
void check(bool condition, const std::string& message) {
  if (!condition) throw std::runtime_error(message);
}
uint64_t now() { return fcitx::now(CLOCK_MONOTONIC); }

Bytes stagedWire(const std::string& text, bool wrongHash) {
  Bytes wire;
  const uint32_t id = 0x89ABCDEF;
  auto append32 = [](Bytes& bytes, uint32_t value) {
    for (int shift : {24, 16, 8, 0}) bytes.push_back(static_cast<uint8_t>(value >> shift));
  };
  auto frame = [&](uint8_t type, const Bytes& payload) {
    auto bytes = BTyPort::SppWire::buildFrame(type, payload.data(), payload.size());
    wire.insert(wire.end(), bytes.begin(), bytes.end());
  };
  frame(BTyPort::SppWire::kTypeHello, {1, 0, 0});
  Bytes begin;
  append32(begin, id);
  append32(begin, static_cast<uint32_t>(text.size()));
  const auto hash = BTyPort::SppWire::hashText(text) ^ (wrongHash ? 1ULL : 0ULL);
  for (int shift = 56; shift >= 0; shift -= 8) begin.push_back(static_cast<uint8_t>(hash >> shift));
  frame(BTyPort::SppWire::kTypeTextBegin, begin);
  for (size_t offset = 0; offset < text.size(); offset += 8192) {
    Bytes chunk;
    append32(chunk, id);
    append32(chunk, static_cast<uint32_t>(offset));
    const auto count = std::min<size_t>(8192, text.size() - offset);
    chunk.insert(chunk.end(), text.begin() + offset, text.begin() + offset + count);
    frame(BTyPort::SppWire::kTypeTextChunk, chunk);
  }
  Bytes commit;
  append32(commit, id);
  frame(BTyPort::SppWire::kTypeTextCommit, commit);
  frame(BTyPort::SppWire::kTypePing, {});
  return wire;
}

class MemoryContext : public fcitx::InputContext {
 public:
  explicit MemoryContext(fcitx::Instance& instance) : InputContext(instance.inputContextManager()) { created(); }
  ~MemoryContext() override { destroy(); }
  const char* frontend() const override { return "btyport-test-memory"; }
  std::vector<std::string> commits;
  std::vector<std::pair<int, unsigned int>> deletes;
  std::vector<std::pair<fcitx::KeySym, bool>> keys;
 private:
  void commitStringImpl(const std::string& text) override { commits.push_back(text); }
  void deleteSurroundingTextImpl(int offset, unsigned int size) override {
    deletes.emplace_back(offset, size);
  }
  void forwardKeyImpl(const fcitx::ForwardKeyEvent& key) override {
    keys.emplace_back(key.key().sym(), key.isRelease());
  }
  void updatePreeditImpl() override {}
};

class BluezPeer : public fcitx::dbus::ObjectVTable<BluezPeer> {
 public:
  std::string destination, profilePath;
  size_t registrations = 0;
  void registerProfile(const fcitx::dbus::ObjectPath& path, const std::string& uuid,
                       const Properties& properties) {
    check(uuid == "00001101-0000-1000-8000-00805f9b34fb", "SPP UUID changed");
    for (const auto& key : {"RequireAuthentication", "RequireAuthorization"}) {
      auto found = std::find_if(properties.begin(), properties.end(),
                               [&](const auto& item) { return item.key() == key; });
      check(found != properties.end() && found->value().dataAs<bool>(), "Profile trust policy changed");
    }
    destination = currentMessage()->sender();
    profilePath = path.path();
    ++registrations;
  }
 private:
  FCITX_OBJECT_VTABLE_METHOD(registerProfile, "RegisterProfile", "osa{sv}", "");
};

struct Peer {
  fcitx::UnixFD fd;
  Bytes received;
  size_t filler = 0;
  bool ready = false, eof = false;
  void send(const Bytes& bytes) {
    auto count = ::send(fd.fd(), bytes.data(), bytes.size(), MSG_NOSIGNAL);
    check(count >= 0 && static_cast<size_t>(count) == bytes.size(), "Test peer send failed");
  }
  bool sendAvailable(const Bytes& bytes, size_t& offset) {
    auto count = ::send(fd.fd(), bytes.data() + offset, bytes.size() - offset, MSG_NOSIGNAL);
    if (count < 0 && (errno == EINTR || errno == EAGAIN || errno == EWOULDBLOCK)) return false;
    check(count > 0, "Large test peer send failed");
    offset += static_cast<size_t>(count);
    return offset == bytes.size();
  }
  void read() {
    uint8_t buffer[4096];
    for (;;) {
      auto count = ::recv(fd.fd(), buffer, sizeof(buffer), 0);
      if (count > 0) received.insert(received.end(), buffer, buffer + count);
      else if (count == 0) { eof = true; return; }
      else if (errno == EINTR) continue;
      else if (errno == EAGAIN || errno == EWOULDBLOCK) return;
      else throw std::runtime_error("Test peer recv failed");
    }
  }
  Bytes replies() const {
    check(received.size() >= filler, "Filler not drained");
    check(std::all_of(received.begin(), received.begin() + filler,
                      [](uint8_t byte) { return byte == 0x55; }), "Filler changed");
    return Bytes(received.begin() + filler, received.end());
  }
};

class Runtime {
 public:
  explicit Runtime(fcitx::Instance& instance,
                   uint16_t capabilities = BTyPort::SppWire::kDefaultCapabilities,
                   bool claimBluezInitially = true)
      : instance(instance), bus(std::string(std::getenv("DBUS_SESSION_BUS_ADDRESS"))),
        first(instance), second(instance) {
    check(bus.isOpen(), "Private D-Bus failed");
    bus.attachEventLoop(&instance.eventLoop());
    check(bus.addObjectVTable("/org/bluez", "org.bluez.ProfileManager1", bluez), "Manager export failed");
    if (claimBluezInitially) {
      check(bus.requestName("org.bluez", fcitx::dbus::RequestNameFlag::None), "Private BlueZ name failed");
    }
    spp = std::make_unique<BTyPort::BTyPortSpp>(&instance, capabilities);
    first.focusIn();
    check(instance.mostRecentInputContext() == &first && first.hasFocus(), "Memory focus failed");
  }
  fcitx::Instance& instance;
  fcitx::dbus::Bus bus;
  BluezPeer bluez;
  MemoryContext first, second;
  std::unique_ptr<BTyPort::BTyPortSpp> spp;
  std::vector<std::unique_ptr<fcitx::dbus::Slot>> calls;
  std::map<std::string, Bytes> frames = sharedProtocolFrames();
  std::vector<std::function<bool()>> steps;
  std::string failure;
  size_t ticks = 0;

  Bytes wire(const std::string& names) const {
    Bytes result;
    for (auto name : fixtureNames(names)) {
      if (name == "welcome") name = "welcome_linux";
      const auto& bytes = frames.at(name);
      result.insert(result.end(), bytes.begin(), bytes.end());
    }
    return result;
  }
  std::shared_ptr<Peer> connect(bool blocked = false) {
    int sockets[2];
    check(::socketpair(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0, sockets) == 0,
          "socketpair failed");
    auto server = fcitx::UnixFD::own(sockets[0]);
    auto peer = std::make_shared<Peer>();
    peer->fd.give(sockets[1]);
    if (blocked) {
      int bufferSize = 1024;
      check(::setsockopt(server.fd(), SOL_SOCKET, SO_SNDBUF, &bufferSize, sizeof(bufferSize)) == 0,
            "SO_SNDBUF failed");
      std::array<uint8_t, 1024> filler;
      filler.fill(0x55);
      for (;;) {
        auto count = ::send(server.fd(), filler.data(), filler.size(), MSG_NOSIGNAL);
        if (count > 0) peer->filler += static_cast<size_t>(count);
        else { check(count < 0 && (errno == EAGAIN || errno == EWOULDBLOCK), "Expected kernel EAGAIN"); break; }
      }
      check(peer->filler > 0, "Kernel backpressure not established");
    }
    auto message = bus.createMethodCall(bluez.destination.c_str(), bluez.profilePath.c_str(),
                                        "org.bluez.Profile1", "NewConnection");
    message << fcitx::dbus::ObjectPath("/org/bluez/hci0/dev_TEST") << server << Properties{};
    calls.push_back(message.callAsync(1000000, [this, peer](fcitx::dbus::Message& reply) {
      if (reply.isError()) failure = "NewConnection failed: " + reply.errorName();
      else peer->ready = true;
      return true;
    }));
    return peer;
  }
  void disconnect(bool& done) {
    auto message = bus.createMethodCall(bluez.destination.c_str(), bluez.profilePath.c_str(),
                                        "org.bluez.Profile1", "RequestDisconnection");
    message << fcitx::dbus::ObjectPath("/org/bluez/hci0/dev_TEST");
    calls.push_back(message.callAsync(1000000, [this, &done](fcitx::dbus::Message& reply) {
      if (reply.isError()) failure = "RequestDisconnection failed";
      else done = true;
      return true;
    }));
  }
  void run() {
    size_t step = 0;
    const auto deadline = now() + 5000000;
    // Zero means sd-event's default coalescing window, not zero jitter.
    auto timer = instance.eventLoop().addTimeEvent(CLOCK_MONOTONIC, now(), 1000,
        [&](fcitx::EventSourceTime* source, uint64_t) {
      try {
        ++ticks;
        check(failure.empty(), failure);
        check(now() < deadline, "Scenario timed out at step " + std::to_string(step));
        if (step < steps.size() && steps[step]()) ++step;
        if (step == steps.size()) { instance.eventLoop().exit(); return true; }
      } catch (const std::exception& error) {
        failure = error.what();
        instance.eventLoop().exit();
        return true;
      }
      source->setTime(now() + 2000);
      source->setOneShot();
      return true;
    });
    timer->setOneShot();
    instance.eventLoop().exec();
    check(failure.empty(), failure);
    check(step == steps.size(), "Event loop exited early");
  }
};
}  // namespace

int main(int argc, char* argv[]) {
  try {
    check(argc == 2, "Scenario name required");
    const auto* address = std::getenv("DBUS_SESSION_BUS_ADDRESS");
    check(address && *address, "Run with dbus-run-session");
    check(::setenv("DBUS_SYSTEM_BUS_ADDRESS", address, 1) == 0, "Private system bus override failed");
    // --disable=all prevents desktop frontends/addons from touching any real application.
    char name[] = "btyport-adapter-test", disable[] = "--disable=all";
    char* arguments[] = {name, disable};
    fcitx::Instance instance(2, arguments);
    instance.addonManager().registerDefaultLoader(nullptr);
    instance.initialize();
    const std::string scenario = argv[1];
    const bool delayedBluez = scenario == "bluez_delayed_start" || scenario == "bluez_race_before_query_reply";
    const uint16_t capabilities = scenario == "edit_keys"
        ? (BTyPort::SppWire::kDefaultCapabilities | BTyPort::SppWire::kCapEditKeys)
        : BTyPort::SppWire::kDefaultCapabilities;
    Runtime runtime(instance, capabilities, !delayedBluez);
    if (delayedBluez) {
      fcitx::dbus::Bus monitor{std::string(address)};
      check(monitor.isOpen(), "Monitor D-Bus failed");
      std::vector<std::string> rules = {
          "type='method_call',interface='org.bluez.ProfileManager1',member='RegisterProfile'",
          "type='method_call',interface='org.bluez.ProfileManager1',member='UnregisterProfile'",
      };
      auto become = monitor.createMethodCall(
          "org.freedesktop.DBus", "/org/freedesktop/DBus",
          "org.freedesktop.DBus.Monitoring", "BecomeMonitor");
      become << rules << uint32_t{0};
      auto becomeReply = become.call(1000000);
      if (becomeReply.isError()) {
        throw std::runtime_error("BecomeMonitor failed: " + becomeReply.errorName());
      }
      monitor.attachEventLoop(&instance.eventLoop());
      size_t wireRegistrations = 0;
      size_t wireUnregistrations = 0;
      auto monitorSlot = monitor.addFilter([&](fcitx::dbus::Message& msg) {
        if (msg.type() == fcitx::dbus::MessageType::MethodCall &&
            msg.interface() == "org.bluez.ProfileManager1") {
          if (msg.member() == "RegisterProfile") {
            ++wireRegistrations;
          } else if (msg.member() == "UnregisterProfile") {
            fcitx::dbus::ObjectPath path;
            msg >> path;
            check(path.path() == "/org/btyport/fcitx", "UnregisterProfile path changed");
            ++wireUnregistrations;
          }
        }
        return true;
      });
      uint64_t mark = now();
      if (scenario == "bluez_delayed_start") {
        runtime.steps.push_back([&] {
          if (now() < mark + 80000) return false;
          check(runtime.bluez.registrations == 0 && wireRegistrations == 0,
                "RegisterProfile sent before org.bluez had an owner");
          check(runtime.bus.requestName("org.bluez", fcitx::dbus::RequestNameFlag::None),
                "Delayed BlueZ claim failed");
          return true;
        });
      } else {
        runtime.steps.push_back([&] {
          check(runtime.bus.requestName("org.bluez", fcitx::dbus::RequestNameFlag::None),
                "Racing BlueZ claim failed");
          return true;
        });
      }
      runtime.steps.push_back([&] {
        if (runtime.bluez.registrations == 0) return false;
        mark = now();
        return true;
      });
      runtime.steps.push_back([&] {
        if (now() < mark + 120000) return false;
        check(runtime.bluez.registrations == 1 && wireRegistrations == 1,
              "Expected exactly one RegisterProfile call, got " + std::to_string(runtime.bluez.registrations) +
                  " (wire=" + std::to_string(wireRegistrations) + ")");
        runtime.spp.reset();
        return true;
      });
      runtime.steps.push_back([&] { return wireUnregistrations == 1; });
      runtime.run();
      std::cout << "PASS real adapter " << scenario << "; " << runtime.ticks << " timer ticks; event="
                << fcitx::EventLoop::impl() << "; dbus=" << fcitx::dbus::Bus::impl() << '\n';
      return 0;
    }
    std::shared_ptr<Peer> peer, next;
    uint64_t sentAt = 0;
    size_t sentTicks = 0, position = 0;
    bool disconnectDone = false;
    runtime.steps.push_back([&] {
      if (runtime.bluez.destination.empty()) return false;
      const bool blocked = scenario == "backpressure" || scenario == "deadline" ||
                           scenario == "replacement" || scenario == "disconnect" ||
                           scenario == "destruction" || scenario == "overflow";
      peer = runtime.connect(blocked);
      return true;
    });
    runtime.steps.push_back([&] { return peer->ready; });

    const auto rows = sharedProtocolRows("sessions.tsv");
    auto row = std::find_if(rows.begin(), rows.end(), [&](const auto& fields) { return fields[0] == scenario; });
    if (row != rows.end()) {
      const auto expected = runtime.wire((*row)[6]);
      std::vector<std::string> texts;
      for (const auto& hex : fixtureNames((*row)[5])) {
        const auto bytes = fixtureHex(hex);
        texts.emplace_back(bytes.begin(), bytes.end());
      }
      runtime.steps.push_back([&] { peer->send(runtime.wire((*row)[1])); return true; });
      runtime.steps.push_back([&] {
        peer->read();
        if ((*row)[7] == "reject" && !peer->eof) return false;
        if ((*row)[7] == "open" && peer->received.size() < expected.size()) return false;
        check(peer->replies() == expected, "Session replies differ from golden");
        check(runtime.first.commits == texts && runtime.second.commits.empty(), "Session injection differs from golden");
        check(peer->eof == ((*row)[7] == "reject"), "Session lifetime differs from golden");
        return true;
      });
      runtime.run();
    } else if (scenario == "edit_keys") {
      runtime.first.setCapabilityFlags(fcitx::CapabilityFlag::SurroundingText);
      runtime.steps.push_back([&] {
        peer->send(runtime.wire("hello,key_action_backspaces,key_action_enter"));
        return true;
      });
      runtime.steps.push_back([&] {
        peer->read();
        const uint8_t welcomePayload[6] = {1, 0, 0x08, 0x21, 0x40, 0x00};
        auto expected = BTyPort::SppWire::buildFrame(
            BTyPort::SppWire::kTypeWelcome, welcomePayload, sizeof(welcomePayload));
        const auto tail = runtime.wire("key_action_result_success,key_action_result_success");
        expected.insert(expected.end(), tail.begin(), tail.end());
        if (peer->received.size() < expected.size()) return false;
        check(peer->replies() == expected, "Surrounding-text edit keys receipt mismatch");
        check(runtime.first.deletes == std::vector<std::pair<int, unsigned int>>{{-2, 2}},
              "Expected deleteSurroundingText(-2, 2)");
        check(runtime.first.keys == std::vector<std::pair<fcitx::KeySym, bool>>{
                  {FcitxKey_Return, false}, {FcitxKey_Return, true}},
              "Expected Return press+release");
        runtime.first.setCapabilityFlags(fcitx::CapabilityFlags{});
        peer->received.clear();
        peer->send(runtime.wire("key_action_backspaces"));
        return true;
      });
      runtime.steps.push_back([&] {
        peer->read();
        const auto expected = runtime.wire("key_action_result_success");
        if (peer->received.size() < expected.size()) return false;
        check(peer->replies() == expected, "Fallback BackSpace receipt mismatch");
        check(runtime.first.keys == std::vector<std::pair<fcitx::KeySym, bool>>{
                  {FcitxKey_Return, false}, {FcitxKey_Return, true},
                  {FcitxKey_BackSpace, false}, {FcitxKey_BackSpace, true},
                  {FcitxKey_BackSpace, false}, {FcitxKey_BackSpace, true}},
              "Expected fallback BackSpace key events");
        return true;
      });
      runtime.run();
    } else if (scenario == "large_text" || scenario == "staged_limit" || scenario == "large_rejected") {
      const bool reject = scenario == "large_rejected";
      const std::string suffix = "中🙂文\nZ";
      const size_t length = scenario == "staged_limit" ? 256 * 1024 : 96 * 1024;
      const std::string text = std::string(length - suffix.size(), 'x') + suffix;
      const auto input = stagedWire(text, reject);
      check(input.size() > BTyPort::SppWire::kMaxBuffer, "Large test did not exceed receive buffer");
      runtime.steps.push_back([&] { return peer->sendAvailable(input, position); });
      runtime.steps.push_back([&] {
        peer->read();
        const auto expected = runtime.wire("welcome,result_success,pong");
        if (reject && !peer->eof) return false;
        if (!reject && peer->received.size() < expected.size() && !peer->eof) return false;
        check(peer->replies() == (reject ? runtime.wire("welcome") : expected), "Large text receipt changed");
        check(peer->eof == reject, "Valid large text was disconnected");
        check(runtime.first.commits == (reject ? std::vector<std::string>{} : std::vector<std::string>{text}),
              "Large text injection changed or was duplicated");
        return true;
      });
      runtime.run();
    } else if (scenario == "fragmentation" || scenario == "backpressure") {
      const auto input = runtime.wire("hello,begin,chunk_first,chunk_last,commit,ping");
      runtime.steps.push_back([&] {
        if (scenario == "fragmentation") peer->send(Bytes{input[position++]});
        else { peer->send(input); position = input.size(); }
        if (position != input.size()) return false;
        sentAt = now(); sentTicks = runtime.ticks;
        return true;
      });
      runtime.steps.push_back([&] {
        if (scenario == "backpressure" && now() < sentAt + 100000) return false;
        if (scenario == "backpressure") {
          check(now() < sentAt + 800000 && runtime.ticks - sentTicks >= 5, "Backpressure blocked event loop");
          check(runtime.first.commits.size() == 1, "Injection blocked behind queued WELCOME");
        }
        peer->read();
        auto expected = runtime.wire("welcome,result_success,pong");
        if (peer->received.size() < peer->filler + expected.size()) return false;
        check(peer->replies() == expected && !peer->eof, "Backpressure/fragmentation lost FIFO bytes");
        check(runtime.first.commits == std::vector<std::string>{"中🙂文\nZ"}, "Staged injection changed");
        return true;
      });
      runtime.run();
    } else if (scenario == "focus_switch") {
      runtime.steps.push_back([&] { peer->send(runtime.wire("hello,begin,chunk_first,chunk_last,commit,ping")); return true; });
      runtime.steps.push_back([&] {
        peer->read();
        if (peer->received.size() < runtime.wire("welcome,result_success,pong").size()) return false;
        check(peer->replies() == runtime.wire("welcome,result_success,pong"), "First focus receipt changed");
        check(runtime.first.commits == std::vector<std::string>{"中🙂文\nZ"}, "First focus injection failed");
        runtime.first.focusOut();
        runtime.second.focusIn();
        peer->send(runtime.wire("begin,chunk_first,chunk_last,commit,ping"));
        return true;
      });
      runtime.steps.push_back([&] {
        peer->read();
        if (peer->received.size() < runtime.wire("welcome,result_success,pong,result_success,pong").size()) return false;
        check(peer->replies() == runtime.wire("welcome,result_success,pong,result_success,pong"), "Second focus receipt changed");
        check(runtime.first.commits.size() == 1 &&
              runtime.second.commits == std::vector<std::string>{"中🙂文\nZ"}, "Injected into stale focus");
        return true;
      });
      runtime.run();
    } else if (scenario == "corruption" || scenario == "no_focus" || scenario == "peer_error") {
      runtime.steps.push_back([&] {
        if (scenario == "corruption") peer->send(fixtureHex(sharedProtocolRows("wire-errors.tsv")[0][1]));
        else if (scenario == "no_focus") {
          runtime.first.focusOut();
          peer->send(runtime.wire("hello,begin,chunk_first,chunk_last,commit,ping"));
        } else {
          check(::shutdown(peer->fd.fd(), SHUT_RD) == 0, "Peer read shutdown failed");
          peer->send(runtime.wire("hello"));
        }
        return true;
      });
      runtime.steps.push_back([&] {
        peer->read();
        if (!peer->eof) return false;
        check(peer->replies() == (scenario == "no_focus" ? runtime.wire("welcome") : Bytes{}) &&
              runtime.first.commits.empty(), "Rejected input was acknowledged/injected");
        next = runtime.connect();
        return true;
      });
      runtime.steps.push_back([&] { if (!next->ready) return false; next->send(runtime.wire("ping")); return true; });
      runtime.steps.push_back([&] {
        next->read();
        if (next->received.empty()) return false;
        check(next->replies() == runtime.wire("pong") && !next->eof, "Failed connection poisoned replacement");
        return true;
      });
      runtime.run();
    } else if (scenario == "deadline" || scenario == "replacement" || scenario == "disconnect" ||
               scenario == "destruction" || scenario == "overflow") {
      runtime.steps.push_back([&] {
        peer->send(runtime.wire("hello")); sentAt = now(); sentTicks = runtime.ticks;
        return true;
      });
      runtime.steps.push_back([&] {
        if (now() < sentAt + 100000) return false;
        check(now() < sentAt + 800000 && runtime.ticks - sentTicks >= 5, "Pending write blocked timers");
        if (scenario == "deadline") {
          if (now() < sentAt + 500000) return false;
          peer->send(runtime.wire("ping"));  // Later traffic must not renew the first queued receipt.
        }
        if (scenario == "replacement") next = runtime.connect();
        if (scenario == "disconnect") runtime.disconnect(disconnectDone);
        if (scenario == "destruction") runtime.spp.reset();
        if (scenario == "overflow") {
          Bytes pings;
          for (size_t i = 0; i < 13104; ++i) { const auto& ping = runtime.frames.at("ping"); pings.insert(pings.end(), ping.begin(), ping.end()); }
          peer->send(pings);
        }
        return true;
      });
      if (scenario == "overflow") {
        runtime.steps.push_back([&] {
          if (now() < sentAt + 200000) return false;
          Bytes extra;
          for (int i = 0; i < 10; ++i) { const auto& ping = runtime.frames.at("ping"); extra.insert(extra.end(), ping.begin(), ping.end()); }
          peer->send(extra);
          return true;
        });
      }
      runtime.steps.push_back([&] {
        if (scenario == "deadline" && now() < sentAt + 1200000) return false;
        if (scenario == "replacement" && !next->ready) return false;
        if (scenario == "disconnect" && !disconnectDone) return false;
        peer->read();
        if (!peer->eof) return false;
        check(peer->replies().empty(), "Closed blocked connection emitted receipt");
        if (scenario == "deadline") check(now() < sentAt + 1800000, "Absolute deadline failed");
        if (scenario == "destruction") return true;
        if (!next) next = runtime.connect();
        return true;
      });
      if (scenario != "destruction") {
        runtime.steps.push_back([&] { if (!next->ready) return false; next->send(runtime.wire("hello,ping")); return true; });
        runtime.steps.push_back([&] {
          next->read();
          if (next->received.size() < runtime.wire("welcome,pong").size()) return false;
          check(next->replies() == runtime.wire("welcome,pong") && !next->eof, "New connection failed");
          if (now() < sentAt + 1300000) return false;
          next->send(runtime.wire("ping"));
          return true;
        });
        runtime.steps.push_back([&] {
          next->read();
          if (next->received.size() < runtime.wire("welcome,pong,pong").size()) return false;
          check(next->replies() == runtime.wire("welcome,pong,pong") && !next->eof, "Old deadline closed new connection");
          return true;
        });
      } else {
        runtime.steps.push_back([&] { return now() >= sentAt + 1300000; });
      }
      runtime.run();
    } else throw std::runtime_error("Unknown scenario: " + scenario);
    std::cout << "PASS real adapter " << scenario << "; " << runtime.ticks << " timer ticks; event="
              << fcitx::EventLoop::impl() << "; dbus=" << fcitx::dbus::Bus::impl() << '\n';
    return 0;
  } catch (const std::exception& error) {
    std::cerr << "FAIL " << error.what() << '\n';
    return 1;
  }
}
