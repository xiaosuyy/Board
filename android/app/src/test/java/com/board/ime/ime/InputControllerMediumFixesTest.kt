package com.board.ime.ime

import android.os.Bundle
import android.os.Handler
import android.text.InputType
import android.view.KeyEvent
import android.view.inputmethod.CompletionInfo
import android.view.inputmethod.CorrectionInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputContentInfo
import com.board.ime.engine.BasicEngine
import com.board.ime.engine.InputMode
import com.board.ime.keyboard.KeySpec
import com.board.ime.keyboard.KeyType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 中等严重度修复回归：首候选空格、Shift、字素退格、回车动作、联想断开。 */
class InputControllerMediumFixesTest {

    private class FakeConnection : InputConnection {
        val text = StringBuilder()
        private var cursor = 0
        private var composingStart = -1
        private var composingEnd = -1
        val editorActions = ArrayList<Int>()
        var editorActionResult = true
        var enterKeyEvents = 0
        private var enterDownPending = false

        fun content(): String = text.toString()

        override fun getTextBeforeCursor(n: Int, flags: Int): CharSequence =
            text.substring(maxOf(0, cursor - n), cursor)

        override fun getTextAfterCursor(n: Int, flags: Int): CharSequence =
            text.substring(cursor, minOf(text.length, cursor + n))

        override fun getSelectedText(flags: Int): CharSequence? = null
        override fun getCursorCapsMode(reqModes: Int): Int = 0
        override fun getExtractedText(request: ExtractedTextRequest?, flags: Int): ExtractedText? = null

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            val start = maxOf(0, cursor - beforeLength)
            text.delete(start, cursor)
            cursor = start
            return true
        }

        override fun deleteSurroundingTextInCodePoints(before: Int, after: Int): Boolean =
            deleteSurroundingText(before, after)

