package com.board.ime.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 词库同步合并：墓碑按时间判定（含学习词衰减防复活）、
 * 同词多编码不吞、自定义词开关独立、编码归一化。
 */
class SyncWordRecordsTest {

    private fun learned(
        word: String,
        code: String?,
        frequency: Int = 5,
        deleted: Boolean = false,
        updatedAt: Long = 0L,
    ) = SyncWordRecord(
        word = word,
        code = code,
        frequency = frequency,
        type = "LEARNED",
        deleted = deleted,
        updatedAt = updatedAt,
    )

    @Test
    fun `decayed learned word is not resurrected by older alive record`() {
        val local = listOf(learned("衰减词", null, deleted = true, updatedAt = 1_000L))
        val remote = listOf(learned("衰减词", "shuai jian ci", updatedAt = 100L))
        val merged = SyncWordMerge.merge(local, remote)
        assertEquals(1, merged.size)
        assertTrue("衰减墓碑应胜出", merged.single().deleted)
        assertEquals("shuai jian ci", merged.single().code)
    }

    @Test
    fun `learned word used after decay wins over tombstone`() {
        val local = listOf(learned("衰减词", null, deleted = true, updatedAt = 1_000L))
        val remote = listOf(learned("衰减词", "shuai jian ci", updatedAt = 2_000L))
        val merged = SyncWordMerge.merge(local, remote)
        assertFalse(merged.single().deleted)
    }

    @Test
    fun `word level tombstone expands to all codes`() {
        val local = listOf(learned("行", null, deleted = true, updatedAt = 1_000L))
        val remote = listOf(
            learned("行", "xing", updatedAt = 100L),
            learned("行", "hang", updatedAt = 100L),
        )
        val merged = SyncWordMerge.merge(local, remote)
        assertEquals(2, merged.size)
        assertTrue(merged.all { it.deleted })
    }

    @Test
    fun `same word different codes are both kept`() {
        val local = listOf(SyncWordRecord("行", "xing", type = "CUSTOM", updatedAt = 1L))
        val remote = listOf(SyncWordRecord("行", "hang", type = "CUSTOM", updatedAt = 1L))
        val merged = SyncWordMerge.merge(local, remote)
        assertEquals(setOf("xing", "hang"), merged.map { it.code }.toSet())
    }

    @Test
    fun `umlaut and v codes merge as one record`() {
        val local = listOf(SyncWordRecord("吕", "lü", type = "CUSTOM", updatedAt = 1L))
        val remote = listOf(SyncWordRecord("吕", "lv", type = "CUSTOM", updatedAt = 2L))
        val merged = SyncWordMerge.merge(local, remote)
        assertEquals(1, merged.size)
        assertEquals("lv", merged.single().code)
    }

    @Test
    fun `custom word frequency and enabled follow newer record`() {
        val local = listOf(
            SyncWordRecord(
                "词", "ci", frequency = 100, type = "CUSTOM",
                enabled = true, updatedAt = 100L,
            ),
        )
        val remote = listOf(
            SyncWordRecord(
                "词", "ci", frequency = 1, type = "CUSTOM",
                enabled = false, updatedAt = 200L,
            ),
        )
        val merged = SyncWordMerge.merge(local, remote).single()
        assertEquals("手动调小的词频不能被旧值顶回去", 1, merged.frequency)
        assertFalse("停用状态应生效", merged.enabled)
    }

    @Test
    fun `learned frequency merges by max`() {
        val merged = SyncWordMerge.merge(
            listOf(learned("你好", "ni hao", frequency = 10, updatedAt = 1L)),
            listOf(learned("你好", "ni hao", frequency = 6, updatedAt = 2L)),
        ).single()
        assertEquals(10, merged.frequency)
    }

    @Test
    fun `dictionary sync switches are independent`() {
        assertEquals(
            listOf("CUSTOM"),
            dictionarySyncTypes(userDictionary = false, customWord = true).map { it.name },
        )
        assertEquals(
            listOf("PINNED", "BLOCKED"),
            dictionarySyncTypes(userDictionary = true, customWord = false).map { it.name },
        )
        assertTrue(dictionarySyncTypes(userDictionary = false, customWord = false).isEmpty())
        assertEquals(
            setOf("CUSTOM", "PINNED", "BLOCKED"),
            dictionarySyncTypes(userDictionary = true, customWord = true)
                .map { it.name }.toSet(),
        )
    }

    @Test
    fun `sync codec round trip keeps enabled and deleted`() {
        val file = SyncWordFile(
            device = "test",
            exportedAt = 42L,
            words = listOf(
                SyncWordRecord("停用", "ting yong", type = "CUSTOM", enabled = false),
                SyncWordRecord("已删", "yi shan", type = "CUSTOM", deleted = true),
            ),
        )
        val parsed = SyncWordCodec.fromJson(SyncWordCodec.toJson(file))!!
        val byWord = parsed.words.associateBy { it.word }
        assertFalse(byWord["停用"]!!.enabled)
        assertTrue(byWord["已删"]!!.deleted)
    }
}
