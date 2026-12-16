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
import com.board.ime.engine.Candidate
import com.board.ime.engine.EngineKey
import com.board.ime.engine.EngineResult
import com.board.ime.engine.InputEngine
import com.board.ime.engine.InputMode
import com.board.ime.keyboard.KeySpec
import com.board.ime.keyboard.KeyType
import com.board.ime.settings.KeyboardKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 直上屏同类问题修复回归：
 * 字母直上 / 邮箱强制英文 / pending @ / DATETIME 数字盘 / 粘贴逐字 /
 * 退格键事件与联想不吃首按 / 自动空格敏感门 / 上滑标点数字语境 / 回车语义。
 */
class InputControllerDirectInputFixesTest {

    private class FakeConnection : InputConnection {
        val text = StringBuilder()
        var cursor = 0
        val commits = mutableListOf<String>()
        var keyEvents = 0
        val editorActions = mutableListOf<Int>()
        private var composingStart = -1
        private var composingEnd = -1

        fun content(): String = text.toString()

        fun seedCommitted(value: String) {
            text.append(value)
            cursor = text.length
        }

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
            if (composingStart >= start) {
                composingStart = -1
                composingEnd = -1
            }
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

        override fun performEditorAction(editorAction: Int): Boolean {
            editorActions += editorAction
            return true
        }

