package com.board.ime.engine

import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 英文候选排序（对齐微信英文：常用词优先）回归测试。
 */
class EnglishLexiconTest {

    @Before
    fun clearPersonal() = EnglishLexicon.resetPersonalForTest()

    @After
    fun clearPersonalAfter() {
        EnglishLexicon.resetPersonalForTest()
        EnglishLexicon.installUnchecked(EnglishLexicon.fallbackWords)
    }

    @Test
    fun `suggest orders by frequency rank not length`() {
        // 传入顺序 = 词频名次：help 最常用，其次 hello，再次 held
        EnglishLexicon.installUnchecked(listOf("help", "hello", "held", "helper", "her"))
        val got = EnglishLexicon.suggest("hel", limit = 10)
        assertEquals(listOf("help", "hello", "held", "helper"), got)
    }

    @Test
    fun `suggest excludes the exact prefix and returns empty for unknown`() {
        EnglishLexicon.installUnchecked(listOf("help", "hello", "held"))
        assertTrue(EnglishLexicon.suggest("he", 10).isNotEmpty())
        assertTrue(EnglishLexicon.suggest("zzz", 10).isEmpty())
        // 精确等于前缀的词不再作为补全返回（由 BasicEngine 的原样输入项负责）
        assertTrue(EnglishLexicon.suggest("help", 10).none { it == "help" })
    }

    @Test
    fun `install ignores tiny lists and keeps fallback`() {
        val before = EnglishLexicon.size
        EnglishLexicon.install(listOf("only", "three"))
        assertEquals(before, EnglishLexicon.size)
    }

    @Test
    fun `correct finds edit distance one words by frequency`() {
        EnglishLexicon.installUnchecked(listOf("the", "they", "then", "hello", "help"))
        // 相邻换位 teh→the；they/then 与 teh 距离为 2，不应出现
        assertEquals(listOf("the"), EnglishLexicon.correct("teh", 5))
        // 插入/替换：helo→hello（插入 l）、helo→help（o→p），按词频序
        assertEquals(listOf("hello", "help"), EnglishLexicon.correct("helo", 5))
    }

    @Test
    fun `correct stays silent for known words and short input`() {
        EnglishLexicon.installUnchecked(listOf("the", "they", "then"))
        assertTrue(EnglishLexicon.correct("the", 5).isEmpty())
        assertTrue(EnglishLexicon.correct("te", 5).isEmpty())
    }

    @Test
    fun `fallback words are ordered by frequency not alphabet`() {
        assertEquals(listOf("the", "of", "and", "to", "a"), EnglishLexicon.fallbackWords.take(5))
        assertTrue(
            EnglishLexicon.fallbackWords.indexOf("the") <
                EnglishLexicon.fallbackWords.indexOf("hello"),
        )
        EnglishLexicon.installUnchecked(EnglishLexicon.fallbackWords)
        assertEquals("the", EnglishLexicon.suggest("th", 10).first())
        assertEquals("the", EnglishLexicon.suggest("t", 10).first())
    }

    @Test
    fun `contractions complete and correct with apostrophe`() {
        EnglishLexicon.installUnchecked(listOf("done", "don", "dont", "can", "cant"))
        assertTrue("don 应补出 don't", "don't" in EnglishLexicon.suggest("don", 10))
        assertTrue("don' 应补出 don't", "don't" in EnglishLexicon.suggest("don'", 10))
        assertEquals("don't", EnglishLexicon.suggest("dont", 10).first())
        assertEquals("don't", EnglishLexicon.correct("dont", 5).first())
        assertEquals("can't", EnglishLexicon.correct("cant", 5).first())
        assertTrue(EnglishLexicon.contains("don't"))
        assertTrue(EnglishLexicon.contains("DON'T"))
    }

    @Test
    fun `suggest and correct are case insensitive`() {
        EnglishLexicon.installUnchecked(listOf("help", "hello", "held"))
        assertEquals(listOf("help", "hello", "held"), EnglishLexicon.suggest("HEL", 10))
        assertEquals(listOf("the"), run {
            EnglishLexicon.installUnchecked(listOf("the", "they"))
            EnglishLexicon.correct("TEH", 5)
        })
    }

    @Test
    fun `personal learning boosts after two uses but not after one`() {
        EnglishLexicon.installUnchecked(listOf("help", "hello", "held"))
        EnglishLexicon.learn("hello")
        assertEquals(listOf("help", "hello", "held"), EnglishLexicon.suggest("hel", 10))
        EnglishLexicon.learn("HELLO")
        assertEquals(listOf("hello", "help", "held"), EnglishLexicon.suggest("hel", 10))
        // 词表外个人新词：学一次只补位，学两次置顶
        EnglishLexicon.learn("helloo")
        assertEquals("helloo", EnglishLexicon.suggest("hel", 10).last())
        EnglishLexicon.learn("helloo")
        assertEquals(
            listOf("hello", "helloo", "help", "held"),
            EnglishLexicon.suggest("hel", 10),
        )
    }

    @Test
    fun `personal learning persists to file and reloads`() {
        val file = File.createTempFile("english-personal", ".tsv")
        try {
            EnglishLexicon.installUnchecked(listOf("help", "hello", "held"))
            EnglishLexicon.configurePersonalFile(file)
            EnglishLexicon.learn("hello")
            EnglishLexicon.learn("hello")
            assertTrue(EnglishLexicon.flushPersonal())
            EnglishLexicon.resetPersonalForTest()
            assertEquals(0, EnglishLexicon.personalUseCount("hello"))
            EnglishLexicon.configurePersonalFile(file)
            assertEquals(2, EnglishLexicon.personalUseCount("hello"))
            assertEquals("hello", EnglishLexicon.suggest("hel", 10).first())
        } finally {
            EnglishLexicon.resetPersonalForTest()
            file.delete()
        }
    }
}
