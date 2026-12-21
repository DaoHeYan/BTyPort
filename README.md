<img src="docs/icon.svg" alt="BTyPort icon" width="88" height="88" />

# BTyPort

**B**lue**t**ooth + **ty**pe + **Port** · [English](#btyport) | [繁體中文](#繁體中文)

Turn your Android phone into a Bluetooth (HID + SPP) keyboard, touchpad, and live text/voice input tool for other devices. Supports Windows, Linux, and Android (including Android TV & Google TV).

## Why BTyPort?

Phones already have fast, accurate voice dictation and great touch keyboards. For people who grew up typing on phones, using a phone directly is a much faster and more natural way to enter text on a computer — and when working with AI agents, there's no need to buy a dedicated gadget that's just a microphone with a couple of confirm/cancel buttons. Existing phone-to-PC typing tools, however, usually require a shared Wi-Fi network or make you compose text in a separate box and tap **Send**, which doesn't work offline or on isolated networks. BTyPort skips the network entirely and sends input directly over Bluetooth.

Early versions tried pure Bluetooth HID (with no software installed on the PC) by sending Traditional Chinese as Big5 `Alt + numpad` sequences. That worked in web browsers, but either did nothing or produced garbled text in desktop apps like Notepad and Microsoft Word. Standard non-PTP Bluetooth HID mice can't send touchpad gestures like smooth scrolling, horizontal scrolling, or pinch-to-zoom either.

BTyPort pairs standard Bluetooth HID with **Bluetooth SPP** (RFCOMM):

- **Reliable live typing across apps** — With a lightweight receiver on the target device, your phone's IME sends Unicode/CJK, voice dictation, and long text straight over SPP instead of relying on fragile keystroke emulation.
- **Extended touchpad gestures** — SPP adds smooth scrolling, horizontal scrolling, and two-finger pinch zoom that standard HID mouse reports cannot send.
- **Pure HID fallback** — Without a receiver installed, BTyPort still works out of the box as a standard Bluetooth HID keyboard, mouse, and media/TV remote.

## Key Features

- **Live Phone IME over Classic Bluetooth (No Internet Permission)**
  Type or dictate with your Android IME, or paste from the clipboard, straight to the connected device. Neither `app/` nor `receiver/` requests the `INTERNET` permission. Text transfers are staged in chunks with FNV-1a hash verification and injection acknowledgments.
- **Hybrid HID + SPP Touchpad**
  On non-PTP hosts such as Windows, pointer movement, clicks, and dragging stay on low-latency native Bluetooth HID (so elevated windows don't block the cursor via UIPI), while smooth/horizontal scrolling and pinch zoom run over SPP. Native PTP mode is also supported on hosts like Linux.
- **Zero-Install HID Fallback & Legacy Encodings**
  Works without any host receiver as a standard Bluetooth HID keyboard, mouse, and media/TV remote. For machines where installing software isn't an option, Settings also retains pure-HID encoding modes (`BIG5`, `GBK`, `Shift_JIS`, `EUC-KR`, `UNICODE (IBus)`, and Unicode Decimal).
- **Cross-Platform Receivers**
  Native receivers for Windows (single-file installer and portable build), Linux (Fcitx5 C++ addon and IBus Python engine, with an APT repository), and Android (receiver IME service).
- **14 UI Languages**
  The Android app, Android receiver, and Windows Helper support English, 繁體中文, 简体中文, 日本語, 한국어, Español, Français, Deutsch, Português, Italiano, Русский, Tiếng Việt, ไทย, and Bahasa Indonesia.

## Download

Prebuilt Android APKs (`app` and `receiver`), the Windows Helper installer and portable `.zip`, and Linux `.deb` packages are available on [**GitHub Releases**](../../releases). Debian/Ubuntu users can also install the Linux receivers via the [APT repository](linux/apt-repo/README.md).

## Modules

- **App** (`app/`) — Android sender: Bluetooth HID keyboard / mouse / consumer remote + SPP client
- **Protocol** (`protocol/`) — Shared Kotlin/JVM SPP wire protocol, capability negotiation, and content policy (used by `:app` and `:receiver`)
- **Receiver** (`receiver/`) — Android receiver `InputMethodService` + SPP server ([notes](receiver/README.md))
- **Helper** (`Helper/`) — Windows SPP receiver for Unicode text, smooth/horizontal scroll, touch/pinch injection, and media control ([setup & packaging](Helper/README.md), version **1.0.0**)
- **Linux Receivers** (`linux/`) — [Fcitx5 C++ addon](linux/btyport-fcitx/README.md), [IBus Python engine](linux/btyport-ibus/README.md), and [APT repository](linux/apt-repo/README.md)

## Requirements

- **Android sender (`app/`)**: Android 9+ (`minSdk 28`, `targetSdk 36`)
- **Android receiver (`receiver/`)**: Android 7.0+ (`minSdk 24`, `targetSdk 36`; device firmware must allow Classic Bluetooth SPP and third-party IMEs)
- **Windows Helper**: Windows 10 version 2004 (build 19041) or newer, x64 (self-contained `.NET` runtime included)
- **Linux receivers**: BlueZ with Fcitx5 or IBus
- Phone and target device paired over Classic Bluetooth

## Input Modes

- **SPP** — Active once the receiver handshake completes; IME text (including single printable ASCII characters) is sent over SPP. When the receiver advertises `editKeys` (bit 11, currently Windows Helper), IME Enter and Backspace also use `KEY_ACTION` (`0x0F`); otherwise (currently Linux and Android Receiver), they continue using HID keys.
- **BIG5** — `Alt + numpad` Big5 byte injection (Traditional Chinese Windows)
- **GBK / Shift_JIS / EUC-KR** — Pure-HID encoding modes for Simplified Chinese, Japanese, and Korean Windows system locales
- **UNICODE (IBus)** — `Ctrl+Shift+U` + hex codepoint (Linux IBus)
- **Unicode Decimal** — `Alt + numpad` decimal codepoint (Windows Rich Edit controls)

You can select the pure-HID encoding mode in Settings. The SPP switch on the main screen reflects whether the current host's SPP session is ready. Turning it off manually keeps SPP disconnected across screen rotations, and you can disable SPP permanently for specific devices in the device list.

For Windows installation, updates, and packaging, see the [Helper documentation](Helper/README.md).

## Documentation

- [Text delivery confirmation boundary](docs/text-delivery-boundary.md)
- [Shared protocol fixtures](protocol/fixtures/README.md)
- [ADR 0001: Documentation and timing evidence](docs/decisions/0001-documentation-and-timing-evidence.md)

## Contributing

Bug reports, feedback, and feature ideas are always welcome via Issues. Because BTyPort is maintained as a single-author project, external pull requests aren't accepted directly — if you run into a bug or would like to see a change, please open an Issue instead.

## Support

If BTyPort is useful to you, you can support its development on [**Ko-fi**](https://ko-fi.com/daoheyan).

## License

Copyright (c) 2026 DaoHeYan.
Licensed under the [GNU General Public License v3.0](LICENSE) (GPL-3.0).

---

## 繁體中文

把 Android 手機當成其他裝置的藍牙（HID + SPP）鍵盤、觸控板與文字／語音即時輸入工具。支援 Windows、Linux 及 Android（含 Android TV 與 Google TV）。

### 開發初衷

手機有方便且成熟的語音辨識、觸控鍵盤，我認為直接拿來輸入，能讓手機原住民更流暢地在電腦打字；這樣在使用 AI agent 時，根本就不用買那種「一顆麥克風配幾個確認／取消鍵」的專屬小硬體。但市面上的手機連電腦打字工具，大多需要連上同一個 Wi-Fi，或是得先在獨立的輸入框裡打好字再按「傳送」，遇到沒有網路、區網隔離的環境就無法使用，所以做了這個 App。

早期版本曾嘗試電腦端完全不裝程式，純靠藍牙 HID 送出 Big5 的 `Alt + 數字鍵` 來打繁體中文。這種做法在瀏覽器裡可行，但在記事本、Word 等桌面軟體會變成亂碼（不支援）；此外，標準藍牙 HID 滑鼠（非 PTP）也無法支援觸控板的平滑捲動、水平捲動與雙指縮放。

因此 BTyPort 採用 **標準藍牙 HID 搭配藍牙 SPP（RFCOMM）** 的做法：

- **跨軟體穩定輸入文字**：目標裝置裝上輕量接收端後，手機輸入法的文字與語音會直接走 SPP 傳送，中文／Unicode 與長文都能穩定輸入，不受模擬按鍵的相容性限制。
- **完整的觸控板手勢**：由 SPP 補上標準 HID 滑鼠做不到的平滑捲動、水平捲動與雙指縮放。
- **不裝接收端也能用**：目標裝置未安裝接收端時，會自動退回標準藍牙 HID 模式，直接當作一般藍牙鍵盤、滑鼠與媒體／電視遙控器。

### 主要功能

- **手機輸入法藍牙直連（無須網路權限）**
  直接用手機鍵盤、語音輸入或剪貼簿打字到目標裝置。`app/` 與 `receiver/` 皆未申請 `INTERNET` 權限；文字會分段傳送，並檢查 FNV-1a 雜湊、確認接收端完成注入。
- **HID + SPP 混合觸控板**
  在 Windows 等非 PTP 環境下，游標移動、點擊與拖曳走原生藍牙 HID，延遲低且不會被系統管理員視窗（UIPI）擋住；平滑／水平捲動與雙指縮放則走 SPP。Linux 等環境也支援原生 PTP 觸控板模式。
- **純 HID 備援模式與多語系編碼**
  不裝接收端即可當作標準藍牙鍵盤、滑鼠與媒體／電視遙控器；若目標電腦無法安裝軟體，設定中也保留多種純 HID 編碼模式（`BIG5`、`GBK`、`Shift_JIS`、`EUC-KR`、`UNICODE (IBus)`、十進位 Unicode）。
- **跨平台接收端**
  提供 Windows Helper（單檔安裝包與免安裝版）、Linux 輸入法接收端（Fcitx5 C++ 附加元件、IBus Python 引擎與 APT 套件庫），以及 Android 接收端輸入法服務。
- **內建 14 種介面語言**
  Android 發送端、Android 接收端與 Windows Helper 皆支援繁體中文、English、简体中文、日本語、한국어、Español、Français、Deutsch、Português、Italiano、Русский、Tiếng Việt、ไทย、Bahasa Indonesia。

### 下載與安裝

打包好的 Android APK（發送端與接收端）、Windows Helper 安裝包／免安裝版，以及 Linux `.deb` 套件皆可在 [**GitHub Releases**](../../releases) 下載；Debian / Ubuntu 使用者也可透過 [APT 套件庫](linux/apt-repo/README.md) 安裝 Linux 接收端。

### 專案模組

- **App**（`app/`）— Android 發送端：藍牙 HID 鍵盤／滑鼠／媒體遙控器 + SPP client
- **Protocol**（`protocol/`）— `:app` 與 `:receiver` 共用的 Kotlin/JVM SPP 傳輸協定、功能交握與字元過濾規則
- **Receiver**（`receiver/`）— Android 接收端 `InputMethodService` + SPP server（[說明](receiver/README.md)）
- **Helper**（`Helper/`）— Windows 端 SPP 接收程式，負責 Unicode 文字、平滑／水平捲動、觸控縮放注入與媒體控制（[安裝與打包說明](Helper/README.md)，目前版本 **1.0.0**）
- **Linux Receivers**（`linux/`）— [Fcitx5 C++ 附加元件](linux/btyport-fcitx/README.md)、[IBus Python 引擎](linux/btyport-ibus/README.md)與 [APT 套件庫](linux/apt-repo/README.md)

### 系統需求

- **Android 發送端（`app/`）**：Android 9 以上（`minSdk 28`、`targetSdk 36`）
- **Android 接收端（`receiver/`）**：Android 7.0 以上（`minSdk 24`、`targetSdk 36`；裝置韌體需開放傳統藍牙 SPP 與第三方輸入法）
- **Windows Helper**：Windows 10 2004（build 19041）以上、x64（已內含 `.NET` 執行環境，無須額外安裝）
- **Linux 接收端**：BlueZ 搭配 Fcitx5 或 IBus
- 手機與目標裝置需先完成傳統藍牙（Classic Bluetooth）配對

### 輸入模式

- **SPP** — 與接收端完成交握後自動啟用，輸入法送出的文字（含一般單一英數符號 ASCII）皆走 SPP。若接收端支援 `editKeys`（bit 11，目前為 Windows Helper），輸入法的 Enter 與 Backspace 也會改走 `KEY_ACTION`（`0x0F`）；其餘接收端（目前為 Linux 與 Android Receiver）則維持使用 HID 按鍵。
- **BIG5** — 以 `Alt + 數字鍵` 送出 Big5 byte（繁體中文 Windows）
- **GBK / Shift_JIS / EUC-KR** — 對應簡體中文、日文、韓文 Windows 系統語系的純 HID 編碼模式
- **UNICODE (IBus)** — `Ctrl+Shift+U` + 十六進位 Unicode code point（Linux IBus）
- **Unicode 十進位** — 以 `Alt + 數字鍵` 送出十進位 Unicode code point（Windows Rich Edit 控制項）

純 HID 編碼模式可在設定中切換。主畫面的 SPP 開關會顯示目前裝置的 SPP 是否已連線就緒；手動關掉後，旋轉螢幕也不會自己重連。若要針對特定裝置永久停用 SPP，可在裝置清單裡個別設定。

Windows 端的安裝、更新與打包方式請參閱 [Helper 說明](Helper/README.md)。

### 相關文件

- [文字傳送的確認邊界](docs/text-delivery-boundary.md)
- [共用協定測試 fixture](protocol/fixtures/README.md)
- [ADR 0001：文件與等待時間驗證決策](docs/decisions/0001-documentation-and-timing-evidence.md)

### 問題回報與貢獻

遇到 bug 或有任何想法與建議，都很歡迎開 Issue 回報討論。本專案目前由個人獨立開發維護，暫不收外部 Pull Request；有問題或需求請直接開 Issue 提出。

### 贊助支持

如果 BTyPort 對你有幫助，歡迎透過 [**Ko-fi**](https://ko-fi.com/daoheyan) 支持後續開發與維護。

### 授權

Copyright (c) 2026 DaoHeYan.
以 [GNU General Public License v3.0](LICENSE)（GPL-3.0）授權釋出。
