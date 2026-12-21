// BTyPort SPP 直收：在 Fcitx5 addon 進程內，透過 BlueZ 註冊一支 Serial Port
// Profile（RFCOMM, UUID 1101），收手機端送來的文字 frame，sanitize 後 commitString
// 給目前焦點視窗——**不需要任何外部 helper**。
//
// 設計：
//   手機 ──Bluetooth SPP──▶ BlueZ ──NewConnection(fd)──▶ 本類 ──commitString──▶ 焦點視窗
//   滑鼠/捲動走 Bluetooth HID（手機端自行路由），所以這裡只宣告/處理 TEXT，TOUCH 忽略。
//
// 權限：以一般使用者身分向 system D-Bus 的 BlueZ 註冊 profile 並取得 RFCOMM fd，
// 免 sudo、免 input group；文字注入仍由使用者的 Fcitx session 處理。
// 此功能獨立於任何輸入法引擎：以 OnDemand=False 的背景 addon 形式常駐，
// commitString 走 mostRecentInputContext，不限定當前作用中的輸入法。
#ifndef SRC_BTYPORTSPP_H_
#define SRC_BTYPORTSPP_H_

#include "SppReplyQueue.h"
#include "SppProtocol.h"
#include <fcitx-utils/dbus/bus.h>
#include <fcitx-utils/event.h>
#include <fcitx/instance.h>

#include <cstddef>
#include <cstdint>
#include <memory>
#include <string>
#include <unordered_map>
#include <vector>

namespace BTyPort {

class BTyPortSpp {
 public:
  explicit BTyPortSpp(fcitx::Instance* instance,
                      uint16_t capabilities = SppWire::kDefaultCapabilities);
  ~BTyPortSpp();

  BTyPortSpp(const BTyPortSpp&) = delete;
  BTyPortSpp& operator=(const BTyPortSpp&) = delete;

 private:
  // 一條 RFCOMM 連線的狀態：fd、device object path、收訊緩衝、IO 事件來源。
  struct Conn {
    explicit Conn(uint16_t capabilities) : textReceiver(capabilities) {}
    int fd = -1;
    std::string devicePath;
    std::vector<uint8_t> buf;
    std::unique_ptr<fcitx::EventSourceIO> io;
    std::unique_ptr<fcitx::EventSourceTime> writeDeadline;
    SppReplyQueue replies;
    SppTextReceiver textReceiver;
  };

  // org.bluez.Profile1 的 D-Bus 物件（定義在 .cpp）。
  class Profile;

  void registerProfile();
  void onProfileReleased();
  void scheduleRegisterRetry();
  void onNewConnection(int fd, std::string devicePath);  // 由 Profile::newConnection 轉進來，已取得 fd 所有權
  void onRequestDisconnection(const std::string& devicePath);  // BlueZ 要求斷線 → 僅關閉相符 device 的連線
  void onReadable(Conn* conn, bool drain = false);
  bool writeFrame(Conn* conn, uint8_t type, const uint8_t* payload, size_t len);
  bool drainWrites(Conn* conn);
  bool syncWriteEvents(Conn* conn);
  void parseBuffer(Conn* conn);
  bool dispatchFrame(Conn* conn, uint8_t type, const std::string& payload);
  void closeConn(int fd);

  fcitx::Instance* instance_;
  uint16_t capabilities_;
  bool profileRegistered_ = false;
  bool bluezPresent_ = false;
  uint64_t retryDelayUs_ = 250000;
  unsigned int retryAttempts_ = 0;
  std::unique_ptr<fcitx::dbus::Bus> bus_;
  std::unique_ptr<Profile> profile_;
  std::unique_ptr<fcitx::dbus::Slot> registerSlot_;
  std::unique_ptr<fcitx::dbus::Slot> nameHasOwnerSlot_;
  std::unique_ptr<fcitx::dbus::Slot> bluezWatchSlot_;  // 監看 org.bluez 上線重註冊
  std::unique_ptr<fcitx::EventSourceTime> registerRetryTimer_;
  std::unordered_map<int, std::unique_ptr<Conn>> conns_;
};

}  // namespace BTyPort

#endif  // SRC_BTYPORTSPP_H_
