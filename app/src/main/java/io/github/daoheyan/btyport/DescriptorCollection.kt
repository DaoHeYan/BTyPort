package io.github.daoheyan.btyport

import android.bluetooth.BluetoothHidDeviceAppSdpSettings

object DescriptorCollection {

    // 定義報告 ID (必須與 MainActivity 和 MouseReport 裡用的一樣)
    const val MOUSE_ID: Byte = 2
    const val KEYBOARD_ID: Byte = 8
    const val CONSUMER_ID: Byte = 3

    // --- Precision Touchpad (PTP / Windows Precision Touchpad) ---
    // 手機呈現一個合規的精密觸控板 → Linux hid-multitouch 綁定 → libinput 原生手勢。
    const val TOUCHPAD_ID: Byte = 4          // PTP input report
    const val FEATURE_CONTACT_MAX_ID: Byte = 6   // Feature: Contact Count Maximum
    const val FEATURE_INPUT_MODE_ID: Byte = 7    // Feature: Input Mode（host SET=3 切多點）
    const val PTP_CONTACT_COUNT = 2          // 同時追蹤幾指（2 = 支援 Linux 原生兩指手勢）
    // 註：曾把描述符砍到 184B（count=1）驗證「秒斷」是否描述符過長造成——結果照樣秒斷，
    // 證明大小不是主因，故維持 2。
    const val PTP_LOGICAL_MAX_X = 3000       // X 邏輯範圍 0..3000
    const val PTP_LOGICAL_MAX_Y = 2000       // Y 邏輯範圍 0..2000
    // 宣告的實體尺寸（Unit Exponent -2、cm）。這是 libinput 的觸控板「調速旋鈕」：宣告愈大，
    // 同一段手指滑動 libinput 算到的 mm 愈多 → 游標移動愈快（靈敏度愈高）。1000=10cm=100mm。
    const val PTP_PHYS_MAX_X = 1500          // ≈150mm（400→1000→1500 再調高靈敏度＋增加單次滑動 reach）
    const val PTP_PHYS_MAX_Y = 1020          // ≈102mm
    // 每 contact 6 bytes：[Tip|Confidence|pad][ContactId][X lo][X hi][Y lo][Y hi]
    // footer：[Contact Count][Button]（Scan Time 已移除以縮短描述符）
    const val PTP_REPORT_LEN = PTP_CONTACT_COUNT * 6 + 2  // = 14

    // 鍵盤 collection（Report ID 8）拆成三段：head（modifier+reserved 輸入）、led（CapsLock/
    // NumLock 燈號的 Output 報告）、keys（6-key 陣列輸入 + End Collection）。
    // 一般 combo 用完整版；PTP 模式用「無 LED」精簡版省 18 bytes，讓 鍵盤+PTP 壓進 SDP 上限。
    private val keyboardHead = byteArrayOf(
        0x05.toByte(), 0x01.toByte(),       // Usage Page (Generic Desktop)
        0x09.toByte(), 0x06.toByte(),       // Usage (Keyboard)
        0xA1.toByte(), 0x01.toByte(),       // Collection (Application)
        0x85.toByte(), KEYBOARD_ID,         //   Report ID (8)
        0x05.toByte(), 0x07.toByte(),       //   Usage Page (Key Codes)
        0x19.toByte(), 0xE0.toByte(),       //   Usage Minimum (224)
        0x29.toByte(), 0xE7.toByte(),       //   Usage Maximum (231)
        0x15.toByte(), 0x00.toByte(),       //   Logical Minimum (0)
        0x25.toByte(), 0x01.toByte(),       //   Logical Maximum (1)
        0x75.toByte(), 0x01.toByte(),       //   Report Size (1)
        0x95.toByte(), 0x08.toByte(),       //   Report Count (8)
        0x81.toByte(), 0x02.toByte(),       //   Input (Data, Variable, Absolute) - Modifier byte
        0x95.toByte(), 0x01.toByte(),       //   Report Count (1)
        0x75.toByte(), 0x08.toByte(),       //   Report Size (8)
        0x81.toByte(), 0x01.toByte()        //   Input (Constant) - Reserved byte
    )

