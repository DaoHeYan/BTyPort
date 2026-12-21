package io.github.daoheyan.btyport.receiver.ime

import android.text.InputType
import android.view.inputmethod.EditorInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EditorPolicyTest {
    @Test
    fun `all Android password variations are sensitive`() {
        val passwordTypes = listOf(
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD,
        )

        passwordTypes.forEach { inputType ->
            assertTrue(
                "Expected inputType 0x${inputType.toString(16)} to be sensitive",
                EditorPolicy.isSensitive(editorInfo(inputType)),
            )
        }
    }

    @Test
    fun `ordinary text editor is not sensitive`() {
        assertFalse(
            EditorPolicy.isSensitive(
                editorInfo(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_NORMAL),
            ),
        )
    }

    @Test
    fun `incognito editor is not sensitive`() {
        val incognito = editorInfo(InputType.TYPE_CLASS_TEXT).apply {
            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        }

        assertFalse(EditorPolicy.isSensitive(incognito))
        assertTrue(EditorPolicy.allowsText(incognito, "搜尋"))
    }

    @Test
    fun `TYPE_NULL editor is not a supported text target`() {
        val editor = editorInfo(InputType.TYPE_NULL)

        assertFalse(EditorPolicy.isSupported(editor))
        assertFalse(EditorPolicy.allowsText(editor, "must not inject"))
    }

    @Test
    fun `multiline flag controls whether newline text is allowed`() {
        val singleLine = editorInfo(InputType.TYPE_CLASS_TEXT)
        val multiline = editorInfo(
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
        )

        assertFalse(EditorPolicy.isMultiline(singleLine))
        assertTrue(EditorPolicy.isMultiline(multiline))
        assertFalse(EditorPolicy.allowsText(singleLine, "first\nsecond"))
        assertTrue(EditorPolicy.allowsText(multiline, "first\nsecond"))
        assertTrue(EditorPolicy.allowsText(singleLine, "ordinary text"))
    }

    @Test
    fun `default enter action only triggers for single-line fields without NO_ENTER_ACTION`() {
        val search = editorInfo(InputType.TYPE_CLASS_TEXT).apply {
            imeOptions = EditorInfo.IME_ACTION_SEARCH
        }
        val suppressed = editorInfo(InputType.TYPE_CLASS_TEXT).apply {
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_ENTER_ACTION
        }
        val multilineAction = editorInfo(
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
        ).apply {
            imeOptions = EditorInfo.IME_ACTION_SEND
        }
        val none = editorInfo(InputType.TYPE_CLASS_TEXT).apply {
            imeOptions = EditorInfo.IME_ACTION_NONE
        }
        val unspecified = editorInfo(InputType.TYPE_CLASS_TEXT).apply {
            imeOptions = EditorInfo.IME_ACTION_UNSPECIFIED
        }

        assertEquals(EditorInfo.IME_ACTION_SEARCH, EditorPolicy.defaultEnterAction(search))
        assertNull(EditorPolicy.defaultEnterAction(suppressed))
        assertNull(EditorPolicy.defaultEnterAction(multilineAction))
        assertNull(EditorPolicy.defaultEnterAction(none))
        assertNull(EditorPolicy.defaultEnterAction(unspecified))
    }

    private fun editorInfo(inputType: Int): EditorInfo =
        EditorInfo().apply { this.inputType = inputType }
}
