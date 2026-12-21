package io.github.daoheyan.btyport.util
object KeyboardUtil {

    // 1. 新增：特殊符號與基礎按鍵的對應表 (這些符號在鍵盤上是同一個鍵)
    private val SYMBOL_TO_BASE = hashMapOf(
        '!' to '1', '@' to '2', '#' to '3', '$' to '4', '%' to '5',
        '^' to '6', '&' to '7', '*' to '8', '(' to '9', ')' to '0',
        '_' to '-', '+' to '=', '{' to '[', '}' to ']', '|' to '\\',
        ':' to ';', '"' to '\'', '<' to ',', '>' to '.', '?' to '/',
        '~' to '`'
    )

    // 將字元轉為 HID KeyCode
    fun getHidCode(c: Char): Pair<Byte, Byte> {
        // 2. 判斷是否為需要 Shift 的特殊符號
        val isShiftSymbol = SYMBOL_TO_BASE.containsKey(c)

        // 3. 決定查詢用的字元：如果是特殊符號就找它的「底層鍵」，否則轉小寫
        val lookupChar = if (isShiftSymbol) SYMBOL_TO_BASE[c]!! else c.lowercaseChar()

        // 4. 從 MAPPING 取得基礎 KeyCode
        val code = MAPPING[lookupChar] ?: return Pair(0, 0)

        // 5. 判斷是否需要加上 Shift 修飾鍵 (大寫字母 或 特殊符號)
        val modifier: Byte = if (c.isUpperCase() || isShiftSymbol) MOD_LEFT_SHIFT else 0

        return Pair(code, modifier)
    }

    // ASCII 到 HID KeyCode 的對照表
    private val MAPPING = hashMapOf(
        'a' to 0x04.toByte(), 'b' to 0x05.toByte(), 'c' to 0x06.toByte(), 'd' to 0x07.toByte(),
        'e' to 0x08.toByte(), 'f' to 0x09.toByte(), 'g' to 0x0A.toByte(), 'h' to 0x0B.toByte(),
        'i' to 0x0C.toByte(), 'j' to 0x0D.toByte(), 'k' to 0x0E.toByte(), 'l' to 0x0F.toByte(),
        'm' to 0x10.toByte(), 'n' to 0x11.toByte(), 'o' to 0x12.toByte(), 'p' to 0x13.toByte(),
        'q' to 0x14.toByte(), 'r' to 0x15.toByte(), 's' to 0x16.toByte(), 't' to 0x17.toByte(),
        'u' to 0x18.toByte(), 'v' to 0x19.toByte(), 'w' to 0x1A.toByte(), 'x' to 0x1B.toByte(),
        'y' to 0x1C.toByte(), 'z' to 0x1D.toByte(),
        '1' to 0x1E.toByte(), '2' to 0x1F.toByte(), '3' to 0x20.toByte(), '4' to 0x21.toByte(),
        '5' to 0x22.toByte(), '6' to 0x23.toByte(), '7' to 0x24.toByte(), '8' to 0x25.toByte(),
        '9' to 0x26.toByte(), '0' to 0x27.toByte(),
        '\n' to 0x28.toByte(), // Enter
        '\b' to 0x2A.toByte(), // Backspace
        ' ' to 0x2C.toByte(),  // Space
        '-' to 0x2D.toByte(), '=' to 0x2E.toByte(), '[' to 0x2F.toByte(), ']' to 0x30.toByte(),
        '\\' to 0x31.toByte(), ';' to 0x33.toByte(), '\'' to 0x34.toByte(), '`' to 0x35.toByte(),
        ',' to 0x36.toByte(), '.' to 0x37.toByte(), '/' to 0x38.toByte()
    )

    // 數字鍵盤 (Keypad) 的 HID Code
    // 注意：這是 USB HID 標準規範的代碼
    private const val KP_1: Byte = 0x59
    private const val KP_2: Byte = 0x5A
    private const val KP_3: Byte = 0x5B
    private const val KP_4: Byte = 0x5C
    private const val KP_5: Byte = 0x5D
    private const val KP_6: Byte = 0x5E
    private const val KP_7: Byte = 0x5F
    private const val KP_8: Byte = 0x60
    private const val KP_9: Byte = 0x61
    private const val KP_0: Byte = 0x62

    // 取得字元對應的數字鍵盤代碼
    fun getNumpadCode(digit: Char): Byte {
        return when (digit) {
            '1' -> KP_1
            '2' -> KP_2
            '3' -> KP_3
            '4' -> KP_4
            '5' -> KP_5
            '6' -> KP_6
            '7' -> KP_7
            '8' -> KP_8
            '9' -> KP_9
            '0' -> KP_0
            else -> 0
        }
    }
    // 功能鍵代碼
    const val KEY_BACKSPACE: Byte = 0x2A.toByte()
    const val KEY_TAB: Byte = 0x2B.toByte()
    const val KP_PLUS: Byte = 0x57
    const val KEY_ESC: Byte = 0x29
    const val KEY_F1: Byte = 0x3A
    const val KEY_F2: Byte = 0x3B
    const val KEY_F3: Byte = 0x3C
    const val KEY_F4: Byte = 0x3D
    const val KEY_F5: Byte = 0x3E
    const val KEY_F6: Byte = 0x3F
    const val KEY_F7: Byte = 0x40
    const val KEY_F8: Byte = 0x41
    const val KEY_F9: Byte = 0x42
    const val KEY_F10: Byte = 0x43
    const val KEY_F11: Byte = 0x44
    const val KEY_F12: Byte = 0x45
    const val KEY_INSERT: Byte = 0x49
    const val KEY_HOME: Byte = 0x4A
    const val KEY_PAGEUP: Byte = 0x4B
    const val KEY_DELETE: Byte = 0x4C
    const val KEY_END: Byte = 0x4D
    const val KEY_PAGEDOWN: Byte = 0x4E
    const val KEY_RIGHT: Byte = 0x4F
    const val KEY_LEFT: Byte = 0x50
    const val KEY_DOWN: Byte = 0x51
    const val KEY_UP: Byte = 0x52

    // 左側修飾鍵 (Left Side)
    const val MOD_LEFT_CTRL: Byte = 0x01
    const val MOD_LEFT_SHIFT: Byte = 0x02
    const val MOD_LEFT_ALT: Byte = 0x04
    const val MOD_LEFT_GUI: Byte = 0x08

    // 右側修飾鍵 (Right Side)
    const val MOD_RIGHT_CTRL: Byte = 0x10   // 16
    const val MOD_RIGHT_SHIFT: Byte = 0x20  // 32
    const val MOD_RIGHT_ALT: Byte = 0x40    // 64
    const val MOD_RIGHT_GUI: Byte = 0x80.toByte() // -128 (因為 Byte 是有號數)
}