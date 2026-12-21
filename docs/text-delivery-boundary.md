# 文字傳送的確認邊界

2026-10-18 起 SPP 文字模式的單字元可印 ASCII 也走 SPP，不以 HID 實體鍵替代；Enter／Backspace 仍是有序 HID 操作。editor 在儲存本機文字、composing、游標與遠端鏡像之前將 CRLF／CR 正規化為 LF。這不放寬 Helper 的其他控制／格式字元拒絕，也不保證電腦已有組字時的 Enter／Backspace 行為。

2026-11-14 Step 2 起以 `KEY_ACTION` (`0x0F`) / `KEY_ACTION_RESULT` (`0x10`) 取代 `HID_WATCH` (`0x0D`) / `HID_WATCH_RESULT` (`0x0E`) 與能力位元 bit 10：`0x01`、`0x04`、`0x0D`、`0x0E` 與能力位元 4／9／10 均已退役且不再重用。WELCOME bit 11 (`0x0800`, `editKeys`) 宣告主機支援 SPP 編輯鍵，僅對端宣告時由手機發送 `KEY_ACTION`；WELCOME bit 12 (`0x1000`, `fineScroll`) 宣告主機支援 TOUCH state 7 高解析捲動；未宣告 bit 11 的主機、純 HID 模式與手機螢幕上的實體按鍵列維持 HID。Windows Helper 回 `0x19EF`（無觸控初始化時 `0x19E7`），Linux (`0x0021`) 與 Android Receiver (`0x00A1`) 已實作 `KEY_ACTION` 處理程式但暫不宣告 bit 11（原因見下節）。新 APK 須搭配同版 Helper；接收端拒絕內容或注入錯誤時，Linux 中斷 session，Windows 與 Android Receiver 依下述 status 1 回報；手機收到失敗或逾時後停止該 IME session 的排隊指令，直到使用者重新開啟鍵盤。

手機只接受 v1 major 且達到基線的 WELCOME；未含 maxRecv 的 4-byte 格式仍可握手。READY 只代表握手完成；Helper 與 Receiver 在 `HELLO` 握手完成前僅允許 `PING`（握手前的 `TEXT_*`／`TOUCH`／`CONTROL`／`KEY_ACTION` 及任意長度的重複 `HELLO` 皆會關閉連線）。TOUCH 依 touchInject／scroll／pinch bit 與封包 state 決定是否可送，未知 state／不完整封包會拒絕。

IME editor 保存本次輸入的遠端尾端鏡像；本機游標可移動，但遠端 caret 維持在已鏡像文字的尾端。中間區段替換會退掉差異尾段、送新內容及原 suffix，不能只退 selection 的長度。退格數按 Unicode code point 算，不切 UTF-16 surrogate pair；host 實際 Backspace 可能按 grapheme／IME 組字刪除，仍須逐編輯器驗證。這份鏡像不是讀取 PC 文件，不涵蓋外部編輯／焦點移動或未確認的文字；Bridge 的 owner／失敗閘門維持原確認界線。raw Enter 後清除此段歷史，避免後續重寫跨越換行。

長按手機鍵盤按鈕可清除本機輸入歷史，後續從電腦目前游標輸入。輸入模式變動、鍵盤失焦關閉或 Activity 銷毀時，Bridge 失效舊 InputConnection generation，取消該 IME context 的工作，丟棄 View 保存的舊 connection，再按需要 restartInput；一般實體按鍵／手勢工作仍使用原 lifetime。取消中 release 保留原 HID ticket。SPP 已送出文字取消仍可能只有部分收件，不能回滾或自動重送。清除歷史不讀取也不校正 PC 游標；外部實體鍵盤／滑鼠或目標程式自動修改仍須使用者主動清除。普通 IME 候選替換不觸發此清理。

Windows Helper、Linux IBus 與 Fcitx 都宣告 staged text。所有文字（含短文字）都使用帶 ID 的確認，將一筆文字視為一個傳輸單位；對端 payload 上限不足 16 bytes 時手機不送文字：

