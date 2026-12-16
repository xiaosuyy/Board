package com.board.ime.ui.panel

import com.board.ime.settings.KeyboardPalette
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

/** 悬浮模块皮肤：色表完整/对比度 + 分离⇄融合几何与图标错峰纯逻辑 */
class FloatingModuleTest {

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
    fun `floating palette light and dark complete and readable`() {
        for (dark in listOf(false, true)) {
            val c = KeyboardPalette.FLOATING_MODULE.colors(dark)!!
            assertTrue(c.floatingModule)
            assertTrue(c.toolbarCapsuleBackground != null)
            assertFalse(c.useHandwrittenFont)
            assertFalse(c.useKittyMoreIcon)
            val surface = c.toolbarCapsuleBackground!!
            assertTrue("dark=$dark 键字", contrast(c.keyText, c.keyBackground) >= 4.5)
            assertTrue("dark=$dark 候选字", contrast(c.candidateText, surface) >= 4.5)
            assertTrue("dark=$dark 次要字", contrast(c.candidateMutedText, surface) >= 4.5)
            assertTrue("dark=$dark 图标", contrast(c.iconColor, surface) >= 4.5)
            assertTrue(
                "dark=$dark 选中字",
                contrast(c.candidateSelectedText, c.candidateSelectedBackground) >= 4.5,
            )
            assertTrue("dark=$dark 强调字", contrast(c.accentText, c.accent) >= 4.5)
        }
        // 其它皮肤不带悬浮标志，不受影响
        assertFalse(KeyboardPalette.CAPSULE.colors(false)!!.floatingModule)
        assertFalse(KeyboardPalette.WHITE_CAPSULE.colors(true)!!.floatingModule)
    }

    @Test
    fun `every palette derives floating surface from own colors readable`() {
        // 悬浮胶囊开关对所有皮肤开放：模块面必须来自皮肤自身面色
        // （胶囊面优先、否则 panelSurface），alpha 封顶 80%，不串色；
        // 候选字/图标落在模块面上可读（深浅两版逐一验）
        for (palette in KeyboardPalette.entries) {
            if (palette == KeyboardPalette.STANDARD) continue
            for (dark in listOf(false, true)) {
                val c = palette.colors(dark)!!
                val base = c.toolbarCapsuleBackground ?: c.panelSurface
                val surface = KeyboardPalette.moduleSurfaceColor(base)
                assertEquals(
                    "$palette dark=$dark 面色 RGB 须为皮肤自身",
                    base and 0x00FFFFFF, surface and 0x00FFFFFF,
                )
                assertTrue(
                    "$palette dark=$dark 面色 alpha 封顶 80%",
                    ((surface ushr 24) and 0xFF) <= 0xCC,
                )
                assertTrue(
                    "$palette dark=$dark 候选字对比 ${contrast(c.candidateText, surface)} text=${Integer.toHexString(c.candidateText)} surface=${Integer.toHexString(surface)} base=${Integer.toHexString(base)}",
                    contrast(c.candidateText, surface) >= 4.5,
                )
                assertTrue(
                    "$palette dark=$dark 图标对比 ${contrast(c.iconColor, surface)}",
                    contrast(c.iconColor, surface) >= 3.0,
                )
                assertTrue(
                    "$palette dark=$dark 选中字对比",
                    contrast(c.candidateSelectedText, c.candidateSelectedBackground) >= 4.3,
                )
            }
        }
        // 标准皮肤面色基色为资源 panelSurface（浅白/深灰），同样封顶
        assertEquals(0xCCFFFFFF.toInt(), KeyboardPalette.moduleSurfaceColor(0xFFFFFFFF.toInt()))
        assertEquals(0xCC2A2D31.toInt(), KeyboardPalette.moduleSurfaceColor(0xFF2A2D31.toInt()))
    }

