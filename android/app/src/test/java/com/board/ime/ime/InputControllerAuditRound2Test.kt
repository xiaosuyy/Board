package com.board.ime.ime

import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import com.board.ime.engine.BasicEngine
import com.board.ime.engine.InputMode
import com.board.ime.keyboard.KeySpec
import com.board.ime.keyboard.KeyType
import com.board.ime.settings.KeyboardKind
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 第二轮审计修复回归：表达式 % / T9 分词 / 切种类保留非字母层 /
 * 换引擎恢复层 / restarting 类别变化 / 搜索临时英文键盘 /
 * 语言键锁定 / OTP 词边界 / 日语上滑标点。
 */
class InputControllerAuditRound2Test {

    private class FakeConnection {
        val commits = mutableListOf<String>()
        var composing = ""
        val connection: InputConnection = Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(InputConnection::class.java),
        ) { _, method, args ->
            when (method.name) {
                "commitText" -> {
                    commits += args?.get(0)?.toString().orEmpty()
                    composing = ""
                    true
                }
                "setComposingText" -> {
                    composing = args?.get(0)?.toString().orEmpty()
                    true
                }
                "finishComposingText" -> {
                    composing = ""
                    true
                }
                "getTextBeforeCursor", "getTextAfterCursor" -> ""
                "getSelectedText" -> null
                "getCursorCapsMode" -> 0
                else -> when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> true
                    Int::class.javaPrimitiveType -> 0
                    else -> null
                }
            }
        } as InputConnection

        fun content(): String = commits.joinToString("")
    }

    private fun info(inputType: Int, hint: String? = null): EditorInfo = EditorInfo().apply {
        this.inputType = inputType
        hintText = hint
    }

    private val textInfo get() = info(InputType.TYPE_CLASS_TEXT)
    private val passwordInfo
        get() = info(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
    private val emailInfo
        get() = info(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
    private val numberInfo get() = info(InputType.TYPE_CLASS_NUMBER)

    private fun controller(
        fake: FakeConnection,
        info: EditorInfo,
        initial: InputMode = InputMode.CHINESE,
        kind: KeyboardKind = KeyboardKind.QWERTY,
    ): InputController {
        val controller = InputController(BasicEngine(), initial, kind)
        controller.onStartInput(fake.connection, info, keepLayer = false)
        return controller
    }

    private fun type(controller: InputController, word: String) {
        word.forEach { controller.onKey(KeySpec(KeyType.CHARACTER, text = it.toString())) }
    }

    private fun symbol(controller: InputController, text: String) {
        controller.onKey(KeySpec(KeyType.SYMBOL, text = text))
    }

    // ---------------------------------------------------------- A5 表达式 %

    @Test
    fun `expression accepts percent and operators via symbol page`() {
        val fake = FakeConnection()
        val controller = controller(fake, textInfo)
        controller.smartSuggest = { raw ->
            SmartInput.expression(raw).map {
                InputController.SmartCandidate(it.display, it.commit)
            }
        }
        type(controller, "v")
        controller.onKey(KeySpec(KeyType.TO_NUMBERS))
        // v200*10% = 20：% 在英文 123 行直达，* 在 #+= 符号二页
        type(controller, "200")
        controller.onKey(KeySpec(KeyType.TO_MORE_SYMBOLS))
        assertEquals(InputMode.SYMBOL, controller.mode)
        symbol(controller, "*")
        controller.onKey(KeySpec(KeyType.TO_NUMBERS))
        type(controller, "10")
        symbol(controller, "%")
        assertEquals("v200*10%", controller.composing.toString())
        controller.onSpace()
        assertEquals("20", fake.content())
    }

    @Test
    fun `expression equals sign settles from symbol page`() {
        val fake = FakeConnection()
        val controller = controller(fake, textInfo)
        controller.smartSuggest = { raw ->
            SmartInput.expression(raw).map {
                InputController.SmartCandidate(it.display, it.commit)
            }
        }
        type(controller, "v")
        controller.onKey(KeySpec(KeyType.TO_NUMBERS))
        type(controller, "1")
        symbol(controller, "+")
        type(controller, "2")
        controller.onKey(KeySpec(KeyType.TO_MORE_SYMBOLS))
        symbol(controller, "=")
        assertEquals("3", fake.content())
    }

    // ---------------------------------------------------------- A8 T9 分词

    @Test
    fun `t9 segment key without composition hints instead of opening symbols`() {
        val fake = FakeConnection()
        val controller = controller(fake, textInfo, InputMode.CHINESE, KeyboardKind.T9)
        val hints = mutableListOf<String>()
        controller.onHint = { hints += it }
        controller.onKey(KeySpec(KeyType.T9_DIGIT, text = "1", subLabel = "分词"))
        assertEquals(InputMode.CHINESE, controller.mode)
        assertEquals(listOf("先输入拼音再分词"), hints)
    }

    // ---------------------------------------------------------- B7 切种类保留层

    @Test
    fun `switching keyboard kind keeps number and symbol layers`() {
        val fake = FakeConnection()
        val controller = controller(fake, textInfo)
        controller.onKey(KeySpec(KeyType.TO_NUMBERS))
        assertEquals(InputMode.NUMBER, controller.mode)
        controller.applyKeyboardKind(KeyboardKind.T9)
        assertEquals(InputMode.NUMBER, controller.mode)
        assertEquals(InputMode.CHINESE, controller.letterMode)

        controller.onKey(KeySpec(KeyType.TO_MORE_SYMBOLS))
        assertEquals(InputMode.SYMBOL, controller.mode)
        assertEquals(1, controller.currentSymbolPage)
        controller.applyKeyboardKind(KeyboardKind.JAPANESE)
        assertEquals(InputMode.SYMBOL, controller.mode)
        assertEquals(1, controller.currentSymbolPage)
        assertEquals(InputMode.JAPANESE, controller.letterMode)
        // 回字母层去日语
        controller.onKey(KeySpec(KeyType.TO_LETTERS))
        assertEquals(InputMode.JAPANESE, controller.mode)
    }

    @Test
    fun `switching keyboard kind keeps numeric pad in number editor`() {
        val fake = FakeConnection()
        val controller = controller(fake, numberInfo)
        assertEquals(InputMode.NUMBER_PAD, controller.mode)
        controller.applyKeyboardKind(KeyboardKind.T9)
        assertEquals(InputMode.NUMBER_PAD, controller.mode)
        controller.applyKeyboardKind(KeyboardKind.JAPANESE)
        assertEquals(InputMode.NUMBER_PAD, controller.mode)
    }

    // ---------------------------------------------------------- B8 换引擎恢复层

    @Test
    fun `restore layer plus keepLayer preserves symbol page`() {
        val fake = FakeConnection()
        val old = controller(fake, textInfo)
        old.onKey(KeySpec(KeyType.TO_SYMBOLS))
        old.onKey(KeySpec(KeyType.TO_EXTRA_SYMBOLS))
        assertEquals(2, old.currentSymbolPage)

        // 模拟 ensureEngineKind：新控制器恢复旧层再 keepLayer 启动
        val rebuilt = InputController(BasicEngine(), InputMode.CHINESE)
        rebuilt.restoreLayer(old.mode, old.currentSymbolPage, old.letterMode)
        rebuilt.onStartInput(fake.connection, textInfo, keepLayer = true)
        assertEquals(InputMode.SYMBOL, rebuilt.mode)
        assertEquals(2, rebuilt.currentSymbolPage)
    }

    @Test
    fun `keepLayer in number editor lands pad from letter but keeps symbol`() {
        val fake = FakeConnection()
        val fromLetter = InputController(BasicEngine(), InputMode.CHINESE)
        fromLetter.onStartInput(fake.connection, numberInfo, keepLayer = true)
        assertEquals(InputMode.NUMBER_PAD, fromLetter.mode)

        val fromSymbol = InputController(BasicEngine(), InputMode.CHINESE)
        fromSymbol.restoreLayer(InputMode.SYMBOL, 1, InputMode.CHINESE)
        fromSymbol.onStartInput(fake.connection, numberInfo, keepLayer = true)
        assertEquals(InputMode.SYMBOL, fromSymbol.mode)
        assertEquals(1, fromSymbol.currentSymbolPage)
    }

    // ---------------------------------------------------------- B9 restarting 类别

    @Test
    fun `restart same category keeps layer`() {
        val fake = FakeConnection()
        val controller = controller(fake, textInfo)
        controller.onKey(KeySpec(KeyType.TO_NUMBERS))
        controller.onRestartInput(fake.connection, textInfo)
        assertEquals(InputMode.NUMBER, controller.mode)
    }

    @Test
    fun `restart into number editor lands pad and back to text restores letters`() {
        val fake = FakeConnection()
        val controller = controller(fake, textInfo)
        assertEquals(InputMode.CHINESE, controller.mode)
        controller.onRestartInput(fake.connection, numberInfo)
        assertEquals(InputMode.NUMBER_PAD, controller.mode)
        controller.onRestartInput(fake.connection, textInfo)
        assertEquals(InputMode.CHINESE, controller.mode)
    }

    @Test
    fun `restart into password forces english letter but keeps symbol layer`() {
        val fake = FakeConnection()
        val controller = controller(fake, textInfo)
        controller.onRestartInput(fake.connection, passwordInfo)
        assertEquals(InputMode.ENGLISH, controller.mode)
        // 变回普通文本恢复中文偏好
        controller.onRestartInput(fake.connection, textInfo)
        assertEquals(InputMode.CHINESE, controller.mode)

        val symbolFake = FakeConnection()
        val symbolController = controller(symbolFake, textInfo)
        symbolController.onKey(KeySpec(KeyType.TO_SYMBOLS))
        symbolController.onRestartInput(symbolFake.connection, passwordInfo)
        assertEquals(InputMode.SYMBOL, symbolController.mode)
    }

    @Test
    fun `restart into email forces english and otp hint lands pad`() {
        val fake = FakeConnection()
        val controller = controller(fake, textInfo)
        controller.onRestartInput(fake.connection, emailInfo)
        assertEquals(InputMode.ENGLISH, controller.mode)

        val otpFake = FakeConnection()
        val otp = controller(otpFake, textInfo)
        otp.onRestartInput(
            otpFake.connection,
            info(InputType.TYPE_CLASS_TEXT, hint = "请输入验证码"),
        )
        assertEquals(InputMode.NUMBER_PAD, otp.mode)
    }

    // ---------------------------------------------------------- B12 搜索键盘

    @Test
    fun `t9 search temporarily uses english full keyboard and restores`() {
        val fake = FakeConnection()
        val controller = controller(fake, textInfo, InputMode.CHINESE, KeyboardKind.T9)
        controller.beginSearchKeyboard()
        assertEquals(InputMode.ENGLISH, controller.mode)
        assertEquals(InputMode.ENGLISH, controller.letterMode)
        controller.endSearchKeyboard()
        assertEquals(InputMode.CHINESE, controller.mode)
        assertEquals(InputMode.CHINESE, controller.letterMode)
    }

    @Test
    fun `t9 search manual language toggle cancels restore`() {
        val fake = FakeConnection()
        val controller = controller(fake, textInfo, InputMode.CHINESE, KeyboardKind.T9)
        controller.beginSearchKeyboard()
        // 用户手动切回中文（九键），结束搜索不强行恢复
        controller.onKey(KeySpec(KeyType.LANGUAGE))
        assertEquals(InputMode.CHINESE, controller.mode)
        controller.endSearchKeyboard()
        assertEquals(InputMode.CHINESE, controller.mode)
        // 再切英文，结束搜索保持英文（用户接管）
        controller.beginSearchKeyboard()
        controller.onKey(KeySpec(KeyType.LANGUAGE))
        controller.onKey(KeySpec(KeyType.LANGUAGE))
        assertEquals(InputMode.ENGLISH, controller.mode)
        controller.endSearchKeyboard()
        assertEquals(InputMode.ENGLISH, controller.mode)
    }

    @Test
    fun `search restore does not break forced english editor`() {
        val fake = FakeConnection()
        val controller = controller(fake, textInfo, InputMode.CHINESE, KeyboardKind.T9)
        controller.beginSearchKeyboard()
        assertEquals(InputMode.ENGLISH, controller.mode)
        // 搜索中切到密码框，再结束搜索：偏好恢复中文，当前层保持英文
        controller.onStartInput(fake.connection, passwordInfo, keepLayer = false)
        controller.endSearchKeyboard()
        assertEquals(InputMode.ENGLISH, controller.mode)
        assertEquals(InputMode.CHINESE, controller.letterMode)
    }

    @Test
    fun `qwerty search does not switch keyboard`() {
        val fake = FakeConnection()
        val controller = controller(fake, textInfo, InputMode.CHINESE, KeyboardKind.QWERTY)
        controller.beginSearchKeyboard()
        assertEquals(InputMode.CHINESE, controller.mode)
        controller.endSearchKeyboard()
        assertEquals(InputMode.CHINESE, controller.mode)
    }

    // ---------------------------------------------------------- B13 语言锁定

    @Test
    fun `password editor language locked english with hint`() {
        val fake = FakeConnection()
        val controller = controller(fake, passwordInfo)
        assertTrue(controller.languageLocked)
        assertEquals(InputMode.ENGLISH, controller.effectiveLetterMode)
        val hints = mutableListOf<String>()
        controller.onHint = { hints += it }
        controller.onKey(KeySpec(KeyType.LANGUAGE))
        assertEquals(InputMode.ENGLISH, controller.mode)
        assertEquals(InputMode.CHINESE, controller.letterMode)
        assertEquals(listOf("当前输入框固定英文"), hints)
    }

    @Test
    fun `normal editor language not locked`() {
        val fake = FakeConnection()
        val controller = controller(fake, textInfo)
        assertFalse(controller.languageLocked)
    }

    // ---------------------------------------------------------- B16 / B2 / B3 分类

    @Test
    fun `otp hint english word boundary hotpot not misjudged`() {
        assertFalse(
            EditorClassification.isOtp(
                info(InputType.TYPE_CLASS_TEXT, hint = "Search hotpot restaurants"),
            ),
        )
        assertFalse(
            EditorClassification.isOtp(
                info(InputType.TYPE_CLASS_TEXT, hint = "myotp"),
            ),
        )
        assertTrue(
            EditorClassification.isOtp(
                info(InputType.TYPE_CLASS_TEXT, hint = "Enter OTP"),
            ),
        )
        assertTrue(
            EditorClassification.isOtp(
                info(InputType.TYPE_CLASS_TEXT, hint = "otp123"),
            ),
        )
        assertTrue(
            EditorClassification.isOtp(
                info(InputType.TYPE_CLASS_TEXT, hint = "verification code"),
            ),
        )
        assertTrue(
            EditorClassification.isOtp(
                info(InputType.TYPE_CLASS_TEXT, hint = "请输入短信验证码"),
            ),
        )
        // 邮箱框 hint 带 otp 也不误判
        assertFalse(
            EditorClassification.isOtp(
                info(
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
                    hint = "otp email",
                ),
            ),
        )
    }

    @Test
    fun `translation auto send blocked for otp and email but not normal`() {
        assertTrue(
            EditorClassification.translationAutoSendBlocked(
                info(InputType.TYPE_CLASS_TEXT, hint = "验证码"),
            ),
        )
        assertTrue(EditorClassification.translationAutoSendBlocked(emailInfo))
        assertFalse(EditorClassification.translationAutoSendBlocked(textInfo))
    }

    @Test
    fun `voice blocked for password and otp and number filter keeps digits`() {
        assertTrue(EditorClassification.voiceBlocked(passwordInfo))
        assertTrue(
            EditorClassification.voiceBlocked(
                info(InputType.TYPE_CLASS_TEXT, hint = "动态码"),
            ),
        )
        assertFalse(EditorClassification.voiceBlocked(textInfo))
        assertEquals(
            "+86 138-0000",
            EditorClassification.filterVoiceTextForNumberEditor("电话 +86 138-0000 谢谢"),
        )
        assertEquals("", EditorClassification.filterVoiceTextForNumberEditor("你好世界"))
    }

    // ---------------------------------------------------------- A4 日语上滑

    @Test
    fun `japanese swipe punctuation commits mapped chars`() {
        val fake = FakeConnection()
        val controller = controller(
            fake, textInfo, InputMode.JAPANESE, KeyboardKind.JAPANESE,
        )
        controller.onLetterSwipeUpPunctuation("，")
        controller.onLetterSwipeUpPunctuation("、")
        controller.onLetterSwipeUpPunctuation("。")
        assertEquals("、・。", fake.content())
    }
}
