package com.board.ime.translation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 译模式原文取对象：拆解取整串、邮箱不取域名、超长不截断。 */
class LiveTranslationSourceTest {

    private fun source(
        before: String = "",
        truncated: Boolean = false,
        composing: String = "",
        chips: List<SegmentChip>? = null,
        candidate: String? = null,
        usable: Boolean = candidate != null,
        selection: Boolean = false,
    ): LiveSourceResult = buildLiveTranslationSource(
        beforeText = before,
        beforeTruncated = truncated,
        composingText = composing,
        segmentChips = chips,
        firstCandidateText = candidate,
        firstCandidateUsable = usable,
        hasSelection = selection,
    )

    @Test
    fun committedLinePlusFirstCandidate() {
        assertEquals(
            LiveSourceResult.Source("今天天气很好", committedChars = 2),
            source(before = "上一行\n今天", composing = "tianqihenhao", candidate = "天气很好"),
        )
    }

    @Test
    fun segmentTakesWholeStringNotFocusOnly() {
        // 拆解：今/天 已选，焦点段首选「天气」，整串 = 今天天气
        val chips = listOf(
            Triple("今", false, true),
            Triple("天", false, true),
            Triple("tianqi", true, false),
        )
        assertEquals(
            LiveSourceResult.Source("今天天气", committedChars = 0),
            source(composing = "今天 tianqi", chips = chips, candidate = "天气"),
        )
    }

    @Test
    fun segmentIncompleteDoesNotTranslate() {
        // 还有两个未选段：整串不完整，等拆解完成，绝不只翻焦点段
        val chips = listOf(
            Triple("今", true, false),
            Triple("tian", false, false),
            Triple("qi", false, false),
        )
        assertEquals(
            LiveSourceResult.None,
            source(composing = "jin tian qi", chips = chips, candidate = "今"),
        )
    }

    @Test
    fun segmentAllChosenTakesWholeString() {
        val chips = listOf(
            Triple("今", false, true),
            Triple("天", true, true),
        )
        assertEquals(
            LiveSourceResult.Source("今天", committedChars = 0),
            source(composing = "今天", chips = chips, candidate = null),
        )
    }

    @Test
    fun emailInProgressIsNotTranslated() {
        // 直输邮箱（域名已上屏）
        assertEquals(LiveSourceResult.None, source(before = "foo@gmail.com"))
        assertEquals(LiveSourceResult.None, source(before = "联系我 foo@bar"))
        // 组词是域名后缀、首选是域名补全候选：不取域名当原文
        assertEquals(
            LiveSourceResult.None,
            source(before = "foo@", composing = "gma", candidate = "gmail.com"),
        )
        // 邮箱已结束、后面是正文：正常翻译整行
        assertEquals(
            LiveSourceResult.Source("foo@bar.com 谢谢", committedChars = 14),
            source(before = "foo@bar.com 谢谢"),
        )
        // 中文 @提及 不是邮箱
        assertEquals(
            LiveSourceResult.Source("你好@张三", committedChars = 3),
            source(before = "你好@", composing = "zhangsan", candidate = "张三"),
        )
    }

    @Test
    fun longLineIsNotTruncatedSilently() {
        // 回看截断且范围内无换行：行首在视野外，提示而不是只翻尾巴
        assertEquals(
            LiveSourceResult.LineTooLong,
            source(before = "很长的一行尾巴", truncated = true),
        )
        // 截断范围内有换行：当前行完整，正常翻译
        assertEquals(
            LiveSourceResult.Source("当前行", committedChars = 3),
            source(before = "旧内容\n当前行", truncated = true),
        )
    }

    @Test
    fun expressionSelectionAndHintCandidateAreSkipped() {
        assertEquals(
            LiveSourceResult.None,
            source(composing = "v1+2*3", candidate = "7"),
        )
        assertEquals(
            LiveSourceResult.None,
            source(before = "你好", selection = true),
        )
        // 有组词但首选不可用（提示候选）：原文不完整不翻
        assertEquals(
            LiveSourceResult.None,
            source(before = "今天", composing = "tianqi", candidate = "", usable = false),
        )
        assertEquals(LiveSourceResult.None, source(before = "   "))
    }

    @Test
    fun freshnessMatchesTextAndCommittedChars() {
        val source = LiveSourceResult.Source("今天天气", committedChars = 2)
        assertTrue(source.matches("今天天气", 2))
        // 原文相同但已上屏覆盖变了（组词刚上屏）：旧译文 committedChars 已过期
        assertFalse(source.matches("今天天气", 4))
        assertFalse(source.matches("今天天气很好", 2))
    }
}