    @Test
    fun `separated geometry circle left main bar right with gap`() {
        val density = 2f
        val width = 720f // 360dp
        val height = FloatingModuleGeometry.PANEL_HEIGHT_DP * density // 48dp
        val circleLeft = FloatingModuleGeometry.circleLeftPx(width, height, density)
        val circleRight = FloatingModuleGeometry.circleRightPx(width, height, density)
        val mainLeft = FloatingModuleGeometry.mainBarLeftPx(width, height, density)
        // 圆钮与主条同高 38dp（面板 48 − 上下内缩 5×2）
        assertEquals(38f, FloatingModuleGeometry.MODULE_HEIGHT_DP, 0.01f)
        assertEquals(76f, FloatingModuleGeometry.circleDiameterPx(height, density), 0.01f)
        // 圆钮贴左内缩，主条在其右并留明显间距，互不遮挡
        assertEquals(FloatingModuleGeometry.INSET_X_DP * density, circleLeft, 0.01f)
        assertEquals(
            FloatingModuleGeometry.GAP_DP * density,
            mainLeft - circleRight,
            0.01f,
        )
        assertEquals(
            width - FloatingModuleGeometry.INSET_X_DP * density,
            FloatingModuleGeometry.mainBarRightPx(width, height, density),
            0.01f,
        )
    }

    @Test
    fun `merged tool viewport reserves circle area`() {
        val density = 2f
        val width = 720f
        val height = FloatingModuleGeometry.PANEL_HEIGHT_DP * density
        val viewportLeft = FloatingModuleGeometry.toolViewportLeftPx(
            width, height, density,
        )
        // 融合整条左缘虽回落内缩，工具视口仍在圆钮右缘+间距之外，
        // 首个工具图标不与左侧更多图标重叠
        assertEquals(
            FloatingModuleGeometry.circleRightPx(width, height, density) +
                FloatingModuleGeometry.GAP_DP * density,
            viewportLeft, 0.01f,
        )
        assertTrue(
            viewportLeft >
                FloatingModuleGeometry.mergedLeftPx(1f, density),
        )
    }

    @Test
    fun `modules approach each other and merge like droplets`() {
        val density = 2f
        val width = 720f
        val height = 112f
        // 分离态：间距全开，圆钮未位移
        assertEquals(
            FloatingModuleGeometry.GAP_DP * density,
            FloatingModuleGeometry.gapPx(0f, density), 0.01f,
        )
        assertEquals(0f, FloatingModuleGeometry.circleShiftPx(0f, density), 0.01f)
        assertFalse(FloatingModuleGeometry.isMerged(0f))
        // 靠近中段：间距收拢，圆钮右移、主条左移，互相靠近
        val mid = FloatingModuleGeometry.APPROACH_END / 2f
        val gapMid = FloatingModuleGeometry.gapPx(mid, density)
        assertTrue(gapMid in 0f..FloatingModuleGeometry.GAP_DP * density)
        assertTrue(FloatingModuleGeometry.circleShiftPx(mid, density) > 0f)
        assertTrue(
            FloatingModuleGeometry.mainLeftAtPx(width, height, density, mid) <
                FloatingModuleGeometry.mainBarLeftPx(width, height, density),
        )
        // 并拢点：间距归零，两模块相接
        val mergeP = FloatingModuleGeometry.APPROACH_END
        assertEquals(0f, FloatingModuleGeometry.gapPx(mergeP, density), 0.01f)
        assertTrue(FloatingModuleGeometry.isMerged(mergeP))
        // 放松阶段与靠近尾段重叠：并拢时整条已在回落，融合表面左缘
        // 在圆钮原位与并拢点之间，连续覆盖两模块（无停顿、无跳变）
        val mergedLeft = FloatingModuleGeometry.mergedLeftPx(mergeP, density)
        assertTrue(
            mergedLeft >= FloatingModuleGeometry.INSET_X_DP * density &&
                mergedLeft <= FloatingModuleGeometry.mainLeftAtPx(
                    width, height, density, mergeP,
                ),
        )
        // 桥颈在断开点连续归零，不跳出一截
        assertTrue(
            FloatingModuleGeometry.bridgeNeckHalfPx(0.05f, 40f) <
                FloatingModuleGeometry.bridgeNeckHalfPx(0.15f, 40f),
        )
        // 融合态：整条左缘回落左内缩，圆钮弹回原位
        assertEquals(0f, FloatingModuleGeometry.circleShiftPx(1f, density), 0.01f)
        assertEquals(
            FloatingModuleGeometry.INSET_X_DP * density,
            FloatingModuleGeometry.mergedLeftPx(1f, density), 0.01f,
        )
        // 坏值按分离态
        assertEquals(
            FloatingModuleGeometry.GAP_DP * density,
            FloatingModuleGeometry.gapPx(Float.NaN, density), 0.01f,
        )
    }

