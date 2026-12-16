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
import com.board.ime.engine.RimeEngine
import com.board.ime.keyboard.KeySpec
import com.board.ime.keyboard.KeyType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 验证码 / 数字直上屏：逐字 commit、不进 composing，宿主多框跳格不被组词拖累 */
class InputControllerOtpDirectDigitTest {

    private class FakeConnection : InputConnection {
        val text = StringBuilder()
        var cursor = 0
        val commits = mutableListOf<String>()
        val composingCalls = mutableListOf<String>()
        private var composingStart = -1
        private var composingEnd = -1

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
            composingCalls += text?.toString().orEmpty()
            replaceComposing(text?.toString().orEmpty())
            return true
        }

        override fun setComposingRegion(start: Int, end: Int): Boolean = true

        override fun finishComposingText(): Boolean {
            composingStart = -1
            composingEnd = -1
            return true
        }

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            commits += text?.toString().orEmpty()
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
        info: EditorInfo,
        engine: RimeEngine = RimeEngine(BasicEngine()),
    ): InputController {
        val controller = InputController(engine, InputMode.CHINESE)
        controller.onStartInput(connection, info, keepLayer = false)
        return controller
    }

    private fun digit(controller: InputController, d: String) =
        controller.onKey(KeySpec(KeyType.CHARACTER, text = d))

    @Test
    fun `number editor digits commit one by one without composing`() {
        val connection = FakeConnection()
        val info = EditorInfo().apply { inputType = InputType.TYPE_CLASS_NUMBER }
        val controller = controller(connection, info)
        assertEquals(InputMode.NUMBER_PAD, controller.mode)
        "123456".forEach { digit(controller, it.toString()) }
        assertEquals(listOf("1", "2", "3", "4", "5", "6"), connection.commits)
        assertTrue(connection.composingCalls.all { it.isEmpty() })
        assertEquals("123456", connection.text.toString())
        assertEquals("", controller.composing.toString())
    }

    @Test
    fun `numeric password editor opens pad and digits direct commit`() {
        val connection = FakeConnection()
        val info = EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        }
        val controller = controller(connection, info)
        assertEquals(InputMode.NUMBER_PAD, controller.mode)
        digit(controller, "8")
        digit(controller, "8")
        assertEquals(listOf("8", "8"), connection.commits)
        // ← 回英文层，不能绕进中文
        controller.onKey(KeySpec(KeyType.TO_LETTERS))
        assertEquals(InputMode.ENGLISH, controller.mode)
    }

    @Test
    fun `otp autofill hint and hint text open pad in text editor`() {
        val byHint = controller(
            FakeConnection(),
            EditorInfo().apply {
                inputType = InputType.TYPE_CLASS_TEXT
                privateImeOptions = "smsOTPCode"
            },
        )
        assertEquals(InputMode.NUMBER_PAD, byHint.mode)

        val byText = controller(
            FakeConnection(),
            EditorInfo().apply {
                inputType = InputType.TYPE_CLASS_TEXT or
                    InputType.TYPE_TEXT_VARIATION_PASSWORD
                hintText = "请输入短信验证码"
            },
        )
        assertEquals(InputMode.NUMBER_PAD, byText.mode)
    }

    @Test
    fun `manual number layer digits direct commit and backspace deletes committed digit`() {
        val connection = FakeConnection()
        val info = EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT }
        val controller = controller(connection, info)
        controller.onKey(KeySpec(KeyType.TO_NUMBERS))
        assertEquals(InputMode.NUMBER, controller.mode)
        digit(controller, "1")
        digit(controller, "2")
        controller.onKey(KeySpec(KeyType.BACKSPACE))
        assertEquals("1", connection.text.toString())
        assertEquals(listOf("1", "2"), connection.commits)
    }

    @Test
    fun `numeric custom word candidate survives direct commit and pick replaces digits`() {
        val connection = FakeConnection()
        val engine = RimeEngine(BasicEngine())
        engine.setNumericCustomPhrases(mapOf("520" to listOf("我爱你")))
        val info = EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT }
        val controller = controller(connection, info, engine)
        controller.onKey(KeySpec(KeyType.TO_NUMBERS))
        "520".forEach { digit(controller, it.toString()) }
        assertEquals("520", connection.text.toString())
        val texts = controller.candidates.map { it.text }
        assertTrue("我爱你" in texts)
        controller.pickCandidate(texts.indexOf("我爱你"))
        assertEquals("我爱你", connection.text.toString())
    }

    @Test
    fun `at sign then digit in number layer keeps both`() {
        val connection = FakeConnection()
        val info = EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT }
        val controller = controller(connection, info)
        controller.onKey(KeySpec(KeyType.TO_NUMBERS))
        controller.onKey(KeySpec(KeyType.SYMBOL, text = "@"))
        digit(controller, "1")
        assertEquals("@1", connection.text.toString())
    }

    @Test
    fun `space does not pick numeric custom and backspace reopens it`() {
        val connection = FakeConnection()
        val engine = RimeEngine(BasicEngine())
        engine.setNumericCustomPhrases(mapOf("520" to listOf("我爱你")))
        val info = EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT }
        val controller = controller(connection, info, engine)
        controller.onKey(KeySpec(KeyType.TO_NUMBERS))
        "520".forEach { digit(controller, it.toString()) }
        controller.onKey(KeySpec(KeyType.BACKSPACE))
        assertEquals("52", connection.text.toString())
        assertTrue(controller.candidates.none { it.text == "我爱你" })
        digit(controller, "0")
        assertTrue(controller.candidates.any { it.text == "我爱你" })
        controller.onKey(KeySpec(KeyType.SPACE))
        assertEquals("520 ", connection.text.toString())
    }

    @Test
    fun `paste breaks digit run and password manual digits direct commit`() {
        val connection = FakeConnection()
        val engine = RimeEngine(BasicEngine())
        engine.setNumericCustomPhrases(mapOf("520" to listOf("我爱你")))
        val info = EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT }
        val controller = controller(connection, info, engine)
        controller.onKey(KeySpec(KeyType.TO_NUMBERS))
        digit(controller, "5")
        controller.commitText("20") // 粘贴整串：宿主分发与否属宿主，影子串必须断开
        assertEquals("520", connection.text.toString())
        assertTrue(controller.candidates.none { it.text == "我爱你" })

        val pwConnection = FakeConnection()
        val pw = controller(
            pwConnection,
            EditorInfo().apply {
                inputType = InputType.TYPE_CLASS_TEXT or
                    InputType.TYPE_TEXT_VARIATION_PASSWORD
            },
        )
        pw.onKey(KeySpec(KeyType.TO_NUMBERS))
        digit(pw, "9")
        digit(pw, "9")
        assertEquals(listOf("9", "9"), pwConnection.commits)
    }

    @Test
    fun `numeric custom candidate dies after cursor moves away`() {
        val connection = FakeConnection()
        val engine = RimeEngine(BasicEngine())
        engine.setNumericCustomPhrases(mapOf("520" to listOf("我爱你")))
        val info = EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT }
        val controller = controller(connection, info, engine)
        controller.onKey(KeySpec(KeyType.TO_NUMBERS))
        "520".forEach { digit(controller, it.toString()) }
        connection.cursor = 0 // 模拟宿主跳格 / 用户移光标
        assertTrue(controller.candidates.none { it.text == "我爱你" })
    }
}
