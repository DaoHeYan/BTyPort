package io.github.daoheyan.btyport.input

import android.content.Context
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager

/**
 * 取代以前的 hidden EditText。極簡 View：唯一職責就是當 IME 的對接 anchor，
 * 並透過 [BTyPortInputConnection] 把 IME 動作翻成「送到 PC」的指令。
 *
 * 不繼承 EditText 是為了徹底避開 Editable / TextWatcher / Layout 那套，
 * 文字狀態完全由 [BTyPortInputConnection] 內部 buffer 管理。
 */
class BTyPortInputView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private var sinkFactory: (() -> BTyPortInputConnection.Sink)? = null
    private var activeConnection: BTyPortInputConnection? = null

    init {
        isFocusable = true
        isFocusableInTouchMode = true
    }

    fun setSinkFactory(factory: () -> BTyPortInputConnection.Sink) {
        sinkFactory = factory
    }

    fun discardInputConnection() { activeConnection = null }

    override fun onCheckIsTextEditor(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val s = sinkFactory?.invoke() ?: return null
        outAttrs.inputType = EditorInfo.TYPE_CLASS_TEXT or
            EditorInfo.TYPE_TEXT_FLAG_MULTI_LINE or
            EditorInfo.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_ACTION_NONE or
            EditorInfo.IME_FLAG_NO_FULLSCREEN or
            EditorInfo.IME_FLAG_NO_EXTRACT_UI
        outAttrs.initialSelStart = 0
        outAttrs.initialSelEnd = 0
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        lateinit var created: BTyPortInputConnection
        created = BTyPortInputConnection(this, s) { selStart, selEnd, compStart, compEnd ->
            if (activeConnection === created) {
                imm?.updateSelection(this, selStart, selEnd, compStart, compEnd)
            }
        }
        activeConnection = created
        return created
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        // 部分 IME / 實體鍵盤會直接走 dispatchKeyEvent 而非 InputConnection.sendKeyEvent。
        // 把這條路徑也接到 connection，行為一致。
        activeConnection?.let { if (it.sendKeyEvent(event)) return true }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        activeConnection?.let { if (it.sendKeyEvent(event)) return true }
        return super.onKeyUp(keyCode, event)
    }
}
