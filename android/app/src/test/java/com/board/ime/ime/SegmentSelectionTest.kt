package com.board.ime.ime

import com.board.ime.engine.Candidate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SegmentSelectionTest {

    private fun selection() =
        SegmentSelection(listOf("wo", "shi", "zhong", "guo", "ren"), focus = 2)

    @Test
    fun `query pinyin is only the focus segment`() {
        assertEquals("zhong", selection().queryPinyin())
    }

    @Test
    fun `match only single candidates of the focus segment`() {
        val candidates = listOf(
            Candidate(text = "中", code = "zhong"),
            Candidate(text = "中国", code = "zhong guo"),
            Candidate(text = "中国人", code = "zhong guo ren"),
            Candidate(text = "钟国", code = "zhong guo"),
            Candidate(text = "种", code = "zhong"),
            Candidate(text = "重", code = "chong"),
            Candidate(text = "国", code = "guo"),
        )
        val matched = selection().matchCandidates(candidates)
        // 不论段位置，只显示该段自己的单个候选，不带后面段的多字词
        assertEquals(
            listOf("中" to 1, "种" to 1),
            matched.map { it.first.text to it.second },
        )
    }

    @Test
    fun `pick middle segment then focus advances and display mixes`() {
        val selection = selection()
        selection.applyChoice("中", consume = 1)
        assertEquals(3, selection.focus)
        assertEquals("wo shi 中guo ren", selection.displayText())
        assertFalse(selection.isComplete)
    }

    @Test
    fun `multi segment word consumes following segments`() {
        val selection = selection()
        selection.applyChoice("中国人", consume = 3)
        assertEquals("wo shi 中国人", selection.displayText())
        // 焦点回到第一个未选段
        assertEquals(0, selection.focus)
    }

    @Test
    fun `complete after all segments chosen`() {
        val selection = SegmentSelection(listOf("ni", "hao"), focus = 0)
        selection.applyChoice("你", consume = 1)
        selection.applyChoice("好", consume = 1)
        assertTrue(selection.isComplete)
        assertEquals("你好", selection.committedText())
    }

    @Test
    fun `backspace deletes letter then segment`() {
        val selection = SegmentSelection(listOf("zhong", "guo"), focus = 0)
        assertTrue(selection.backspace())
        assertEquals("zhon", selection.segments[0].pinyin)
        repeat(4) { selection.backspace() }
        assertEquals(1, selection.segments.size)
        assertEquals("guo", selection.segments[0].pinyin)
    }

    @Test
    fun `backspace on chosen segment reopens it`() {
        val selection = SegmentSelection(listOf("ni", "hao"), focus = 0)
        selection.applyChoice("你", consume = 1)
        selection.focusSegment(0)
        assertTrue(selection.backspace())
        assertFalse(selection.segments[0].isChosen)
    }

    @Test
    fun `merge and split segments`() {
        val selection = SegmentSelection(listOf("xi", "an"), focus = 0)
        selection.toggleMerge(0)
        assertEquals(1, selection.segments.size)
        assertEquals("xian", selection.segments[0].pinyin)
        selection.toggleMerge(0)
        assertEquals(2, selection.segments.size)
        assertEquals("xi", selection.segments[0].pinyin)
    }

    @Test
    fun `u-umlaut segment is not split and matches v code`() {
        // lü se：ü 是元音，lü 不能被拆成 l/ü；查询喂 lv，候选编码 lv 匹配
        val selection = SegmentSelection(listOf("lü", "se"), focus = 0)
        assertEquals(2, selection.segments.size)
        assertEquals("lv", selection.queryPinyin())
        val matched = selection.matchCandidates(
            listOf(Candidate(text = "绿", code = "lv"), Candidate(text = "路", code = "lu")),
        )
        assertEquals(listOf("绿"), matched.map { it.first.text })
    }

    @Test
    fun `append letter extends last segment`() {
        val selection = SegmentSelection(listOf("ni", "hao"), focus = 0)
        selection.applyChoice("你好", consume = 2)
        selection.appendLetter('m')
        assertEquals(3, selection.segments.size)
        assertEquals("m", selection.segments[2].pinyin)
        assertEquals(2, selection.focus)
    }
}