    @Test
    fun `liquid bridge neck thins stretches and breaks`() {
        val faceHalf = 40f
        // 分离态无桥
        assertEquals(0f, FloatingModuleGeometry.bridgeNeckHalfPx(0f, faceHalf), 0.01f)
        // 靠近初期拉丝细颈，临并拢变宽，单调增宽
        val thin = FloatingModuleGeometry.bridgeNeckHalfPx(0.15f, faceHalf)
        val wide = FloatingModuleGeometry.bridgeNeckHalfPx(0.40f, faceHalf)
        assertTrue(thin > 0f)
        assertTrue(wide > thin)
        assertTrue(wide <= faceHalf)
        // 并拢时颈部并入整条（接近全宽）
        assertEquals(
            faceHalf,
            FloatingModuleGeometry.bridgeNeckHalfPx(
                FloatingModuleGeometry.APPROACH_END, faceHalf,
            ),
            0.01f,
        )
        // 坏值无桥
        assertEquals(0f, FloatingModuleGeometry.bridgeNeckHalfPx(Float.NaN, faceHalf), 0.01f)
    }

    @Test
    fun `idle narrow capsule wraps clipboard and collapse on right`() {
        val density = 2f
        val width = 720f // 360dp
        val height = FloatingModuleGeometry.PANEL_HEIGHT_DP * density
        // 默认工具栏只有剪切板：窄胶囊 = 左右留白 10+10 + 热区 44×2 + 间距 2
        val idleLeft = FloatingModuleGeometry.idleBarLeftPx(
            width, height, density,
            toolCount = 1, hitPx = 88f, sidePaddingPx = 20f, gapPx = 4f,
        )
        assertEquals(
            width - 16f - (40f + 176f + 4f), idleLeft, 0.01f,
        )
        assertTrue(
            idleLeft > FloatingModuleGeometry.mainBarLeftPx(width, height, density),
        )
        assertTrue(
            FloatingModuleGeometry.isIdleNarrow(width, height, density, idleLeft),
        )
        // 工具拉满时胶囊左缘不越过满宽主条左缘，不压圆钮
        val fullLeft = FloatingModuleGeometry.idleBarLeftPx(
            width, height, density,
            toolCount = 6, hitPx = 88f, sidePaddingPx = 20f, gapPx = 4f,
        )
        assertEquals(
            FloatingModuleGeometry.mainBarLeftPx(width, height, density),
            fullLeft, 0.01f,
        )
        // 窄⇄宽左缘插值与反推进度一致（中途反向续接）
        val full = FloatingModuleGeometry.mainBarLeftPx(width, height, density)
        val mid = FloatingModuleGeometry.barLeftAtExpandPx(idleLeft, full, 0.5f)
        assertEquals(
            0.5f,
            FloatingModuleGeometry.expandProgressForLeft(mid, idleLeft, full),
            0.001f,
        )
    }

    @Test
    fun `fusion from idle narrow expands then bridges`() {
        val density = 2f
        val width = 720f
        val height = FloatingModuleGeometry.PANEL_HEIGHT_DP * density
        val idleLeft = FloatingModuleGeometry.idleBarLeftPx(
            width, height, density,
            toolCount = 1, hitPx = 88f, sidePaddingPx = 20f, gapPx = 4f,
        )
        // 起步：主条在窄胶囊位，间距大、无桥、圆钮不动
        assertEquals(
            idleLeft,
            FloatingModuleGeometry.mainLeftAtPx(width, height, density, 0f, idleLeft),
            0.01f,
        )
        assertTrue(
            FloatingModuleGeometry.gapPx(0f, width, height, density, idleLeft) >
                FloatingModuleGeometry.GAP_DP * density,
        )
        assertEquals(
            0f,
            FloatingModuleGeometry.bridgeNeckHalfPx(
                38f,
                FloatingModuleGeometry.gapPx(0f, width, height, density, idleLeft),
                density,
            ),
            0.01f,
        )
        assertEquals(
            0f,
            FloatingModuleGeometry.circleShiftPx(
                0f, width, height, density, idleLeft,
            ),
            0.01f,
        )
        assertFalse(
            FloatingModuleGeometry.isMerged(0.5f, width, height, density, idleLeft),
        )
        // 展开中段主条持续左移，间距单调收拢
        val leftMid = FloatingModuleGeometry.mainLeftAtPx(
            width, height, density, 0.4f, idleLeft,
        )
        val leftLate = FloatingModuleGeometry.mainLeftAtPx(
            width, height, density, 0.7f, idleLeft,
        )
        assertTrue(leftMid < idleLeft && leftLate < leftMid)
        assertTrue(
            FloatingModuleGeometry.gapPx(0.7f, width, height, density, idleLeft) <
                FloatingModuleGeometry.gapPx(0.4f, width, height, density, idleLeft),
        )
        // 并拢点后成整条，图标延后显露
        assertTrue(
            FloatingModuleGeometry.isMerged(
                FloatingModuleGeometry.NARROW_MERGED_AT,
                width, height, density, idleLeft,
            ),
        )
        assertEquals(
            0f,
            FloatingModuleGeometry.itemProgress(
                0.5f, 0, 6, FloatingModuleGeometry.NARROW_REVEAL_START,
            ),
            0.001f,
        )
        assertEquals(
            1f,
            FloatingModuleGeometry.itemProgress(
                1f, 5, 6, FloatingModuleGeometry.NARROW_REVEAL_START,
            ),
            0.001f,
        )
    }

