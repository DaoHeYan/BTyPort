// BTyPort Fcitx5 輸入法 addon。
//
// 這顆 engine 本身「不轉換任何按鍵」——實體鍵盤打字一律放行（= 英文/你的鍵盤布局），
// 它真正的工作是在背景把手機端送來的文字注入焦點視窗:
//   - BTyPortSpp：直接收 Bluetooth SPP（免外部 daemon）
// 收到文字走 commitString，免剪貼簿、不被輸入法攔。
//
// 用法：把作用中輸入法切到「BTyPort」→ PC 鍵盤打英文、手機中文照樣注入、HID 英文不變注音。
// 滑鼠走 Bluetooth HID。全程零 sudo（SPP 註冊與注入都在 user session）。
#ifndef SRC_BTYPORTENGINE_H_
#define SRC_BTYPORTENGINE_H_

#include <fcitx/addonfactory.h>
#include <fcitx/addonmanager.h>
#include <fcitx/inputmethodengine.h>
#include <fcitx/instance.h>

#include <memory>

#include "BTyPortSpp.h"

namespace BTyPort {

class BTyPortEngine : public fcitx::InputMethodEngine {
 public:
  explicit BTyPortEngine(fcitx::Instance* instance);

  // 唯一的純虛擬：這裡刻意「不處理」任何按鍵 → 全部放行給 app（英文/鍵盤布局）。
  void keyEvent(const fcitx::InputMethodEntry& entry,
                fcitx::KeyEvent& keyEvent) override;

 private:
  fcitx::Instance* instance_;
  std::unique_ptr<BTyPortSpp> spp_;  // 直收 SPP
};

class BTyPortEngineFactory : public fcitx::AddonFactory {
  fcitx::AddonInstance* create(fcitx::AddonManager* manager) override {
    return new BTyPortEngine(manager->instance());
  }
};

}  // namespace BTyPort

#endif  // SRC_BTYPORTENGINE_H_
