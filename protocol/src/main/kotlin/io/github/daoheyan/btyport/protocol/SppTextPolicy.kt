package io.github.daoheyan.btyport.protocol

/**
 * Shared Unicode code-point allow-list for SPP remote text injection.
 *
 * Allows `\n` unconditionally, optionally `\t` (allowed on Android/Linux; dropped by Windows Helper),
 * and rejects C0/DEL controls, Unicode Control/LineSeparator/ParagraphSeparator/Surrogate categories,
 * and Format (`Cf`) characters except ZWNJ (`U+200C`), ZWJ (`U+200D`), and emoji tag characters
 * (`U+E0020..U+E007F`) used by subdivision flag sequences.
 */
object SppTextPolicy {
    private const val LINE_FEED = 0x000A
    private const val TAB = 0x0009
    private const val ZERO_WIDTH_NON_JOINER = 0x200C
    private const val ZERO_WIDTH_JOINER = 0x200D
    private const val EMOJI_TAG_START = 0xE0020
    private const val EMOJI_TAG_END = 0xE007F

    fun isAllowedCodePoint(codePoint: Int, allowTab: Boolean): Boolean {
        if (codePoint == LINE_FEED) return true
        if (codePoint == TAB) return allowTab
        if (codePoint < 0x20) return false
        if (codePoint < 0x7F) return true

        return when (Character.getType(codePoint)) {
            Character.CONTROL.toInt(),
            Character.LINE_SEPARATOR.toInt(),
            Character.PARAGRAPH_SEPARATOR.toInt(),
            Character.SURROGATE.toInt(),
            -> false

            Character.FORMAT.toInt() -> codePoint == ZERO_WIDTH_NON_JOINER ||
                codePoint == ZERO_WIDTH_JOINER ||
                codePoint in EMOJI_TAG_START..EMOJI_TAG_END

            else -> true
        }
    }
}
