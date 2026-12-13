package com.board.ime.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

/**
 * 粉白 / 白胶囊深浅色回归：
 * - 两套皮肤浅/深都必须有完整色表、胶囊条与 20dp 键帽圆角；
 * - 粉白带手写字体 + Kitty 更多图标，白胶囊两者都没有、底行走默认色；
 * - 关键文字/底色对比度不低于 4.5:1（次要字不低于 4.5，选中字同）；
 * - 外观坏值（NaN）不透传到圆角/模糊/键高。
 *
 * 只测胶囊显式色表：锚点推导走 android.graphics.Color，JVM 桩下不可测。
 */
class KeyboardPaletteCapsuleTest {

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
    fun `capsule skins have light and dark tables with capsule bar`() {
        for (palette in listOf(KeyboardPalette.CAPSULE, KeyboardPalette.WHITE_CAPSULE)) {
            for (dark in listOf(false, true)) {
                val colors = palette.colors(dark)!!
                assertTrue(colors.toolbarCapsuleBackground != null)
                assertEquals(20f, colors.keyCornerRadiusDp)
            }
        }
    }

    @Test
    fun `pink capsule keeps handwriting and kitty white capsule does not`() {
        for (dark in listOf(false, true)) {
            val pink = KeyboardPalette.CAPSULE.colors(dark)!!
            assertTrue(pink.useHandwrittenFont)
            assertTrue(pink.useKittyMoreIcon)
            assertTrue(pink.bottomKeyBackground != null)
            assertTrue(pink.bottomKeyText != null)

            val white = KeyboardPalette.WHITE_CAPSULE.colors(dark)!!
            assertFalse(white.useHandwrittenFont)
            assertFalse(white.useKittyMoreIcon)
            assertNull(white.bottomKeyBackground)
            assertNull(white.bottomKeyText)
        }
    }

    @Test
    fun `capsule text contrast is readable in light and dark`() {
        for (palette in listOf(KeyboardPalette.CAPSULE, KeyboardPalette.WHITE_CAPSULE)) {
            for (dark in listOf(false, true)) {
                val c = palette.colors(dark)!!
                val capsule = c.toolbarCapsuleBackground!!
                assertTrue(
                    "${palette.name} dark=$dark 键字",
                    contrast(c.keyText, c.keyBackground) >= 4.5,
                )
                assertTrue(
                    "${palette.name} dark=$dark 候选字",
                    contrast(c.candidateText, capsule) >= 4.5,
                )
                assertTrue(
                    "${palette.name} dark=$dark 次要字",
                    contrast(c.candidateMutedText, capsule) >= 4.5,
                )
                assertTrue(
                    "${palette.name} dark=$dark 选中字",
                    contrast(c.candidateSelectedText, c.candidateSelectedBackground) >= 4.5,
                )
                assertTrue(
                    "${palette.name} dark=$dark 图标",
                    contrast(c.iconColor, capsule) >= 4.5,
                )
                assertTrue(
                    "${palette.name} dark=$dark 强调字",
                    contrast(c.accentText, c.accent) >= 4.5,
                )
                if (c.bottomKeyBackground != null && c.bottomKeyText != null) {
                    assertTrue(
                        "${palette.name} dark=$dark 底行字",
                        contrast(c.bottomKeyText, c.bottomKeyBackground) >= 4.5,
                    )
                }
            }
        }
    }

    @Test
    fun `nan appearance values fall back instead of propagating`() {
        val config = AppearanceConfig(
            radii = mapOf(AppearanceRadius.KEY to Float.NaN),
            keyboardBackgroundAlpha = Float.NaN,
            keyboardBlurStrength = Float.NaN,
        )
        assertEquals(10f, config.radiusDp(AppearanceRadius.KEY, 10f))
        assertTrue(config.effectiveBlurStrength.isFinite())
        assertTrue(config.effectiveBlurStrength in 0f..1f)
    }

    @Test
    fun `nan geometry does not produce nan height or custom gap`() {
        val geometry = KeyboardGeometry(
            level = KeyboardHeightLevel.CUSTOM,
            customHeightFactor = Float.NaN,
            keyGapDp = Float.NaN,
            keyCornerRadiusDp = Float.NaN,
        )
        assertEquals(1f, geometry.heightFactor)
        assertFalse(geometry.hasCustomGap)
        assertFalse(geometry.hasCustomRadius)
    }
}