        override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
            replaceComposing(text?.toString().orEmpty())
            return true
        }

        override fun setComposingRegion(start: Int, end: Int): Boolean {
            composingStart = start
            composingEnd = end
            return true
        }

        override fun finishComposingText(): Boolean {
            composingStart = -1
            composingEnd = -1
            return true
        }

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            replaceComposing(text?.toString().orEmpty())
            finishComposingText()
            return true
        }

        private fun replaceComposing(value: String) {
            if (composingStart >= 0) {
                text.replace(composingStart, composingEnd, value)
                cursor = composingStart + value.length
                composingEnd = cursor
            } else {
                text.insert(cursor, value)
                cursor += value.length
                composingStart = cursor - value.length
                composingEnd = cursor
            }
        }

        override fun commitCompletion(text: CompletionInfo?): Boolean = true
        override fun commitCorrection(correctionInfo: CorrectionInfo?): Boolean = true
        override fun setSelection(start: Int, end: Int): Boolean {
            cursor = end
            return true
        }

        override fun performEditorAction(editorAction: Int): Boolean {
            editorActions += editorAction
            return editorActionResult
        }

        override fun performContextMenuAction(id: Int): Boolean = true
        override fun beginBatchEdit(): Boolean = true
        override fun endBatchEdit(): Boolean = true

        override fun sendKeyEvent(event: KeyEvent?): Boolean {
            // 模拟多行编辑器处理 KEYCODE_ENTER：down/up 一对插入一个换行
            enterKeyEvents++
            if (!enterDownPending) {
                enterDownPending = true
                text.insert(cursor, "\n")
                cursor++
            } else {
                enterDownPending = false
            }
            return true
        }

        override fun clearMetaKeyStates(states: Int): Boolean = true
        override fun reportFullscreenMode(enabled: Boolean): Boolean = true
        override fun performPrivateCommand(action: String?, data: Bundle?): Boolean = true
        override fun requestCursorUpdates(cursorUpdateMode: Int): Boolean = true
        override fun getHandler(): Handler? = null
        override fun closeConnection() = Unit
        override fun commitContent(info: InputContentInfo, flags: Int, opts: Bundle?): Boolean = true
    }

    private fun controller(
        connection: FakeConnection,
        info: EditorInfo = EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT },
    ): InputController {
        val controller = InputController(BasicEngine(), InputMode.ENGLISH)
        controller.autoCapitalize = { true }
        controller.onStartInput(connection, info)
        return controller
    }

    private fun type(controller: InputController, word: String) {
        word.forEach { controller.onKey(KeySpec(KeyType.CHARACTER, text = it.toString())) }
    }

    private fun shift(controller: InputController) =
        controller.onKey(KeySpec(KeyType.SHIFT))

    @Test
    fun `space picks leading custom candidate`() {
        val connection = FakeConnection()
        val controller = controller(connection)
        controller.customSuggest = { raw ->
            if (raw == "abc") listOf(InputController.SmartCandidate("自定义词", "自定义词"))
            else emptyList()
        }
        type(controller, "abc")
        assertEquals("自定义词", controller.candidates.first().text)
        controller.onSpace()
        assertEquals("自定义词", connection.content())
    }

    @Test
    fun `space picks leading email domain`() {
        val connection = FakeConnection()
        val controller = controller(connection)
        type(controller, "user")
        controller.onKey(KeySpec(KeyType.SYMBOL, text = "@"))
        type(controller, "gm")
        assertEquals("gmail.com", controller.candidates.first().text)
        controller.onSpace()
        assertEquals("user@gmail.com", connection.content())
    }

    @Test
    fun `enter picks leading custom candidate`() {
        val connection = FakeConnection()
        val controller = controller(connection)
        controller.customSuggest = { raw ->
            if (raw == "abc") listOf(InputController.SmartCandidate("自定义词", "自定义词"))
            else emptyList()
        }
        type(controller, "abc")
        controller.onEnter()
        assertEquals("自定义词", connection.content())
    }

    @Test
    fun `auto cap shift can be tapped off`() {
        val connection = FakeConnection()
        val controller = controller(
            connection,
            EditorInfo().apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            },
        )
        assertTrue(controller.shiftActive)
        shift(controller)
        assertFalse(controller.shiftActive)
        type(controller, "a")
        assertEquals("a", connection.content().trimEnd())
    }

    @Test
    fun `caps lock single tap exits`() {
        val connection = FakeConnection()
        val controller = controller(connection)
        shift(controller)
        shift(controller)
        assertTrue(controller.capsLock)
        shift(controller)
        assertFalse(controller.capsLock)
        assertFalse(controller.shiftActive)
    }

    @Test
    fun `fast off then on is not caps lock`() {
        val connection = FakeConnection()
        val controller = controller(connection)
        var now = 1_000L
        controller.clock = { now }
        shift(controller) // on
        now += InputController.DOUBLE_TAP_TIMEOUT_MS + 50
        shift(controller) // off (slow, not double tap)
        assertFalse(controller.shiftActive)
        shift(controller) // fast on again
        assertTrue(controller.shiftActive)
        assertFalse(controller.capsLock)
    }

    @Test
    fun `grapheme length covers emoji sequences`() {
        assertEquals(2, InputController.lastGraphemeLength("e\u0301"))
        assertEquals(4, InputController.lastGraphemeLength("👍🏽"))
        assertEquals(2, InputController.lastGraphemeLength("é"))
        assertEquals(4, InputController.lastGraphemeLength("🇨🇳"))
        // ZWJ 家庭表情整簇
        val family = "👨‍👩‍👧"
        assertEquals(family.length, InputController.lastGraphemeLength("x$family"))
        assertEquals(1, InputController.lastGraphemeLength("ab"))
    }

    @Test
    fun `backspace deletes whole emoji`() {
        val connection = FakeConnection()
        val controller = controller(connection)
        controller.commitText("a😀")
        controller.onBackspace()
        assertEquals("a", connection.content())
    }

    @Test
    fun `enter uses custom action id and respects result`() {
        val connection = FakeConnection()
        val info = EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            imeOptions = EditorInfo.IME_ACTION_SEND
            actionId = 4242
        }
        val controller = controller(connection, info)
        connection.editorActionResult = true
        controller.onEnter()
        assertEquals(listOf(4242), connection.editorActions)
        assertEquals("", connection.content())

        // App 没处理动作：多行框回退 KEYCODE_ENTER 换行
        connection.editorActionResult = false
        controller.onEnter()
        assertEquals("\n", connection.content())
        assertEquals(2, connection.enterKeyEvents)
    }

    @Test
    fun `association cleared by punctuation`() {
        val connection = FakeConnection()
        val controller = controller(connection)
        controller.associationStore = AssociationStore(null, mapOf("hello" to listOf("world")))
        type(controller, "hello")
        controller.onSpace()
        assertEquals(listOf("world"), controller.candidates.map { it.text })
        controller.onKey(KeySpec(KeyType.PERIOD))
        assertTrue(controller.candidates.none { it.text == "world" })
        // 句号后空格也不复活联想
        controller.onSpace()
        assertTrue(controller.candidates.none { it.text == "world" })
    }

    @Test
    fun `selection change clears expression state`() {
        val connection = FakeConnection()
        val controller = InputController(BasicEngine(), InputMode.CHINESE)
        controller.onStartInput(
            connection,
            EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT },
        )
        // 直接验证光标移走后组词状态不复活：先制造组词再触发选区取消
        type(controller, "ni")
        assertTrue(controller.hasComposition)
        controller.onSelectionChanged(-1, -1)
        assertFalse(controller.hasComposition)
    }

    @Test
    fun `smart candidate cache expires`() {
        val connection = FakeConnection()
        // 智能日期候选只在中文语境注入
        val controller = InputController(BasicEngine(), InputMode.CHINESE)
        controller.onStartInput(connection, EditorInfo())
        var now = 1_000L
        controller.clock = { now }
        var calls = 0
        controller.smartSuggest = {
            calls++
            listOf(InputController.SmartCandidate("time$calls", "time$calls"))
        }
        type(controller, "sj")
        assertTrue(controller.candidates.any { it.text == "time1" })
        assertTrue(controller.candidates.any { it.text == "time1" })
        now += InputController.SMART_CACHE_TTL_MS + 1
        assertTrue(controller.candidates.any { it.text == "time2" })
    }
}
