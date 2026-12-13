package com.board.ime.commit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 直连 commitText 分块：不拆代理对，失败保留未上屏后缀。 */
class ChunkedCommitTest {

    @Test
    fun chunksRespectLimitAndReassemble() {
        val text = "a".repeat(100)
        val chunks = chunkCommitText(text, chunkChars = 16)
        assertTrue(chunks.all { it.length <= 16 })
        assertEquals(text, chunks.joinToString(""))
    }

    @Test
    fun surrogatePairIsNotSplit() {
        // 😀 是代理对，恰好跨在块边界上时整对挪到下一块
        val text = "abc😀def"
        val chunks = chunkCommitText(text, chunkChars = 4)
        assertEquals(text, chunks.joinToString(""))
        assertTrue(chunks.none { it.last().isHighSurrogate() })
        assertTrue(chunks.none { it.first().isLowSurrogate() })
    }

    @Test
    fun crlfIsNotSplit() {
        val chunks = chunkCommitText("abc\r\ndef", chunkChars = 4)
        assertEquals("abc\r\ndef", chunks.joinToString(""))
        assertTrue(chunks.none { it.endsWith("\r") })
    }

    @Test
    fun failureKeepsRemainingSuffix() {
        val text = "0123456789"
        var calls = 0
        val result = commitInChunks(text, chunkChars = 4) {
            calls++
            calls < 2 // 第二块失败
        }
        assertFalse(result.success)
        assertEquals(4, result.committedChars)
        assertEquals("456789", result.remainingOf(text))
    }

    @Test
    fun exceptionCountsAsFailure() {
        val result = commitInChunks("hello world", chunkChars = 4) {
            throw RuntimeException("binder died")
        }
        assertFalse(result.success)
        assertEquals(0, result.committedChars)
        assertEquals("hello world", result.remainingOf("hello world"))
    }

    @Test
    fun emptyAndShortText() {
        assertEquals(ChunkedCommitResult(0, 0), commitInChunks("") { true })
        val result = commitInChunks("你好") { true }
        assertTrue(result.success)
        assertEquals("", result.remainingOf("你好"))
    }
}
