#include "BTyPortSpp.h"

#include <fcitx-utils/dbus/objectvtable.h>
#include <fcitx-utils/dbus/variant.h>
#include <fcitx-utils/key.h>
#include <fcitx-utils/log.h>
#include <fcitx/inputcontext.h>

#include <fcntl.h>
#include <sys/socket.h>
#include <unistd.h>

#include <algorithm>
#include <cerrno>
#include <cstring>
#include <exception>
#include <string>
#include <utility>

namespace BTyPort {

namespace {
// 標準 Serial Port Profile UUID。兩端協定固定。
constexpr char kSppUuid[] = "00001101-0000-1000-8000-00805f9b34fb";
constexpr char kProfilePath[] = "/org/btyport/fcitx";
constexpr char kProfileIface[] = "org.bluez.Profile1";
constexpr uint64_t kRetryInitialUs = 250000;
constexpr uint64_t kRetryMaxUs = 4000000;
constexpr unsigned int kMaxRetryAttempts = 12;

using SppWire::kMaxBuffer;
using SppWire::buildFrame;
}  // namespace

// org.bluez.Profile1：BlueZ 在有 SPP 連線進來時呼叫 NewConnection，把 RFCOMM fd 交給我們。
// Release 正常回覆；RequestDisconnection 同時關閉目前連線。
class BTyPortSpp::Profile
    : public fcitx::dbus::ObjectVTable<BTyPortSpp::Profile> {
 public:
  explicit Profile(BTyPortSpp* owner) : owner_(owner) {}

  // 簽章 "oha{sv}"：device path、RFCOMM fd、fd properties。
  // UnixFD 不可複製，必須以參考接；release() 取走所有權交給 owner 管理。
  // properties 我們用不到（滑鼠走 HID、只處理文字），忽略。
  void newConnection(
      fcitx::dbus::ObjectPath device, fcitx::UnixFD& fd,
      const std::vector<
          fcitx::dbus::DictEntry<std::string, fcitx::dbus::Variant>>&
      /*props*/) {
    int raw = fd.release();
    if (raw < 0) {
      return;
    }
    owner_->onNewConnection(raw, device.path());
  }

  void release() { owner_->onProfileReleased(); }
  // BlueZ 要求斷線：僅關閉與 device path 相符的連線，避免誤砍已取代舊裝置的新連線。
  void requestDisconnection(fcitx::dbus::ObjectPath device) {
    owner_->onRequestDisconnection(device.path());
  }

 private:
  BTyPortSpp* owner_;

  FCITX_OBJECT_VTABLE_METHOD(newConnection, "NewConnection", "oha{sv}", "");
  FCITX_OBJECT_VTABLE_METHOD(release, "Release", "", "");
  FCITX_OBJECT_VTABLE_METHOD(requestDisconnection, "RequestDisconnection", "o",
                             "");
};

BTyPortSpp::BTyPortSpp(fcitx::Instance* instance, uint16_t capabilities)
    : instance_(instance), capabilities_(capabilities) {
  bus_ = std::make_unique<fcitx::dbus::Bus>(fcitx::dbus::BusType::System);
  if (!bus_->isOpen()) {
    FCITX_WARN() << "[BTyPort] 連不上 system bus，SPP 直收停用";
    bus_.reset();
    return;
  }
  bus_->attachEventLoop(&instance_->eventLoop());

  profile_ = std::make_unique<Profile>(this);
  if (!bus_->addObjectVTable(kProfilePath, kProfileIface, *profile_)) {
    FCITX_WARN() << "[BTyPort] 註冊 Profile1 物件失敗，SPP 直收停用";
    profile_.reset();
    return;
  }

  // 監看 org.bluez 的 NameOwnerChanged（argumentMatch 已把 arg0 過濾成 org.bluez）：
  // 每次它取得 name（首次上線 / bluetoothd 重啟後重新上線）就重註冊 profile。一個機制
  // 同時解「IME 比 bluetoothd 早起」「bluetoothd 重啟遺忘所有 client 註冊」兩種坑。
  bluezWatchSlot_ = bus_->addMatch(
      fcitx::dbus::MatchRule("org.freedesktop.DBus", "/org/freedesktop/DBus",
                             "org.freedesktop.DBus", "NameOwnerChanged",
                             {"org.bluez"}),
      [this](fcitx::dbus::Message& msg) {
        std::string name, oldOwner, newOwner;
        msg >> name >> oldOwner >> newOwner;
        if (name == "org.bluez") {
          if (newOwner.empty()) {
            FCITX_INFO() << "[BTyPort] 偵測到 bluez 離線，重置 SPP profile 註冊狀態";
            bluezPresent_ = false;
            profileRegistered_ = false;
            nameHasOwnerSlot_.reset();
            registerSlot_.reset();
            registerRetryTimer_.reset();
          } else {
            FCITX_INFO() << "[BTyPort] 偵測到 bluez 上線，重新註冊 SPP profile";
            bluezPresent_ = true;
            profileRegistered_ = false;
            nameHasOwnerSlot_.reset();
            registerSlot_.reset();
            registerRetryTimer_.reset();
            retryDelayUs_ = kRetryInitialUs;
            retryAttempts_ = 0;
            registerProfile();
          }
        }
        return true;
      });
  // 比照 IBus：先確認 org.bluez 是否已有 owner，避免 bluetoothd 尚未啟動時
  // 無條件送出的 RegisterProfile 與 NameOwnerChanged 競態產生重複呼叫與 AlreadyExists 風暴。
  auto query = bus_->createMethodCall(
      "org.freedesktop.DBus", "/org/freedesktop/DBus",
      "org.freedesktop.DBus", "NameHasOwner");
  query << std::string("org.bluez");
  nameHasOwnerSlot_ = query.callAsync(
      5ULL * 1000000ULL, [this](fcitx::dbus::Message& reply) {
        if (reply.isError()) {
          FCITX_WARN() << "[BTyPort] 查詢 org.bluez 狀態失敗（改等 NameOwnerChanged）: "
                       << reply.errorName() << " " << reply.errorMessage();
          return true;
        }
        bool hasOwner = false;
        reply >> hasOwner;
        if (hasOwner && !bluezPresent_ && !profileRegistered_) {
          bluezPresent_ = true;
          retryDelayUs_ = kRetryInitialUs;
          retryAttempts_ = 0;
          registerRetryTimer_.reset();
          registerProfile();
        }
        return true;
      });
}

BTyPortSpp::~BTyPortSpp() {
  bluezPresent_ = false;
  registerRetryTimer_.reset();
  registerSlot_.reset();
  nameHasOwnerSlot_.reset();
  bluezWatchSlot_.reset();
  for (auto& [fd, conn] : conns_) {
    conn->writeDeadline.reset();
    conn->io.reset();
    ::close(fd);
  }
  conns_.clear();
  if (bus_ && profileRegistered_) {
    auto msg = bus_->createMethodCall(
        "org.bluez", "/org/bluez", "org.bluez.ProfileManager1", "UnregisterProfile");
    msg << fcitx::dbus::ObjectPath(kProfilePath);
    (void)msg.send();
    bus_->flush();
    profileRegistered_ = false;
  }
  // profile_ / bus_ 解構時自動取消註冊、斷開 bus。
}

void BTyPortSpp::onProfileReleased() {
  profileRegistered_ = false;
}

void BTyPortSpp::scheduleRegisterRetry() {
  if (!bluezPresent_ || retryAttempts_ >= kMaxRetryAttempts) {
    FCITX_WARN() << "[BTyPort] SPP profile 重試註冊已達上限或 bluez 離線，停止重試";
    return;
  }
  ++retryAttempts_;
  const uint64_t delayUs = retryDelayUs_;
  retryDelayUs_ = std::min(retryDelayUs_ * 2, kRetryMaxUs);
  try {
    registerRetryTimer_ = instance_->eventLoop().addTimeEvent(
        CLOCK_MONOTONIC, fcitx::now(CLOCK_MONOTONIC) + delayUs, 1000,
        [this](fcitx::EventSourceTime*, uint64_t) {
          auto* self = this;
          auto expired = std::move(self->registerRetryTimer_);
          if (self->bluezPresent_ && !self->profileRegistered_) {
            self->registerProfile();
          }
          return true;
        });
    registerRetryTimer_->setOneShot();
  } catch (const std::exception& ex) {
    FCITX_WARN() << "[BTyPort] 建立 RegisterProfile 重試計時器失敗: " << ex.what();
    registerRetryTimer_.reset();
  }
}

void BTyPortSpp::registerProfile() {
  if (!bus_ || !bluezPresent_) {
    return;
  }
  auto msg =
      bus_->createMethodCall("org.bluez", "/org/bluez",
                             "org.bluez.ProfileManager1", "RegisterProfile");
  msg << fcitx::dbus::ObjectPath(kProfilePath);
  msg << std::string(kSppUuid);

  std::vector<fcitx::dbus::DictEntry<std::string, fcitx::dbus::Variant>> opts;
  opts.emplace_back("Name",
                    fcitx::dbus::Variant(std::string("BTyPort Fcitx5")));
  opts.emplace_back("Role", fcitx::dbus::Variant(std::string("server")));
  // RequireAuthentication=True：強制連線經過配對認證+加密，只有已 bond 的裝置能連，
  // 擋掉未配對/偽冒裝置直接打開 channel 注入文字（本功能會把字串直送焦點視窗）。
  // RequireAuthorization=True：bonded 仍不夠——任何「配對過」的裝置（朋友傳檔配過的手機等）
  // 都不該能注入文字（焦點是終端機時 \n 等於執行指令）。開啟後 BlueZ 對「未標記 Trusted」
  // 的裝置會透過桌面藍牙 agent 跳授權提示（可記住）；已 Trusted 的裝置（正常從 PC 設定
  // 配對的就是）完全無感。等效 Windows Helper 的 AllowList + TrustPrompt，用 OS 內建機制
  // 達成。被拒時：bluetoothctl trust <MAC>。
  opts.emplace_back("RequireAuthorization", fcitx::dbus::Variant(true));
  opts.emplace_back("RequireAuthentication", fcitx::dbus::Variant(true));
  msg << opts;

  registerSlot_ = msg.callAsync(
      5ULL * 1000000ULL, [this](fcitx::dbus::Message& reply) {
        if (!bluezPresent_) {
          return true;
        }
        if (reply.isError()) {
          std::string err = reply.errorName();
          if (err == "org.bluez.Error.AlreadyExists") {
            if (profileRegistered_) {
              FCITX_INFO() << "[BTyPort] SPP profile 已存在（沿用）";
            } else {
              FCITX_INFO() << "[BTyPort] SPP profile 尚被舊實例佔用（AlreadyExists），排程重試註冊";
              scheduleRegisterRetry();
            }
          } else if (err == "org.freedesktop.DBus.Error.NoReply" ||
                     err == "org.freedesktop.DBus.Error.ServiceUnknown" ||
                     err == "org.freedesktop.DBus.Error.Timeout" ||
                     err == "org.bluez.Error.Failed") {
            FCITX_WARN() << "[BTyPort] RegisterProfile 暫時性失敗，排程重試: "
                         << err << " " << reply.errorMessage();
            scheduleRegisterRetry();
          } else {
            FCITX_WARN() << "[BTyPort] RegisterProfile 失敗（等下次上線重試）: "
                         << err << " " << reply.errorMessage();
          }
        } else {
          profileRegistered_ = true;
          retryDelayUs_ = kRetryInitialUs;
          retryAttempts_ = 0;
          registerRetryTimer_.reset();
          FCITX_INFO()
              << "[BTyPort] SPP profile 已註冊（UUID 1101），等手機連線";
        }
        return true;
      });
}

void BTyPortSpp::onNewConnection(int fd, std::string devicePath) {
  // 單連線設計：新連線一律頂掉所有既有連線。否則手機 BT 斷線重連、舊 RFCOMM fd
  // 還沒收到 EOF（半開）時，兩條 conn 會並存 → HELLO 各回一次 WELCOME、TEXT 被
  // commit 兩次（重複注入）。先全關再加新的，也縮小同時被多裝置連入的攻擊面。
  if (!conns_.empty()) {
    std::vector<int> stale;
    stale.reserve(conns_.size());
    for (auto& [oldFd, conn] : conns_) {
      stale.push_back(oldFd);
    }
    for (int oldFd : stale) {
      FCITX_INFO() << "[BTyPort] 新連線進入，關閉既有連線 (fd=" << oldFd << ")";
      closeConn(oldFd);
    }
  }

  int flags = ::fcntl(fd, F_GETFL, 0);
  if (flags < 0 || ::fcntl(fd, F_SETFL, flags | O_NONBLOCK) < 0) {
    FCITX_WARN() << "[BTyPort] 無法設定 nonblocking fd，拒絕連線";
    ::close(fd);
    return;
  }

  auto conn = std::make_unique<Conn>(capabilities_);
  conn->fd = fd;
  conn->devicePath = std::move(devicePath);
  Conn* raw = conn.get();
  try {
    conn->io = instance_->eventLoop().addIOEvent(
        fd, {fcitx::IOEventFlag::In, fcitx::IOEventFlag::Err, fcitx::IOEventFlag::Hup},
        [this, raw](fcitx::EventSourceIO* source, int readyFd, fcitx::IOEventFlags flags) {
          auto it = conns_.find(readyFd);
          if (it == conns_.end() || it->second->io.get() != source) return true;
          if (flags.test(fcitx::IOEventFlag::Err) || flags.test(fcitx::IOEventFlag::Hup)) {
            if (flags.test(fcitx::IOEventFlag::In)) {
              onReadable(raw, true);
              it = conns_.find(readyFd);
              if (it == conns_.end() || it->second->io.get() != source) return true;
            }
            closeConn(readyFd);
            return true;
          }
          if (flags.test(fcitx::IOEventFlag::Out) && !drainWrites(raw)) {
            closeConn(readyFd);
            return true;
          }
          if (flags.test(fcitx::IOEventFlag::In)) onReadable(raw);
          return true;
        });
  } catch (const std::exception& ex) {
    FCITX_WARN() << "[BTyPort] 無法加入 RFCOMM IO 事件，關閉連線 (fd=" << fd << "): " << ex.what();
    ::close(fd);
    return;
  }
  if (!conn->io) {
    FCITX_WARN() << "[BTyPort] addIOEvent 回傳空指標，關閉連線 (fd=" << fd << ")";
    ::close(fd);
    return;
  }
  conns_[fd] = std::move(conn);
  FCITX_INFO() << "[BTyPort] 手機已連線 (fd=" << fd << ")";
}

bool BTyPortSpp::writeFrame(Conn* conn, uint8_t type, const uint8_t* payload, size_t len) {
  if (!conn->replies.append(buildFrame(type, payload, len), fcitx::now(CLOCK_MONOTONIC))) {
    FCITX_WARN() << "[BTyPort] 回覆佇列已滿，關閉連線 (fd=" << conn->fd << ")";
    return false;
  }
  return drainWrites(conn);
}

bool BTyPortSpp::drainWrites(Conn* conn) {
  auto result = conn->replies.flush(
      [conn](const uint8_t* bytes, size_t length) {
        // RFCOMM is a socket; suppress SIGPIPE so EPIPE closes only this session.
        auto count = ::send(conn->fd, bytes, length, MSG_NOSIGNAL);
        return SppReplyQueue::WriteResult{count, count < 0 ? errno : 0};
      }, [] { return fcitx::now(CLOCK_MONOTONIC); });
  if (result == SppReplyQueue::FlushResult::Expired || result == SppReplyQueue::FlushResult::Failed) {
    FCITX_WARN() << "[BTyPort] 回覆未完整送出，關閉連線 (fd=" << conn->fd
                 << "): " << (result == SppReplyQueue::FlushResult::Expired ? "deadline" : "write error");
    return false;
  }
  return syncWriteEvents(conn);
}

bool BTyPortSpp::syncWriteEvents(Conn* conn) {
  try {
    fcitx::IOEventFlags flags{fcitx::IOEventFlag::In, fcitx::IOEventFlag::Err, fcitx::IOEventFlag::Hup};
    if (conn->replies.empty()) {
      conn->io->setEvents(flags);
      conn->writeDeadline.reset();
      return true;
    }
    conn->io->setEvents(flags | fcitx::IOEventFlag::Out);
    if (conn->writeDeadline) {
      conn->writeDeadline->setTime(conn->replies.deadline());
      conn->writeDeadline->setOneShot();
      return true;
    }
    const int fd = conn->fd;
    conn->writeDeadline = instance_->eventLoop().addTimeEvent(
        CLOCK_MONOTONIC, conn->replies.deadline(), 1000,
        [this, fd](fcitx::EventSourceTime* source, uint64_t) {
          auto it = conns_.find(fd);
          if (it == conns_.end() || it->second->writeDeadline.get() != source) return true;
          auto* current = it->second.get();
          if (fcitx::now(CLOCK_MONOTONIC) >= current->replies.deadline()) {
            FCITX_WARN() << "[BTyPort] 回覆寫入逾時，關閉連線 (fd=" << fd << ")";
            closeConn(fd);
            return true;
          }
          // Early timer: keep the original absolute deadline.
          if (!syncWriteEvents(current)) closeConn(fd);
          return true;
        });
    conn->writeDeadline->setOneShot();
    return true;
  } catch (const std::exception& ex) {
    FCITX_WARN() << "[BTyPort] 回覆事件來源失敗，關閉連線 (fd=" << conn->fd << "): " << ex.what();
    return false;
  }
}

void BTyPortSpp::onReadable(Conn* conn, bool drain) {
  const int fd = conn->fd;
  uint8_t tmp[4096];
  // Parse each bounded read before collecting more input. Otherwise a valid staged
  // transfer can exceed the framing buffer before any of its chunks are consumed.
  // Remaining readable data is dispatched again by the event loop unless draining on HUP/ERR.
  do {
    ssize_t n = ::read(fd, tmp, sizeof(tmp));
    if (n > 0) {
      conn->buf.insert(conn->buf.end(), tmp, tmp + n);
      if (conn->buf.size() > kMaxBuffer) {
        FCITX_WARN() << "[BTyPort] 收訊緩衝過大，斷線 (fd=" << fd << ")";
        closeConn(fd);
        return;
      }
      parseBuffer(conn);
      // Parsing can close and destroy conn.
      if (!drain) return;
      auto it = conns_.find(fd);
      if (it == conns_.end() || it->second.get() != conn) return;
      continue;
    }
    if (n == 0) {
      FCITX_INFO() << "[BTyPort] 手機斷線 (fd=" << fd << ")";
      closeConn(fd);
      return;
    }
    if (errno == EINTR) {
      if (!drain) return;
      continue;
    }
    if (errno == EAGAIN || errno == EWOULDBLOCK) return;
    FCITX_WARN() << "[BTyPort] read 失敗: " << std::strerror(errno);
    closeConn(fd);
    return;
  } while (drain);
}

void BTyPortSpp::parseBuffer(Conn* conn) {
  std::vector<SppWire::Frame> frames;
  if (!SppWire::takeFrames(conn->buf, frames)) {
    FCITX_WARN() << "[BTyPort] 封包損壞，關閉連線 (fd=" << conn->fd << ")";
    closeConn(conn->fd);
    return;
  }
  for (const auto& frame : frames) {
    const int fd = conn->fd;
    if (!dispatchFrame(conn, frame.type, frame.payload)) {
      closeConn(fd);
      return;  // closeConn destroys conn; never access it or acknowledge the suffix.
    }
  }
}

bool BTyPortSpp::dispatchFrame(Conn* conn, uint8_t type,
                               const std::string& payload) {
  return conn->textReceiver.dispatch(type, payload,
      [this](const std::string& text) {
        // Commit through the focused Fcitx context, independent of the active engine.
        auto* ic = instance_->mostRecentInputContext();
        if (ic == nullptr || !ic->hasFocus()) return false;
        ic->commitString(text);
        return true;
      },
      [this](uint8_t action, uint16_t count) {
        auto* ic = instance_->mostRecentInputContext();
        if (ic == nullptr || !ic->hasFocus()) return false;
        if (action == SppWire::kKeyActionBackspace) {
          if (ic->capabilityFlags().test(fcitx::CapabilityFlag::SurroundingText)) {
            ic->deleteSurroundingText(-static_cast<int>(count), count);
          } else {
            const fcitx::Key key(FcitxKey_BackSpace);
            for (uint16_t i = 0; i < count; ++i) {
              ic->forwardKey(key, false);
              ic->forwardKey(key, true);
            }
          }
          return true;
        }
        if (action == SppWire::kKeyActionEnter) {
          const fcitx::Key key(FcitxKey_Return);
          for (uint16_t i = 0; i < count; ++i) {
            ic->forwardKey(key, false);
            ic->forwardKey(key, true);
          }
          return true;
        }
        return false;
      },
      [this, conn](uint8_t replyType, const uint8_t* bytes, size_t length) {
        return writeFrame(conn, replyType, bytes, length);
      });
}

void BTyPortSpp::onRequestDisconnection(const std::string& devicePath) {
  // 收 fd 清單再關（closeConn 會 erase conns_，不能邊迭代邊刪）。
  // 僅關閉與 devicePath 相符的連線，避免舊裝置斷線通知誤砍已取代它的新連線。
  std::vector<int> fds;
  for (auto& [fd, conn] : conns_) {
    if (conn->devicePath == devicePath) {
      fds.push_back(fd);
    }
  }
  for (int fd : fds) {
    FCITX_INFO() << "[BTyPort] BlueZ 要求斷線，關閉連線 (fd=" << fd
                 << ", device=" << devicePath << ")";
    closeConn(fd);
  }
}

void BTyPortSpp::closeConn(int fd) {
  auto it = conns_.find(fd);
  if (it == conns_.end()) {
    return;
  }
  // 注意：closeConn 常從 onReadable（即該 fd 的 IO callback 本體）內被呼叫，這裡
  // io.reset() 等於「在 event source 自己的 callback 內銷毀該 source」。fcitx 的
  // event loop 對 source 釋放是延遲的（同 sd-event 語意），callback 回傳後才真正
  // free，故安全；且 callback 之後只有 `return true` 字面值、不再 deref 任何 capture。
  it->second->writeDeadline.reset();
  it->second->io.reset();  // 先移除 event source，再關 fd
  ::close(fd);
  conns_.erase(it);
}

}  // namespace BTyPort
