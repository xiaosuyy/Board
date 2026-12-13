package com.board.ime.dictionary

import com.board.ime.database.entity.DictionaryEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 词库文件编解码：导出 → 导入闭环（type / enabled / 多编码）、
 * 权重浮点与百分比、编码归一化、屏蔽词不进 Rime 词典。
 */
class DictionaryCodecTest {

    private fun entry(
        word: String,
        code: String?,
        type: WordType = WordType.CUSTOM,
        enabled: Boolean = true,
        frequency: Int = 0,
    ) = DictionaryEntry(
        word = word,
        code = code,
        type = type,
        enabled = enabled,
        frequency = frequency,
    )

    @Test
    fun `json round trip keeps type and enabled`() {
        val entries = listOf(
            entry("你好", "ni hao", WordType.CUSTOM, enabled = true, frequency = 7),
            entry("坏词", "huai ci", WordType.BLOCKED, enabled = false),
            entry("固定", "gu ding", WordType.PINNED, enabled = false, frequency = 3),
        )
        val parsed = DictionaryCodec.parse(
            DictionaryCodec.serialize(entries, DictionaryFormat.JSON),
            DictionaryFormat.JSON,
        )
        assertEquals(0, parsed.failed)
        assertEquals(3, parsed.entries.size)
        val byWord = parsed.entries.associateBy { it.word }
        assertEquals(WordType.CUSTOM, byWord["你好"]?.type)
        assertEquals(true, byWord["你好"]?.enabled)
        assertEquals(7, byWord["你好"]?.frequency)
        assertEquals(WordType.BLOCKED, byWord["坏词"]?.type)
        assertEquals(false, byWord["坏词"]?.enabled)
        assertEquals(WordType.PINNED, byWord["固定"]?.type)
        assertEquals(false, byWord["固定"]?.enabled)
    }

    @Test
    fun `csv and txt round trip keep type and enabled`() {
        val entries = listOf(
            entry("屏蔽我", "ping bi wo", WordType.BLOCKED, enabled = true),
            entry("停用词", "ting yong ci", WordType.CUSTOM, enabled = false),
        )
        for (format in listOf(DictionaryFormat.CSV, DictionaryFormat.TXT)) {
            val parsed = DictionaryCodec.parse(
                DictionaryCodec.serialize(entries, format),
                format,
            )
            val byWord = parsed.entries.associateBy { it.word }
            assertEquals("$format 屏蔽词类型丢失", WordType.BLOCKED, byWord["屏蔽我"]?.type)
            assertEquals("$format 停用状态丢失", false, byWord["停用词"]?.enabled)
        }
    }

    @Test
    fun `rime dict export never contains blocked disabled or codeless words`() {
        val entries = listOf(
            entry("正常词", "zheng chang ci"),
            entry("屏蔽词", "ping bi ci", WordType.BLOCKED),
            entry("停用词", "ting yong ci", enabled = false),
            entry("无编码", null),
        )
        val text = DictionaryCodec.serialize(entries, DictionaryFormat.RIME_DICT)
        assertTrue(text.contains("正常词"))
        assertFalse("屏蔽词进了 Rime 词典会变候选", text.contains("屏蔽词"))
        assertFalse(text.contains("停用词"))
        assertFalse(text.contains("无编码"))
        assertEquals(1, DictionaryCodec.serializedRowCount(entries, DictionaryFormat.RIME_DICT))
        // TXT 导出则保留屏蔽词（闭环），但无编码死词不导出
        assertEquals(3, DictionaryCodec.serializedRowCount(entries, DictionaryFormat.TXT))
    }

    @Test
    fun `multi code word expands to one row per code`() {
        val entries = listOf(entry("行", "xing | hang"))
        val parsed = DictionaryCodec.parse(
            DictionaryCodec.serialize(entries, DictionaryFormat.TXT),
            DictionaryFormat.TXT,
        )
        assertEquals(listOf("xing", "hang"), parsed.entries.map { it.code })
    }

    @Test
    fun `float and percent weights are preserved`() {
        val parsed = DictionaryCodec.parse(
            "甲\tjia\t12.6\n乙\tyi\t0.85%\n丙\tbing\tc=42\n",
            DictionaryFormat.TXT,
        )
        val byWord = parsed.entries.associateBy { it.word }
        assertEquals(12.6, byWord["甲"]!!.weight, 0.0)
        assertEquals(13, byWord["甲"]!!.frequency)
        assertEquals(0.85, byWord["乙"]!!.weight, 0.0)
        assertEquals(42.0, byWord["丙"]!!.weight, 0.0)
        assertEquals("12.5", DictionaryCodec.formatWeight(12.5))
        assertEquals("100", DictionaryCodec.formatWeight(100.0))
    }

