package com.board.ime.translation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 翻译面板替换锚点校验：原文 / 选区变化不删无关内容，超长不残留头尾。 */
class TranslationAnchorTest {

    private fun whole(text: String, before: String = text, after: String = "") =
        TranslationAnchor(text, selected = false, beforeText = before, afterText = after)

    private fun selected(text: String, before: String, after: String) =
        TranslationAnchor(text, selected = true, beforeText = before, afterText = after)

    @Test
    fun wholeUnchangedReplacesByCurrentSplit() {
        val anchor = whole("你好世界", before = "你好", after = "世界")
        // 光标挪到末尾：全文未变，按现状前后长度删除仍安全
        val current = whole("你好世界", before = "你好世界", after = "")
        assertEquals(
            TranslationReplaceDecision.DeleteAndCommit(4, 0),
            decideTranslationReplace(anchor, current, partialPrefix = null),
        )
    }

    @Test
    fun wholeChangedIsRefused() {
        val anchor = whole("你好")
        // 用户在面板打开期间改了原文 / 追加了内容
        assertNull(decideTranslationReplace(anchor, whole("你好呀"), null))
        assertNull(decideTranslationReplace(anchor, whole("您好"), null))
        assertNull(decideTranslationReplace(anchor, whole(""), null))
    }

    @Test
    fun wholeSelectedAllReplacesSelection() {
        val anchor = whole("你好")
        val current = selected("你好", before = "", after = "")
        assertEquals(
            TranslationReplaceDecision.ReplaceSelection,
            decideTranslationReplace(anchor, current, null),
        )
    }

    @Test
    fun selectedUnchangedReplacesSelection() {
        val anchor = selected("你好", before = "前文", after = "后文")
        val current = selected("你好", before = "前文", after = "后文")
        assertEquals(
            TranslationReplaceDecision.ReplaceSelection,
            decideTranslationReplace(anchor, current, null),
        )
    }

    @Test
    fun selectedMovedOrContextChangedIsRefused() {
        val anchor = selected("你好", before = "前文", after = "后文")
        // 选区文字相同但位置 / 上下文变了：不删错位置
        assertNull(
            decideTranslationReplace(anchor, selected("你好", "别处", "后文"), null),
        )
        // 选区被取消、或选了别的内容
        assertNull(decideTranslationReplace(anchor, whole("前文你好后文"), null))
        assertNull(
            decideTranslationReplace(anchor, selected("世界", "前文", "后文"), null),
        )
    }

    @Test
    fun incompleteAnchorOrCurrentIsRefused() {
        // 超长截断：替换会残留头尾，一律拒绝
        val anchor = whole("长文本").copy(incomplete = true)
        assertNull(decideTranslationReplace(anchor, whole("长文本"), null))
        assertNull(
            decideTranslationReplace(
                whole("你好"),
                whole("你好").copy(incomplete = true),
                null,
            ),
        )
    }

    @Test
    fun wholeRetryAfterCommitFailureUsesPartialPrefix() {
        val anchor = whole("你好世界")
        // 原文已删、译文只上屏了 "Hel"
        val current = whole("Hel", before = "Hel", after = "")
        assertEquals(
            TranslationReplaceDecision.DeleteAndCommit(3, 0),
            decideTranslationReplace(anchor, current, partialPrefix = "Hel"),
        )
        // 一字未上屏的重试形态
        assertEquals(
            TranslationReplaceDecision.DeleteAndCommit(0, 0),
            decideTranslationReplace(anchor, whole(""), partialPrefix = ""),
        )
        // 没有失败记录时，空框不许冒充重试
        assertNull(decideTranslationReplace(anchor, whole(""), partialPrefix = null))
    }

    @Test
    fun selectedRetryAfterCommitFailureDeletesOnlyPrefix() {
        val anchor = selected("你好", before = "前文", after = "后文")
        val current = whole("前文Hel后文", before = "前文Hel", after = "后文")
        // 只删已上屏前缀，不动两侧上下文
        assertEquals(
            TranslationReplaceDecision.DeleteAndCommit(3, 0),
            decideTranslationReplace(anchor, current, partialPrefix = "Hel"),
        )
        // 上下文也被改过：拒绝
        val tampered = whole("前文Hel改", before = "前文Hel", after = "改")
        assertNull(decideTranslationReplace(anchor, tampered, partialPrefix = "Hel"))
    }
}
