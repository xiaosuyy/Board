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
import com.board.ime.engine.RimeEngine
import com.board.ime.keyboard.KeySpec
import com.board.ime.keyboard.KeyType
import com.board.ime.translation.LiveSourceResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 缺口修复回归：隐私门接线、译文新鲜度统一、联想不抢占、
 * 邮箱域名中文/数字层、智能首位空格、拆解 restore 跨会话与收起重喂。
 */
class InputControllerGapFixesTest {

    private class FakeConnection : InputConnection {
        val text = StringBuilder()
        var cursor = 0
        private var composingStart = -1
        private var composingEnd = -1
        val editorActions = ArrayList<Int>()

        fun content(): String = text.toString()

        /** 直接把一段文本当作已上屏内容放进输入框（光标在末尾） */
        fun seedCommitted(value: String) {
            text.append(value)
            cursor = text.length
        }

        /** 把一段文本当作正在组词的内容放进输入框 */
        fun seedComposing(value: String) {
            composingStart = cursor
            text.insert(cursor, value)
            cursor += value.length
            composingEnd = cursor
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
            val end = minOf(text.length, cursor + afterLength)
            text.delete(start, end)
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

    /** 拆解 / 中文组词用假引擎：组词可变，查询按音节给单字候选，记录喂入的键 */
    private class FakeChineseEngine(
        var composingText: String = "ni hao",
        var candidateList: List<Candidate> = emptyList(),
    ) : InputEngine {
        override val id = "fake"
        override val displayName = "Fake"
        override var mode: InputMode = InputMode.CHINESE
        override val composing: CharSequence get() = composingText
        val fedKeys = StringBuilder()
        override fun candidates(): List<Candidate> = candidateList
        override fun handleKey(key: EngineKey): EngineResult {
            if (key is EngineKey.Letter) {
                fedKeys.append(key.char)
                composingText += key.char
                return EngineResult.Composing(composingText)
            }
            return EngineResult.Ignored
        }
        override fun pickCandidate(index: Int): EngineResult = EngineResult.Ignored
        override fun queryCandidates(raw: String): List<Candidate> = when (raw) {
            "ni" -> listOf(Candidate(text = "你", code = "ni"))
            "hao" -> listOf(Candidate(text = "好", code = "hao"))
            else -> emptyList()
        }
        override fun reset() {
            composingText = ""
        }
    }

    private fun textInfo(): EditorInfo = EditorInfo().apply {
        inputType = InputType.TYPE_CLASS_TEXT
    }

    private fun type(controller: InputController, word: String) {
        word.forEach { controller.onKey(KeySpec(KeyType.CHARACTER, text = it.toString())) }
    }

    // ---------------------------------------------------------- 隐私门

    @Test
    fun `no personalized learning disables engine suggestions and translation`() {
        val engine = BasicEngine()
        val controller = InputController(engine, InputMode.ENGLISH)
        val info = textInfo().apply {
            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        }
        controller.onStartInput(FakeConnection(), info)
        assertFalse(engine.suggestionsEnabled)
        // 译文注入被隐私门挡下，不展示更不外发
        controller.setLiveTranslation(
            InputController.LiveTranslation("hello", "译 你好", "你好", 5),
        )
        assertEquals(null, controller.liveTranslation)
        // 回到普通输入框恢复
        controller.onStartInput(FakeConnection(), textInfo())
        assertTrue(engine.suggestionsEnabled)
    }

    @Test
    fun `password editor wires explicit gate into rime engine`() {
        val engine = RimeEngine(BasicEngine())
        val controller = InputController(engine, InputMode.CHINESE)
        val password = EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        controller.onStartInput(FakeConnection(), password)
        assertTrue(engine.passwordEditor)
        assertFalse(engine.suggestionsEnabled)
        controller.onStartInput(FakeConnection(), textInfo())
        assertFalse(engine.passwordEditor)
        assertTrue(engine.suggestionsEnabled)
    }

    // ---------------------------------------------------------- 联想不抢占

    private fun englishWithAssociation(
        connection: FakeConnection,
        info: EditorInfo = textInfo(),
    ): InputController {
        val controller = InputController(BasicEngine(), InputMode.ENGLISH)
        controller.doubleSpacePeriod = { true }
        controller.clock = { 10_000L }
        controller.associationStore =
            AssociationStore(null, mapOf("hello" to listOf("world")))
        controller.onStartInput(connection, info)
        type(controller, "hello")
        controller.onSpace()
        assertEquals(listOf("world"), controller.candidates.map { it.text })
        return controller
    }

    @Test
    fun `enter sends instead of picking association`() {
        val connection = FakeConnection()
        val info = textInfo().apply { imeOptions = EditorInfo.IME_ACTION_SEND }
        val controller = englishWithAssociation(connection, info)
        controller.onEnter()
        assertEquals(listOf(EditorInfo.IME_ACTION_SEND), connection.editorActions)
        assertEquals("hello ", connection.content())
    }

    @Test
    fun `double space period wins over association`() {
        val connection = FakeConnection()
        val controller = englishWithAssociation(connection)
        controller.onSpace()
        assertEquals("hello. ", connection.content())
    }

    @Test
    fun `association invalidated when cursor moves away`() {
        val connection = FakeConnection()
        val controller = englishWithAssociation(connection)
        // 上屏后的首次选区回调记锚点，联想保留
        controller.onSelectionChanged(-1, -1, 6, 6)
        assertEquals(listOf("world"), controller.candidates.map { it.text })
        // 光标点到别处：联想失效
        controller.onSelectionChanged(-1, -1, 0, 0)
        assertTrue(controller.candidates.none { it.text == "world" })
    }

    // ---------------------------------------------------------- 智能首位

    @Test
    fun `space picks leading smart candidate`() {
        val connection = FakeConnection()
        val controller = InputController(BasicEngine(), InputMode.CHINESE)
        controller.smartSuggest = { raw ->
            if (raw == "riqi") {
                listOf(InputController.SmartCandidate("2026年12月12日", "2026年12月12日"))
            } else {
                emptyList()
            }
        }
        controller.onStartInput(connection, textInfo())
        type(controller, "riqi")
        assertEquals("2026年12月12日", controller.candidates.first().text)
        controller.onSpace()
        assertEquals("2026年12月12日", connection.content())
    }

    // ---------------------------------------------------------- 邮箱域名

    @Test
    fun `email domain works on numeric pad`() {
        val connection = FakeConnection()
        val controller = InputController(BasicEngine(), InputMode.CHINESE)
        val info = EditorInfo().apply { inputType = InputType.TYPE_CLASS_NUMBER }
        controller.onStartInput(connection, info)
        assertEquals(InputMode.NUMBER_PAD, controller.mode)
        connection.seedCommitted("user@gm")
        assertEquals("gmail.com", controller.candidates.first().text)
        controller.onSpace()
        assertEquals("user@gmail.com", connection.content())
    }

    @Test
    fun `email domain works when whole address is chinese composing`() {
        val connection = FakeConnection()
        val engine = FakeChineseEngine(composingText = "user@gm")
        val controller = InputController(engine, InputMode.CHINESE)
        controller.onStartInput(connection, textInfo())
        engine.composingText = "user@gm"
        connection.seedComposing("user@gm")
        assertEquals("gmail.com", controller.candidates.first().text)
        controller.pickCandidate(0)
        // @ 与本地部分不能被域名替换吞掉
        assertEquals("user@gmail.com", connection.content())
    }

    @Test
    fun `email domain works in number layer after at sign`() {
        val connection = FakeConnection()
        val controller = InputController(BasicEngine(), InputMode.ENGLISH)
        controller.onStartInput(connection, textInfo())
        type(controller, "user")
        controller.onKey(KeySpec(KeyType.TO_NUMBERS))
        assertEquals(InputMode.NUMBER, controller.mode)
        controller.onKey(KeySpec(KeyType.SYMBOL, text = "@"))
        assertEquals("gmail.com", controller.candidates.first().text)
        controller.onSpace()
        assertEquals("user@gmail.com", connection.content())
    }

    // ---------------------------------------------------------- 拆解

    @Test
    fun `reopened segment restore does not leak across sessions`() {
        val connection = FakeConnection()
        val engine = FakeChineseEngine()
        val controller = InputController(engine, InputMode.CHINESE)
        controller.onStartInput(connection, textInfo())
        engine.composingText = "ni hao"
        controller.onSegmentTap(0)
        controller.pickCandidate(0) // 选你
        controller.onSegmentTap(0) // 重开已选段，恢复点 = 你
        assertEquals("ni hao", controller.composing.toString())
        controller.onEnter() // 混合串上屏退出拆解
        assertFalse(controller.segmentActive)
        // 新拆解会话：再点第一段不能把上一会话的「你」恢复回来
        engine.composingText = "ni hao"
        controller.onSegmentTap(0)
        controller.onSegmentTap(0)
        assertEquals("ni hao", controller.composing.toString())
        assertFalse(controller.segmentChips[0].third)
    }

    @Test
    fun `collapse refeeds u-umlaut as v and keeps syllable separators`() {
        val connection = FakeConnection()
        val engine = FakeChineseEngine(composingText = "nü xi an")
        val controller = InputController(engine, InputMode.CHINESE)
        controller.onStartInput(connection, textInfo())
        engine.composingText = "nü xi an"
        controller.onSegmentTap(0)
        assertTrue(controller.segmentActive)
        controller.exitSegmentSelectionOnCollapse()
        assertFalse(controller.segmentActive)
        assertEquals("nv'xi'an", engine.fedKeys.toString())
    }

    // ---------------------------------------------------------- 译文新鲜度

    @Test
    fun `live source uses custom commit text when custom is leading`() {
        val connection = FakeConnection()
        val engine = FakeChineseEngine(
            composingText = "riqi",
            candidateList = listOf(Candidate(text = "日期", code = "ri qi")),
        )
        val controller = InputController(engine, InputMode.CHINESE)
        controller.customSuggest = { raw ->
            if (raw == "riqi") {
                listOf(InputController.SmartCandidate("自定义长句…", "自定义长句完整版"))
            } else {
                emptyList()
            }
        }
        controller.onStartInput(connection, textInfo())
        engine.composingText = "riqi"
        connection.seedCommitted("今天")
        connection.seedComposing("riqi")
        assertEquals(
            LiveSourceResult.Source("今天自定义长句完整版", committedChars = 2),
            controller.liveTranslationSource(),
        )
    }

    @Test
    fun `live source takes whole segment string`() {
        val connection = FakeConnection()
        val engine = FakeChineseEngine()
        val controller = InputController(engine, InputMode.CHINESE)
        controller.onStartInput(connection, textInfo())
        engine.composingText = "ni hao"
        connection.seedComposing("ni hao")
        controller.onSegmentTap(0)
        controller.pickCandidate(0) // 你已选，焦点 hao 首选好
        assertEquals(
            LiveSourceResult.Source("你好", committedChars = 0),
            controller.liveTranslationSource(),
        )
    }

    @Test
    fun `translation commit checks committed chars and long lines`() {
        val connection = FakeConnection()
        val controller = InputController(BasicEngine(), InputMode.CHINESE)
        controller.onStartInput(connection, textInfo())
        val line = "长".repeat(300)
        connection.seedCommitted(line)
        assertEquals(
            LiveSourceResult.Source(line, committedChars = 300),
            controller.liveTranslationSource(),
        )
        // committedChars 对不上：过期，不删字不上屏
        controller.setLiveTranslation(
            InputController.LiveTranslation(line, "译 x", "translated", committedChars = 299),
        )
        assertFalse(controller.commitLiveTranslation())
        assertEquals(line, connection.content())
        // 口径一致时长行可替换
        controller.setLiveTranslation(
            InputController.LiveTranslation(line, "译 x", "translated", committedChars = 300),
        )
        assertTrue(controller.commitLiveTranslation())
        assertEquals("translated", connection.content())
    }
}