    @Test
    fun `code normalization handles umlaut apostrophe and pollution`() {
        val parsed = DictionaryCodec.parse(
            "吕\tLü\t1\n西安\txi'an\t1\n虐\tnu:e\t1\n",
            DictionaryFormat.TXT,
        )
        val byWord = parsed.entries.associateBy { it.word }
        assertEquals("lv", byWord["吕"]?.code)
        assertEquals("xi an", byWord["西安"]?.code)
        assertEquals("nve", byWord["虐"]?.code)

        val json = DictionaryCodec.parse(
            """[{"word":"污染\t词","code":"ni\thao\n","type":"CUSTOM","enabled":false}]""",
            DictionaryFormat.JSON,
        )
        assertEquals("污染 词", json.entries.single().word)
        assertEquals("ni hao", json.entries.single().code)
        assertFalse(json.entries.single().enabled)
    }

    @Test
    fun `unknown type is not guessed as custom`() {
        val parsed = DictionaryCodec.parse(
            "某词\tmou ci\t1\t不存在的类型\t1\n",
            DictionaryFormat.TXT,
        )
        assertNull(parsed.entries.single().type)
    }

    @Test
    fun `csv quoted word with comma and quote round trips`() {
        val entries = listOf(entry("你好,\"世界\"", "ni hao"))
        val parsed = DictionaryCodec.parse(
            DictionaryCodec.serialize(entries, DictionaryFormat.CSV),
            DictionaryFormat.CSV,
        )
        assertEquals("你好,\"世界\"", parsed.entries.single().word)
    }

    @Test
    fun `long phrase over 64 chars round trips but over 512 is rejected`() {
        val longWord = "长".repeat(100)
        val entries = listOf(entry(longWord, "chang ci", WordType.PHRASE))
        for (format in listOf(
            DictionaryFormat.TXT, DictionaryFormat.CSV, DictionaryFormat.JSON,
        )) {
            val parsed = DictionaryCodec.parse(
                DictionaryCodec.serialize(entries, format), format,
            )
            assertEquals("$format 长词丢失", listOf(longWord), parsed.entries.map { it.word })
            assertEquals(WordType.PHRASE, parsed.entries.single().type)
        }
        val tooLong = "长".repeat(DictionaryCodec.MAX_PHRASE_LENGTH + 1)
        val rejected = DictionaryCodec.parse(
            "$tooLong\tchang\t0\tCUSTOM\t1\n", DictionaryFormat.TXT,
        )
        assertEquals(0, rejected.entries.size)
        assertEquals(1, rejected.failed)
        // Rime 候选词典仍是 64 上限：长词不进候选词库
        val rime = DictionaryCodec.parse(
            "---\n...\n$longWord\tchang ci\t1\n", DictionaryFormat.RIME_DICT,
        )
        assertEquals(0, rime.entries.size)
        assertEquals(1, rime.failed)
    }

    @Test
    fun `multiline word round trips in json and csv`() {
        val multiline = "第一行地址\n第二行电话"
        val entries = listOf(entry(multiline, "di zhi", WordType.CUSTOM))
        for (format in listOf(DictionaryFormat.JSON, DictionaryFormat.CSV)) {
            val parsed = DictionaryCodec.parse(
                DictionaryCodec.serialize(entries, format), format,
            )
            assertEquals("$format 多行词被拆/被合并", multiline, parsed.entries.single().word)
            assertEquals("di zhi", parsed.entries.single().code)
        }
        // 外部 CSV 的引号多行字段同样不能按物理行拆开
        val external = DictionaryCodec.parse(
            "word,code,frequency,type,enabled\n\"甲\n乙\",jia yi,0,CUSTOM,1\n丙,bing,0,CUSTOM,0\n",
            DictionaryFormat.CSV,
        )
        assertEquals(listOf("甲\n乙", "丙"), external.entries.map { it.word })
        assertFalse(external.entries[1].enabled)
    }

    @Test
    fun `rime user dict caps absurd word length`() {
        val ok = "学".repeat(100)
        val tooLong = "学".repeat(DictionaryCodec.MAX_PHRASE_LENGTH + 1)
        val parsed = DictionaryCodec.parseRimeUserDict(
            "$ok\txue\t5\n$tooLong\txue\t5\n",
        )
        assertEquals(listOf(ok), parsed.entries.map { it.word })
        assertEquals(1, parsed.failed)
    }

    @Test
    fun `rime user dict keeps tombstone negative count`() {
        val parsed = DictionaryCodec.parseRimeUserDict("衰减词\tshuai jian ci\t-1\n活词\thuo ci\t5\n")
        val byWord = parsed.entries.associateBy { it.word }
        assertEquals(-1, byWord["衰减词"]?.frequency)
        assertEquals(5, byWord["活词"]?.frequency)
    }
}