        override fun performContextMenuAction(id: Int): Boolean = true
        override fun beginBatchEdit(): Boolean = true
        override fun endBatchEdit(): Boolean = true
        override fun sendKeyEvent(event: KeyEvent?): Boolean {
            keyEvents++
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

    /** 模拟 Rime 数字/符号层 @ 组词：@ 进 composing，其余按拉丁引擎语义 */
    private class FakeAtEngine : InputEngine {
        override val id = "fake-at"
        override val displayName = "FakeAt"
        override var mode: InputMode = InputMode.ENGLISH
        private var buffer = ""
        override val composing: CharSequence get() = buffer
        override fun candidates(): List<Candidate> = emptyList()
        override fun handleKey(key: EngineKey): EngineResult = when (key) {
            is EngineKey.Punctuation -> {
                buffer = key.text
                EngineResult.Composing(buffer)
            }
            is EngineKey.Letter -> {
                buffer += key.char
                EngineResult.Composing(buffer)
            }
            EngineKey.Space -> {
                val raw = buffer
                buffer = ""
                if (raw.isEmpty()) EngineResult.Ignored else EngineResult.Commit("$raw ")
            }
            EngineKey.Enter -> {
                val raw = buffer
                buffer = ""
                if (raw.isEmpty()) EngineResult.Ignored else EngineResult.Commit(raw)
            }
            EngineKey.Backspace -> {
                if (buffer.isEmpty()) {
                    EngineResult.Ignored
                } else {
                    buffer = buffer.dropLast(1)
                    EngineResult.Composing(buffer)
                }
            }
            else -> EngineResult.Ignored
        }
        override fun pickCandidate(index: Int): EngineResult = EngineResult.Ignored
        override fun reset() {
            buffer = ""
        }
    }

    private fun info(inputType: Int, imeOptions: Int = 0): EditorInfo = EditorInfo().apply {
        this.inputType = inputType
        this.imeOptions = imeOptions
    }

    private val textInfo get() = info(InputType.TYPE_CLASS_TEXT)
    private val passwordInfo
        get() = info(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
    private val emailInfo
        get() = info(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
    private val urlInfo
        get() = info(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
    private val noSuggestionsInfo
        get() = info(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)

    private fun controller(
        connection: FakeConnection,
        info: EditorInfo,
        initial: InputMode = InputMode.ENGLISH,
        engine: InputEngine = BasicEngine(),
    ): InputController {
        val controller = InputController(engine, initial)
        controller.onStartInput(connection, info, keepLayer = false)
        return controller
    }

    private fun type(controller: InputController, word: String) {
        word.forEach { controller.onKey(KeySpec(KeyType.CHARACTER, text = it.toString())) }
    }

    // ---------------------------------------------------------- 1 字母直上

    @Test
    fun `password letters commit one by one with shift and apostrophe`() {
        val connection = FakeConnection()
        val controller = controller(connection, passwordInfo, InputMode.CHINESE)
        assertEquals(InputMode.ENGLISH, controller.mode)
        type(controller, "ab")
        controller.onKey(KeySpec(KeyType.SHIFT))
        type(controller, "cd")
        controller.onKey(KeySpec(KeyType.SYMBOL, text = "'"))
        type(controller, "t")
        assertEquals(listOf("a", "b", "C", "d", "'", "t"), connection.commits)
        assertEquals("abCd't", connection.content())
        assertEquals("", controller.composing.toString())
    }

    @Test
    fun `email letters direct commit and domain completion still works`() {
        val connection = FakeConnection()
        val controller = controller(connection, emailInfo, InputMode.CHINESE)
        type(controller, "user")
        controller.onKey(KeySpec(KeyType.SYMBOL, text = "@"))
        type(controller, "gm")
        assertEquals("user@gm", connection.content())
        assertEquals("gmail.com", controller.candidates.first().text)
        controller.onSpace()
        assertEquals("user@gmail.com", connection.content())
    }

    @Test
    fun `no suggestions english direct but chinese still composes`() {
        val enConnection = FakeConnection()
        val en = controller(enConnection, noSuggestionsInfo, InputMode.ENGLISH)
        type(en, "hi")
        assertEquals(listOf("h", "i"), enConnection.commits)
        assertEquals("", en.composing.toString())

        val zhConnection = FakeConnection()
        val zh = controller(zhConnection, noSuggestionsInfo, InputMode.CHINESE)
        assertEquals(InputMode.CHINESE, zh.mode)
        type(zh, "ni")
        assertEquals("ni", zh.composing.toString())
        assertTrue(zhConnection.commits.isEmpty())
    }

    @Test
    fun `suggestions on english keeps composing for correction`() {
        val connection = FakeConnection()
        val controller = controller(connection, textInfo, InputMode.ENGLISH)
        type(controller, "teh")
        assertEquals("teh", controller.composing.toString())
        assertTrue(connection.commits.isEmpty())
        assertTrue(controller.candidates.any { it.text == "the" })
    }

    @Test
    fun `auto capitalize applies to first direct letter in no suggestions editor`() {
        val connection = FakeConnection()
        val controller = InputController(BasicEngine(), InputMode.ENGLISH)
        controller.autoCapitalize = { true }
        controller.onStartInput(
            connection,
            info(
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
                    InputType.TYPE_TEXT_FLAG_CAP_SENTENCES,
            ),
            keepLayer = false,
        )
        assertTrue(controller.shiftActive)
        type(controller, "ab")
        assertEquals("Ab", connection.content())
    }

    // ---------------------------------------------------------- 2 邮箱强制英文

    @Test
    fun `email forces english for session without touching preference`() {
        for (editor in listOf(emailInfo)) {
            val connection = FakeConnection()
            val controller = controller(connection, editor, InputMode.CHINESE)
            assertEquals(InputMode.ENGLISH, controller.mode)
            assertEquals(InputMode.CHINESE, controller.letterMode)
            assertEquals(InputMode.ENGLISH, controller.effectiveLetterMode)
            // 中/EN 键不切、123 回来仍英文、符号回弹仍英文
            controller.onKey(KeySpec(KeyType.LANGUAGE))
            assertEquals(InputMode.ENGLISH, controller.mode)
            controller.onKey(KeySpec(KeyType.TO_NUMBERS))
            controller.onKey(KeySpec(KeyType.TO_LETTERS))
            assertEquals(InputMode.ENGLISH, controller.mode)
            controller.symbolAutoReturn = { true }
            controller.onKey(KeySpec(KeyType.TO_SYMBOLS))
            controller.onKey(KeySpec(KeyType.SYMBOL, text = "!"))
            assertEquals(InputMode.ENGLISH, controller.mode)
            // 切九键种类仍英文层（全键盘键位），偏好跟种类走
            controller.applyKeyboardKind(KeyboardKind.T9)
            assertEquals(InputMode.ENGLISH, controller.mode)
            assertEquals("q", controller.currentLayout.rows[0].keys[0].text)
            // 离开邮箱框恢复中文偏好
            controller.onStartInput(connection, textInfo, keepLayer = false)
            assertEquals(InputMode.CHINESE, controller.mode)
        }
    }

    @Test
    fun `url keeps chinese preference across layers and kind switch`() {
        val connection = FakeConnection()
        val controller = controller(connection, urlInfo, InputMode.CHINESE)
        assertEquals(InputMode.CHINESE, controller.mode)
        assertFalse(controller.languageLocked)
        // 123 / 符号回弹回中文层，不被拽去英文
        controller.onKey(KeySpec(KeyType.TO_NUMBERS))
        controller.onKey(KeySpec(KeyType.TO_LETTERS))
        assertEquals(InputMode.CHINESE, controller.mode)
        controller.symbolAutoReturn = { true }
        controller.onKey(KeySpec(KeyType.TO_SYMBOLS))
        controller.onKey(KeySpec(KeyType.SYMBOL, text = "!"))
        assertEquals(InputMode.CHINESE, controller.mode)
        // 中/EN 可切，切英文直输、切回中文组词
        controller.onKey(KeySpec(KeyType.LANGUAGE))
        assertEquals(InputMode.ENGLISH, controller.mode)
        type(controller, "ab")
        assertEquals("!ab", connection.content())
        controller.onKey(KeySpec(KeyType.LANGUAGE))
        assertEquals(InputMode.CHINESE, controller.mode)
        // 切九键种类走中文九键，不停英文
        controller.applyKeyboardKind(KeyboardKind.T9)
        assertEquals(InputMode.CHINESE, controller.mode)
    }

    // ---------------------------------------------------------- 3 pending @

    private fun pendingAt(connection: FakeConnection, seed: String): InputController {
        val controller = controller(connection, textInfo, InputMode.ENGLISH, FakeAtEngine())
        connection.seedCommitted(seed)
        controller.onKey(KeySpec(KeyType.TO_NUMBERS))
        controller.onKey(KeySpec(KeyType.SYMBOL, text = "@"))
        assertEquals("@", controller.composing.toString())
        return controller
    }

    @Test
    fun `pending at space picks leading domain candidate`() {
        val connection = FakeConnection()
        val controller = pendingAt(connection, "user")
        assertEquals("gmail.com", controller.candidates.first().text)
        controller.onSpace()
        assertEquals("user@gmail.com", connection.content())
    }

    @Test
    fun `pending at space without domain commits at then space`() {
        val connection = FakeConnection()
        val controller = pendingAt(connection, "")
        controller.onSpace()
        assertEquals("@ ", connection.content())
        assertEquals(listOf("@", " "), connection.commits)
    }

    @Test
    fun `pending at enter commits at then runs editor action`() {
        val connection = FakeConnection()
        val controller = controller(
            connection,
            info(InputType.TYPE_CLASS_TEXT, EditorInfo.IME_ACTION_GO),
            InputMode.ENGLISH,
            FakeAtEngine(),
        )
        controller.onKey(KeySpec(KeyType.TO_NUMBERS))
        controller.onKey(KeySpec(KeyType.SYMBOL, text = "@"))
        controller.onEnter()
        assertEquals("@", connection.content())
        assertEquals(listOf(EditorInfo.IME_ACTION_GO), connection.editorActions)
    }

    @Test
    fun `pending at backspace deletes only the at sign`() {
        val connection = FakeConnection()
        val controller = pendingAt(connection, "ab")
        assertEquals("ab@", connection.content())
        controller.onBackspace()
        assertEquals("ab", connection.content())
        assertEquals("", controller.composing.toString())
        controller.onBackspace()
        assertEquals("a", connection.content())
    }

    // ---------------------------------------------------------- 4 DATETIME

    @Test
    fun `datetime editor opens numeric pad and digits direct commit`() {
        val connection = FakeConnection()
        val controller = controller(
            connection,
            info(InputType.TYPE_CLASS_DATETIME or InputType.TYPE_DATETIME_VARIATION_TIME),
            InputMode.CHINESE,
        )
        assertEquals(InputMode.NUMBER_PAD, controller.mode)
        type(controller, "12")
        controller.onKey(KeySpec(KeyType.SYMBOL, text = ":"))
        type(controller, "30")
        assertEquals("12:30", connection.content())
        assertEquals(listOf("1", "2", ":", "3", "0"), connection.commits)
    }

    // ---------------------------------------------------------- 7 粘贴逐字

    @Test
    fun `paste commits per character in otp number and password editors`() {
        val otpConnection = FakeConnection()
        val otp = controller(
            otpConnection,
            info(InputType.TYPE_CLASS_TEXT).apply { hintText = "请输入验证码" },
            InputMode.CHINESE,
        )
        assertEquals(InputMode.NUMBER_PAD, otp.mode)
        otp.pasteText("a1b2")
        assertEquals(listOf("a", "1", "b", "2"), otpConnection.commits)
        // 混合验证码切字母层恒英文、字母直上（中文偏好不进拼音组词）
        otp.onKey(KeySpec(KeyType.TO_LETTERS))
        assertEquals(InputMode.ENGLISH, otp.mode)
        type(otp, "x")
        assertEquals("a1b2x", otpConnection.content())

        val numberConnection = FakeConnection()
        val number = controller(numberConnection, info(InputType.TYPE_CLASS_NUMBER))
        number.pasteText("138")
        assertEquals(listOf("1", "3", "8"), numberConnection.commits)

        val passwordConnection = FakeConnection()
        val password = controller(passwordConnection, passwordInfo, InputMode.CHINESE)
        password.pasteText("p@ss")
        assertEquals(listOf("p", "@", "s", "s"), passwordConnection.commits)

        val normalConnection = FakeConnection()
        val normal = controller(normalConnection, textInfo)
        normal.pasteText("hello world")
        assertEquals(listOf("hello world"), normalConnection.commits)
    }

    @Test
    fun `swipe down v paste is per character in password editor`() {
        val connection = FakeConnection()
        val controller = controller(connection, passwordInfo, InputMode.CHINESE)
        controller.clipboardText = { "x9y" }
        controller.onLetterSwipeDown("v")
        assertEquals(listOf("x", "9", "y"), connection.commits)
    }

    // ---------------------------------------------------------- 8 退格

    @Test
    fun `number editor backspace at empty or separator sends del key event`() {
        val separatorConnection = FakeConnection()
        val separator = controller(separatorConnection, info(InputType.TYPE_CLASS_PHONE))
        separatorConnection.seedCommitted("138-")
        separator.onBackspace()
        assertEquals(2, separatorConnection.keyEvents)
        assertEquals("138-", separatorConnection.content())

        val emptyConnection = FakeConnection()
        val empty = controller(
            emptyConnection,
            info(InputType.TYPE_CLASS_TEXT).apply { hintText = "短信验证码" },
            InputMode.CHINESE,
        )
        empty.onBackspace()
        assertEquals(2, emptyConnection.keyEvents)

        val digitConnection = FakeConnection()
        val digit = controller(digitConnection, info(InputType.TYPE_CLASS_NUMBER))
        digitConnection.seedCommitted("138")
        digit.onBackspace()
        assertEquals(0, digitConnection.keyEvents)
        assertEquals("13", digitConnection.content())

        val normalConnection = FakeConnection()
        val normal = controller(normalConnection, textInfo)
        normalConnection.seedCommitted("ab-")
        normal.onBackspace()
        assertEquals(0, normalConnection.keyEvents)
        assertEquals("ab", normalConnection.content())
    }

    @Test
    fun `backspace with association visible deletes and clears association`() {
        val connection = FakeConnection()
        val controller = controller(connection, textInfo, InputMode.ENGLISH)
        controller.associationStore = AssociationStore(null, mapOf("hello" to listOf("world")))
        type(controller, "hello")
        controller.onSpace()
        assertEquals(listOf("world"), controller.candidates.map { it.text })
        controller.onBackspace()
        assertEquals("hello", connection.content())
        assertTrue(controller.candidates.none { it.text == "world" })
    }

    // ---------------------------------------------------------- 9 自动空格门

    @Test
    fun `auto space never pollutes sensitive editors but stays in normal ones`() {
        val config = { AutoSpaceConfig(letters = true, digits = true) }

        val passwordConnection = FakeConnection()
        val password = controller(passwordConnection, passwordInfo, InputMode.CHINESE)
        password.autoSpace = config
        passwordConnection.seedCommitted("你好")
        type(password, "a")
        assertEquals("你好a", passwordConnection.content())

        val emailConnection = FakeConnection()
        val email = controller(emailConnection, emailInfo, InputMode.CHINESE)
        email.autoSpace = config
        emailConnection.seedCommitted("你好")
        type(email, "a")
        assertEquals("你好a", emailConnection.content())
        email.commitText("bc")
        assertEquals("你好abc", emailConnection.content())

        val numberConnection = FakeConnection()
        val number = controller(numberConnection, info(InputType.TYPE_CLASS_NUMBER))
        number.autoSpace = config
        numberConnection.seedCommitted("你好")
        type(number, "5")
        assertEquals("你好5", numberConnection.content())

        // 普通框手动 123 层数字前导空格保留（第 5）
        val normalConnection = FakeConnection()
        val normal = controller(normalConnection, textInfo, InputMode.CHINESE)
        normal.autoSpace = config
        normalConnection.seedCommitted("你好")
        normal.onKey(KeySpec(KeyType.TO_NUMBERS))
        type(normal, "5")
        assertEquals("你好 5", normalConnection.content())
    }

    @Test
    fun `space in password editor is exactly one plain space`() {
        val connection = FakeConnection()
        val controller = controller(connection, passwordInfo, InputMode.CHINESE)
        controller.autoSpace = { AutoSpaceConfig(letters = true, digits = true) }
        type(controller, "a")
        controller.onSpace()
        type(controller, "b")
        assertEquals("a b", connection.content())
    }

    // ---------------------------------------------------------- 10 上滑标点

    @Test
    fun `swipe up punctuation is half width after digit in chinese mode`() {
        val digitConnection = FakeConnection()
        val digit = controller(digitConnection, textInfo, InputMode.CHINESE)
        digitConnection.seedCommitted("192")
        digit.onLetterSwipeUpPunctuation("。")
        assertEquals("192.", digitConnection.content())
        digitConnection.seedCommitted("168")
        digit.onLetterSwipeUpPunctuation("：")
        assertEquals("192.168:", digitConnection.content())

        val hanConnection = FakeConnection()
        val han = controller(hanConnection, textInfo, InputMode.CHINESE)
        hanConnection.seedCommitted("你好")
        han.onLetterSwipeUpPunctuation("，")
        assertEquals("你好，", hanConnection.content())
    }

    // ---------------------------------------------------------- 11 回车

    @Test
    fun `enter with composition only confirms and does not run action`() {
        val connection = FakeConnection()
        val controller = controller(
            connection,
            info(InputType.TYPE_CLASS_TEXT, EditorInfo.IME_ACTION_SEND),
            InputMode.ENGLISH,
        )
        type(controller, "hi")
        controller.onEnter()
        assertEquals("hi", connection.content())
        assertTrue(connection.editorActions.isEmpty())
        controller.onEnter()
        assertEquals(listOf(EditorInfo.IME_ACTION_SEND), connection.editorActions)
    }

    @Test
    fun `invalid expression space and enter fall back to normal behavior`() {
        val smart = { raw: String ->
            if (raw == "v1+2") {
                listOf(InputController.SmartCandidate("3", "3"))
            } else {
                emptyList()
            }
        }
        val spaceConnection = FakeConnection()
        val space = controller(spaceConnection, textInfo, InputMode.CHINESE)
        space.smartSuggest = smart
        type(space, "v")
        space.onKey(KeySpec(KeyType.TO_NUMBERS))
        type(space, "1")
        space.onKey(KeySpec(KeyType.SYMBOL, text = "+"))
        space.onSpace()
        assertEquals(" ", spaceConnection.content())
        assertEquals(InputMode.CHINESE, space.mode)

        val enterConnection = FakeConnection()
        val enter = controller(
            enterConnection,
            info(InputType.TYPE_CLASS_TEXT, EditorInfo.IME_ACTION_SEND),
            InputMode.CHINESE,
        )
        enter.smartSuggest = smart
        type(enter, "v")
        enter.onKey(KeySpec(KeyType.TO_NUMBERS))
        type(enter, "1")
        enter.onKey(KeySpec(KeyType.SYMBOL, text = "+"))
        enter.onEnter()
        assertEquals("", enterConnection.content())
        assertEquals(listOf(EditorInfo.IME_ACTION_SEND), enterConnection.editorActions)

        // 有效表达式空格照常结算
        val validConnection = FakeConnection()
        val valid = controller(validConnection, textInfo, InputMode.CHINESE)
        valid.smartSuggest = smart
        type(valid, "v")
        valid.onKey(KeySpec(KeyType.TO_NUMBERS))
        type(valid, "1")
        valid.onKey(KeySpec(KeyType.SYMBOL, text = "+"))
        type(valid, "2")
        valid.onSpace()
        assertEquals("3", validConnection.content())
    }
}
