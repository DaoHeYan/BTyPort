package io.github.daoheyan.btyport.receiver.ime

import android.text.InputType
import android.view.inputmethod.EditorInfo

object EditorPolicy {
    fun isSupported(editorInfo: EditorInfo): Boolean =
        editorInfo.inputType and InputType.TYPE_MASK_CLASS != InputType.TYPE_NULL

    /**
     * Password fields only. IME_FLAG_NO_PERSONALIZED_LEARNING (incognito tabs, some chats)
     * asks a keyboard not to learn from input; this one learns nothing, so it may type there.
     */
    fun isSensitive(editorInfo: EditorInfo): Boolean {
        val inputClass = editorInfo.inputType and InputType.TYPE_MASK_CLASS
        val variation = editorInfo.inputType and InputType.TYPE_MASK_VARIATION
        return when (inputClass) {
            InputType.TYPE_CLASS_TEXT -> variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD

            InputType.TYPE_CLASS_NUMBER ->
                variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD

            else -> false
        }
    }

    fun isMultiline(editorInfo: EditorInfo): Boolean =
        editorInfo.inputType and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_TEXT &&
            editorInfo.inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE != 0

    fun allowsText(editorInfo: EditorInfo, text: String): Boolean =
        isSupported(editorInfo) &&
            !isSensitive(editorInfo) &&
            ('\n' !in text || isMultiline(editorInfo))

    /** Non-null IME action only for single-line fields that request an explicit Enter action. */
    fun defaultEnterAction(editorInfo: EditorInfo): Int? {
        if (isMultiline(editorInfo)) return null
        if (editorInfo.imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION != 0) return null
        val action = editorInfo.imeOptions and EditorInfo.IME_MASK_ACTION
        return action.takeIf {
            it != EditorInfo.IME_ACTION_NONE && it != EditorInfo.IME_ACTION_UNSPECIFIED
        }
    }
}
