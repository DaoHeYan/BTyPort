package io.github.daoheyan.btyport.input

import android.text.Editable
import android.text.Selection
import android.text.TextUtils
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.*
import io.github.daoheyan.btyport.BuildConfig

/** IME editor with a bounded local history; the remote caret stays at the end of its mirror.
 * Middle edits rewrite the changed tail, including the untouched suffix. Non-ASCII composition
 * remains pending until commit/finish; ASCII composition is mirrored immediately.
 */
class BTyPortInputConnection(
    targetView: View,
    private val sink: Sink,
    private val onSelectionChanged: (selStart: Int, selEnd: Int, composingStart: Int, composingEnd: Int) -> Unit = { _, _, _, _ -> },
) : BaseInputConnection(targetView, true) {
    interface Sink {
        fun sendText(text: String)
        /** Counts Unicode code points, not UTF-16 code units. Host deletion behavior needs validation. */
        fun sendBackspaces(count: Int)
        fun sendEnter()
    }
    private val text = StringBuilder()
    private var mirrored = ""
    private var selStart = 0
    private var selEnd = 0
    private var composingStart = -1
    private var composingEnd = -1
    private var composingPendingRemote = false
    private val editable: Editable = Editable.Factory.getInstance().newEditable("")
    private var batchDepth = 0
    private var dirtySync = false
    private var dirtyTrim = false
    private var dirtyNewlineReset = false
    private var lastReportedSelStart = 0
    private var lastReportedSelEnd = 0
    private var lastReportedCompStart = -1
    private var lastReportedCompEnd = -1
    private fun hasComposing() = composingStart >= 0
    private fun clearComposition() { composingStart = -1; composingEnd = -1; composingPendingRemote = false }

    private fun notifySelectionIfNeeded() {
        if (batchDepth > 0) return
        if (selStart == lastReportedSelStart && selEnd == lastReportedSelEnd &&
            composingStart == lastReportedCompStart && composingEnd == lastReportedCompEnd) return
        lastReportedSelStart = selStart
        lastReportedSelEnd = selEnd
        lastReportedCompStart = composingStart
        lastReportedCompEnd = composingEnd
        onSelectionChanged(selStart, selEnd, composingStart, composingEnd)
    }

    private fun trace(event: String) {
        if (BuildConfig.DEBUG) {
            ImeDebugRecorder.log(
                "ic=${System.identityHashCode(this)} b=$batchDepth $event buf(${text.length})=${ImeDebugRecorder.quote(text)} mir(${mirrored.length})=${ImeDebugRecorder.quote(mirrored)} sel=$selStart:$selEnd comp=$composingStart:$composingEnd"
            )
        }
    }
    override fun beginBatchEdit(): Boolean {
        batchDepth++
        trace("beginBatchEdit")
        return true
    }
    override fun endBatchEdit(): Boolean {
        if (batchDepth > 0) batchDepth--
        trace("endBatchEdit")
        if (batchDepth == 0) {
            if (dirtySync) {
                dirtySync = false
                syncRemoteNow()
            }
            if (dirtyNewlineReset) {
                dirtyNewlineReset = false
                dirtyTrim = false
                text.clear(); mirrored = ""; selStart = 0; selEnd = 0
            }
            if (dirtyTrim) {
                dirtyTrim = false
                trimBufferNow()
            }
            notifySelectionIfNeeded()
        }
        return batchDepth > 0
    }
    override fun getEditable(): Editable {
        editable.replace(0, editable.length, text)
        Selection.setSelection(editable, selStart, selEnd)
        removeComposingSpans(editable)
        return editable
    }
    override fun getCursorCapsMode(reqModes: Int): Int = TextUtils.getCapsMode(text, selStart, reqModes)
    @androidx.annotation.RequiresApi(31)
    override fun getSurroundingText(beforeLength: Int, afterLength: Int, flags: Int): SurroundingText? {
        if (beforeLength < 0 || afterLength < 0) return null
        val start = (selStart - beforeLength).coerceAtLeast(0)
        val end = (selEnd.toLong() + afterLength).coerceAtMost(text.length.toLong()).toInt()
        return SurroundingText(text.substring(start, end), selStart - start, selEnd - start, start)
    }
    @androidx.annotation.RequiresApi(33)
    override fun takeSnapshot(): TextSnapshot = TextSnapshot(
        SurroundingText(text.toString(), selStart, selEnd, 0), composingStart, composingEnd,
        getCursorCapsMode(TextUtils.CAP_MODE_CHARACTERS or TextUtils.CAP_MODE_WORDS or TextUtils.CAP_MODE_SENTENCES),
    )

    /** Never retain half a surrogate at an edit or diff boundary. */
    private fun boundary(position: Int): Boolean = position in 0..text.length &&
        !(position > 0 && position < text.length && Character.isHighSurrogate(text[position - 1]) && Character.isLowSurrogate(text[position]))
    private fun cursor(start: Int, length: Int, requested: Int): Int {
        val candidate = (if (requested > 0) start.toLong() + length + requested - 1 else start.toLong() + requested)
            .coerceIn(0, text.length.toLong()).toInt()
        return if (boundary(candidate)) candidate else candidate - 1
    }
    private fun syncRemote() {
        if (batchDepth > 0) { dirtySync = true; return }
        syncRemoteNow()
    }
    private fun syncRemoteNow() {
        val target = if (hasComposing() && composingPendingRemote &&
            !text.substring(composingStart, composingEnd).all { it.code in 32..126 })
            text.substring(0, composingStart) + text.substring(composingEnd) else text.toString()
        var common = 0
        while (common < minOf(mirrored.length, target.length) && mirrored[common] == target[common]) common++
        if (common > 0 && common < mirrored.length && Character.isHighSurrogate(mirrored[common - 1]) && Character.isLowSurrogate(mirrored[common])) common--
        val backspaces = mirrored.codePointCount(common, mirrored.length)
        val tail = target.substring(common)
        trace("syncRemote common=$common bs=$backspaces tail=${ImeDebugRecorder.quote(tail)}")
        if (backspaces > 0) sink.sendBackspaces(backspaces)
        if (tail.isNotEmpty()) sink.sendText(tail)
        mirrored = target
    }
    private fun wellFormed(s: CharSequence): Boolean {
        var i = 0
        while (i < s.length) {
            if (Character.isHighSurrogate(s[i])) {
                if (i + 1 >= s.length || !Character.isLowSurrogate(s[i + 1])) return false
                i += 2
            } else {
                if (Character.isLowSurrogate(s[i])) return false
                i++
            }
        }
        return true
    }
    private fun replace(
        s: String,
        newCursorPosition: Int,
        composing: Boolean,
        pendingRemote: Boolean = true,
    ): Boolean {
        if (!wellFormed(s)) return false
        // Canonicalize before storing text, composition spans, cursor coordinates or
        // the remote mirror. Filtering only at the transport would desynchronize edits.
        val canonical = s.replace("\r\n", "\n").replace('\r', '\n')
        val from = if (hasComposing()) composingStart else selStart
        val to = if (hasComposing()) composingEnd else selEnd
        if (!boundary(from) || !boundary(to)) return false
        text.replace(from, to, canonical)
        if (composing && canonical.isNotEmpty()) {
            composingStart = from
            composingEnd = from + canonical.length
            composingPendingRemote = pendingRemote
        } else clearComposition()
        selStart = cursor(from, canonical.length, newCursorPosition)
        selEnd = selStart
        if (!composing && canonical.contains('\n')) {
            // Committing a newline moves the host caret beyond this history: flush first and
            // clear local mirror so subsequent edits/backspaces never cross the newline boundary.
            if (batchDepth == 0) {
                dirtySync = false
                dirtyTrim = false
                dirtyNewlineReset = false
                syncRemoteNow()
                text.clear(); mirrored = ""; selStart = 0; selEnd = 0
                notifySelectionIfNeeded()
            } else {
                dirtySync = true
                dirtyNewlineReset = true
            }
            return true
        }
        syncRemote()
        trimBuffer()
        notifySelectionIfNeeded()
        return true
    }
    override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
        trace("setComposingText text=${ImeDebugRecorder.quote(text)} cursor=$newCursorPosition")
        return replace(text?.toString() ?: "", newCursorPosition, true)
    }
    override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
        trace("commitText text=${ImeDebugRecorder.quote(text)} cursor=$newCursorPosition")
        return replace(text?.toString() ?: "", newCursorPosition, false)
    }
    override fun replaceText(start: Int, end: Int, text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?): Boolean {
        require(start >= 0 && end >= 0)
        val from = minOf(start, end).coerceAtMost(this.text.length)
        val to = maxOf(start, end).coerceAtMost(this.text.length)
        if (!boundary(from) || !boundary(to)) return false
        if (!wellFormed(text)) return false
        trace("replaceText range=$start:$end text=${ImeDebugRecorder.quote(text)} cursor=$newCursorPosition")
        clearComposition()
        // Replace atomically: don't flush the old pending candidate or trim its coordinates first.
        selStart = from; selEnd = to
        return commitText(text, newCursorPosition)
    }
    override fun setComposingRegion(start: Int, end: Int): Boolean {
        trace("setComposingRegion range=$start:$end")
        val from = minOf(start, end).coerceIn(0, text.length)
        val to = maxOf(start, end).coerceIn(0, text.length)
        if (!boundary(from) || !boundary(to)) return false
        val keepPending = hasComposing() && composingPendingRemote &&
            from >= composingStart && to <= composingEnd
        clearComposition()
        if (from != to) {
            composingStart = from
            composingEnd = to
            composingPendingRemote = keepPending
        }
        syncRemote()
        notifySelectionIfNeeded()
        return true
    }
    override fun finishComposingText(): Boolean {
        trace("finishComposingText")
        clearComposition(); syncRemote(); trimBuffer(); notifySelectionIfNeeded(); return true
    }
    override fun setSelection(start: Int, end: Int): Boolean {
        trace("setSelection range=$start:$end")
        if (!boundary(start) || !boundary(end)) return false
        selStart = minOf(start, end); selEnd = maxOf(start, end)
        notifySelectionIfNeeded()
        return true
    }
    override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
        trace("deleteSurroundingText before=$beforeLength after=$afterLength")
        if (beforeLength < 0 || afterLength < 0) return false
        val from = selStart - minOf(beforeLength, selStart)
        val to = selEnd + minOf(afterLength, text.length - selEnd)
        if (!boundary(from) || !boundary(to)) return false
        return deleteRanges(from, to)
    }
    override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean {
        trace("deleteSurroundingTextInCodePoints before=$beforeLength after=$afterLength")
        if (beforeLength < 0 || afterLength < 0) return false
        val before = Character.codePointCount(text, 0, selStart)
        val after = Character.codePointCount(text, selEnd, text.length)
        return deleteRanges(Character.offsetByCodePoints(text, selStart, -minOf(before, beforeLength)),
            Character.offsetByCodePoints(text, selEnd, minOf(after, afterLength)))
    }
    private fun deleteRanges(from: Int, to: Int): Boolean {
        val before = selStart - from
        val after = to - selEnd
        if (before == 0 && after == 0) return true
        val oldStart = selStart
        val oldEnd = selEnd
        text.delete(oldEnd, to)
        text.delete(from, oldStart)
        selStart = from; selEnd = oldEnd - before
        if (hasComposing()) {
            // Preserve a disjoint composition; an overlapping deletion ends it, matching the
            // existing policy so the next composingText starts a fresh region.
            val overlapsBefore = before > 0 && from < composingEnd && oldStart > composingStart
            val overlapsAfter = after > 0 && oldEnd < composingEnd && to > composingStart
            if (overlapsBefore || overlapsAfter) clearComposition()
            else {
                if (composingStart >= to) { composingStart -= after; composingEnd -= after }
                if (composingStart >= oldStart) { composingStart -= before; composingEnd -= before }
            }
        }
        syncRemote()
        notifySelectionIfNeeded()
        return true
    }
    override fun sendKeyEvent(event: KeyEvent): Boolean {
        val codePoint = if (!event.isCtrlPressed && !event.isAltPressed && !event.isMetaPressed) event.unicodeChar else 0
        val printable = Character.isValidCodePoint(codePoint) && codePoint > 0 && !Character.isISOControl(codePoint)
        val handled = printable || event.keyCode == KeyEvent.KEYCODE_DEL || event.keyCode == KeyEvent.KEYCODE_ENTER
        if (event.action == KeyEvent.ACTION_UP) return handled
        if (event.action != KeyEvent.ACTION_DOWN) return false
        trace("sendKeyEvent code=${event.keyCode} unicode=$codePoint")
        when (event.keyCode) {
            KeyEvent.KEYCODE_DEL -> {
                if (hasComposing() && selStart >= composingStart && selEnd <= composingEnd && selEnd > composingStart) {
                    val wasPending = composingPendingRemote
                    val start = composingStart
                    val s = text.substring(composingStart, composingEnd)
                    val from = if (selStart == selEnd) text.offsetByCodePoints(selStart, -1) else selStart
                    val lengthAfterEdit = text.length - (selEnd - from)
                    val changed = s.removeRange(from - start, selEnd - start)
                    val accepted = replace(changed, 1, composing = true, pendingRemote = wasPending)
                    if (accepted) {
                        val cursor = from - (lengthAfterEdit - text.length)
                        setSelection(cursor, cursor)
                    }
                    return accepted
                }
                if (selStart != selEnd) {
                    clearComposition()
                    return commitText("", 1)
                }
                if (selStart > 0) return deleteSurroundingTextInCodePoints(1, 0)
                if (text.isEmpty()) sink.sendBackspaces(1)
                return true
            }
            KeyEvent.KEYCODE_ENTER -> {
                clearComposition()
                dirtySync = false
                dirtyTrim = false
                dirtyNewlineReset = false
                syncRemoteNow()
                sink.sendEnter()
                // Enter moves the host caret beyond this history: don't rewrite across it later.
                text.clear(); mirrored = ""; selStart = 0; selEnd = 0
                notifySelectionIfNeeded()
                return true
            }
        }
        if (printable) { finishComposingText(); return commitText(String(Character.toChars(codePoint)), 1) }
        return false
    }
    override fun getTextBeforeCursor(n: Int, flags: Int): CharSequence = text.substring((selStart - n.coerceAtLeast(0)).coerceAtLeast(0), selStart)
    override fun getTextAfterCursor(n: Int, flags: Int): CharSequence = text.substring(selEnd, (selEnd.toLong() + n.coerceAtLeast(0)).coerceAtMost(text.length.toLong()).toInt())
    override fun getSelectedText(flags: Int): CharSequence? = if (selStart == selEnd) null else text.substring(selStart, selEnd)
    override fun getExtractedText(request: ExtractedTextRequest?, flags: Int) = ExtractedText().also {
        it.text = text.toString(); it.startOffset = 0; it.selectionStart = selStart; it.selectionEnd = selEnd
        it.partialStartOffset = -1; it.partialEndOffset = -1
    }
    private fun trimBuffer() {
        if (batchDepth > 0) { dirtyTrim = true; return }
        trimBufferNow()
    }
    private fun trimBufferNow() {
        if (text.length <= 400) return
        var drop = minOf(text.length - 200, selStart, selEnd)
        if (hasComposing()) drop = minOf(drop, composingStart)
        if (!boundary(drop)) drop--
        if (drop <= 0) return
        trace("trimBuffer drop=$drop")
        text.delete(0, drop); mirrored = mirrored.substring(drop)
        selStart -= drop; selEnd -= drop
        if (hasComposing()) { composingStart -= drop; composingEnd -= drop }
    }
}
