package com.board.ime.ui.panel

import org.junit.Assert.assertEquals
import org.junit.Test

/** 更多面板拖动落点 / 边缘自动滚动的纯计算测试（View 表现真机验证） */
class MoreDragMathTest {

    private val centers = listOf(32f, 96f, 160f, 224f, 288f)

    @Test
    fun `nearest slot picks closest center`() {
        assertEquals(0, MoreDragMath.nearestSlot(centers, 0f))
        assertEquals(0, MoreDragMath.nearestSlot(centers, 60f))
        assertEquals(1, MoreDragMath.nearestSlot(centers, 70f))
        assertEquals(4, MoreDragMath.nearestSlot(centers, 999f))
    }

    @Test
    fun `nearest slot tie keeps earlier slot`() {
        // 64 是槽位 0/1 中点：取靠前者，边界不来回跳
        assertEquals(0, MoreDragMath.nearestSlot(centers, 64f))
    }

    @Test
    fun `edge velocity zero outside edge bands`() {
        assertEquals(
            0f,
            MoreDragMath.edgeScrollVelocity(200f, 0f, 400f, 56f, 720f),
            0.001f,
        )
    }

    @Test
    fun `edge velocity scales with depth and caps`() {
        // 左边缘带一半深度 → 半速向左
        assertEquals(
            -360f,
            MoreDragMath.edgeScrollVelocity(28f, 0f, 400f, 56f, 720f),
            0.001f,
        )
        // 深入带外（手指越过视口左缘）→ 封顶
        assertEquals(
            -720f,
            MoreDragMath.edgeScrollVelocity(-40f, 0f, 400f, 56f, 720f),
            0.001f,
        )
        // 右边缘带一半深度 → 半速向右
        assertEquals(
            360f,
            MoreDragMath.edgeScrollVelocity(372f, 0f, 400f, 56f, 720f),
            0.001f,
        )
        assertEquals(
            720f,
            MoreDragMath.edgeScrollVelocity(440f, 0f, 400f, 56f, 720f),
            0.001f,
        )
    }
}