    // LED 輸出報告（CapsLock/NumLock 燈號同步）。手機鍵盤沒有實體燈，PTP 模式可砍掉省 18B。
    private val keyboardLed = byteArrayOf(
        0x95.toByte(), 0x05.toByte(),       //   Report Count (5) - LED bits
        0x75.toByte(), 0x01.toByte(),       //   Report Size (1)
        0x05.toByte(), 0x08.toByte(),       //   Usage Page (LEDs)
        0x19.toByte(), 0x01.toByte(),       //   Usage Minimum (1)
        0x29.toByte(), 0x05.toByte(),       //   Usage Maximum (5)
        0x91.toByte(), 0x02.toByte(),       //   Output (Data, Variable, Absolute)
        0x95.toByte(), 0x01.toByte(),       //   Report Count (1)
        0x75.toByte(), 0x03.toByte(),       //   Report Size (3)
        0x91.toByte(), 0x01.toByte()        //   Output (Constant) - LED padding
    )

    // key array 範圍擴到 0x81（原 101/0x65）→ 多涵蓋鍵盤頁的 Mute(0x7F)/Volume Up(0x80)/
    // Volume Down(0x81)。Logical Max 129>127 需用 16-bit 形式（0x26），+1 byte。Linux kernel
    // 會把這些 usage 對映成 KEY_MUTE/VOLUMEUP/VOLUMEDOWN → PTP 模式（無 Consumer collection）
    // 也能用音量鍵。（Windows 對鍵盤頁音量支援不可靠，那邊仍建議用 Consumer/系統音量。）
    private val keyboardKeys = byteArrayOf(
        0x95.toByte(), 0x06.toByte(),       //   Report Count (6) - Key codes
        0x75.toByte(), 0x08.toByte(),       //   Report Size (8)
        0x15.toByte(), 0x00.toByte(),       //   Logical Minimum (0)
        0x26.toByte(), 0x81.toByte(), 0x00.toByte(), // Logical Maximum (129) — 16-bit
        0x05.toByte(), 0x07.toByte(),       //   Usage Page (Key Codes)
        0x19.toByte(), 0x00.toByte(),       //   Usage Minimum (0)
        0x29.toByte(), 0x81.toByte(),       //   Usage Maximum (129)
        0x81.toByte(), 0x00.toByte(),       //   Input (Data, Array)
        0xC0.toByte()                       // End Collection (Keyboard)
    )

    // 完整鍵盤（含 LED 輸出報告）：一般 combo 用。
    private val keyboardCollection = keyboardHead + keyboardLed + keyboardKeys

    // 精簡鍵盤（無 LED 輸出報告，省 18B）：PTP 模式的「鍵盤+PTP」用，壓進 SDP 上限。
    private val keyboardCollectionNoLed = keyboardHead + keyboardKeys

