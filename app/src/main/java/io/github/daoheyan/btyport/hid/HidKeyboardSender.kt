package io.github.daoheyan.btyport.hid

import android.annotation.SuppressLint
import android.util.Log
import io.github.daoheyan.btyport.util.KeyboardUtil
import io.github.daoheyan.btyport.input.InputMode
import io.github.daoheyan.btyport.protocol.SppProtocol
import io.github.daoheyan.btyport.reports.KeyboardReport
import io.github.daoheyan.btyport.spp.SppDeliveryResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.UnsupportedCharsetException

@SuppressLint("MissingPermission")
class HidKeyboardSender(
    private val scope: CoroutineScope,
    private val sink: HidReportSink,
    private val mode: () -> InputMode,
    // Fixed fallback for tests; the app captures a destination-bound fallback per command.
    sppFallback: suspend (String) -> Boolean = { false },
    private val captureSppFallback: () -> (suspend (String) -> SppDeliveryResult) = {
        { text -> if (sppFallback(text)) SppDeliveryResult.DELIVERED else SppDeliveryResult.FAILED }
    },
    private val captureSppEditKey: () -> (suspend (Byte, Int) -> SppDeliveryResult)? = { null },
) {
    // report 只在 inputSession.write／reset 內讀寫；兩者共用 session lock，
    // 所以 main thread 的 resetImmediately 與發送中的 coroutine 不會看到半新半舊的 bytes。
    private val report = KeyboardReport()
    private val inputSession: HidInputSession = HidInputSession(sink, onOverload = { resetImmediately() })
    private var captureInputPermit: () -> (() -> Boolean) = { { true } }
    private var captureQueueFailure: () -> (() -> Unit) = { {} }
    private var captureMinQueueWaitMs: () -> Long = { 0L }

    internal fun setInputAdmission(
        capture: () -> (() -> Boolean),
        onTimeout: () -> (() -> Unit) = { {} },
        minQueueWaitMs: () -> Long = { 0L },
    ) {
        captureInputPermit = capture
        captureQueueFailure = onTimeout
        captureMinQueueWaitMs = minQueueWaitMs
    }
    suspend fun awaitInputIdle() = inputSession.awaitIdle()

    /** Also used by IME commands so text/Enter/backspaces capture ownership before queueing. */
    fun launchInput(ownerScope: CoroutineScope = scope, onRejected: () -> Unit = {},
                    release: Boolean = false, queueWaitMs: Long? = null,
                    block: suspend () -> Unit): kotlinx.coroutines.Job {
        val permit = captureInputPermit()
        val queueFailure = captureQueueFailure()
        val effectiveQueueWaitMs = queueWaitMs?.let { maxOf(it, captureMinQueueWaitMs()) }
        return inputSession.launch(ownerScope, onRejected = { onRejected(); if (permit()) queueFailure() }, queueWaitMs = effectiveQueueWaitMs,
            onQueueTimeout = { if (permit()) queueFailure() }) {
            if (!release && !permit()) throw CancellationException("Input depends on failed editor history")
            block()
        }
    }
    suspend fun ensureInputCurrent() = inputSession.write { }
    internal fun appendIfInputTail(command: kotlinx.coroutines.Job, append: () -> Boolean) =
        inputSession.appendIfTail(command, append)
    /** Capture before enqueueing so a mixed command keeps one input mechanism. */
    private fun captureInputMode(): InputMode = mode()
    fun captureInput(): CapturedInput {
        val acceptedMode = captureInputMode()
        val editKey = if (acceptedMode == InputMode.SPP) captureSppEditKey() else null
        return CapturedInput(acceptedMode, sink.captureSession(), captureSppFallback(), editKey)
    }

    /** One acceptance snapshot shared by text, Enter and deletion, including SPP fallback. */
    inner class CapturedInput internal constructor(
        val mode: InputMode,
        private val destination: HidReportSink,
        private val fallback: suspend (String) -> SppDeliveryResult,
        private val editKey: (suspend (Byte, Int) -> SppDeliveryResult)?,
    ) {
        val hasSppEditKey: Boolean get() = editKey != null
        fun canEncodeHid(text: String): Boolean = canEncodeForHidMode(text, mode)
        suspend fun sendHid(text: String): Boolean = destination.isCurrent() && suspendSendString(text, mode)
        suspend fun sendSpp(text: String): SppDeliveryResult {
            if (!destination.isCurrent()) return SppDeliveryResult.FAILED
            return fallback(text)
        }
        suspend fun tapHid(keyCode: Byte): Boolean = destination.isCurrent() && suspendTapKey(keyCode)
        suspend fun sendEditKey(action: Byte, count: Int): SppDeliveryResult {
            val send = editKey ?: return SppDeliveryResult.FAILED
            require(count >= 0)
            var remaining = count
            while (remaining > 0) {
                val size = minOf(remaining, SppProtocol.MAX_KEY_ACTION_COUNT)
                if (!destination.isCurrent()) return SppDeliveryResult.FAILED
                val step = send(action, size)
                if (step != SppDeliveryResult.DELIVERED) return step
                remaining -= size
            }
            return SppDeliveryResult.DELIVERED
        }
    }

    fun pressKey(keyCode: Byte, modifier: Byte = 0) {
        launchInput(queueWaitMs = NAVIGATION_QUEUE_WAIT_MS) {
            HidScope.KeyboardMutex.withLock { sendPressedKey(keyCode, modifier) }
        }
    }

    /** The View keeps this action for the entire DOWN/UP gesture, including delayed DOWN. */
    fun captureGesture(): (() -> Unit) -> Boolean = inputSession.captureAction()

    /** Execute inside an already accepted FIFO command, retaining its original ticket. */
    internal suspend fun suspendPressKey(keyCode: Byte, modifier: Byte) = inputSession.run {
        HidScope.KeyboardMutex.withLock { sendPressedKey(keyCode, modifier); Unit }
    }
    internal suspend fun suspendReleaseKey() = inputSession.run {
        HidScope.KeyboardMutex.withLock { releaseAllKeysWithRetry(); Unit }
    }

    fun sendJoystick(up: Boolean, down: Boolean, left: Boolean, right: Boolean) {
        val release = !up && !down && !left && !right
        launchInput(release = release, queueWaitMs = if (release) null else NAVIGATION_QUEUE_WAIT_MS) {
            HidScope.KeyboardMutex.withLock {
                inputSession.write { destination ->
                    report.reset()
                    if (up) report.addKey(KeyboardUtil.KEY_UP)
                    if (down) report.addKey(KeyboardUtil.KEY_DOWN)
                    if (left) report.addKey(KeyboardUtil.KEY_LEFT)
                    if (right) report.addKey(KeyboardUtil.KEY_RIGHT)
                    val snapshot = report.bytes.copyOf()
                    try { destination.send(KeyboardReport.ID, snapshot) }
                    catch (e: CancellationException) { throw e }
                    catch (e: SecurityException) { Log.e(TAG, "方向鍵失敗: ${e.message}") }
                }
            }
        }
    }

    fun releaseKey() {
        launchInput(release = true) {
            HidScope.KeyboardMutex.withLock { releaseAllKeysWithRetry() }
        }
    }

    internal fun tapKey(keyCode: Byte, modifier: Byte = 0) {
        launchInput(queueWaitMs = NAVIGATION_QUEUE_WAIT_MS) {
            HidScope.KeyboardMutex.withLock {
                releaseOnFailure {
                    sendPressedKey(keyCode, modifier)
                    delay(TAP_KEY_HOLD_MS)
                    releaseAllKeysWithRetry()
                }
            }
        }
    }

    suspend fun suspendTapKey(keyCode: Byte, modifier: Byte = 0): Boolean = inputSession.run {
        releaseOnFailure {
            val pressed = sendHidReportExplicit(keyCode, modifier)
            delay(EXPLICIT_TAP_REPORT_GAP_MS)
            val released = sendHidReportExplicit(0, 0)
            if (pressed && !released) releaseAllKeysWithRetry()
            delay(EXPLICIT_TAP_REPORT_GAP_MS)
            pressed && released
        }
    }

    suspend fun suspendSendString(
        text: String,
        acceptedMode: InputMode = captureInputMode(),
    ): Boolean = inputSession.run {
        releaseOnFailure {
            val accepted = sendStringWithMode(text, acceptedMode)
            // Never replay text whose preceding reports may already have reached the host.
            if (!accepted) releaseAllKeysWithRetry()
            accepted
        }
    }

    private suspend fun <T> releaseOnFailure(block: suspend () -> T): T {
        try { return block() }
        catch (e: Exception) {
            // Inherit the original ticket, including during cancellation. reset or a
            // replacement destination still rejects this write; never capture a new host.
            withContext(NonCancellable) {
                try { sendHidReportExplicit(0, 0) }
                catch (releaseFailure: CancellationException) {
                    if (e is CancellationException) {
                        if (releaseFailure !== e) e.addSuppressed(releaseFailure)
                        retainCancellationCleanup(e, releaseFailure)
                    } else {
                        if (releaseFailure !== e) releaseFailure.addSuppressed(e)
                        throw releaseFailure
                    }
                }
                catch (releaseFailure: Exception) {
                    if (releaseFailure !== e) e.addSuppressed(releaseFailure)
                    if (e is CancellationException) retainCancellationCleanup(e, releaseFailure)
                }
            }
            throw e
        }
    }

    private fun retainCancellationCleanup(cancelled: CancellationException, failure: Exception) {
        // Coroutine stack-trace recovery can wrap the Job's cancellation reason.
        // A cancelled withContext may rethrow that reason rather than the caught copy.
        val reason = cancelled.cause as? CancellationException
        if (reason != null && reason !== cancelled && reason !== failure) reason.addSuppressed(failure)
    }

    private suspend fun sendStringWithMode(
        text: String,
        acceptedMode: InputMode,
    ): Boolean {
        if (!acceptedMode.isHid) return false
        // Reject the whole command before sending even its ASCII prefix. Encoding
        // substitution or a later unsupported character must not leave partial text.
        if (acceptedMode.mechanism == InputMode.Mechanism.ALT_NUMPAD_BYTES &&
            charsetAltCodes(text, acceptedMode.charsetName!!) == null) return false
        val asciiChars = StringBuilder(); val nonAsciiChars = StringBuilder()
        for (char in text) {
            if (char.code in 32..126) {
                if (nonAsciiChars.isNotEmpty()) {
                    if (!suspendSendNonAscii(nonAsciiChars.toString(), acceptedMode)) return false
                    nonAsciiChars.clear()
                }
                asciiChars.append(char)
            } else {
                if (asciiChars.isNotEmpty()) {
                    if (!suspendSendAscii(asciiChars.toString())) return false
                    asciiChars.clear()
                }
                nonAsciiChars.append(char)
            }
        }
        if (nonAsciiChars.isNotEmpty() && !suspendSendNonAscii(nonAsciiChars.toString(), acceptedMode)) return false
        return asciiChars.isEmpty() || suspendSendAscii(asciiChars.toString())
    }

    private suspend fun suspendSendAscii(text: String): Boolean {
        try {
            if (!sendHidReportExplicit(0, 0)) return false
            delay(TEXT_RESET_SETTLE_MS)
            for (char in text) {
                val (code, modifier) = KeyboardUtil.getHidCode(char)
                if (code == 0.toByte()) return false
                if (!sendHidReportExplicit(code, modifier)) return false
                delay(ASCII_KEY_HOLD_MS)
                if (!sendHidReportExplicit(0, 0)) return false
                delay(ASCII_RELEASE_GAP_MS)
            }
            return true
        } catch (e: CancellationException) { throw e }
        catch (e: SecurityException) { Log.e(TAG, "發送 ASCII 失敗: ${e.message}"); return false }
    }

    private suspend fun suspendSendNonAscii(text: String, m: InputMode): Boolean {
        try {
            if (!releaseAllKeysWithRetry()) return false
            delay(TEXT_RESET_SETTLE_MS)
            return when (m.mechanism) {
                InputMode.Mechanism.SPP_RELAY -> false
                InputMode.Mechanism.CTRL_SHIFT_U_HEX -> suspendSendUnicodeHex(text)
                InputMode.Mechanism.ALT_NUMPAD_DECIMAL -> suspendSendUnicodeDecimal(text)
                InputMode.Mechanism.ALT_NUMPAD_BYTES -> suspendSendCharsetBytes(text, m.charsetName!!)
            }
        } catch (e: CancellationException) { throw e }
        catch (e: SecurityException) { Log.e(TAG, "發送非 ASCII 失敗: ${e.message}"); return false }
    }

    /** Encode each character independently; never pair bytes across character boundaries. */
    private suspend fun suspendSendCharsetBytes(text: String, charsetName: String): Boolean {
        val codes = charsetAltCodes(text, charsetName) ?: return false
        for (code in codes) {
            if (!suspendSendAltNumpad(code)) return false
            delay(CHARSET_CHARACTER_GAP_MS)
        }
        return true
    }

    /**
     * Unicode 十進位（`Alt + numpad(decimal codepoint)`）：Word / Outlook / Project 等
     * Rich Edit 控制項可用，能涵蓋 BMP 外字元（含 emoji）。一般 Edit Control / 瀏覽器
     * `<input>` 不支援。
     *
     * 用 codePointAt 而非 char 迭代，否則 surrogate pair（如 `🎉` U+1F389）會被當成兩個
     * codepoint 各送一次 Alt+numpad，結果完全錯亂。
     */
    private suspend fun suspendSendUnicodeDecimal(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (!suspendSendAltNumpad(cp.toString())) return false
            delay(DECIMAL_CHARACTER_GAP_MS)
            i += Character.charCount(cp)
        }
        return true
    }

    private suspend fun suspendSendUnicodeHex(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val codePoint = text.codePointAt(i)
            val hex = Integer.toHexString(codePoint)

            val modCtrlShift = (KeyboardUtil.MOD_LEFT_CTRL.toInt() or KeyboardUtil.MOD_LEFT_SHIFT.toInt()).toByte()
            val (uCode, _) = KeyboardUtil.getHidCode('u')

            if (!pacedReport(0, modCtrlShift, HEX_REPORT_GAP_MS)) return false
            if (!pacedReport(uCode, modCtrlShift, HEX_REPORT_GAP_MS)) return false
            if (!pacedReport(0, modCtrlShift, HEX_REPORT_GAP_MS)) return false
            if (!pacedReport(0, 0, HEX_SEQUENCE_SETTLE_MS)) return false

            for (digit in hex) {
                val (dCode, dMod) = KeyboardUtil.getHidCode(digit)
                if (dCode != 0.toByte()) {
                    if (!pacedReport(dCode, dMod, HEX_REPORT_GAP_MS)) return false
                    if (!pacedReport(0, 0, HEX_REPORT_GAP_MS)) return false
                }
            }

            val (enterCode, _) = KeyboardUtil.getHidCode('\n')
            if (!pacedReport(enterCode, 0, HEX_REPORT_GAP_MS)) return false
            if (!pacedReport(0, 0, HEX_SEQUENCE_SETTLE_MS)) return false

            i += Character.charCount(codePoint)
        }
        return true
    }

    private suspend fun suspendSendAltNumpad(codeString: String): Boolean {
        val MOD_ALT_LEFT = KeyboardUtil.MOD_LEFT_ALT
        if (!pacedReport(0, MOD_ALT_LEFT, ALT_NUMPAD_REPORT_GAP_MS)) return false
        for (digit in codeString) {
            val keyCode = KeyboardUtil.getNumpadCode(digit)
            if (keyCode != 0.toByte()) {
                if (!pacedReport(keyCode, MOD_ALT_LEFT, ALT_NUMPAD_REPORT_GAP_MS)) return false
                if (!pacedReport(0, MOD_ALT_LEFT, ALT_NUMPAD_REPORT_GAP_MS)) return false
            }
        }
        return pacedReport(0, 0, ALT_NUMPAD_REPORT_GAP_MS)
    }

    private suspend fun pacedReport(keyCode: Byte, modifier: Byte, waitMs: Long): Boolean {
        val accepted = sendHidReportExplicit(keyCode, modifier)
        delay(waitMs)
        return accepted
    }

    private suspend fun sendHidReportExplicit(keyCode: Byte, modifier: Byte): Boolean {
        var accepted = false
        inputSession.write { destination ->
            report.bytes.fill(0)
            report.bytes[0] = modifier; report.bytes[2] = keyCode
            val snapshot = report.bytes.copyOf()
            accepted = try { destination.send(KeyboardReport.ID, snapshot) }
            catch (e: CancellationException) { throw e }
            catch (e: SecurityException) { Log.e(TAG, "sendHidReportExplicit 失敗: ${e.message}"); false }
        }
        return accepted
    }

    private suspend fun sendPressedKey(keyCode: Byte, modifiers: Byte) = inputSession.write { destination ->
        report.setKey(keyCode, modifiers)
        val snapshot = report.bytes.copyOf()
        try { destination.send(KeyboardReport.ID, snapshot) }
        catch (e: CancellationException) { throw e }
        catch (e: SecurityException) { Log.e(TAG, "sendKey 失敗: ${e.message}") }
    }

    private suspend fun releaseAllKeysWithRetry(): Boolean {
        // Preserve all idempotent release attempts. One locally accepted all-up report
        // suffices for release; this still cannot prove host delivery.
        var accepted = false
        repeat(RELEASE_ATTEMPTS) { attempt ->
            inputSession.write { destination ->
                report.reset()
                val snapshot = report.bytes.copyOf()
                try { accepted = destination.send(KeyboardReport.ID, snapshot) || accepted }
                catch (e: CancellationException) { throw e }
                catch (e: SecurityException) {
                    Log.e(TAG, "releaseKey 失敗(嘗試 ${attempt + 1}): ${e.message}")
                }
            }
            if (attempt + 1 < RELEASE_ATTEMPTS) delay(RELEASE_RETRY_GAP_MS)
        }
        return accepted
    }

    fun resetImmediately() = inputSession.reset {
        report.reset()
        val snapshot = report.bytes.copyOf()
        try { sink.send(KeyboardReport.ID, snapshot) }
        catch (e: CancellationException) { throw e }
        catch (e: SecurityException) { Log.w(TAG, "resetImmediately 略過: ${e.message}") }
    }

    companion object {
        internal const val NAVIGATION_QUEUE_WAIT_MS = 30_000L
        private const val TAG = "HidKeyboardSender"

        // Existing host pacing, not Bluetooth protocol requirements or measured minima.
        // Keep values unchanged until actual host key events/text are compared per mechanism.
        private const val TAP_KEY_HOLD_MS = 50L // UI tap: keep key down before all-up retries.
        private const val EXPLICIT_TAP_REPORT_GAP_MS = 10L // IME tap: after both down and up.
        private const val TEXT_RESET_SETTLE_MS = 15L // Let the pre-text all-up settle.
        private const val ASCII_KEY_HOLD_MS = 25L // ASCII down -> up, including repeated letters.
        private const val ASCII_RELEASE_GAP_MS = 20L // ASCII up -> next character down.
        private const val CHARSET_CHARACTER_GAP_MS = 20L // Between encoded Alt+numpad characters.
        private const val DECIMAL_CHARACTER_GAP_MS = 25L // Between Rich Edit codepoints.
        private const val HEX_REPORT_GAP_MS = 30L // Ctrl+Shift+U, hex digits and Enter reports.
        private const val HEX_SEQUENCE_SETTLE_MS = 40L // After entering/committing hex input.
        private const val ALT_NUMPAD_REPORT_GAP_MS = 20L // Alt/digits/up within one composition.
        private const val RELEASE_ATTEMPTS = 3 // Idempotent all-up retries, not text retries.
        // Between attempts only; native host A/B/A verified UP, repeated text and cancellation.
        private const val RELEASE_RETRY_GAP_MS = 20L

        internal fun canEncodeForHidMode(text: String, mode: InputMode): Boolean {
            if (mode.mechanism != InputMode.Mechanism.ALT_NUMPAD_BYTES) return true
            val charsetName = mode.charsetName ?: return false
            return charsetAltCodes(text, charsetName) != null
        }

        /** Printable ASCII keeps the ordinary HID path; other codepoints use strict DBCS. */
        internal fun charsetAltCodes(text: String, charsetName: String): List<String>? {
            val encoder = try {
                Charset.forName(charsetName).newEncoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
            } catch (e: UnsupportedCharsetException) { return null }
            catch (e: java.nio.charset.IllegalCharsetNameException) { return null }
            val codes = mutableListOf<String>()
            var index = 0
            while (index < text.length) {
                val cp = text.codePointAt(index)
                val end = index + Character.charCount(cp)
                if (cp !in 32..126) {
                    if (Character.isISOControl(cp)) return null
                    val bytes = try { encoder.encode(CharBuffer.wrap(text, index, end)) }
                    catch (e: CharacterCodingException) { return null }
                    val width = bytes.remaining()
                    if (width !in 1..2) return null
                    var code = 0
                    while (bytes.hasRemaining()) code = (code shl 8) or (bytes.get().toInt() and 0xff)
                    // A leading zero selects Windows ANSI rather than OEM for one-byte codes.
                    codes += if (width == 1) "0" + code.toString().padStart(3, '0') else code.toString()
                }
                index = end
            }
            return codes
        }
    }
}