| Frame | Payload（big-endian） | 用途 |
| --- | --- | --- |
| `TEXT_BEGIN` `0x09` | `id:u32, length:u32, fnv1a64:u64` | 宣告完整 UTF-8 長度與雜湊 |
| `TEXT_CHUNK` `0x0A` | `id:u32, offset:u32, bytes` | 依序暫存；每個 payload 不超過 WELCOME 的 `maxRecv` |
| `TEXT_COMMIT` `0x0B` | `id:u32` | 收齊後才驗證並嘗試注入 |
| `TEXT_RESULT` `0x0C` | `id:u32, status:u8` | `0` 表示接收端注入呼叫已完成；協商後 `1` 表示內容在注入前明確拒絕 |

接收端每條連線只保留一筆暫存，最多 256 KiB；每次收到 chunk 後超過 15 秒，下一個 frame 到達時會先丟棄逾期暫存。長度、offset、ID、雜湊或 UTF-8 不合法時會中斷連線，不注入也不回覆成功。文字內容拒絕只在宣告 bit 7 的 Windows Helper 以 status 1 回報，Linux 仍以斷線處理。若手機在 `COMMIT` 前取消佇列，未送出的 `COMMIT` 會被跳過；若 `COMMIT` 可能已送出，結果視為不明。

內容／未注入前拒絕：Windows Helper 宣告 WELCOME bit 7；手機只在原 request 捕獲 bit 7 時，才將匹配 ID 的 `TEXT_RESULT`／`KEY_ACTION_RESULT` status 1 視為「尚未呼叫或未實際注入任何原生事件」。Helper 只在文字內容驗證拒絕，或目標視窗於第一批 `SendInput` 即完全拒收（`sent == 0`，如 UIPI 高權限視窗）時回報 status 1，保留傳輸連線；手機重置本次 IME 緩衝與編輯狀態但不強行收合鍵盤，並在畫面內顯示完整折行警語，同時觸控板、實體按鍵與同一 transport 仍可繼續使用，使用者切換回一般視窗即可繼續輸入。部分送出（`sent > 0` 或跨批後段失敗）、native 呼叫其他失敗、逾時、斷線、未知 status、未宣告 bit 7 時的 status 1 仍屬不明，退休原 session，不重播。

手機端文字流程對單一 chunk 設 30 秒期限，多個 chunk 依 UTF-8 payload 長度將 deadline 從 90 秒線性延伸至最多 300 秒（`30s + ceil(KB) * 1.1s`，與 256 KiB 上限及 Windows 1 ms 計時器批次注入吞吐對齊）；命令入口最多等 305 秒。期限涵蓋文字 mutex 等待、所有分段與確認。staged 文字取消或逾時都會在文字 mutex 解鎖前關閉原 session，不自動重送未知結果的文字。

單段文字的兩端期限刻意不對稱：手機只等 30 秒，Helper 對任何 staged 文字的注入期限最少 90 秒。若單段文字在 Helper 端的注入落在 30～90 秒之間，手機會先判定結果不明並關閉 SPP，Helper 再因讀到 EOF 取消剩餘注入；已注入的部分不會回滾或重送。這是為了不讓短命令變成 90 秒的等待，不是遺漏。

Helper 以獨立 reader 讀取並即時回覆 PING，以兩條背景 worker 分離執行：一條依序執行文字（含 `timeBeginPeriod(1)` 降低跨批 sleep 延遲）、CONTROL 與 `KEY_ACTION`（64 筆／512 KiB 上限），另一條專用 worker 依序處理 `TOUCH`（256 筆上限），並在每筆文字／`KEY_ACTION` 開始前先等待當下已入列的指標事件完成，兼顧送字前的滑鼠點擊順序與長文注入期間持續移動觸控板不斷線；writer 互斥防止 PONG 與 `TEXT_RESULT` / `KEY_ACTION_RESULT` bytes 交錯。PONG 不確認任何輸入，成功結果只在注入完成後送出。對宣告 bit 6（`0x0040`）的對端，手機在文字期間維持 PING／逾時檢查。

手機端與對端（宣告 bit 6 時）以入站接收作為對端存活依據：只有 reader 收到任何 frame 才代表對端仍正常回應，並重置心跳未回應計數與寬限；outbox 成功 flush 出非心跳 frame 的進展僅用來暫緩未回應計數（最多連續 3 個心跳間隔，約 10.5 秒），不將失敗計數歸零也不省略 `PING` 探針。即使對端死鎖但持續送出觸控板／媒體封包進本機緩衝區，寬限耗盡後仍會於連續三次未回應後觸發逾時斷線（高層上傳總期限仍由文字 deadline 管理）。