    // 標準 combo：鍵盤 (ID 8) + 消費者控制 (ID 3) + 滑鼠 (ID 2)。PTP 關時用這份。
    val MOUSE_KEYBOARD_COMBO = keyboardCollection + byteArrayOf(
        // -------------------------------------------------
        // 消費者控制 (Report ID: 3) -> 16-bit Array
        // 改用 Array 格式可以大幅提升在 Android 7 等舊系統上的相容性
        // -------------------------------------------------
        0x05.toByte(), 0x0C.toByte(),       // Usage Page (Consumer)
        0x09.toByte(), 0x01.toByte(),       // Usage (Consumer Control)
        0xA1.toByte(), 0x01.toByte(),       // Collection (Application)
        0x85.toByte(), CONSUMER_ID,         //   Report ID (3)
        0x15.toByte(), 0x00.toByte(),       //   Logical Minimum (0)
        0x26.toByte(), 0xFF.toByte(), 0x03.toByte(), //   Logical Maximum (1023)
        0x19.toByte(), 0x00.toByte(),       //   Usage Minimum (0)
        0x2A.toByte(), 0xFF.toByte(), 0x03.toByte(), //   Usage Maximum (1023)
        0x75.toByte(), 0x10.toByte(),       //   Report Size (16)
        0x95.toByte(), 0x01.toByte(),       //   Report Count (1)
        0x81.toByte(), 0x00.toByte(),       //   Input (Data, Array, Absolute)
        0xC0.toByte(),                      // End Collection

        // -------------------------------------------------
        // 滑鼠設定 (Report ID: 2)
        // -------------------------------------------------
        0x05.toByte(), 0x01.toByte(),       // Usage Page (Generic Desktop)
        0x09.toByte(), 0x02.toByte(),       // Usage (Mouse)
        0xA1.toByte(), 0x01.toByte(),       // Collection (Application)
        0x85.toByte(), MOUSE_ID,            //   Report ID (2)
        0x09.toByte(), 0x01.toByte(),       //   Usage (Pointer)
        0xA1.toByte(), 0x00.toByte(),       //   Collection (Physical)

        // 按鍵 (3個按鍵: 左、右、中)
        0x05.toByte(), 0x09.toByte(),       //   Usage Page (Button)
        0x19.toByte(), 0x01.toByte(),       //   Usage Minimum (Button 1)
        0x29.toByte(), 0x03.toByte(),       //   Usage Maximum (Button 3)
        0x15.toByte(), 0x00.toByte(),       //   Logical Minimum (0)
        0x25.toByte(), 0x01.toByte(),       //   Logical Maximum (1)
        0x95.toByte(), 0x03.toByte(),       //   Report Count (3)
        0x75.toByte(), 0x01.toByte(),       //   Report Size (1)
        0x81.toByte(), 0x02.toByte(),       //   Input (Data, Variable, Absolute)

        // 按鍵填充 (補滿 1 Byte)
        0x95.toByte(), 0x01.toByte(),       //   Report Count (1)
        0x75.toByte(), 0x05.toByte(),       //   Report Size (5)
        0x81.toByte(), 0x03.toByte(),       //   Input (Constant, Variable, Absolute)

        // X 軸移動 (1 Byte)
        0x05.toByte(), 0x01.toByte(),       //   Usage Page (Generic Desktop)
        0x09.toByte(), 0x30.toByte(),       //   Usage (X)
        0x15.toByte(), 0x81.toByte(),       //   Logical Minimum (-127)
        0x25.toByte(), 0x7F.toByte(),       //   Logical Maximum (127)
        0x75.toByte(), 0x08.toByte(),       //   Report Size (8)
        0x95.toByte(), 0x01.toByte(),       //   Report Count (1)
        0x81.toByte(), 0x06.toByte(),       //   Input (Data, Variable, Relative)

        // Y 軸移動 (1 Byte)
        0x09.toByte(), 0x31.toByte(),       //   Usage (Y)
        0x81.toByte(), 0x06.toByte(),       //   Input (Data, Variable, Relative)

        // 滾輪 (1 Byte)
        0x09.toByte(), 0x38.toByte(),       //   Usage (Wheel)
        0x15.toByte(), 0x81.toByte(),       //   Logical Minimum (-127)
        0x25.toByte(), 0x7F.toByte(),       //   Logical Maximum (127)
        0x81.toByte(), 0x06.toByte(),       //   Input (Data, Variable, Relative)

        0xC0.toByte(),                      //   End Collection (Physical)
        0xC0.toByte()                       // End Collection (Application)
    )

