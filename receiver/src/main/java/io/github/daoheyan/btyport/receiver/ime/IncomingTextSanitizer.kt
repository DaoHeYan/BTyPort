package io.github.daoheyan.btyport.receiver.ime

import io.github.daoheyan.btyport.protocol.SppProtocol
import io.github.daoheyan.btyport.protocol.SppTextPolicy

object IncomingTextSanitizer {
    // UTF-16 units can never exceed the byte count of a valid UTF-8 payload, so text
    // within the staged ceiling is never dropped here after the sender sent it.
    const val MAX_UTF16_CODE_UNITS = SppProtocol.MAX_STAGED_TEXT_BYTES

    fun sanitize(text: String): Result {
        if (text.isEmpty()) return Result.Rejected(RejectionReason.EMPTY)
        if (text.length > MAX_UTF16_CODE_UNITS) {
            return Result.Rejected(RejectionReason.TOO_LONG)
        }

        var index = 0
        while (index < text.length) {
            val first = text[index]
            val codePoint: Int
            when {
                Character.isHighSurrogate(first) -> {
                    if (index + 1 >= text.length || !Character.isLowSurrogate(text[index + 1])) {
                        return Result.Rejected(RejectionReason.UNPAIRED_SURROGATE)
                    }
                    codePoint = Character.toCodePoint(first, text[index + 1])
                    index += 2
                }

                Character.isLowSurrogate(first) -> {
                    return Result.Rejected(RejectionReason.UNPAIRED_SURROGATE)
                }

                else -> {
                    codePoint = first.code
                    index += 1
                }
            }

            if (!SppTextPolicy.isAllowedCodePoint(codePoint, allowTab = true)) {
                return Result.Rejected(RejectionReason.DISALLOWED_CODE_POINT)
            }
        }

        return Result.Accepted(text)
    }

    sealed interface Result {
        data class Accepted(val text: String) : Result
        data class Rejected(val reason: RejectionReason) : Result
    }

    enum class RejectionReason {
        EMPTY,
        TOO_LONG,
        DISALLOWED_CODE_POINT,
        UNPAIRED_SURROGATE,
    }
}
