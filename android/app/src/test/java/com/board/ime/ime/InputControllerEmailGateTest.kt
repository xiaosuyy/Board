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
import com.board.ime.translation.LiveSourceResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 邮箱 / 网址框注入门回归（中3）与联想跨键盘种类清理、切换条打字判定：
 * - 自定义 / 智能 / emoji / 译文候选在邮箱 / 网址框不展示、不抢空格 / 回车
 * - 学习词 / 最近符号 / emoji 最近不记账；译模式不取源（不外发当前行）
 * - 邮箱域名补全在邮箱框照常工作（它是主场，不被注入门误关）
 */
class InputControllerEmailGateTest {

    private class FakeConnection : InputConnection {
        val text = StringBuilder()
        var cursor = 0
        private var composingStart = -1
        private var composingEnd = -1
        val editorActions = ArrayList<Int>()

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
        override fun sendKeyEvent(event: KeyEvent?): Boolean = true
        override fun clearMetaKeyStates(states: Int): Boolean = true
        override fun reportFullscreenMode(enabled: Boolean): Boolean = true
        override fun performPrivateCommand(action: String?, data: Bundle?): Boolean = true
        override fun requestCursorUpdates(cursorUpdateMode: Int): Boolean = true
        override fun getHandler(): Handler? = null
        override fun closeConnection() = Unit
        override fun commitContent(info: InputContentInfo, flags: Int, opts: Bundle?): Boolean = true
    }

    /** 中文组词假引擎：空格选首选、回车原样上屏组词 */
    private class FakeChineseEngine : InputEngine {
        override val id = "fake"
        override val displayName = "Fake"
        override var mode: InputMode = InputMode.CHINESE
        var composingText = "riqi"
        override val composing: CharSequence get() = composingText
        override fun candidates(): List<Candidate> =
            if (composingText.isEmpty()) emptyList()
            else listOf(Candidate(text = "日期"), Candidate(text = "日记"), Candidate(text = "历法"))

        override fun handleKey(key: EngineKey): EngineResult = when (key) {
            EngineKey.Space -> {
                composingText = ""
                EngineResult.Commit("日期")
            }

            EngineKey.Enter -> {
                val raw = composingText
                composingText = ""
                EngineResult.Commit(raw)
            }

            is EngineKey.Letter -> {
                composingText += key.char
                EngineResult.Composing(composingText)
            }

            else -> EngineResult.Ignored
        }

        override fun pickCandidate(index: Int): EngineResult = EngineResult.Ignored
        override fun reset() {
            composingText = ""
        }
    }

    private fun infoOf(variation: Int): EditorInfo = EditorInfo().apply {
        inputType = InputType.TYPE_CLASS_TEXT or variation
    }