未宣告 bit 6 的 Linux 在事件迴圈內同步注入，PING 於注入後依序回覆；手機對它在文字期間暫停心跳逾時檢查。Helper 的 `_inputs` backlog 含 active command 上限 64 筆／512 KiB，`_touches` backlog 上限 256 筆；滿載關閉原 session，不丟棄單獨 UP 或重播。文字 native worker 依實際 payload 長度設 90～300 秒取消期限，並在斷線／關閉時取消及等待實際返回，再釋放輸入、socket 與同 peer 交接。原生呼叫若不返回，不能把 cancellation 當作完成。讀到 EOF 時尚未處理的佇列輸入會被取消，不保證注入。

成功的 `TEXT_RESULT` 只表示接收端的注入呼叫完成，**不表示目標程式已保存全部字元**。Windows 的 `SendInput` 會分批注入；Linux 的 IBus/Fcitx `commit_text`／`commitString` 也不提供目標編輯器的提交結果。staged 可避免「前幾個 frame 已注入、後幾個在傳輸中失敗」，但不能讓任意編輯器的輸入具有交易式回滾。`COMMIT` 後斷線或回覆遺失時不可自動重送或用退格回滾；使用者須先檢查對端內容。多行文字含可能觸發目標程式動作的換行，也不能視為原子操作。

Windows Helper 沒有可編輯目標／輸入焦點的拒絕檢查，注入使用當下 Windows 的全域輸入目標；切換前景或焦點可能改變後續字元的接收位置。暫時切換 en-US 並還原輸入法不等於固定收件視窗。實機測試的 scratch 前景 guard／nonce 許可只保護測試流程，沒有成為產品契約。

Windows Helper 對同一 peer 的新 socket 先取消前任，再等待舊注入、輸入法還原、input release 及 socket 清理實際返回，才處理新 session；連續替換也沿同一完成鏈等待。這防止同一手機的舊／新注入交錯，不能回滾已收到的舊文字，也不保證只有斷線、尚未建立 replacement 時便立即停止正在執行的 COMMIT。不同 peer 仍獨立執行，全域輸入的多手機仲裁尚未提供。

同 peer 的整個 TouchInjector 沿用到 replacement；mouse／contact／pinch UP 原生拒絕時保存原狀態，新 session 在 ReleaseInputs 成功前不處理輸入。Win32 真實拒絕矩陣仍待驗，不把 cleanup 返回當作所有 UP 已成功。

指標／媒體路由：媒體只讀 WELCOME bit 8；相對滑鼠 SPP 通道要求 touch bit 1、捲動要求 bit 2、縮放要求 bit 3；原生 PTP descriptor 不等於相對滑鼠。**非 PTP 描述符採混合路由**：相對指標移動、左右鍵、拖曳與點擊（`update()`／`click()`）走 `HID_MOUSE`（低延遲且不受 Windows UIPI `Win32Err=5` 阻擋）；`scrollFine()`（水平滾輪與 `WHEEL_DELTA` 120 平滑滾輪）與 `pinchBegin/Update/End()` 在對端宣告對應能力且未觸發 `pointer_fallback:hid` 時走 `SPP_MOUSE`（無 SPP 或 `pointer_fallback:hid` 期間 `scrollFine()` 回退 `HID_MOUSE`、`pinch*()` 停用）。純 PTP 描述符維持既有行為（對端宣告 `touchInject` 時走 `SPP_MOUSE`，否則 `HID_PTP`）。不額外加跨 HID／SPP 全域 ACK 屏障；「點擊 → SPP 文字」仍由 `OrderedMouseSink`＋`HidMouseSender.awaitRelease()`（`40ms`）排序。輸入通道必須匹配同一 HID 目的地及 ready SPP owner，舊手勢不沿替換連線續送。

