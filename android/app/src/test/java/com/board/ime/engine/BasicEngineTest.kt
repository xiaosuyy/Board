package com.board.ime.engine

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 候选上屏的尾随空格规则：
 * 英文选词补空格（Gboard 习惯），数字 / 纯符号不补。
 */
class BasicEngineTest {

    @Before
    fun setUp() {
        EnglishLexicon.resetPersonalForTest()
        EnglishLexicon.installUnchecked(listOf("help", "hello", "held", "done", "don", "dont"))
    }

    @After
    fun tearDown() {
        EnglishLexicon.resetPersonalForTest()
        EnglishLexicon.installUnchecked(EnglishLexicon.fallbackWords)
    }

    private fun engineTyping(text: String): BasicEngine {
        val engine = BasicEngine(InputMode.ENGLISH)
        text.forEach { ch ->
            if (ch == '\'') {
                engine.handleKey(EngineKey.Punctuation("'"))
            } else {
                engine.handleKey(EngineKey.Letter(ch))
            }
        }
        return engine
    }

    private fun candidateTexts(engine: BasicEngine): List<String> =
        engine.candidates().map { it.text }

    @Test
    fun `number candidate commits without trailing space`() {
        val engine = BasicEngine(InputMode.NUMBER)
        "123".forEach { engine.handleKey(EngineKey.Letter(it)) }
        val result = engine.pickCandidate(0) as EngineResult.Commit
        assertEquals("123", result.text)
    }

    @Test
    fun `english candidate keeps trailing space`() {
        val engine = BasicEngine(InputMode.ENGLISH)
        "hel".forEach { engine.handleKey(EngineKey.Letter(it)) }
        val result = engine.pickCandidate(0) as EngineResult.Commit
        assertEquals("hel ", result.text)
    }

    @Test
    fun `all caps input gives all caps candidates`() {
        val texts = candidateTexts(engineTyping("HEL"))
        assertTrue("HELLO" in texts)
        assertFalse("Hello" in texts)
        assertFalse("hello" in texts)
    }

    @Test
    fun `capitalized and lowercase input keep their case`() {
        assertTrue("Hello" in candidateTexts(engineTyping("Hel")))
        assertTrue("hello" in candidateTexts(engineTyping("hel")))
        assertTrue("H" == candidateTexts(engineTyping("H")).first())
    }

    @Test
    fun `apostrophe contractions are suggested`() {
        assertTrue("don't" in candidateTexts(engineTyping("don")))
        assertEquals("don't", candidateTexts(engineTyping("dont"))[1])
        assertEquals("don't", candidateTexts(engineTyping("don'"))[1])
        assertTrue("DON'T" in candidateTexts(engineTyping("DON")))
    }

    @Test
    fun `trailing space is not duplicated in mid text editing`() {
        val beforeSpace = engineTyping("hel").apply { nextCharProvider = { ' ' } }
        assertEquals("hel", (beforeSpace.pickCandidate(0) as EngineResult.Commit).text)

        val beforePeriod = engineTyping("hel").apply { nextCharProvider = { '.' } }
        assertEquals("hel", (beforePeriod.pickCandidate(0) as EngineResult.Commit).text)

        val beforeWord = engineTyping("hel").apply { nextCharProvider = { 'w' } }
        assertEquals("hel ", (beforeWord.pickCandidate(0) as EngineResult.Commit).text)

        val atEnd = engineTyping("hel").apply { nextCharProvider = { null } }
        assertEquals("hel ", (atEnd.pickCandidate(0) as EngineResult.Commit).text)
    }

    @Test
    fun `picking a candidate learns it and boosts it later`() {
        repeat(2) {
            val engine = engineTyping("hel")
            val index = candidateTexts(engine).indexOf("hello")
            assertTrue(index > 0)
            engine.pickCandidate(index)
        }
        assertEquals(2, EnglishLexicon.personalUseCount("hello"))
        // 原样输入仍第一，hello 成为第一个补全
        assertEquals(listOf("hel", "hello"), candidateTexts(engineTyping("hel")).take(2))
    }

    @Test
    fun `no learning when suggestions are disabled`() {
        val engine = BasicEngine(InputMode.ENGLISH)
        engine.suggestionsEnabled = false
        "hello".forEach { engine.handleKey(EngineKey.Letter(it)) }
        engine.handleKey(EngineKey.Space)
        assertEquals(0, EnglishLexicon.personalUseCount("hello"))
    }

    @Test
    fun `only the raw input candidate is marked isRawInput`() {
        val candidates = engineTyping("hel").candidates()
        assertEquals("hel", candidates.first().text)
        assertTrue(candidates.first().isRawInput)
        assertTrue(candidates.drop(1).none { it.isRawInput })
        assertTrue(candidates.drop(1).isNotEmpty())
    }

    @Test
    fun `space commits raw input not the correction`() {
        // 悬浮皮肤藏原样后不高亮纠错的依据：空格语义是原样上屏
        val engine = engineTyping("hel")
        assertTrue(candidateTexts(engine).contains("hello"))
        val result = engine.handleKey(EngineKey.Space) as EngineResult.Commit
        assertEquals("hel ", result.text)
    }

    @Test
    fun `unknown word yields only the marked raw candidate`() {
        val candidates = engineTyping("zxq").candidates()
        assertEquals(listOf("zxq"), candidates.map { it.text })
        assertTrue(candidates.single().isRawInput)
    }

    @Test
    fun `password editor gate blocks candidates and learning`() {
        val engine = BasicEngine(InputMode.ENGLISH)
        engine.passwordEditor = true
        "hello".forEach { engine.handleKey(EngineKey.Letter(it)) }
        assertTrue(engine.candidates().isEmpty())
        engine.handleKey(EngineKey.Space)
        assertEquals(0, EnglishLexicon.personalUseCount("hello"))
    }
}
