package io.github.daoheyan.btyport.input

import io.github.daoheyan.btyport.R
import java.util.Locale

/**
 * 輸入模式。同一個 String 抵達 HID 輸出層後，依 [Mechanism] 走不同編碼路徑送到對端。
 *
 *  - [Mechanism.ALT_NUMPAD_BYTES]：把字串編碼成 [charsetName] 指定的 charset bytes，
 *    按字元邊界組成十進位，透過 `Alt + numpad(decimal)` 送出；單 byte 使用前導零。
 *    不可編碼的整筆文字在送出前拒絕。涵蓋 CJK Windows 的
 *    四個地區編碼（Big5 / GBK / Shift_JIS / EUC-KR）。詳細原理：Windows `Alt + N`（N>255）
 *    走當前 ANSI code page 的 16-bit DBCS lookup；CJK 字剛好都是 lead+trail 兩 byte。
 *  - [Mechanism.CTRL_SHIFT_U_HEX]：Linux IBus 的 `Ctrl+Shift+U` + hex + Enter。
 *  - [Mechanism.ALT_NUMPAD_DECIMAL]：`Alt + numpad(decimal codepoint)`，能涵蓋 BMP 外字元
 *    （含 emoji），但只在 Windows Rich Edit 控制項可用（Word / Outlook / Project / 部分編輯器）。
 *  - [Mechanism.SPP_RELAY]：透過 Helper 走 SPP 通道注入，不限字元範圍但需 Helper 在線。
 *
 *  [shortName] 給主畫面用（空間有限），[displayName] 給設定頁用（多一行括號說明），
 *  [description] 故意用該模式對應的語系寫——讓使用者一眼看出哪個適合自己常用平台。
 */
enum class InputMode(
    val shortName: String,
    val displayName: String,
    val description: String,
    val mechanism: Mechanism,
    val charsetName: String? = null,
    // 非 null 時，設定頁顯示在地化字串而非上面的 literal。
    // CJK 模式刻意保留各自語系的名稱與說明（讓使用者一眼認出目標平台）；只有非地區性的
    // Unicode 兩個模式跟著 App 語言走。
    val displayNameRes: Int? = null,
    val descriptionRes: Int? = null,
) {
    BIG5(
        shortName = "Big5",
        displayName = "Big5（繁體中文 Windows）",
        description = "適用繁體中文 Windows。需把 PC「系統地區設定」設為「中文（繁體，台灣）」或「中文（繁體，香港特別行政區）」（重開機後生效）。",
        mechanism = Mechanism.ALT_NUMPAD_BYTES,
        charsetName = "Big5",
    ),
    GBK(
        shortName = "GBK",
        displayName = "GBK（简体中文 Windows）",
        description = "适用简体中文 Windows。需把 PC「系统区域设置」改为「中文（简体，中国）」（重启后生效）。",
        mechanism = Mechanism.ALT_NUMPAD_BYTES,
        charsetName = "GBK",
    ),
    SHIFT_JIS(
        shortName = "SJIS",
        displayName = "Shift_JIS（日本語 Windows）",
        description = "日本語版 Windows 用。PC の「システム ロケール」を「日本語（日本）」に設定してください（再起動後に有効）。",
        mechanism = Mechanism.ALT_NUMPAD_BYTES,
        charsetName = "Shift_JIS",
    ),
    EUC_KR(
        shortName = "EUC-KR",
        displayName = "EUC-KR（한국어 Windows）",
        description = "한국어 Windows용. PC '시스템 로캘'을 '한국어(대한민국)'으로 설정해야 합니다(재부팅 후 적용).",
        mechanism = Mechanism.ALT_NUMPAD_BYTES,
        charsetName = "EUC-KR",
    ),
    UNICODE(
        shortName = "Unicode",
        displayName = "Unicode（Linux IBus）",
        description = "Linux + IBus 環境用。`Ctrl+Shift+U` + hex codepoint + Enter 送出。不需 PC 端額外設定，但只在 IBus 接管的輸入框可用。",
        mechanism = Mechanism.CTRL_SHIFT_U_HEX,
        displayNameRes = R.string.inputmode_title_unicode,
        descriptionRes = R.string.inputmode_desc_unicode,
    ),
    UNICODE_DEC(
        shortName = "Uni-Dec",
        displayName = "Unicode 十進位（Rich Edit）",
        description = "Word / Outlook / Project 等 Rich Edit 控制項可用。直接送 `Alt + 十進位 codepoint`，能輸入 emoji（如 🎉）。一般 Edit Control / 瀏覽器 input 不支援。",
        mechanism = Mechanism.ALT_NUMPAD_DECIMAL,
        displayNameRes = R.string.inputmode_title_unicode_dec,
        descriptionRes = R.string.inputmode_desc_unicode_dec,
    ),
    SPP(
        shortName = "SPP",
        displayName = "SPP（Helper）",
        description = "透過 PC 端 Helper 走 SPP 通道注入，不限字元範圍但需 Helper 在線。",
        mechanism = Mechanism.SPP_RELAY,
    );

    val isHid: Boolean get() = mechanism != Mechanism.SPP_RELAY

    enum class Mechanism { ALT_NUMPAD_BYTES, CTRL_SHIFT_U_HEX, ALT_NUMPAD_DECIMAL, SPP_RELAY }

    companion object {
        /**
         * 依手機 locale 推測「最可能用到」的預設 HID 模式。第一次啟動時用，使用者改過之後就
         * 以 [InputModePreferences] 存的值為準（不再覆寫）。
         */
        fun defaultForLocale(locale: Locale): InputMode {
            val lang = locale.language.lowercase(Locale.ROOT)
            val script = locale.script
            val country = locale.country.uppercase(Locale.ROOT)
            return when {
                lang == "zh" && (
                    script.equals("Hans", ignoreCase = true) ||
                        (!script.equals("Hant", ignoreCase = true) && country in setOf("CN", "SG", "MY"))
                    ) -> GBK
                lang == "zh" -> BIG5  // Hant / TW / HK / MO / 未指定
                lang == "ja" -> SHIFT_JIS
                lang == "ko" -> EUC_KR
                else -> BIG5
            }
        }
    }
}