2026-10-18 核心導航排序：方向／功能／快捷鍵及相對滑鼠按鍵不再取消前面的已接受文字。接受導航時退休舊 editor，保留前筆命令；原 FIFO 依序完成文字、導航 sender 工作、新 editor 文字。滑鼠 DOWN／拖曳／UP 保留原 owner，前筆失敗阻止新的 DOWN／文字，UP cleanup 仍可釋放原 owner；導航排隊 30 秒，容量 64 筆，未知結果不重播。無積壓時純移動不清鏡像。RemoteKeyBinder 的 Power／Home／Back／PlayPause 亦採有序路由快照，SPP 單發 UP 不多送 HID release；音量仍即時。原生 PTP 與外部焦點改變仍沿用既有取消邊界。

正常 HID 反註冊現在使用每次註冊獨立的清理觀測器；一般 callback owner 退休後只觀測清理，不恢復連線。2 秒內的匹配 false、實際平台呼叫返回及捕獲 proxy close 完成才能確認 RELEASED；拒絕／逾時／重新 true／緊急清理保持 UNKNOWN。回呼逾時不等於阻塞平台工作已完成，Service cleanup barrier 仍等實際工作返回。重註冊確認後保留原 500ms 相容等待，未知結果先關閉捕獲 proxy 再有界重取；不把固定等待當完成證據。

裝置清單切換先等 SPP 實際 close，再斷開原主機、套用目標描述符並重註冊，最後才連線；原 500ms 重註冊等待不變。SPP close 返回後驗證選擇 operation 與 Service Gate 的 RUNNING 世代；關閉、重選或取消不能續送舊連線。管理頁仍明確重註冊。2026-10-29 已撤回「觀測舊主機斷線後重用註冊」的優化，因硬體上從未走成。

實機已發現混合通道的限制：中文桌面 IME 與 CapsLock 同開時，SPP 字元收件正確，但候選替換的 HID Backspace 可集中晚到，越過後續 SPP 文字。手機 FIFO／sendReport 接受只保證本機排送，不能保證跨 HID 與 SPP 的主機實際編輯次序。此問題在宣告 `editKeys`（見下節 `KEY_ACTION`）的主機上改由同一條 SPP FIFO 處理。

### SPP 編輯鍵指令 (`KEY_ACTION`)

WELCOME bit 11（`0x0800`, `editKeys`）表示主機支援直接透過 SPP 執行 IME 產生的 Backspace 與 Enter，不經過 Bluetooth HID；bit 10（`HID_WATCH`）與 `0x0D`／`0x0E` 已退役移除。只有當對端於 `WELCOME` 宣告 bit 11 時，手機的 IME Backspace／Enter 才會改送 `KEY_ACTION`；未宣告 bit 11 的主機、純 HID 模式與螢幕按鍵列／遙控按鍵皆沿用 HID。

| Frame | Payload（big-endian） | 用途 |
| --- | --- | --- |
| `KEY_ACTION` `0x0F` | `id:u32 (!= 0), action:u8 (1=Backspace, 2=Enter), count:u16 (1..1024)` | 請求於目前目標依序注入退格或 Enter；超過 1024 次時手機自動分段依序送出 |
| `KEY_ACTION_RESULT` `0x10` | `id:u32, status:u8` | `0` 表示主機端編輯鍵呼叫已完成；`1` 表示在修改編輯器前已明確拒絕（限有效未修改目標前拒收，並保留傳輸連線） |
| `CONTROL` `0x03`（主機 → 手機） | UTF-8 `"pointer_fallback:hid"` | Windows Helper 於 `TEXT`／`KEY_ACTION`／`TOUCH` 遇到 UIPI `Win32Err=5` 時單向發出（400 ms 節流）；非 PTP 模式下指標移動／點擊／拖曳已固定走 `HID_MOUSE`，收到此訊號後 `scrollFine()` 暫時退回 `HID_MOUSE`、`pinch*()` 暫停 5 秒（或收到下筆 `status=0` 確認即復原 `SPP_MOUSE`） |

各端現況與已知邊界：

