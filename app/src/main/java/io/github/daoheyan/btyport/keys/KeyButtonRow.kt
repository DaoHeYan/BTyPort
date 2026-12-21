package io.github.daoheyan.btyport.keys

import android.content.Context
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import androidx.core.content.ContextCompat
import io.github.daoheyan.btyport.R
import io.github.daoheyan.btyport.util.KeyboardUtil
import io.github.daoheyan.btyport.hid.HidKeyboardSender

/**
 * 動態建立功能鍵 / 快捷鍵按鈕列的 helper。
 *
 * 把 button 樣式（高度、padding、margin、背景）的重複程式碼集中於此，
 * MainActivity 只需呼叫 [addFunctionKeys] / [addShortcutKeys]。
 */
object KeyButtonRow {

    /**
     * 在 [container] 裡建立：地球鍵（Win+Space）+ Esc / Tab / Del / F5 / F11。
     */
    fun addFunctionKeys(
        container: LinearLayout,
        keyboard: HidKeyboardSender,
        onInputContextInvalidated: () -> Unit = {},
    ) {
        val ctx = container.context
        container.removeAllViews()

        // 地球鍵：Win + Space
        val switchImeHelp = ctx.getString(R.string.cd_key_input_switch)
        container.addView(
            makeButton(
                ctx, label = "🌐", textSize = 14f,
                background = R.drawable.btn_toggle_border,
            ).also {
                it.contentDescription = switchImeHelp
                it.tooltipText = switchImeHelp
                KeyButtonBinder.bindHold(
                    it, keyCode = 0x2C.toByte(), keyboard = keyboard,
                    modifierProvider = { KeyboardUtil.MOD_LEFT_GUI },
                    onPress = onInputContextInvalidated,
                )
            }
        )

        // 一般功能鍵
        listOf(
            "Esc" to KeyboardUtil.KEY_ESC,
            "Tab" to KeyboardUtil.KEY_TAB,
            "Del" to KeyboardUtil.KEY_DELETE,
            "F5" to KeyboardUtil.KEY_F5,
            "F11" to KeyboardUtil.KEY_F11,
        ).forEach { (label, code) ->
            container.addView(
                makeButton(
                    ctx, label = label, textSize = 11f,
                    background = R.drawable.btn_toggle_border,
                ).also {
                    // 一般功能鍵不帶修飾鍵，bindHoldWithDelay 的 modifierProvider 預設 { 0 }
                    KeyButtonBinder.bindHoldWithDelay(
                        it, keyCode = code, keyboard = keyboard,
                        onPress = onInputContextInvalidated,
                    )
                }
            )
        }
    }

    /**
     * 在 [container] 裡建立：Ctrl+C / Ctrl+V / Ctrl+X / Ctrl+Z 快捷鍵列。
     */
    fun addShortcutKeys(
        container: LinearLayout,
        keyboard: HidKeyboardSender,
        onInputContextInvalidated: () -> Unit = {},
    ) {
        val ctx = container.context
        container.removeAllViews()

        listOf(
            "Ctrl+C" to 0x06.toByte(),
            "Ctrl+V" to 0x19.toByte(),
            "Ctrl+X" to 0x1B.toByte(),
            "Ctrl+Z" to 0x1D.toByte(),
        ).forEach { (label, code) ->
            container.addView(
                makeButton(
                    ctx, label = label, textSize = 11f,
                    background = R.drawable.btn_shortcut_bg,
                    textColor = R.color.md_on_primary_container,
                    // 等寬分配：4 顆平均填滿整列，螢幕再窄也不會把最後一顆擠掉
                    // （這排不在 HorizontalScrollView 裡，不能靠 WRAP_CONTENT 溢出捲動）。
                    widthWeight = 1f,
                ).also {
                    KeyButtonBinder.bindHold(
                        it, keyCode = code, keyboard = keyboard,
                        modifierProvider = { KeyboardUtil.MOD_LEFT_CTRL },
                        onPress = onInputContextInvalidated,
                    )
                }
            )
        }
    }

    private fun makeButton(
        ctx: Context,
        label: String,
        textSize: Float,
        background: Int,
        textColor: Int = R.color.ui_text_secondary,
        widthWeight: Float? = null,
    ): Button {
        val dp = ctx.resources.displayMetrics.density
        return Button(ctx).apply {
            text = label
            this.textSize = textSize
            // 恢復 8/9 版本的 48dp 按鍵高度；觸控板以 weight 使用剩餘空間。
            // widthWeight != null → 寬度 0 + weight，整列等寬分配（給快捷鍵用）；
            // null → WRAP_CONTENT，隨文字撐開（給可捲動的功能鍵列用）。
            layoutParams = if (widthWeight != null) {
                LinearLayout.LayoutParams(0, (48 * dp).toInt(), widthWeight)
            } else {
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    (48 * dp).toInt()
                )
            }.apply { setMargins((6 * dp).toInt(), 0, (6 * dp).toInt(), 0) }
            setPadding((16 * dp).toInt(), 0, (16 * dp).toInt(), 0)
            setTextColor(ContextCompat.getColor(ctx, textColor))
            setBackgroundResource(background)
            stateListAnimator = null
        }
    }
}
