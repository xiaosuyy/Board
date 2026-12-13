package com.board.ime.ime

import android.text.InputType
import android.view.inputmethod.EditorInfo
import com.board.ime.engine.BasicEngine
import com.board.ime.engine.Candidate
import com.board.ime.engine.EngineKey
import com.board.ime.engine.EngineResult
import com.board.ime.engine.InputEngine
import com.board.ime.settings.KeyboardKind
import com.board.ime.engine.InputMode
import com.board.ime.engine.RimeEngine
import com.board.ime.keyboard.KeySpec
import com.board.ime.keyboard.KeyType
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 输入层保持单元测试（P3：修「输数字又跳回字母层」）。
 *
 * 系统在同一次输入里「重启输入」（onStartInputView restarting=true）时，必须保留当前层；
 * 真正进入新输入框（restarting=false）时才回到字母层。
 */
class InputControllerModeTest {

    private fun controller(layer: InputMode) = InputController(RimeEngine(BasicEngine()), layer)

    @Test
    fun `restart keeps the number layer`() {
        val controller = controller(InputMode.CHINESE)
        controller.onKey(KeySpec(KeyType.TO_NUMBERS))
        assertEquals(InputMode.NUMBER, controller.mode)

        controller.onStartInput(null, null, keepLayer = true)
        assertEquals(InputMode.NUMBER, controller.mode)
    }

    @Test
    fun `new input returns to the preferred letter layer`() {
        val controller = controller(InputMode.CHINESE)
        controller.onKey(KeySpec(KeyType.TO_NUMBERS))
        assertEquals(InputMode.NUMBER, controller.mode)

        controller.onStartInput(null, null, keepLayer = false)
        assertEquals(InputMode.CHINESE, controller.mode)
    }

    @Test
    fun `number editor opens the numeric pad not the horizontal number layer`() {
        val controller = controller(InputMode.CHINESE)
        val info = EditorInfo().apply { inputType = InputType.TYPE_CLASS_NUMBER }
        controller.onStartInput(null, info, keepLayer = false)
        assertEquals(InputMode.NUMBER_PAD, controller.mode)
    }

    @Test
    fun `phone editor opens the numeric pad`() {
        val controller = controller(InputMode.CHINESE)
        val info = EditorInfo().apply { inputType = InputType.TYPE_CLASS_PHONE }
        controller.onStartInput(null, info, keepLayer = false)
        assertEquals(InputMode.NUMBER_PAD, controller.mode)
    }

    @Test
    fun `manual 123 still opens the horizontal number layer`() {
        val controller = controller(InputMode.CHINESE)
        controller.onKey(KeySpec(KeyType.TO_NUMBERS))
        assertEquals(InputMode.NUMBER, controller.mode)
    }

    private fun passwordInfo() = EditorInfo().apply {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
    }

    @Test
    fun `password editor cannot bypass to chinese via layers language or kind`() {
        val controller = controller(InputMode.CHINESE)
        controller.onStartInput(null, passwordInfo(), keepLayer = false)
        assertEquals(InputMode.ENGLISH, controller.mode)
        // 123 -> ABC
        controller.onKey(KeySpec(KeyType.TO_NUMBERS))
        controller.onKey(KeySpec(KeyType.TO_LETTERS))
        assertEquals(InputMode.ENGLISH, controller.mode)
        // 符号层回弹
        controller.symbolAutoReturn = { true }
        controller.onKey(KeySpec(KeyType.TO_SYMBOLS))
        controller.onKey(KeySpec(KeyType.SYMBOL, text = "!"))
        assertEquals(InputMode.ENGLISH, controller.mode)
        // 中英键不翻转偏好
        controller.onKey(KeySpec(KeyType.LANGUAGE))
        assertEquals(InputMode.ENGLISH, controller.mode)
        assertEquals(InputMode.CHINESE, controller.letterMode)
        // 九键 / 日语种类
        controller.applyKeyboardKind(KeyboardKind.T9)
        assertEquals(InputMode.ENGLISH, controller.mode)
        controller.applyKeyboardKind(KeyboardKind.JAPANESE)
        assertEquals(InputMode.ENGLISH, controller.mode)
        // letterMode 跟种类走（下个普通框以日语开局），密码框内仍恒英文
        assertEquals(InputMode.JAPANESE, controller.letterMode)
        // 设置页切语言也不进中文
        controller.setLetterMode(InputMode.CHINESE)
        assertEquals(InputMode.ENGLISH, controller.mode)
    }