    // PTP 模式描述符：精簡鍵盤（無 LED）+ 精密觸控板（取代滑鼠），≈247B（實測天花板 [247,256)）。
    // 為壓進 Android SDP 上限連砍：拿掉滑鼠/消費鍵、鍵盤 LED 輸出報告(-18B)、PTP 的 Scan Time
    //(-26B)、每指冗餘全域宣告(-10B)；鍵盤 key array 範圍擴到 0x81(+1B) 換得鍵盤頁音量鍵。
    // physical 實體尺寸（靈敏度）保留。鍵盤保留 → PTP 模式下實體鍵盤（含 raw 快捷鍵 + 音量）照常可用。
    // get() 延後計算避免 init 順序坑。
    val KEYBOARD_PTP: ByteArray get() = keyboardCollectionNoLed + ptpCollection()

    // 純 PTP（不含鍵盤）。保留備用/測試；目前 PTP 模式用 KEYBOARD_PTP。
    val PTP_ONLY: ByteArray get() = ptpCollection()

    // ====== Precision Touchpad collection（Report ID 4）======
    // 程式化組裝：N 個 Finger Logical Collection（重複同一塊）+ footer + 兩個 Feature。
    // 用 b(...) 收斂 .toByte()，免手打出錯。寬欄位用 16/32-bit data 形式。
    private fun b(vararg v: Int): ByteArray = ByteArray(v.size) { v[it].toByte() }

    // 一個 Finger（Logical Collection）：Tip+Confidence(2bit)+pad、Contact Id(8bit)、X/Y(16bit)。
    // X/Y 上限直接用 const PTP_LOGICAL_MAX_*（編譯期常數）內聯，避免引用未初始化的執行期 val。
    //
    // 描述符瘦身（壓進 Android SDP 上限，[236,256) 之間）：
    //  - X 的 Logical Min 不再重複宣告（前面 Tip Switch 已設 0、全域延續）。
    //  - Physical Min / Unit / Unit-Exp 是 HID「全域項」，只在第一指宣告，後續指自動延續 →
    //    first=false 時省掉 6B/指。physical 實體尺寸（Physical Max=靈敏度）每軸仍逐一宣告、不變。
    // 報告版面完全不受影響（這些都是描述符 metadata，不佔報告 byte）。
    private fun fingerBlock(first: Boolean): ByteArray {
        var out = b(
            0x05, 0x0D,                   // Usage Page (Digitizers)
            0x09, 0x22,                   // Usage (Finger)
            0xA1, 0x02,                   // Collection (Logical)
            0x09, 0x42,                   //   Usage (Tip Switch)   → report bit0
            0x09, 0x47,                   //   Usage (Confidence)   → report bit1
            0x15, 0x00,                   //   Logical Minimum (0)
            0x25, 0x01,                   //   Logical Maximum (1)
            0x75, 0x01,                   //   Report Size (1)
            0x95, 0x02,                   //   Report Count (2)
            0x81, 0x02,                   //   Input (Data,Var,Abs)
            0x95, 0x06,                   //   Report Count (6)
            0x81, 0x03,                   //   Input (Cnst,Var,Abs) — pad to byte
            0x05, 0x0D,                   //   Usage Page (Digitizers)
            0x09, 0x51,                   //   Usage (Contact Identifier)
            0x25, 0x7F,                   //   Logical Maximum (127)
            0x75, 0x08,                   //   Report Size (8)
            0x95, 0x01,                   //   Report Count (1)
            0x81, 0x02,                   //   Input (Data,Var,Abs)
            0x05, 0x01,                   //   Usage Page (Generic Desktop)
            0x09, 0x30,                   //   Usage (X)
            // Logical Min 0 沿用前面 Tip 的設定（全域延續），不重複宣告。
            0x26, PTP_LOGICAL_MAX_X and 0xFF, (PTP_LOGICAL_MAX_X shr 8) and 0xFF // Logical Maximum (3000)
        )
        if (first) out += b(0x35, 0x00)   // Physical Minimum (0) — 全域，只第一指宣告
        out += b(0x46, PTP_PHYS_MAX_X and 0xFF, (PTP_PHYS_MAX_X shr 8) and 0xFF) // Physical Max X（靈敏度）
        if (first) out += b(
            0x55, 0x0E,                   // Unit Exponent (-2) — 全域，只第一指宣告
            0x65, 0x11                    // Unit (SI Linear, cm) — 全域，只第一指宣告
        )
        out += b(
            0x75, 0x10,                   //   Report Size (16)
            0x95, 0x01,                   //   Report Count (1)
            0x81, 0x02,                   //   Input (Data,Var,Abs)
            0x09, 0x31,                   //   Usage (Y)
            0x26, PTP_LOGICAL_MAX_Y and 0xFF, (PTP_LOGICAL_MAX_Y shr 8) and 0xFF, // Logical Maximum (2000)
            0x46, PTP_PHYS_MAX_Y and 0xFF, (PTP_PHYS_MAX_Y shr 8) and 0xFF, // Physical Max Y（靈敏度）
            0x81, 0x02,                   //   Input (Data,Var,Abs)
            0xC0                          // End Collection (Logical)
        )
        return out
    }

