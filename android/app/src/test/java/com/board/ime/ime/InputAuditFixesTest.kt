package com.board.ime.ime

import com.board.ime.engine.Candidate
import com.board.ime.engine.CandidateRanking
import com.board.ime.engine.EnglishLexicon
import com.board.ime.engine.JapaneseRomanizer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** 输入 / 候选 / 拆解 / 九键 / 日语 / 英文审计修复回归。 */
class InputAuditFixesTest {

    @Before
    fun clearPersonal() = EnglishLexicon.resetPersonalForTest()

    @After
    fun clearPersonalAfter() {
        EnglishLexicon.resetPersonalForTest()
        EnglishLexicon.installUnchecked(EnglishLexicon.fallbackWords)
    }

    @Test
    fun `japanese nya row and incomplete tail are preserved`() {
        assertEquals("にゅう", JapaneseRomanizer.toKana("nyuu"))
        assertEquals("にゃ", JapaneseRomanizer.toKana("nya"))
        assertEquals("きんようび", JapaneseRomanizer.toKana("kin'youbi"))
        // 未打完尾巴不能丢：composing 变空会让退格删正文
        assertEquals("k", JapaneseRomanizer.toKana("k"))
        assertEquals("ky", JapaneseRomanizer.toKana("ky"))
        assertEquals("さk", JapaneseRomanizer.toKana("sak"))
        assertEquals("まっちゃ", JapaneseRomanizer.toKana("matcha"))
        assertEquals("しんぶん", JapaneseRomanizer.toKana("shimbun"))
        assertEquals("しちつふじ", JapaneseRomanizer.toKana("sitituhuzi"))
    }

    @Test
    fun `merged segment matches single syllable and multi syllable words`() {
        val selection = SegmentSelection(listOf("xi", "an", "ren"), focus = 0)
        selection.toggleMerge(0)
        val matched = selection.matchCandidates(
            listOf(
                Candidate(text = "先", code = "xian"),
                Candidate(text = "西安", code = "xi an"),
                Candidate(text = "人", code = "ren"),
                Candidate.hint("提示"),
            ),
        )
        assertEquals(listOf("先", "西安"), matched.map { it.first.text })
    }

    @Test
    fun `digraph residual segment can merge with next residual`() {
        val selection = SegmentSelection(listOf("zh", "s"), focus = 0)
        selection.toggleMerge(0)
        assertEquals(listOf("zhs"), selection.segments.map { it.pinyin })
    }

    @Test
    fun `reopen empty consumed segment reopens the word owner`() {
        val selection = SegmentSelection(listOf("ni", "hao", "ma"), focus = 0)
        selection.applyChoice("你好", consume = 2)
        selection.reopenSegment(1)
        assertFalse(selection.segments[0].isChosen)
        assertFalse(selection.segments[1].isChosen)
        assertEquals(0, selection.focus)
    }

    @Test
    fun `apply choice consume is at least one`() {
        val selection = SegmentSelection(listOf("ni", "hao"), focus = 0)
        selection.applyChoice("你", consume = 0)
        assertEquals(1, selection.focus)
    }

    @Test
    fun `explicit separator input does not treat merged syllable as exact`() {
        // xi'an：西安精确，先（xian）不能靠字母串相等压过
        val order = CandidateRanking.exactFirstOrder(
            listOf("xian", "xi an"),
            "xi'an",
        )
        assertEquals(listOf(1, 0), order)
        // 连打 xiangqu 对 xiang qu 仍是精确
        val joined = CandidateRanking.exactFirstOrder(
            listOf("xiang qu", "xiang"),
            "xiangqu",
        )
        assertEquals(0, joined.first())
    }

    @Test
    fun `negative derived cap does not crash`() {
        val order = CandidateRanking.exactFirstOrder(
            listOf("tai shang", "yao shang"),
            "yao shang",
            maxDerived = -1,
        )
        assertEquals(listOf(1), order)
    }

    @Test
    fun `personal english word is not spell corrected and double apostrophe not learned`() {
        EnglishLexicon.installUnchecked(listOf("hello", "help", "held"))
        EnglishLexicon.learn("helo")
        assertTrue(EnglishLexicon.correct("helo", 5).isEmpty())
        EnglishLexicon.learn("don''t")
        assertEquals(0, EnglishLexicon.personalUseCount("don''t"))
    }

    @Test
    fun `schema gate queue repeat quota ignores normal entries`() {
        val queue = SchemaGateQueue(capacity = 10)
        repeat(5) {
            assertFalse(
                queue.offer(
                    SchemaGateQueue.Entry(
                        editorGeneration = 1,
                        priority = SchemaGateQueue.Priority.NORMAL,
                        mergeKey = null,
                    ) {},
                ),
            )
        }
        assertEquals(0, queue.totalRepeatCount())
    }
}