    @Test
    fun `custom and smart candidates gated in password and no suggestions editors`() {
        for (info in listOf(
            passwordInfo(),
            EditorInfo().apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            },
        )) {
            val controller = controller(InputMode.CHINESE)
            controller.customSuggest = { listOf(InputController.SmartCandidate("自定义", "自定义")) }
            controller.smartSuggest = { listOf(InputController.SmartCandidate("日期", "日期")) }
            controller.onStartInput(null, info, keepLayer = false)
            val texts = controller.candidates.map { it.text }
            assertEquals(emptyList<String>(), texts.filter { it == "自定义" || it == "日期" })
        }
    }

    /** 拆解选词用假引擎：组词 ni hao，查询按拼音给单字候选 */
    private class SegmentFakeEngine : InputEngine {
        override val id = "fake"
        override val displayName = "Fake"
        override var mode: InputMode = InputMode.CHINESE
        override val composing: CharSequence = "ni hao"
        override fun candidates(): List<Candidate> = emptyList()
        override fun handleKey(key: EngineKey): EngineResult = EngineResult.Ignored
        override fun pickCandidate(index: Int): EngineResult = EngineResult.Ignored
        override fun queryCandidates(raw: String): List<Candidate> = when (raw) {
            "ni" -> listOf(Candidate(text = "你", code = "ni"))
            "hao" -> listOf(Candidate(text = "好", code = "hao"))
            else -> emptyList()
        }
        override fun reset() = Unit
    }

    @Test
    fun `expanded return deletes from end when no segment picked`() {
        val controller = InputController(SegmentFakeEngine(), InputMode.CHINESE)
        controller.onSegmentTap(0)
        assertEquals(true, controller.segmentActive)
        // 没选过段：返回图标删末尾字母（hao -> ha），不是原地重开
        controller.expandedBackspace()
        assertEquals("ni ha", controller.composing.toString())
        // 选了段之后：返回图标重选该段（恢复拼音）
        controller.onSegmentTap(0)
        controller.pickCandidate(0)
        controller.expandedBackspace()
        assertEquals("ni ha", controller.composing.toString())
        assertEquals(listOf("你"), controller.candidates.map { it.text })
    }

    @Test
    fun `expanded return after tapping other segment deletes from end`() {
        val controller = InputController(SegmentFakeEngine(), InputMode.CHINESE)
        controller.onSegmentTap(0)
        controller.pickCandidate(0) // 选你，焦点到 hao
        controller.onSegmentTap(1) // 点其它段，陈旧 lastPicked 清除
        controller.expandedBackspace() // 应删末尾 hao->ha，而不是重开你
        assertEquals("你ha", controller.composing.toString())
    }

    @Test
    fun `restart keeps the symbol layer`() {
        val controller = controller(InputMode.CHINESE)
        controller.onKey(KeySpec(KeyType.TO_SYMBOLS))
        assertEquals(InputMode.SYMBOL, controller.mode)

        controller.onStartInput(null, null, keepLayer = true)
        assertEquals(InputMode.SYMBOL, controller.mode)
    }

    /** 基本拼音候选假引擎：组词 tu biao，候选图标/图表 */
    private class PinyinFakeEngine : InputEngine {
        override val id = "fake"
        override val displayName = "Fake"
        override var mode: InputMode = InputMode.CHINESE
        override val composing: CharSequence = "tu biao"
        override fun candidates(): List<Candidate> =
            listOf(Candidate(text = "图标", code = "tu biao"), Candidate(text = "图表", code = "tu biao"))
        override fun handleKey(key: EngineKey): EngineResult = EngineResult.Ignored
        override fun pickCandidate(index: Int): EngineResult = EngineResult.Ignored
        override fun reset() = Unit
    }

    @Test
    fun `no suggestions and no personalized editors still show basic pinyin candidates`() {
        // X 搜索框类 NO_SUGGESTIONS：只关联想/注入/学习，中文转换照常
        for (info in listOf(
            EditorInfo().apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            },
            EditorInfo().apply {
                inputType = InputType.TYPE_CLASS_TEXT
                imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            },
        )) {
            val controller = InputController(PinyinFakeEngine(), InputMode.CHINESE)
            controller.customSuggest = { listOf(InputController.SmartCandidate("自定义", "自定义")) }
            controller.smartSuggest = { listOf(InputController.SmartCandidate("日期", "日期")) }
            controller.onStartInput(null, info, keepLayer = false)
            val texts = controller.candidates.map { it.text }
            assertEquals(listOf("图标", "图表"), texts)
        }
    }

    @Test
    fun `segment selection works in no suggestions editor but not password`() {
        val noSuggestions = EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        val controller = InputController(SegmentFakeEngine(), InputMode.CHINESE)
        controller.onStartInput(null, noSuggestions, keepLayer = false)
        controller.onSegmentTap(0)
        assertEquals(true, controller.segmentActive)
        assertEquals(listOf("你"), controller.candidates.map { it.text })

        val password = InputController(SegmentFakeEngine(), InputMode.CHINESE)
        password.onStartInput(null, passwordInfo(), keepLayer = false)
        password.onSegmentTap(0)
        assertEquals(false, password.segmentActive)
    }
}
