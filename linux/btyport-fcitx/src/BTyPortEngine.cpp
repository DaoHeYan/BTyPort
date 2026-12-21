#include "BTyPortEngine.h"

#include <fcitx-utils/log.h>

namespace BTyPort {

BTyPortEngine::BTyPortEngine(fcitx::Instance* instance) : instance_(instance) {
  // 載入即在背景啟動 SPP 直收（addon OnDemand=False，fcitx 開機就載）。
  spp_ = std::make_unique<BTyPortSpp>(instance_);
  FCITX_INFO() << "[BTyPort] engine 就緒（按鍵放行 + 背景文字注入）";
}

void BTyPortEngine::keyEvent(const fcitx::InputMethodEntry& /*entry*/,
                             fcitx::KeyEvent& /*keyEvent*/) {
  // 刻意什麼都不做：不 filterAndAccept → 按鍵原樣交給 app。
  // 這顆輸入法只負責「把手機文字 commit 進來」，鍵盤輸入完全放行（英文/布局）。
}

}  // namespace BTyPort

FCITX_ADDON_FACTORY(BTyPort::BTyPortEngineFactory);
