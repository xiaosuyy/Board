package com.board.ime.dictionary

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 隐私门（邮箱 / 网址 / NO_SUGGESTIONS / 禁止个性化学习）内
 * `custom_phrase` 自定义词识别与降序：
 * - 打自定义编码时自定义词不占首位、不抢空格 / 回车（降到普通候选之后）
 * - 只剩自定义词时全部过滤（否则仍是首位）
 * - 普通词库候选（含整词补全）不误伤
 */
class CustomPhraseMatcherTest {

    private val matcher = CustomPhraseMatcher(
        listOf(
            CustomWord("我的邮箱", "mail"),
            CustomWord("北京大学", "beijingdaxue"),
            CustomWord("北京大学", "bjdx"), // 简拼别名行
            CustomWord("@qq.com", "@"),
            CustomWord("北京", "beijing"),
        ),
    )

    @Test
    fun `custom word demoted behind normal candidates`() {
        // mail：自定义词原本靠 initial_quality 排首位，门内降到最后
        val order = matcher.gatedOrder(
            texts = listOf("我的邮箱", "买", "卖"),
            candidateCodes = listOf("", "mai", "mai"),
            inputs = listOf("mail", "mail"),
        )
        assertEquals(listOf(1, 2, 0), order)
    }

    @Test
    fun `only custom candidates are filtered out`() {
        val order = matcher.gatedOrder(
            texts = listOf("@qq.com", "@gmail.com"),
            candidateCodes = listOf("", ""),
            inputs = listOf("@", "@"),
        )
        // @gmail.com 不在表中是普通候选时保留；这里两条都命中 @ 前缀规则中
        // 只有 @qq.com 在表内，@gmail.com 不在表内应保留并占首位
        assertEquals(listOf(1, 0), order)

        val onlyCustom = matcher.gatedOrder(
            texts = listOf("@qq.com"),
            candidateCodes = listOf(""),
            inputs = listOf("@", "@"),
        )
        assertEquals(emptyList<Int>(), onlyCustom)
    }

    @Test
    fun `abbreviation and prefix coverage match`() {
        // 简拼别名 bjdx 精确命中
        assertTrue(
            matcher.isCustomCandidate("北京大学", "", listOf("bjdx")),
        )
        // 自定义词只覆盖输入前段：beijingdaxue 里的北京
        assertTrue(
            matcher.isCustomCandidate("北京", "", listOf("beijingdaxue", "bei jing da xue")),
        )
        // 双拼：原始按键是键位编码，preedit 全拼命中
        assertTrue(
            matcher.isCustomCandidate("北京", "", listOf("bwjy", "bei jing")),
        )
    }

    @Test
    fun `completion of longer custom code is not demoted`() {
        // 只打了 beijing：北京大学是词库整词补全（custom_phrase 不补全），
        // 不能因编码以输入为前缀就降序；北京本身编码精确命中则降序
        assertFalse(
            matcher.isCustomCandidate("北京大学", "bei jing da xue", listOf("beijing")),
        )
        assertTrue(
            matcher.isCustomCandidate("北京", "bei jing", listOf("beijing")),
        )
    }

    @Test
    fun `unrelated code does not demote same text`() {
        // 同名普通候选、输入与自定义编码无关：不降序
        assertFalse(
            matcher.isCustomCandidate("北京", "bei jing", listOf("shoudu")),
        )
        // 不在表中的词永不命中
        assertFalse(
            matcher.isCustomCandidate("南京", "nan jing", listOf("nanjing")),
        )
    }

    @Test
    fun `empty matcher keeps original order`() {
        val empty = CustomPhraseMatcher(emptyList())
        assertEquals(
            listOf(0, 1),
            empty.gatedOrder(listOf("我的邮箱", "买"), listOf("", "mai"), listOf("mail")),
        )
    }

    @Test
    fun `parse custom phrase lines round trips built lines`() {
        val entries = listOf(
            com.board.ime.database.entity.DictionaryEntry(word = "北京大学", code = "bei jing da xue"),
            com.board.ime.database.entity.DictionaryEntry(word = "停用", code = "ting yong", enabled = false),
            com.board.ime.database.entity.DictionaryEntry(
                word = "第一行\n第二行",
                code = "di zhi",
                type = WordType.PHRASE,
            ),
        )
        val words = DictionaryRepository.parseCustomPhraseLines(
            DictionaryRepository.buildCustomPhraseLines(entries).lines,
        )
        // 主编码 + 简拼别名都在；停用 / 换行词不在（与写入文件一致）
        assertEquals(
            setOf("beijingdaxue", "bjdx"),
            words.filter { it.word == "北京大学" }.map { it.code }.toSet(),
        )
        assertTrue(words.none { it.word == "停用" })
        assertTrue(words.none { it.word.contains("第一行") })
    }
}
