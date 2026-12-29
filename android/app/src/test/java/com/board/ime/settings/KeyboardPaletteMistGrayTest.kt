package com.board.ime.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

/**
 * 雾灰皮肤回归：
 * - 浅色灰蓝底板 #D6DAE0、白键帽、灰功能键、小圆角；
 * - 深色对应深灰蓝版（非纯黑）；两版都带小写字母 / 中文空格标签 / 柔影标志；
 * - 不带胶囊条与底行专属色（空格白、功能键灰靠功能键色区分，
 *   与悬浮胶囊 / 拟物琴键正交）；
 * - 关键文字对比度不低于 4.5:1。
 */
class KeyboardPaletteMistGrayTest {

    private fun luminance(color: Int): Double {
        fun channel(value: Int): Double {
            val c = value / 255.0
            return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * channel((color shr 16) and 0xFF) +
            0.7152 * channel((color shr 8) and 0xFF) +
            0.0722 * channel(color and 0xFF)
    }

    private fun contrast(a: Int, b: Int): Double {
        val (hi, lo) = listOf(luminance(a), luminance(b)).sortedDescending()
        return (hi + 0.05) / (lo + 0.05)
    }

    @Test
    fun `mist gray light table matches reference`() {
        val c = KeyboardPalette.MIST_GRAY.colors(isDark = false)!!
        assertEquals(0xFFD6DAE0.toInt(), c.keyboardBackground)
        assertEquals(0xFFFFFFFF.toInt(), c.keyBackground)
        // 功能键灰、空格走普通键白：不设底行专属色与胶囊条
        assertTrue(luminance(c.functionKeyBackground) < luminance(c.keyBackground))
        assertNull(c.bottomKeyBackground)
        assertNull(c.toolbarCapsuleBackground)
        assertEquals(7f, c.keyCornerRadiusDp)
    }

    @Test
    fun `mist gray flags in both modes`() {
        for (dark in listOf(false, true)) {
            val c = KeyboardPalette.MIST_GRAY.colors(dark)!!
            assertTrue("dark=$dark lowercase", c.lowercaseLetters)
            assertTrue("dark=$dark chinese space label", c.chineseSpaceLabel)
            assertTrue("dark=$dark soft shadow", c.softKeyShadow)
            assertEquals(7f, c.keyCornerRadiusDp)
            // 候选栏 / 工具栏与底板同色，子面板面与键帽同质感
            assertEquals(c.keyboardBackground, c.panelBackground)
            assertEquals(c.keyboardBackground, c.toolbarBackground)
        }
    }

    @Test
    fun `mist gray dark matches neutral dark gray reference`() {
        val light = KeyboardPalette.MIST_GRAY.colors(isDark = false)!!
        val dark = KeyboardPalette.MIST_GRAY.colors(isDark = true)!!
        assertEquals(0xFF1B1B1D.toInt(), dark.keyboardBackground)
        assertEquals(0xFF3A3A3C.toInt(), dark.keyBackground)
        assertEquals(dark.keyBackground, dark.functionKeyBackground)
        assertEquals(dark.keyboardBackground, dark.panelBackground)
        assertEquals(dark.keyboardBackground, dark.toolbarBackground)
        assertTrue(luminance(dark.accent) > luminance(dark.keyBackground))
        assertTrue(luminance(dark.keyboardBackground) < luminance(light.keyboardBackground))
        assertTrue(luminance(dark.keyBackground) > luminance(dark.keyboardBackground))
        assertTrue(luminance(dark.keyText) > luminance(dark.keyBackground))
    }

    @Test
    fun `mist gray text contrast is readable in light and dark`() {
        for (dark in listOf(false, true)) {
            val c = KeyboardPalette.MIST_GRAY.colors(dark)!!
            val pairs = listOf(
                "键字" to (c.keyText to c.keyBackground),
                "键字按下" to (c.keyText to c.keyPressedBackground),
                "功能键字" to (c.functionKeyText to c.functionKeyBackground),
                "功能键字按下" to (c.functionKeyText to c.functionKeyPressedBackground),
                "候选字" to (c.candidateText to c.panelBackground),
                "次要字" to (c.candidateMutedText to c.panelBackground),
                "选中字" to (c.candidateSelectedText to c.candidateSelectedBackground),
                "强调字" to (c.accentText to c.accent),
                "图标" to (c.iconColor to c.panelBackground),
                "面板字" to (c.candidateText to c.panelSurface),
            )
            for ((name, pair) in pairs) {
                assertTrue(
                    "dark=$dark $name contrast=${contrast(pair.first, pair.second)}",
                    contrast(pair.first, pair.second) >= 4.5,
                )
            }
        }
    }

    @Test
    fun `mist gray resolves from stored name`() {
        assertEquals(KeyboardPalette.MIST_GRAY, KeyboardPalette.fromName("MIST_GRAY"))
        assertEquals("雾灰", KeyboardPalette.MIST_GRAY.label)
    }
}
