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
    fun `busi token splits into bu si and focus follows chip index`() {
        // 引擎 composing "busi hua"：busi 二次切分 bu|si，chip 序 bu/si/hua
        assertEquals(
            listOf("bu", "si", "hua"),
            SegmentSelection.expand(listOf("busi", "hua")),
        )
        val si = SegmentSelection(listOf("busi", "hua"), focus = 1)
        assertEquals(listOf("bu", "si", "hua"), si.segments.map { it.pinyin })
        assertEquals(1, si.focus)
        assertEquals("si", si.queryPinyin())
        assertEquals(
            // 模糊候选放行降序：是（shi）排在精确四/死之后
            listOf("四", "死", "是"),
            si.matchCandidates(
                listOf(
                    Candidate(text = "四", code = "si"),
                    Candidate(text = "死", code = "si"),
                    Candidate(text = "是", code = "shi"),
                    Candidate(text = "不是", code = "bu shi"),
                ),
            ).map { it.first.text },
        )
        // 点 hua chip（下标 2）焦点就是 hua，不错位
        assertEquals("hua", SegmentSelection(listOf("busi", "hua"), focus = 2).queryPinyin())
        assertEquals("bu'si'hua", si.refeedPinyin())
    }

    @Test
    fun `xian single syllable token is not split`() {
        assertEquals(listOf("xian", "ren"), SegmentSelection.expand(listOf("xian", "ren")))
    }

    @Test
    fun `sban residual sb stays whole and matches abbreviation words`() {
        // "sb an"：sb 是上班声母简拼，保持整段，不拆 s|b
        assertEquals(listOf("sb", "an"), SegmentSelection.expand(listOf("sb", "an")))
        val selection = SegmentSelection(listOf("sb", "an"), focus = 0)
        assertEquals("sb", selection.queryPinyin())
        val matched = selection.matchCandidates(
            listOf(
                Candidate(text = "上班", code = "shang ban"),
                Candidate(text = "随便", code = "sui bian"),
                Candidate(text = "上", code = "shang"),
                Candidate(text = "安", code = "an"),
                Candidate(text = "死板", code = "si ban"),
            ),
        )
        // 简拼多字词进来，单字上/安不混入
        assertEquals(listOf("上班", "随便", "死板"), matched.map { it.first.text })
        assertEquals("sban", selection.refeedPinyin())
        // 选上班后焦点进 an 段，已选可重开恢复
        selection.applyChoice("上班", consume = 1)
        assertEquals(1, selection.focus)
        assertEquals("上班an", selection.displayText())
        selection.reopenSegment(0)
        assertFalse(selection.segments[0].isChosen)
        assertEquals(0, selection.focus)
    }

    @Test
    fun `residual segment long press splits to letters and merges back`() {
        val selection = SegmentSelection(listOf("sb", "an"), focus = 0)
        selection.toggleMerge(0)
        assertEquals(listOf("s", "b", "an"), selection.segments.map { it.pinyin })
        selection.toggleMerge(0)
        assertEquals(listOf("sb", "an"), selection.segments.map { it.pinyin })
        // 残段不与完整音节段合并（sb+an 查询无候选）
        val ky = SegmentSelection(listOf("jiu", "ky"), focus = 1)
        ky.toggleMerge(1)
        assertEquals(listOf("jiu", "k", "y"), ky.segments.map { it.pinyin })
        ky.toggleMerge(1)
        assertEquals(listOf("jiu", "ky"), ky.segments.map { it.pinyin })
    }

    @Test
    fun `jiuky ky stays whole and matches abbreviation words`() {
        val selection = SegmentSelection(listOf("jiu", "ky", "hao"), focus = 2)
        assertEquals(listOf("jiu", "ky", "hao"), selection.segments.map { it.pinyin })
        assertEquals(2, selection.focus)
        assertEquals("hao", selection.queryPinyin())
        val ky = SegmentSelection(listOf("jiu", "ky"), focus = 1)
        assertEquals("ky", ky.queryPinyin())
        assertEquals(
            listOf("可以"),
            ky.matchCandidates(
                listOf(
                    Candidate(text = "可以", code = "ke yi"),
                    Candidate(text = "看", code = "kan"),
                    Candidate(text = "久", code = "jiu"),
                ),
            ).map { it.first.text },
        )
    }

    @Test
    fun `haiy trailing y segment completes by prefix`() {
        // 引擎 composing "hai y"：y 是未打完段，显示 y 开头单音节候选
        val selection = SegmentSelection(listOf("hai", "y"), focus = 1)
        assertEquals(listOf("hai", "y"), selection.segments.map { it.pinyin })
        assertEquals(
            listOf("以", "要"),
            selection.matchCandidates(
                listOf(
                    Candidate(text = "以", code = "yi"),
                    Candidate(text = "要", code = "yao"),
                    Candidate(text = "还", code = "hai"),
                ),
            ).map { it.first.text },
        )
    }

    @Test
    fun `backspace on residual segment deletes letter by letter`() {
        val selection = SegmentSelection(listOf("sb", "an"), focus = 0)
        assertTrue(selection.backspace())
        assertEquals("s", selection.segments[0].pinyin)
        assertTrue(selection.backspace())
        assertEquals(listOf("an"), selection.segments.map { it.pinyin })
        assertEquals(0, selection.focus)
    }

    @Test
    fun `xian segment does not match xi an word`() {
        val selection = SegmentSelection(listOf("xian", "ren"), focus = 0)
        val matched = selection.matchCandidates(
            listOf(
                Candidate(text = "西安", code = "xi an"),
                Candidate(text = "先", code = "xian"),
                Candidate(text = "先", code = "xian"),
            ),
        )
        assertEquals(listOf("先"), matched.map { it.first.text })
    }

    @Test
    fun `complete segment no prefix fallback but fuzzy demoted and a segment completes`() {
        val an = SegmentSelection(listOf("an", "ren"), focus = 0)
        // an 不走前缀回退与精确混排；昂（ang）是前后鼻音模糊候选，
        // 放行但降序排在精确安之后（原序在前也不例外）
        assertEquals(
            listOf("安", "昂"),
            an.matchCandidates(
                listOf(
                    Candidate(text = "昂", code = "ang"),
                    Candidate(text = "安", code = "an"),
                ),
            ).map { it.first.text },
        )
        val a = SegmentSelection(listOf("a", "ren"), focus = 0)
        assertEquals(
            listOf("爱"),
            a.matchCandidates(listOf(Candidate(text = "爱", code = "ai"))).map { it.first.text },
        )
    }

    @Test
    fun `append letter extends focus segment`() {
        val selection = SegmentSelection(listOf("ni", "ha"), focus = 1)
        selection.appendLetter('o')
        assertEquals("hao", selection.segments[1].pinyin)
        assertEquals(1, selection.focus)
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

    @Test
    fun `append letter on chosen segment does not pollute next segment`() {
        val selection = SegmentSelection(listOf("ni", "hao"), focus = 0)
        selection.applyChoice("你", consume = 1)
        selection.focusSegment(0)
        selection.appendLetter('m')
        // hao 不被污染成 haom，新字母自成一段在已选段之后
        assertEquals(listOf("ni", "m", "hao"), selection.segments.map { it.pinyin })
        assertEquals(1, selection.focus)
        assertEquals("你m hao", selection.displayText())
    }

    @Test
    fun `refeed pinyin keeps separator and normalizes u-umlaut`() {
        assertEquals("xi'an", SegmentSelection(listOf("xi", "an"), 0).refeedPinyin())
        assertEquals("lv'se", SegmentSelection(listOf("lü", "se"), 0).refeedPinyin())
        assertEquals("jiu'ky", SegmentSelection(listOf("jiu", "ky"), 0).refeedPinyin())
        assertEquals("bei'ji", SegmentSelection(listOf("bei", "ji"), 0).refeedPinyin())
    }

    @Test
    fun `open syllable segment completes but nasal coda only fuzzy demoted`() {
        val ji = SegmentSelection(listOf("bei", "ji"), focus = 1)
        assertEquals(
            listOf("京"),
            ji.matchCandidates(listOf(Candidate(text = "京", code = "jing")))
                .map { it.first.text },
        )
        val zha = SegmentSelection(listOf("zha"), focus = 0)
        assertEquals(
            listOf("张"),
            zha.matchCandidates(listOf(Candidate(text = "张", code = "zhang")))
                .map { it.first.text },
        )
        val jin = SegmentSelection(listOf("jin"), focus = 0)
        // jin 不走前缀补全；京（jing）是前后鼻音模糊候选，
        // 放行但降序排在精确金之后（原序在前也不例外）
        assertEquals(
            listOf("金", "京"),
            jin.matchCandidates(
                listOf(
                    Candidate(text = "京", code = "jing"),
                    Candidate(text = "金", code = "jin"),
                ),
            ).map { it.first.text },
        )
    }
}
