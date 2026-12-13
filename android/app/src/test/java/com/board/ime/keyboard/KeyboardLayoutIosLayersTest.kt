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
        assertEquals(listOf("-", "/", ":", ";", "(", ")", "$", "&", "@", "\""), texts(en, 1))
        // 行3 第一键是 #+=（去符号二层），行4 第一键是 ABC（回字母层）
        assertEquals(KeyType.TO_MORE_SYMBOLS, en.rows[2].keys.first().type)
        assertEquals("#+=", en.rows[2].keys.first().label)
        assertEquals(KeyType.TO_LETTERS, en.rows[3].keys.first().type)
    }

    @Test
    fun `manual 123 layer in chinese uses full width punctuation`() {
        val zh = KeyboardLayouts.numbersRow(chinese = true)
        assertEquals(listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0"), texts(zh, 0))
        assertEquals("、", texts(zh, 1).first())
        assertTrue(texts(zh, 1).contains("￥"))
        assertTrue(texts(zh, 2).contains("？"))
    }

    @Test
    fun `numeric pad is kept for number editors`() {
        val pad = KeyboardLayouts.numericPad
        assertTrue(texts(pad, 0).containsAll(listOf("1", "2", "3")))
        assertTrue(texts(pad, 2).containsAll(listOf("7", "8", "9")))
        assertEquals(KeyType.BACKSPACE, pad.rows[0].keys.last().type)
    }

    @Test
    fun `second symbol page is the iOS hash-plus layer`() {
        val layer = KeyboardLayouts.symbolsMore
        assertEquals(listOf("[", "]", "{", "}", "#", "%", "^", "*", "+", "="), texts(layer, 0))
        assertEquals(listOf("_", "\\", "|", "~", "<", ">", "€", "£", "¥", "•"), texts(layer, 1))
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
            "-", "/", ":", ";", "(", ")", "$", "&", "@", "\"", ".", ",", "?", "!", "'",
            // #+= 层
            "[", "]", "{", "}", "#", "%", "^", "*", "+", "=",
            "_", "\\", "|", "~", "<", ">", "€", "£", "¥", "•",
            // 原有符号不得丢失（箭头 / 数学 / 生僻符号在更多符号页）
            "→", "←", "↑", "↓", "★", "☆", "✓", "℃", "§",
            "×", "÷", "＝", "≈", "≠", "≤", "≥", "∞",
            "¶", "†", "¿", "¡", "½", "`", "¢", "©", "®", "°", "±",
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
        assertEquals(4.65f, bottom[2].units, 0.001f)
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
        assertTrue("～…— 必须留在第一行: $firstRow",
            firstRow.containsAll(listOf("～", "…", "—")))
        assertEquals(listOf("～", "…", "—"), firstRow.takeLast(3))
    }

    @Test
    fun `symbol pages two and three can return to numeric pad`() {
        for (layer in listOf(
            KeyboardLayouts.symbolsMoreLayout(fromNumericPad = true),
            KeyboardLayouts.symbolsExtraLayout(fromNumericPad = true),
        )) {
            assertEquals(KeyType.TO_NUMBERS, layer.rows[3].keys.first().type)
            assertEquals("123", layer.rows[3].keys.first().label)
        }
        // 默认（从字母层进）底行首键仍回字母层
        assertEquals(
            KeyType.TO_LETTERS,
            KeyboardLayouts.symbolsMore.rows[3].keys.first().type,
        )
        assertEquals(
            KeyType.TO_LETTERS,
            KeyboardLayouts.symbolsExtra.rows[3].keys.first().type,
        )
    }
}