    private val emailInfo get() = infoOf(InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
    private val webEmailInfo get() = infoOf(InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS)
    private val urlInfo get() = infoOf(InputType.TYPE_TEXT_VARIATION_URI)
    private val textInfo get() = infoOf(0)

    /** 带齐四类注入候选的中文控制器；[invoked] 记录注入回调是否被调用 */
    private fun chineseWithInjected(
        connection: FakeConnection,
        info: EditorInfo,
        invoked: MutableList<String>,
    ): InputController {
        val controller = InputController(FakeChineseEngine(), InputMode.CHINESE)
        controller.customSuggest = {
            invoked += "custom"
            listOf(InputController.SmartCandidate("自定义词", "自定义词"))
        }
        controller.smartSuggest = {
            invoked += "smart"
            listOf(InputController.SmartCandidate("2026年12月13日", "2026年12月13日"))
        }
        controller.emojiSuggest = {
            invoked += "emoji"
            InputController.EmojiCandidate("📅", "📅", "📅")
        }
        controller.onStartInput(connection, info)
        controller.setLiveTranslation(
            InputController.LiveTranslation("riqi", "译 date", "date", 0),
        )
        return controller
    }

    private fun restoreComposing(controller: InputController) {
        // 假引擎组词被 onStartInput 的 reset 清掉，逐字打回 riqi
        "riqi".forEach {
            controller.onKey(KeySpec(KeyType.CHARACTER, text = it.toString()))
        }
    }

    @Test
    fun `email editors force english and hide injected candidates`() {
        for (info in listOf(emailInfo, webEmailInfo)) {
            val invoked = ArrayList<String>()
            val connection = FakeConnection()
            val controller = chineseWithInjected(connection, info, invoked)
            // 本次会话强制英文层：中文偏好不进拼音组词，字母逐字直上
            assertEquals(InputMode.ENGLISH, controller.mode)
            assertEquals(InputMode.CHINESE, controller.letterMode)
            assertTrue(controller.languageLocked)
            restoreComposing(controller)
            assertEquals("riqi", connection.content())
            assertNull(controller.liveTranslation)
            assertTrue(controller.candidates.isEmpty())
            assertTrue("注入回调不应被调用: $invoked", invoked.isEmpty())
        }
    }

    @Test
    fun `url editor allows chinese search but hides injected candidates`() {
        val invoked = ArrayList<String>()
        val connection = FakeConnection()
        val controller = chineseWithInjected(connection, urlInfo, invoked)
        // 地址栏兼搜索框：不强制英文，按中文偏好开局，语言键不锁
        assertEquals(InputMode.CHINESE, controller.mode)
        assertEquals(InputMode.CHINESE, controller.effectiveLetterMode)
        assertFalse(controller.languageLocked)
        restoreComposing(controller)
        // 中文组词不直上，基本候选照常；注入候选仍被隐私门关死
        assertEquals("riqi", controller.composing.toString())
        assertEquals(listOf("日期", "日记", "历法"), controller.candidates.map { it.text })
        assertNull(controller.liveTranslation)
        assertTrue("注入回调不应被调用: $invoked", invoked.isEmpty())
        controller.onSpace()
        assertEquals("日期", connection.content())
    }

    @Test
    fun `url editor toggles to english direct commit for domains`() {
        val connection = FakeConnection()
        val controller = InputController(BasicEngine(), InputMode.CHINESE)
        controller.onStartInput(connection, urlInfo)
        controller.toggleLanguage()
        assertEquals(InputMode.ENGLISH, controller.mode)
        "example".forEach {
            controller.onKey(KeySpec(KeyType.CHARACTER, text = it.toString()))
        }
        // 英文逐字直上不进组词，域名输入不被候选纠错拖住
        assertEquals("example", connection.content())
        assertEquals("", controller.composing.toString())
        controller.toggleLanguage()
        assertEquals(InputMode.CHINESE, controller.mode)
    }

    @Test
    fun `field categories force or allow chinese appropriately`() {
        fun modeOf(info: EditorInfo): InputController {
            val controller = InputController(BasicEngine(), InputMode.CHINESE)
            controller.onStartInput(FakeConnection(), info)
            return controller
        }
        // 允许中文：搜索过滤 / 网页编辑 / 姓名 / 地址 / 短信 / 普通文本 /
        // 文件名与用户名常见的 NO_SUGGESTIONS、禁止个性化学习
        val allowChinese = listOf(
            infoOf(InputType.TYPE_TEXT_VARIATION_FILTER),
            infoOf(InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT),
            infoOf(InputType.TYPE_TEXT_VARIATION_PERSON_NAME),
            infoOf(InputType.TYPE_TEXT_VARIATION_POSTAL_ADDRESS),
            infoOf(InputType.TYPE_TEXT_VARIATION_SHORT_MESSAGE),
            infoOf(InputType.TYPE_TEXT_VARIATION_NORMAL),
            infoOf(InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS),
            textInfo.apply {
                imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            },
        )
        for (info in allowChinese) {
            val controller = modeOf(info)
            assertEquals(InputMode.CHINESE, controller.mode)
            assertFalse(controller.languageLocked)
        }
        // 保留强制英文：各类密码
        for (variation in listOf(
            InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
        )) {
            val controller = modeOf(infoOf(variation))
            assertEquals(InputMode.ENGLISH, controller.mode)
            assertTrue(controller.languageLocked)
        }
        // 保留数字盘：数字 / 电话 / 日期时间 / 数字密码 / 验证码 hint
        val pads = listOf(
            EditorInfo().apply { inputType = InputType.TYPE_CLASS_NUMBER },
            EditorInfo().apply { inputType = InputType.TYPE_CLASS_PHONE },
            EditorInfo().apply { inputType = InputType.TYPE_CLASS_DATETIME },
            EditorInfo().apply {
                inputType = InputType.TYPE_CLASS_NUMBER or
                    InputType.TYPE_NUMBER_VARIATION_PASSWORD
            },
            textInfo.apply { hintText = "请输入验证码" },
        )
        for (info in pads) {
            assertEquals(InputMode.NUMBER_PAD, modeOf(info).mode)
        }
    }

    @Test
    fun `restart transitions between url email and text restore language`() {
        val connection = FakeConnection()
        val controller = InputController(BasicEngine(), InputMode.CHINESE)
        controller.onStartInput(connection, urlInfo)
        assertEquals(InputMode.CHINESE, controller.mode)
        controller.onRestartInput(connection, emailInfo)
        assertEquals(InputMode.ENGLISH, controller.mode)
        assertTrue(controller.languageLocked)
        controller.onRestartInput(connection, urlInfo)
        assertEquals(InputMode.CHINESE, controller.mode)
        assertFalse(controller.languageLocked)
    }

    @Test
    fun `normal editor still shows injected candidates`() {
        val invoked = ArrayList<String>()
        val controller = chineseWithInjected(FakeConnection(), textInfo, invoked)
        restoreComposing(controller)
        val texts = controller.candidates.map { it.text }
        assertEquals("自定义词", texts.first())
        assertTrue(texts.containsAll(listOf("日期", "译 date", "2026年12月13日", "📅")))
    }

    @Test
    fun `space is plain space not injected pick in email editor`() {
        val connection = FakeConnection()
        val controller = chineseWithInjected(connection, emailInfo, ArrayList())
        restoreComposing(controller)
        controller.candidates // 渲染快照
        controller.onSpace()
        // 字母已逐字直上，空格就是普通空格，不选注入候选也不补尾随
        assertEquals("riqi ", connection.content())
    }

    @Test
    fun `enter runs editor action not injected in url editor`() {
        val connection = FakeConnection()
        val info = urlInfo.apply { imeOptions = EditorInfo.IME_ACTION_GO }
        val controller = chineseWithInjected(connection, info, ArrayList())
        // 切英文直输域名后回车执行前往，不被注入候选抢占
        controller.toggleLanguage()
        restoreComposing(controller)
        controller.candidates
        controller.onEnter()
        assertEquals(listOf(EditorInfo.IME_ACTION_GO), connection.editorActions)
        assertEquals("riqi", connection.content())
    }

    @Test
    fun `email domain completion still works in email editor without custom`() {
        val connection = FakeConnection()
        val controller = InputController(BasicEngine(), InputMode.ENGLISH)
        controller.customSuggest = {
            listOf(InputController.SmartCandidate("自定义词", "自定义词"))
        }
        controller.onStartInput(connection, emailInfo)
        connection.seedCommitted("user@gm")
        val texts = controller.candidates.map { it.text }
        assertEquals("gmail.com", texts.first())
        assertFalse(texts.contains("自定义词"))
        controller.onSpace()
        assertEquals("user@gmail.com", connection.content())
    }

    @Test
    fun `no word symbol or emoji bookkeeping in email editor`() {
        val connection = FakeConnection()
        val controller = InputController(BasicEngine(), InputMode.ENGLISH)
        val words = ArrayList<String>()
        val symbols = ArrayList<String>()
        val emojis = ArrayList<String>()
        controller.onWordCommitted = { words += it }
        controller.onSymbolCommitted = { symbols += it }
        controller.onEmojiCommitted = { emojis += it }
        controller.onStartInput(connection, emailInfo)
        "hi".forEach { controller.onKey(KeySpec(KeyType.CHARACTER, text = it.toString())) }
        controller.onKey(KeySpec(KeyType.SYMBOL, text = "#"))
        controller.onSpace()
        assertTrue(connection.content().contains("hi"))
        assertTrue(words.isEmpty())
        assertTrue(symbols.isEmpty())
        assertTrue(emojis.isEmpty())
    }

    @Test
    fun `bookkeeping still happens in normal editor`() {
        val connection = FakeConnection()
        val controller = InputController(BasicEngine(), InputMode.ENGLISH)
        val words = ArrayList<String>()
        val symbols = ArrayList<String>()
        controller.onWordCommitted = { words += it }
        controller.onSymbolCommitted = { symbols += it }
        controller.onStartInput(connection, textInfo)
        "hello".forEach { controller.onKey(KeySpec(KeyType.CHARACTER, text = it.toString())) }
        controller.onSpace()
        controller.onKey(KeySpec(KeyType.SYMBOL, text = "#"))
        assertTrue(words.isNotEmpty())
        assertEquals(listOf("#"), symbols)
    }

    @Test
    fun `live translation source is none in email and url editors`() {
        for ((info, seed) in listOf(
            emailInfo to "hello@example.com",
            urlInfo to "https://example.com/path",
        )) {
            val connection = FakeConnection()
            val controller = InputController(BasicEngine(), InputMode.ENGLISH)
            controller.onStartInput(connection, info)
            connection.seedCommitted(seed)
            assertEquals(LiveSourceResult.None, controller.liveTranslationSource())
            controller.setLiveTranslation(
                InputController.LiveTranslation(seed, "译 x", "x", seed.length),
            )
            assertNull(controller.liveTranslation)
            assertFalse(controller.commitLiveTranslation())
            assertEquals(seed, connection.content())
        }
        // 普通框照常取源
        val connection = FakeConnection()
        val controller = InputController(BasicEngine(), InputMode.ENGLISH)
        controller.onStartInput(connection, textInfo)
        connection.seedCommitted("hello world")
        assertTrue(controller.liveTranslationSource() is LiveSourceResult.Source)
    }

    @Test
    fun `expression smart result does not trap space in email editor`() {
        val connection = FakeConnection()
        val controller = InputController(BasicEngine(), InputMode.CHINESE)
        controller.smartSuggest = { raw ->
            if (raw == "v1+2") listOf(InputController.SmartCandidate("3", "3"))
            else emptyList()
        }
        controller.onStartInput(connection, emailInfo)
        controller.onKey(KeySpec(KeyType.CHARACTER, text = "v"))
        controller.onKey(KeySpec(KeyType.TO_NUMBERS))
        assertEquals(InputMode.NUMBER, controller.mode)
        controller.onKey(KeySpec(KeyType.CHARACTER, text = "1"))
        controller.onKey(KeySpec(KeyType.SYMBOL, text = "+"))
        controller.onKey(KeySpec(KeyType.CHARACTER, text = "2"))
        controller.onSpace()
        // 不进表达式：原文照常上屏，空格不被吞、结果不被智能候选替换
        assertEquals("v1+2 ", connection.content())
    }

    @Test
    fun `association does not survive keyboard kind switch`() {
        val connection = FakeConnection()
        val controller = InputController(BasicEngine(), InputMode.ENGLISH)
        controller.associationStore =
            AssociationStore(null, mapOf("hello" to listOf("world")))
        controller.onStartInput(connection, textInfo)
        "hello".forEach { controller.onKey(KeySpec(KeyType.CHARACTER, text = it.toString())) }
        controller.onSpace()
        assertEquals(listOf("world"), controller.candidates.map { it.text })
        // 同种类重复调用是无操作，联想保留
        controller.applyKeyboardKind(KeyboardKind.QWERTY)
        assertEquals(listOf("world"), controller.candidates.map { it.text })
        // 切种类后旧联想清理，空格不再选它
        controller.applyKeyboardKind(KeyboardKind.JAPANESE)
        assertTrue(controller.candidates.none { it.text == "world" })
        controller.onSpace()
        assertFalse(connection.content().contains("world"))
    }

    @Test
    fun `association predicted by commit on kind switch is also cleared`() {
        val connection = FakeConnection()
        val controller = InputController(BasicEngine(), InputMode.ENGLISH)
        controller.associationStore =
            AssociationStore(null, mapOf("hello" to listOf("world")))
        controller.onStartInput(connection, textInfo)
        "hello".forEach { controller.onKey(KeySpec(KeyType.CHARACTER, text = it.toString())) }
        // 切种类时提交组词会预测联想，但切完必须清掉
        controller.applyKeyboardKind(KeyboardKind.T9)
        assertTrue(connection.content().contains("hello"))
        assertTrue(controller.candidates.none { it.text == "world" })
    }

    @Test
    fun `email or url input type detection`() {
        assertTrue(isEmailOrUrlInputType(emailInfo.inputType))
        assertTrue(isEmailOrUrlInputType(webEmailInfo.inputType))
        assertTrue(isEmailOrUrlInputType(urlInfo.inputType))
        assertFalse(isEmailOrUrlInputType(textInfo.inputType))
        assertFalse(
            isEmailOrUrlInputType(
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            ),
        )
        assertFalse(isEmailOrUrlInputType(InputType.TYPE_CLASS_NUMBER))
        assertFalse(isEmailOrUrlInputType(0))
        // 邮箱与网址分开判定：只有邮箱强制英文
        assertTrue(EditorClassification.isEmail(emailInfo))
        assertTrue(EditorClassification.isEmail(webEmailInfo))
        assertFalse(EditorClassification.isEmail(urlInfo))
        assertTrue(EditorClassification.isUrl(urlInfo))
        assertFalse(EditorClassification.isUrl(emailInfo))
    }

    @Test
    fun `typing key types yield switch bar but layer keys do not`() {
        // 英文 / 数字直输与符号、空格、回车、退格都算打字
        for (type in listOf(
            KeyType.CHARACTER, KeyType.T9_DIGIT, KeyType.SYMBOL,
            KeyType.COMMA, KeyType.PERIOD, KeyType.PUNCTUATION,
            KeyType.SPACE, KeyType.ENTER, KeyType.ENTER_NEWLINE, KeyType.BACKSPACE,
        )) {
            assertTrue("$type 应让切换条让位", isTypingKeyType(type))
        }
        for (type in listOf(
            KeyType.SHIFT, KeyType.LANGUAGE, KeyType.TO_NUMBERS, KeyType.TO_LETTERS,
            KeyType.TO_SYMBOLS, KeyType.VOICE, KeyType.RESET,
        )) {
            assertFalse("$type 不算打字", isTypingKeyType(type))
        }
    }
}