    @Test
    fun `floating dark matches default keyboard dark`() {
        val c = KeyboardPalette.FLOATING_MODULE.colors(true)!!
        // colors.xml kb_dark_* 默认深色：底/键帽/文字不自创灰蓝
        assertEquals(0xFF262628.toInt(), c.keyboardBackground)
        assertEquals(0x4E4E52, c.keyBackground and 0xFFFFFF)
        assertEquals(0x4E4E52, c.functionKeyBackground and 0xFFFFFF)
        assertEquals(0xFFF2F4F6.toInt(), c.keyText)
        assertEquals(0xFFC3C9CF.toInt(), c.functionKeyText)
        assertEquals(0xFF5B8CFF.toInt(), c.accent)
        assertEquals(0x232527, c.toolbarCapsuleBackground!! and 0xFFFFFF)
        // 分离宿主主条左缘钳制：续接起步不压圆钮区
        val density = 2f
        val width = 720f
        val height = FloatingModuleGeometry.PANEL_HEIGHT_DP * density
        assertEquals(
            FloatingModuleGeometry.mainBarLeftPx(width, height, density),
            FloatingModuleGeometry.separatedMainLeftPx(
                0f, width, height, density,
            ),
            0.01f,
        )
    }

    @Test
    fun `typing while more fused yields back to candidates`() {
        // 闲置打开更多后打 q：组词变化，分离回候选栏
        assertTrue(MoreTypingYield.shouldYield("", "q"))
        // 组词中途打开更多后继续打：同样让位
        assertTrue(MoreTypingYield.shouldYield("q", "qw"))
        // 选词/退格清空组词：让位回工具栏/联想候选
        assertTrue(MoreTypingYield.shouldYield("q", ""))
        // 打开后组词未变（主动点开、联想刷新）：不打扰
        assertFalse(MoreTypingYield.shouldYield("q", "q"))
        assertFalse(MoreTypingYield.shouldYield("", ""))
        // 无快照不误判
        assertFalse(MoreTypingYield.shouldYield(null, "q"))
    }

    @Test
    fun `items reveal with fusion staggered from circle side`() {
        val count = 6
        // 靠近初期图标不抢显露
        for (i in 0 until count) {
            assertEquals(0f, FloatingModuleGeometry.itemProgress(0.2f, i, count), 0.001f)
            assertEquals(1f, FloatingModuleGeometry.itemProgress(1f, i, count), 0.001f)
        }
        // 融合中段：最左（离圆钮最近）先显露，最右最后
        val mid = 0.65f
        val leftmost = FloatingModuleGeometry.itemProgress(mid, 0, count)
        val rightmost = FloatingModuleGeometry.itemProgress(mid, count - 1, count)
        assertTrue(leftmost > rightmost)
        // 单个/零个不除零
        assertTrue(FloatingModuleGeometry.itemProgress(0.65f, 0, 1) in 0f..1f)
        assertTrue(FloatingModuleGeometry.itemProgress(0.65f, 0, 0) in 0f..1f)
    }
}
