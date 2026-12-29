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

/**
 * 删除滑轨的控制器会话：
 * - 预览期待删文字进 composing 区（内容不变、光标在删除点）；
 * - 右滑回减少、取消一字不差恢复、松手才真正删除；
 * - 组词中先删组词、超出再吸收已上屏尾；
 * - 密码 / OTP / 数字框不启用；宿主取不到文本降级按字数删。
 */
class InputControllerSlideDeleteTest {

    /** 内存版 InputConnection：组词区 + 光标语义与 EditText 对齐 */
    private class FakeConnection : InputConnection {
        val text = StringBuilder()
        var cursor = 0
            private set
        private var composingStart = -1
        private var composingEnd = -1
        var selected: String? = null
        var hideTextBeforeCursor = false

        fun content(): String = text.toString()
        fun composingText(): String =
            if (composingStart >= 0) text.substring(composingStart, composingEnd) else ""

        fun seed(value: String) {
            text.setLength(0)
            text.append(value)
            cursor = value.length
            composingStart = -1
            composingEnd = -1
        }

        override fun getTextBeforeCursor(n: Int, flags: Int): CharSequence? {
            if (hideTextBeforeCursor) return null
            val start = maxOf(0, cursor - n)
            return text.substring(start, cursor)
        }

        override fun getTextAfterCursor(n: Int, flags: Int): CharSequence =
            text.substring(cursor, minOf(text.length, cursor + n))

        override fun getSelectedText(flags: Int): CharSequence? = selected
        override fun getCursorCapsMode(reqModes: Int): Int = 0
        override fun getExtractedText(request: ExtractedTextRequest?, flags: Int): ExtractedText? = null

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            val start = maxOf(0, cursor - beforeLength)
            val end = minOf(text.length, cursor + afterLength)
            text.delete(start, end)
            cursor = start
            if (composingStart >= 0) {
                // 删除点在组词区之前时组词区整体前移（本测试的吸收路径）
                val removed = beforeLength.coerceAtMost(cursor + beforeLength - start)
                composingStart = maxOf(0, composingStart - removed)
                composingEnd = maxOf(composingStart, composingEnd - removed)
            }
            return true
        }

        override fun deleteSurroundingTextInCodePoints(before: Int, after: Int): Boolean =
            deleteSurroundingText(before, after)