    private fun ptpCollection(): ByteArray {
        var out = b(
            0x05, 0x0D,               // Usage Page (Digitizers)
            0x09, 0x05,               // Usage (Touch Pad)
            0xA1, 0x01,               // Collection (Application)
            0x85, TOUCHPAD_ID.toInt() and 0xFF  // Report ID (4)
        )
        for (i in 0 until PTP_CONTACT_COUNT) out += fingerBlock(first = i == 0)
        out += b(
            // ---- footer (一次) ----
            0x05, 0x0D,               // Usage Page (Digitizers)
            0x09, 0x54,               //   Usage (Contact Count)
            0x15, 0x00,               //   Logical Minimum (0)
            0x25, 0x7F,               //   Logical Maximum (127)
            0x75, 0x08,               //   Report Size (8)
            0x95, 0x01,               //   Report Count (1)
            0x81, 0x02,               //   Input (Data,Var,Abs)
            0x05, 0x09,               //   Usage Page (Button)
            0x09, 0x01,               //   Usage (Button 1) — clickpad
            0x15, 0x00,               //   Logical Minimum (0)
            0x25, 0x01,               //   Logical Maximum (1)
            0x75, 0x01,               //   Report Size (1)
            0x95, 0x01,               //   Report Count (1)
            0x81, 0x02,               //   Input (Data,Var,Abs)
            0x95, 0x07,               //   Report Count (7)
            0x81, 0x03,               //   Input (Cnst,Var,Abs) — pad button byte
            // Scan Time 已移除（省 26B 把「鍵盤+PTP」壓進 Android SDP 描述符上限）：libinput 改用
            // 封包到達時間估手勢速度，hid-multitouch 不靠它綁定。報告 footer 也同步少 2 bytes
            // （見 PtpReport / PTP_REPORT_LEN）。physical 實體尺寸（靈敏度旋鈕）保留不動。
            // ---- Feature: Contact Count Maximum (Report ID 6) ----
            0x05, 0x0D,               // Usage Page (Digitizers)
            0x85, FEATURE_CONTACT_MAX_ID.toInt() and 0xFF,
            0x09, 0x55,               //   Usage (Contact Count Maximum)
            0x25, 0x7F,               //   Logical Maximum (127)
            0x75, 0x08,               //   Report Size (8)
            0x95, 0x01,               //   Report Count (1)
            0xB1, 0x02,               //   Feature (Data,Var,Abs)
            // ---- Feature: Input Mode (Report ID 7) ----
            0x85, FEATURE_INPUT_MODE_ID.toInt() and 0xFF,
            0x09, 0x52,               //   Usage (Input Mode)
            0x25, 0x0A,               //   Logical Maximum (10)
            0x75, 0x08,               //   Report Size (8)
            0x95, 0x01,               //   Report Count (1)
            0xB1, 0x02,               //   Feature (Data,Var,Abs)
            0xC0                      // End Collection (Application)
        )
        return out
    }
}