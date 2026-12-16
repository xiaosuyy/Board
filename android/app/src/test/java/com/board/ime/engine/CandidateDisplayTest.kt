package com.board.ime.engine

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 悬浮皮肤「候选只出词」过滤 / 高亮规则（候选栏与展开网格共用）。
 *
 * 旧实现按 `candidate.text == composing` 隐藏：九键 composing 本身就是
 * 首选词、日语 composing 是假名串、自定义词可等于组词串，都会误藏。
 * 新规则只认 [Candidate.isRawInput] 来源标记。
 */
class CandidateDisplayTest {

    private fun raw(text: String) = Candidate(text = text, isRawInput = true)
    private fun word(text: String) = Candidate(text = text)

    @Test
    fun `floating hides only raw input, real candidates equal to composing stay`() {
        // 九键首选 / 日语假名 / 自定义词：文字等于 composing 但不是原样输入
        val t9 = listOf(word("你好"), word("你还"), word("你"))
        assertEquals(emptySet<Int>(), CandidateDisplay.hiddenIndices(t9, floatingModule = true))
        assertEquals(0, CandidateDisplay.highlightIndex(t9, floatingModule = true))

        val japanese = listOf(word("ありがとう"), word("有難う"))
        assertEquals(
            emptySet<Int>(),
            CandidateDisplay.hiddenIndices(japanese, floatingModule = true),
        )
        assertEquals(0, CandidateDisplay.highlightIndex(japanese, floatingModule = true))

        val custom = listOf(word("hel"), word("hello"))
        assertEquals(emptySet<Int>(), CandidateDisplay.hiddenIndices(custom, floatingModule = true))
        assertEquals(0, CandidateDisplay.highlightIndex(custom, floatingModule = true))
    }

    @Test
    fun `floating hides english raw and does not highlight correction`() {
        // 英文空格上屏原样、不选纠错：原样首项被藏后高亮不能顺延给纠错，
        // 否则谎称空格会选它
        val candidates = listOf(raw("teh"), word("the"), word("tea"))
        assertEquals(setOf(0), CandidateDisplay.hiddenIndices(candidates, floatingModule = true))
        assertEquals(-1, CandidateDisplay.highlightIndex(candidates, floatingModule = true))
    }

    @Test
    fun `floating keeps raw when it is the only pickable candidate`() {
        // 生词无补全：候选栏不能整条空白，原样保留显示且高亮（空格上屏它）
        val onlyRaw = listOf(raw("zxq"))
        assertEquals(emptySet<Int>(), CandidateDisplay.hiddenIndices(onlyRaw, floatingModule = true))
        assertEquals(0, CandidateDisplay.highlightIndex(onlyRaw, floatingModule = true))

        // 旁边只有 hint / 禁用项时同样保留原样
        val rawPlusHint = listOf(raw("zxq"), Candidate.hint("无候选"))
        assertEquals(
            emptySet<Int>(),
            CandidateDisplay.hiddenIndices(rawPlusHint, floatingModule = true),
        )
        assertEquals(0, CandidateDisplay.highlightIndex(rawPlusHint, floatingModule = true))
    }

    @Test
    fun `injected candidate first keeps highlight while raw behind it is hidden`() {
        // 自定义词排第一、空格选它；原样在其后被藏不影响首位高亮
        val candidates = listOf(word("我的邮箱"), raw("hel"), word("hello"))
        assertEquals(setOf(1), CandidateDisplay.hiddenIndices(candidates, floatingModule = true))
        assertEquals(0, CandidateDisplay.highlightIndex(candidates, floatingModule = true))
    }

    @Test
    fun `non floating shows everything and highlights first`() {
        val candidates = listOf(raw("teh"), word("the"))
        assertEquals(emptySet<Int>(), CandidateDisplay.hiddenIndices(candidates, floatingModule = false))
        assertEquals(0, CandidateDisplay.highlightIndex(candidates, floatingModule = false))
    }

    @Test
    fun `hint or disabled first candidate is never highlighted`() {
        assertEquals(
            -1,
            CandidateDisplay.highlightIndex(
                listOf(Candidate.hint("中文引擎未接入")),
                floatingModule = true,
            ),
        )
        assertEquals(
            -1,
            CandidateDisplay.highlightIndex(
                listOf(Candidate(text = "你好", enabled = false), word("你还")),
                floatingModule = false,
            ),
        )
        assertEquals(-1, CandidateDisplay.highlightIndex(emptyList(), floatingModule = true))
        assertEquals(emptySet<Int>(), CandidateDisplay.hiddenIndices(emptyList(), floatingModule = true))
    }
}
