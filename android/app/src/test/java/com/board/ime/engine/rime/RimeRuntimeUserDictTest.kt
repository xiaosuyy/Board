package com.board.ime.engine.rime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 全部 userdb 覆盖：导出合并（luna/common/modern/ext/t9/jp）、
 * 导入按编码形态分发（数字编码只进九键库）。
 */
class RimeRuntimeUserDictTest {

    @Test
    fun `all learning user dicts are covered`() {
        assertEquals(
            listOf(
                "luna_pinyin",
                "board_common",
                "board_modern",
                "board_ext",
                "board_t9",
                "board_jp",
            ),
            RimeRuntime.USER_DICT_NAMES,
        )
    }

    @Test
    fun `export merge takes max count and keeps tombstone only when all deleted`() {
        val merged = RimeRuntime.mergeUserDictTexts(
            listOf(
                "你好\tni hao\t10\n衰减词\tshuai jian ci\t-1\n",
                "你好\tni hao\t6\n活词\thuo ci\t3\n",
                "衰减词\tshuai jian ci\t-1\n",
            ),
        )
        val byWord = merged.lineSequence()
            .filter { it.isNotBlank() }
            .associate { line ->
                val columns = line.split('\t')
                columns[0] to columns[2].toInt()
            }
        assertEquals(10, byWord["你好"])
        assertEquals(-1, byWord["衰减词"])
        assertEquals(3, byWord["活词"])
    }

    @Test
    fun `alive record in one dict beats tombstone in another`() {
        val merged = RimeRuntime.mergeUserDictTexts(
            listOf(
                "词\tci\t-1\n",
                "词\tci\t4\n",
            ),
        )
        assertTrue(merged.contains("词\tci\t4"))
    }

    @Test
    fun `import split sends digit codes only to t9 dict`() {
        val byDict = RimeRuntime.splitImportByDict(
            "你好\tni hao\t10\n号码\t6446\t3\n衰减词\tshuai jian ci\t-1\n",
        )
        assertEquals(
            setOf("luna_pinyin", "board_common", "board_modern", "board_ext", "board_jp"),
            byDict.keys - "board_t9",
        )
        assertTrue(byDict["board_t9"]!!.contains("号码"))
        assertTrue("数字编码不能进拼音 userdb", byDict["luna_pinyin"]!!.contains("号码").not())
        assertTrue("墓碑要写进全部拼音 userdb", byDict["board_ext"]!!.contains("-1"))
        assertTrue(byDict["board_jp"]!!.contains("你好"))
    }
}