        override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
            replaceComposing(text?.toString().orEmpty(), newCursorPosition, keepRegion = true)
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
            replaceComposing(text?.toString().orEmpty(), newCursorPosition, keepRegion = false)
            return true
        }

        private fun replaceComposing(value: String, newCursorPosition: Int, keepRegion: Boolean) {
            val regionStart: Int
            if (composingStart >= 0) {
                regionStart = composingStart
                text.replace(composingStart, composingEnd, value)
            } else {
                regionStart = cursor
                text.insert(cursor, value)
            }
            if (keepRegion) {
                composingStart = regionStart
                composingEnd = regionStart + value.length
            } else {
                composingStart = -1
                composingEnd = -1
            }
            cursor = if (newCursorPosition > 0) {
                regionStart + value.length + newCursorPosition - 1
            } else {
                regionStart + newCursorPosition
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
        override fun sendKeyEvent(event: KeyEvent?): Boolean = true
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
        inputType: Int = InputType.TYPE_CLASS_TEXT,
        hint: String? = null,
    ): InputController {
        val controller = InputController(BasicEngine(), InputMode.ENGLISH)
        // 单测 JVM 里 SpannableString 是桩会丢文本，注入恒等样式
        controller.slidePreviewStyler = { text, _ -> text }
        val info = EditorInfo().apply {
            this.inputType = inputType
            hintText = hint
        }
        controller.onStartInput(connection, info)
        return controller
    }

    private fun type(controller: InputController, word: String) {
        word.forEach { ch ->
            controller.onKey(KeySpec(KeyType.CHARACTER, text = ch.toString()))
        }
    }

    @Test
    fun `preview keeps text and commit deletes exactly`() {
        val connection = FakeConnection().apply { seed("See you Friday after work") }
        val controller = controller(connection)
        assertEquals(25, controller.beginSlideDelete())
        assertEquals(4, controller.updateSlideDelete(4))
        // 预览期全文不变，待删尾巴在组词区，光标停在删除点
        assertEquals("See you Friday after work", connection.content())
        assertEquals("work", connection.composingText())
        assertEquals("See you Friday after ".length, connection.cursor)
        // 右滑回减少预览
        assertEquals(2, controller.updateSlideDelete(2))
        assertEquals("rk", connection.composingText())
        assertEquals("See you Friday after work", connection.content())
        // 松手真正删除
        controller.commitSlideDelete(2)
        assertEquals("See you Friday after wo", connection.content())
        assertFalse(controller.slideDeleteActive)
    }

    @Test
    fun `cancel restores text exactly`() {
        val connection = FakeConnection().apply { seed("hello world") }
        val controller = controller(connection)
        controller.beginSlideDelete()
        controller.updateSlideDelete(5)
        assertEquals("world", connection.composingText())
        controller.cancelSlideDelete()
        assertEquals("hello world", connection.content())
        assertEquals("", connection.composingText())
        assertEquals("hello world".length, connection.cursor)
    }

    @Test
    fun `slide back to zero then commit deletes nothing`() {
        val connection = FakeConnection().apply { seed("abcdef") }
        val controller = controller(connection)
        controller.beginSlideDelete()
        controller.updateSlideDelete(3)
        controller.updateSlideDelete(0)
        assertEquals("abcdef", connection.content())
        controller.commitSlideDelete(0)
        assertEquals("abcdef", connection.content())
    }

    @Test
    fun `count capped by available text`() {
        val connection = FakeConnection().apply { seed("abc") }
        val controller = controller(connection)
        assertEquals(3, controller.beginSlideDelete())
        assertEquals(3, controller.updateSlideDelete(99))
        controller.commitSlideDelete(99)
        assertEquals("", connection.content())
    }

    @Test
    fun `composing deleted first then committed tail`() {
        val connection = FakeConnection().apply { seed("say ") }
        val controller = controller(connection)
        type(controller, "hello")
        assertEquals("say hello", connection.content())
        assertEquals("hello", connection.composingText())
        // 可删 = 已上屏 4 + 组词 5
        assertEquals(9, controller.beginSlideDelete())
        // 删 2：只动组词尾
        controller.updateSlideDelete(2)
        assertEquals("say hello", connection.content())
        assertEquals("hello", connection.composingText())
        // 删 7：组词全删 + 已上屏尾 "y " 被吸收进预览区
        controller.updateSlideDelete(7)
        assertEquals("say hello", connection.content())
        assertEquals("y hello", connection.composingText())
        // 滑回 2：已上屏尾恢复、组词预览回来
        controller.updateSlideDelete(2)
        assertEquals("say hello", connection.content())
        assertEquals("hello", connection.composingText())
        // 松手删 2 个组词字母，引擎与宿主同步
        controller.commitSlideDelete(2)
        assertEquals("say hel", connection.content())
        assertEquals("hel", controller.composing.toString())
    }

    @Test
    fun `commit beyond composing removes committed tail and resets engine`() {
        val connection = FakeConnection().apply { seed("say ") }
        val controller = controller(connection)
        type(controller, "hello")
        controller.beginSlideDelete()
        controller.updateSlideDelete(7)
        controller.commitSlideDelete(7)
        assertEquals("sa", connection.content())
        assertEquals("", controller.composing.toString())
        assertFalse(controller.hasComposition)
    }

    @Test
    fun `cancel with composing restores composing`() {
        val connection = FakeConnection().apply { seed("say ") }
        val controller = controller(connection)
        type(controller, "hello")
        controller.beginSlideDelete()
        controller.updateSlideDelete(8)
        controller.cancelSlideDelete()
        assertEquals("say hello", connection.content())
        assertEquals("hello", connection.composingText())
        assertEquals("hello", controller.composing.toString())
    }

    @Test
    fun `emoji grapheme counts as one`() {
        val connection = FakeConnection().apply { seed("a👨‍👩‍👧b") }
        val controller = controller(connection)
        // a + 家庭表情（ZWJ 序列）+ b = 3 个字素簇
        assertEquals(3, controller.beginSlideDelete())
        controller.updateSlideDelete(2)
        assertEquals("👨‍👩‍👧b", connection.composingText())
        controller.commitSlideDelete(2)
        assertEquals("a", connection.content())
    }

    @Test
    fun `password otp and number editors do not slide`() {
        val password = FakeConnection().apply { seed("secret") }
        assertEquals(
            -1,
            controller(
                password,
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            ).beginSlideDelete(),
        )
        val otp = FakeConnection().apply { seed("123456") }
        assertEquals(-1, controller(otp, hint = "请输入验证码").beginSlideDelete())
        val number = FakeConnection().apply { seed("12345") }
        assertEquals(-1, controller(number, InputType.TYPE_CLASS_NUMBER).beginSlideDelete())
        val phone = FakeConnection().apply { seed("1380000") }
        assertEquals(-1, controller(phone, InputType.TYPE_CLASS_PHONE).beginSlideDelete())
    }

    @Test
    fun `selection and empty text do not slide`() {
        val selected = FakeConnection().apply {
            seed("hello")
            selected = "ell"
        }
        assertEquals(-1, controller(selected).beginSlideDelete())
        val empty = FakeConnection()
        assertEquals(-1, controller(empty).beginSlideDelete())
    }

    @Test
    fun `host without text before cursor degrades to count delete`() {
        val connection = FakeConnection().apply {
            seed("hello world")
            hideTextBeforeCursor = true
        }
        val controller = controller(connection)
        assertEquals(48, controller.beginSlideDelete())
        // 降级不预览：宿主文本在松手前不动
        controller.updateSlideDelete(5)
        assertEquals("hello world", connection.content())
        assertEquals("", connection.composingText())
        controller.commitSlideDelete(5)
        assertEquals("hello ", connection.content())
    }

    @Test
    fun `finish input cancels preview without deleting`() {
        val connection = FakeConnection().apply { seed("hello world") }
        val controller = controller(connection)
        controller.beginSlideDelete()
        controller.updateSlideDelete(5)
        controller.onFinishInput()
        assertEquals("hello world", connection.content())
        assertFalse(controller.slideDeleteActive)
    }

    @Test
    fun `typing during preview cancels it first`() {
        val connection = FakeConnection().apply { seed("hello ") }
        val controller = controller(connection)
        controller.beginSlideDelete()
        controller.updateSlideDelete(3)
        type(controller, "x")
        // 预览已恢复，打字正常进组词
        assertEquals("hello x", connection.content())
        assertFalse(controller.slideDeleteActive)
        assertTrue(controller.hasComposition)
    }
}
