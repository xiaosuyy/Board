package com.board.ime.keyboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * iOS 层骨架测试（v1.5.0）：
 * - 手动 123 = 横排数字层（中英两套标点行）
 * - 九宫格数字盘保留给数字 / 电话输入框
 * - 符号第二页 = iOS #+= 层，且全部 iOS 符号在各层中可达、无丢失
 */
class KeyboardLayoutIosLayersTest {

    private fun texts(layout: KeyboardLayout, row: Int): List<String> =
        layout.rows[row].keys.map { it.text.orEmpty() }

    @Test
    fun `manual 123 layer is the iOS horizontal number row`() {
        val en = KeyboardLayouts.numbersRow(chinese = false)
        assertEquals(listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0"), texts(en, 0))
        // + % 进英文 123 层（电话 / 百分比），被换下的 & " 在符号第三页
        assertEquals(listOf("-", "/", ":", ";", "(", ")", "$", "+", "@", "%"), texts(en, 1))
        // 行3 第一键是 #+=（去符号二页），行4 ← 回字母层、「符号」去符号一页，不重复
        assertEquals(KeyType.TO_MORE_SYMBOLS, en.rows[2].keys.first().type)
        assertEquals("#+=", en.rows[2].keys.first().label)
        assertEquals(KeyType.TO_LETTERS, en.rows[3].keys.first().type)
        assertEquals("←", en.rows[3].keys.first().label)
        assertEquals(KeyType.TO_SYMBOLS, en.rows[3].keys[1].type)
        assertEquals("符号", en.rows[3].keys[1].label)
    }

    @Test
    fun `manual 123 layer in chinese uses full width punctuation`() {
        val zh = KeyboardLayouts.numbersRow(chinese = true)
        assertEquals(listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0"), texts(zh, 0))
        assertEquals("、", texts(zh, 1).first())
        assertTrue(texts(zh, 1).contains("￥"))
        assertTrue(texts(zh, 2).contains("？"))
        // 数字语境半角直达：, 千分位 / : 时间，全角 ，： 不占 123 层
        assertTrue(texts(zh, 1).containsAll(listOf(",", ":")))
        assertTrue(texts(zh, 1).none { it == "，" || it == "：" })
        // A1：/ % _ 进中文 123（日期 / 百分比 / 账号），换下 ＂＇～
        assertTrue(texts(zh, 2).containsAll(listOf("/", "%", "_")))
        assertTrue(texts(zh, 2).none { it == "＂" || it == "＇" || it == "～" })
    }

    @Test
    fun `numeric pad is kept for number editors`() {
        val pad = KeyboardLayouts.numericPad
        assertTrue(texts(pad, 0).containsAll(listOf("1", "2", "3")))
        assertTrue(texts(pad, 2).containsAll(listOf("7", "8", "9")))
        assertEquals(KeyType.BACKSPACE, pad.rows[0].keys.last().type)
        // 底行补 :（时间），电话 * # + 与 . , 一个不丢
        val all = pad.rows.flatMap { it.keys }.mapNotNull { it.text }
        assertTrue(all.containsAll(listOf(":", "*", "#", "+", ".", ",", "-", "0")))
    }

    @Test
    fun `second symbol page is the iOS hash-plus layer`() {
        val layer = KeyboardLayouts.symbolsMore
        assertEquals(listOf("[", "]", "{", "}", "#", "%", "^", "*", "+", "="), texts(layer, 0))
        // A2：$ 与 € £ ¥ 同货币组（换下 •）
        assertEquals(listOf("_", "\\", "|", "~", "<", ">", "€", "£", "¥", "$"), texts(layer, 1))
        assertEquals(KeyType.TO_NUMBERS, layer.rows[2].keys.first().type)
    }

    @Test
    fun `every iOS symbol is reachable in some layer`() {
        val layouts = listOf(
            KeyboardLayouts.numbersRow(chinese = false),
            KeyboardLayouts.numbersRow(chinese = true),
            KeyboardLayouts.symbolsMainWithRecent(emptyList()),
            KeyboardLayouts.symbolsMore,
            KeyboardLayouts.symbolsExtra,
            KeyboardLayouts.numericPad,
            KeyboardLayouts.t9,
        )
        val all = layouts.flatMap { layout ->
            layout.rows.flatMap { row -> row.keys.mapNotNull { it.text } }
        }.toSet()
        val iosSymbols = listOf(
            // 123 层（英文）
            "-", "/", ":", ";", "(", ")", "$", "+", "@", "%", ".", ",", "?", "!", "'",
            // #+= 层
            "[", "]", "{", "}", "#", "%", "^", "*", "+", "=",
            "_", "\\", "|", "~", "<", ">", "€", "£", "¥", "$", ";", "(", ")",
            // 原有符号不得丢失（箭头 / 数学 / 生僻符号在更多符号页）
            "→", "←", "↑", "↓", "★", "☆", "✓", "℃", "§",
            "×", "÷", "＝", "≈", "≠", "≤", "≥", // ∞ 低频让位半角 ; ( )
            // 符号三页补的半角 : @ / 与英文 123 换下的 & "（牺牲 ¶ † ¿ ¡ ¢）
            ":", "@", "/", "&", "\"", "½", "`", "©", "®", "…", "—",
        )
        val missing = iosSymbols.filter { it !in all }
        assertTrue("缺失符号: $missing", missing.isEmpty())
    }

    @Test
    fun `letter rows carry swipe-up sublabels`() {
        val rows = KeyboardLayouts.letters.rows
        // 第一行 q→1 … p→0
        assertEquals(
            listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0"),
            rows[0].keys.map { it.subLabel },
        )
        // 第二行 a→， s→。 … l→）
        assertEquals(
            listOf("，", "。", "？", "！", "、", "；", "：", "（", "）"),
            rows[1].keys.map { it.subLabel },
        )
        // 英文半角映射与第二行一一对应
        val half = rows[1].keys.map {
            KeyboardLayouts.HALF_WIDTH_PUNCT.getValue(it.subLabel!!.single())
        }
        assertEquals(listOf(',', '.', '?', '!', '/', ';', ':', '(', ')'), half)
    }

    @Test
    fun `letter bottom row has no apostrophe key and space takes the width`() {
        val bottom = KeyboardLayouts.letters.rows[3].keys
        assertEquals(
            listOf(
                KeyType.TO_NUMBERS, KeyType.TO_SYMBOLS, KeyType.SPACE,
                KeyType.LANGUAGE, KeyType.ENTER,
            ),
            bottom.map { it.type },
        )
        assertTrue(bottom.none { it.text == "'" })
        // A14：回车统一 1.8，空格 4.25
        assertEquals(4.25f, bottom[2].units, 0.001f)
        assertEquals(1.8f, bottom[4].units, 0.001f)
        // 英文撇号仍有路径：123 层（英文）与符号第二页都有 '
        val enNumbers = KeyboardLayouts.numbersRow(chinese = false)
            .rows.flatMap { it.keys }.mapNotNull { it.text }
        val symbolsMore = KeyboardLayouts.symbolsMore
            .rows.flatMap { it.keys }.mapNotNull { it.text }
        assertTrue("'" in enNumbers)
        assertTrue("'" in symbolsMore)
    }

    @Test
    fun `every row of every layer is exactly ten units wide`() {
        val layouts = listOf(
            KeyboardLayouts.letters,
            KeyboardLayouts.numbersRow(chinese = false),
            KeyboardLayouts.numbersRow(chinese = true),
            KeyboardLayouts.numbersRow(chinese = false, japanese = true),
            KeyboardLayouts.numericPad,
            KeyboardLayouts.symbolsMore,
            KeyboardLayouts.symbolsExtra,
            KeyboardLayouts.t9,
        )
        layouts.forEach { layout ->
            layout.rows.forEach { row ->
                assertEquals(10f, row.totalUnits, 0.001f)
            }
        }
    }

    @Test
    fun `recent symbols never push out protected punctuation`() {
        val layer = KeyboardLayouts.symbolsMainWithRecent(
            listOf("→", "★", "✓", "℃", "§"),
        )
        val firstRow = texts(layer, 0)
        assertEquals(10, firstRow.size)
        // A6：最近上限 3，？！；：～ 受保护不被挤出第一行，
        // … — 固定第三行不被挤出第一页
        assertEquals(listOf("→", "★", "✓"), firstRow.take(3))
        assertTrue("，。？！；：～ 必须留在第一行: $firstRow",
            firstRow.containsAll(listOf("，", "。", "？", "！", "；", "：", "～")))
        assertTrue(texts(layer, 2).containsAll(listOf("…", "—")))
    }

    @Test
    fun `japanese numbers row carries brackets long vowel and middle dot`() {
        val ja = KeyboardLayouts.numbersRow(chinese = false, japanese = true)
        val all = ja.rows.flatMap { it.keys }.mapNotNull { it.text }
        assertTrue(all.containsAll(listOf("「", "」", "ー", "・", "、", "。")))
    }

    @Test
    fun `second row sublabel mapping matches commit per language`() {
        // A4：a 键副标签 ， 日语显示 / 上屏都是 、；g 键 、 都是 ・
        assertEquals('、', KeyboardLayouts.secondRowPunctFor('，', english = false, japanese = true))
        assertEquals('・', KeyboardLayouts.secondRowPunctFor('、', english = false, japanese = true))
        assertEquals(',', KeyboardLayouts.secondRowPunctFor('，', english = true, japanese = false))
        assertEquals('，', KeyboardLayouts.secondRowPunctFor('，', english = false, japanese = false))
    }

    @Test
    fun `enter width is unified across letter numbers and symbol layers`() {
        fun enterUnits(layout: KeyboardLayout): Float =
            layout.rows[3].keys.last { it.type == KeyType.ENTER }.units
        fun spaceUnits(layout: KeyboardLayout): Float =
            layout.rows[3].keys.first { it.type == KeyType.SPACE }.units
        for (layout in listOf(
            KeyboardLayouts.letters,
            KeyboardLayouts.numbersRow(chinese = true),
            KeyboardLayouts.numbersRow(chinese = false),
            KeyboardLayouts.symbolsMainWithRecent(emptyList()),
            KeyboardLayouts.symbolsMore,
            KeyboardLayouts.symbolsExtra,
        )) {
            assertEquals(1.8f, enterUnits(layout), 0.001f)
        }
        // 123 / 符号层回车收窄的宽度给空格
        assertEquals(5.4f, spaceUnits(KeyboardLayouts.numbersRow(chinese = true)), 0.001f)
        assertEquals(5.4f, spaceUnits(KeyboardLayouts.symbolsMore), 0.001f)
    }

    @Test
    fun `symbol pages bottom row returns to letters and row three to numbers`() {
        // 无论从数字盘还是字母层进：底行首键恒 ← 回字母，第三行 123 回数字层，
        // 不出现两个 123（控制器在数字编辑器下把 123 映射回九宫格数字盘）
        for (layer in listOf(
            KeyboardLayouts.symbolsMainWithRecent(emptyList(), fromNumericPad = true),
            KeyboardLayouts.symbolsMoreLayout(fromNumericPad = true),
            KeyboardLayouts.symbolsExtraLayout(fromNumericPad = true),
            KeyboardLayouts.symbolsMainWithRecent(emptyList()),
            KeyboardLayouts.symbolsMore,
            KeyboardLayouts.symbolsExtra,
        )) {
            assertEquals(KeyType.TO_LETTERS, layer.rows[3].keys.first().type)
            assertEquals("←", layer.rows[3].keys.first().label)
            assertEquals(KeyType.TO_NUMBERS, layer.rows[2].keys.first().type)
            assertEquals("123", layer.rows[2].keys.first().label)
            val numberKeys = layer.rows.flatMap { it.keys }
                .count { it.type == KeyType.TO_NUMBERS }
            assertEquals(1, numberKeys)
        }
    }

    @Test
    fun `symbol page toggle labels name the destination page`() {
        val page1 = KeyboardLayouts.symbolsMainWithRecent(emptyList()).rows[3].keys[1]
        assertEquals(KeyType.TO_MORE_SYMBOLS, page1.type)
        assertEquals("#+=", page1.label)
        val page2 = KeyboardLayouts.symbolsMore.rows[3].keys[1]
        assertEquals(KeyType.TO_EXTRA_SYMBOLS, page2.type)
        assertEquals("更多", page2.label)
        val page3 = KeyboardLayouts.symbolsExtra.rows[3].keys[1]
        assertEquals(KeyType.TO_MAIN_SYMBOLS, page3.type)
        assertEquals("符号", page3.label)
    }

    @Test
    fun `symbol pages together carry half width colon at and slash`() {
        val all = listOf(
            KeyboardLayouts.symbolsMainWithRecent(emptyList()),
            KeyboardLayouts.symbolsMore,
            KeyboardLayouts.symbolsExtra,
        ).flatMap { layout -> layout.rows.flatMap { it.keys }.mapNotNull { it.text } }
        assertTrue(all.containsAll(listOf(":", "@", "/")))
    }

    @Test
    fun `t9 bottom row order matches letter layer numbers then symbols`() {
        val bottom = KeyboardLayouts.t9.rows[3].keys
        assertEquals(
            listOf(
                KeyType.TO_NUMBERS, KeyType.TO_SYMBOLS, KeyType.SPACE,
                KeyType.LANGUAGE, KeyType.ENTER,
            ),
            bottom.map { it.type },
        )
        assertEquals("123", bottom[0].label)
        assertEquals("符", bottom[1].label)
        // 槽宽不变保列对齐：123 落左列、符落数字列
        assertEquals(1.8f, bottom[0].units, 0.001f)
        assertTrue(bottom[1].units > bottom[0].units)
    }

    @Test
    fun `manual 123 layer has no duplicate symbol entry in either language`() {
        for (layer in listOf(
            KeyboardLayouts.numbersRow(chinese = false),
            KeyboardLayouts.numbersRow(chinese = true),
        )) {
            val keys = layer.rows.flatMap { it.keys }
            assertEquals(1, keys.count { it.type == KeyType.TO_MORE_SYMBOLS })
            assertEquals(1, keys.count { it.type == KeyType.TO_SYMBOLS })
            assertEquals("←", layer.rows[3].keys.first().label)
            assertEquals("符号", layer.rows[3].keys[1].label)
        }
    }
}