- **Windows Helper (`0x19EF`, 宣告 bit 11 與 bit 12；若 `InitializeTouchInjection` 失敗則改回 `0x19E7` 清除 `pinchZoom` bit 3)**：由 `SppSession` 的 `_inputs` worker 與 staged 文字同一 FIFO 依序呼叫 `TextInjector.InjectEditKey`（長文／多批注入期間以 `timeBeginPeriod(1)` 縮短批間 sleep 誤差），透過 `SendInput` 分批送出 `VK_BACK` (`0x08`)／`VK_RETURN` (`0x0D`) 與 `MapVirtualKey` 對應硬體掃描碼（不切換鍵盤配置），待 `SendInput` 全數完成後才回 `KEY_ACTION_RESULT` status `0`。另由獨立 `_touches` worker（256 筆上限）處理 `TOUCH` frame，即使長文注入耗時也不阻塞或擠爆 `_inputs`；滑鼠相對移動、按鍵與滾輪（`state 4/5/6/7`）不依賴 `InitializeTouchInjection`，觸控初始化失敗時仍可正常移動與點擊，僅停用原生觸控與雙指縮放。受 UIPI 限制，高權限（以系統管理員身分執行）視窗會讓第一批 `SendInput` 直接回傳 `0`（`Win32Err = 5`，完全未送出任何原生事件），此時 Helper 會對該筆 `TEXT` / `KEY_ACTION` 回覆 status `1` 並保留 SPP 連線（僅當部分送出或跨批後段失敗時才關閉連線，不誤發 ACK）；若 `TEXT` / `KEY_ACTION` / `TOUCH`（滑鼠或觸控事件）遇到 `Win32Err = 5`，Helper 也會以 `400ms` 節流送出 `CONTROL` `"pointer_fallback:hid"`，讓手機於非原生 PTP 模式下暫時改走系統核心層的 `HID_MOUSE`（5 秒逾時或下次文字／編輯鍵 `status == 0` 時恢復 `SPP_MOUSE`），並讓手機保持鍵盤開啟、僅以畫面內橫幅提示使用者切回一般視窗後繼續輸入。
  - **組字守護 (`ImmPreeditGuard`) 與現代 TSF 邊界**：`TextInjector.Inject` 改由 `ImmPreeditGuard` 透過 `GetGUIThreadInfo(0)` 查詢前景焦點視窗並對預設 IME 視窗送出 `WM_IME_CONTROL`（`IMC_GETOPENSTATUS` / `IMC_SETOPENSTATUS`），於注入前暫時關閉開啟中的桌面輸入法（於還原前留短暫輸入佇列排空延遲 `15ms`），不載入或切換系統鍵盤配置。對傳統 IMM32 程式（含 WinForms RichEdit + 微軟注音）可提交既有組字並防止吞字；惟跨行程 `WM_IME_CONTROL` 對純現代 Windows 11 TSF 程式（新記事本、Chrome、VS Code）可能靜默無效且不主動介入。`KEY_ACTION` 編輯鍵維持不調整 IME 狀態以避免閃爍；桌面鍵盤正處於組字中時，SPP 退格仍會先刪到進行中的桌面組字，屬可接受的既定邊界。中文完整選字替換與高權限視窗切回後的觸控板／鍵盤恢復仍須 Windows 實機持續驗證。
- **Linux IBus / Fcitx (`0x0021`, 暫不宣告 bit 11)**：兩端皆已實作 `KEY_ACTION` 處理與測試（偵測 `SurroundingText` 能力決定呼叫 `delete_surrounding_text`／`deleteSurroundingText` 或轉送 `BackSpace`/`Return`），但實機上 `delete_surrounding_text` 無回傳值、目標程式不支援時可能靜默失效卻仍回傳 status `0`，且轉送按鍵未帶硬體鍵碼（`keycode = 0`）。因此先維持 `0x0021` 讓手機續用確定可用的 HID 路徑，待真實桌面環境驗證後再開啟 bit 11。
- **Android Receiver (`0x00A1`, 暫不宣告 bit 11)**：已實作 `KEY_ACTION` 與 `ImeEditorBridge`／`EditorPolicy` 編輯鍵配送（Backspace 走 `deleteSurroundingTextInCodePoints`、單行動作欄走 `performEditorAction` 否則送 `KEYCODE_ENTER`）及單元測試；同樣待雙 Android 實機驗證後再宣告 bit 11。

`KEY_ACTION_RESULT` status `0` 與 `TEXT_RESULT` 相同，只代表主機端注入 API 已執行完畢，**不表示目標程式已完成存檔或更新畫面**；不得在有未完成 `staged` 文字交易期間穿插 `KEY_ACTION`。任何格式錯誤、`COMMIT`／結果順序錯誤或原生注入例外皆須關閉連線而不回報成功，防止手機端鏡像錯位。
