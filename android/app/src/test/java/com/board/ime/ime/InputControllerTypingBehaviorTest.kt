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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.4 新增的大厂 / iOS 式打字行为：
 * - 双击空格 = 「. 」
 * - 英文句首自动大写（一次性 Shift，输入后自动复位）
 * - 回车键动作标签（发送 / 搜索 / 前往…）
 * - 密码 / 邮箱 / 网址框关闭英文联想
 */
class InputControllerTypingBehaviorTest {

    /** 极简内存版 InputConnection：只实现控制器真正用到的语义（组词区 + 光标） */
    private class FakeConnection : InputConnection {
        val text = StringBuilder()
        private var cursor = 0
        private var composingStart = -1
        private var composingEnd = -1

        fun content(): String = text.toString()

        override fun getTextBeforeCursor(n: Int, flags: Int): CharSequence {
            val start = maxOf(0, cursor - n)
            return text.substring(start, cursor)
        }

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

        override fun performEditorAction(editorAction: Int): Boolean = true
        override fun performContextMenuAction(id: Int): Boolean = true
        override fun beginBatchEdit(): Boolean = true
        override fun endBatchEdit(): Boolean = true
        private var enterDownPending = false

        override fun sendKeyEvent(event: KeyEvent?): Boolean {
            // 模拟多行编辑器处理 KEYCODE_ENTER：down/up 一对插入一个换行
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

    private fun textEditorInfo(flags: Int = 0): EditorInfo = EditorInfo().apply {
        inputType = InputType.TYPE_CLASS_TEXT or flags
    }

    private fun englishController(
        connection: FakeConnection,
        info: EditorInfo?,
    ): InputController {
        val controller = InputController(BasicEngine(), InputMode.ENGLISH)
        controller.doubleSpacePeriod = { true }
        controller.autoCapitalize = { true }
        controller.onStartInput(connection, info)
        return controller
    }

    private fun type(controller: InputController, word: String) {
        word.forEach { ch ->
            controller.onKey(KeySpec(KeyType.CHARACTER, text = ch.toString()))
        }
    }

    @Test
    fun `double space after a word becomes period space`() {
        val connection = FakeConnection()
        val controller = englishController(connection, textEditorInfo())
        type(controller, "hi")
        controller.onSpace()
        assertEquals("hi ", connection.content())
        controller.onSpace()
        assertEquals("hi. ", connection.content())
    }

    @Test
    fun `double space does not fire when the feature is off`() {
        val connection = FakeConnection()
        val controller = InputController(BasicEngine(), InputMode.ENGLISH)
        controller.doubleSpacePeriod = { false }
        controller.onStartInput(connection, textEditorInfo())
        type(controller, "hi")
        controller.onSpace()
        controller.onSpace()
        assertEquals("hi  ", connection.content())
    }

    @Test
    fun `chinese double space becomes full width period`() {
        val connection = FakeConnection()
        val controller = InputController(BasicEngine(), InputMode.CHINESE)
        controller.doubleSpacePeriod = { true }
        controller.onStartInput(connection, textEditorInfo())
        connection.commitText("好", 1)
        controller.onSpace()
        assertEquals("好 ", connection.content())
        controller.onSpace()
        assertEquals("好。", connection.content())
    }

    @Test
    fun `auto capitalize turns on shift at field start and resets after one letter`() {
        val connection = FakeConnection()
        val controller = englishController(
            connection,
            textEditorInfo(InputType.TYPE_TEXT_FLAG_CAP_SENTENCES),
        )
        assertTrue(controller.shiftActive)
        type(controller, "h")
        assertFalse(controller.shiftActive)
        controller.onSpace()
        assertEquals("H ", connection.content())
    }

    @Test
    fun `auto capitalize turns on shift after a sentence end`() {
        val connection = FakeConnection()
        val controller = englishController(
            connection,
            textEditorInfo(InputType.TYPE_TEXT_FLAG_CAP_SENTENCES),
        )
        type(controller, "hi")
        controller.onKey(KeySpec(KeyType.SYMBOL, text = "."))
        controller.onSpace()
        assertEquals("Hi. ", connection.content())
        assertTrue(controller.shiftActive)
    }

    @Test
    fun `email editor disables english suggestions`() {
        val engine = BasicEngine()
        val controller = InputController(engine, InputMode.ENGLISH)
        val info = EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
        }
        controller.onStartInput(FakeConnection(), info)
        assertFalse(engine.suggestionsEnabled)
        type(controller, "hel")
        assertTrue(controller.candidates.isEmpty())
    }

    @Test
    fun `password editor disables suggestions and forces english`() {
        val engine = BasicEngine()
        val controller = InputController(engine, InputMode.CHINESE)
        val info = EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        controller.onStartInput(FakeConnection(), info)
        assertFalse(engine.suggestionsEnabled)
        assertEquals(InputMode.ENGLISH, controller.mode)
    }

    @Test
    fun `number editor starts on the numeric pad`() {
        val controller = InputController(BasicEngine(), InputMode.CHINESE)
        val info = EditorInfo().apply { inputType = InputType.TYPE_CLASS_NUMBER }
        controller.onStartInput(FakeConnection(), info)
        assertEquals(InputMode.NUMBER_PAD, controller.mode)
    }

    @Test
    fun `enter action labels follow editor info`() {
        assertEquals("发送", InputController.enterActionLabel(EditorInfo.IME_ACTION_SEND, null))
        assertEquals("搜索", InputController.enterActionLabel(EditorInfo.IME_ACTION_SEARCH, null))
        assertEquals("前往", InputController.enterActionLabel(EditorInfo.IME_ACTION_GO, null))
        assertEquals("完成", InputController.enterActionLabel(EditorInfo.IME_ACTION_DONE, null))
        assertEquals(
            "自定义",
            InputController.enterActionLabel(EditorInfo.IME_ACTION_SEND, "自定义"),
        )
        assertNull(InputController.enterActionLabel(EditorInfo.IME_ACTION_NONE, null))
        assertNull(
            InputController.enterActionLabel(
                EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_ENTER_ACTION,
                null,
            ),
        )
    }

    @Test
    fun `enter inserts newline in multiline editor without action`() {
        val connection = FakeConnection()
        val controller = englishController(
            connection,
            textEditorInfo(InputType.TYPE_TEXT_FLAG_MULTI_LINE),
        )
        type(controller, "hi")
        controller.onSpace()
        controller.onEnter()
        assertEquals("hi \n", connection.content())
    }

    @Test
    fun `enter falls back to enter key event in single line editor without action`() {
        val connection = FakeConnection()
        val controller = englishController(connection, textEditorInfo())
        type(controller, "hi")
        controller.onSpace()
        controller.onEnter()
        // 无组词无 action：补发 KEYCODE_ENTER 交宿主处理（跳下一项 / 提交），
        // 假连接按多行语义插入换行证明键事件确实发出去了
        assertEquals("hi \n", connection.content())
    }

    @Test
    fun `apostrophe continues english composition`() {
        val connection = FakeConnection()
        val controller = englishController(connection, textEditorInfo())
        type(controller, "don")
        controller.onKey(KeySpec(KeyType.SYMBOL, text = "'"))
        type(controller, "t")
        controller.onSpace()
        assertEquals("don't ", connection.content())
    }
}
