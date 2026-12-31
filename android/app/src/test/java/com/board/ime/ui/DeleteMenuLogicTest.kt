package com.board.ime.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class DeleteMenuLogicTest {

    // 菜单 300..660（每项 120），纵向 400..500，取消边距 50
    private fun sel(x: Float, y: Float) = DeleteMenuLogic.selectionAt(
        x = x, y = y,
        menuLeft = 300f, menuTop = 400f, menuRight = 660f, menuBottom = 500f,
        optionWidth = 120f, cancelMarginPx = 50f,
    )

    @Test
    fun `三选项等宽命中`() {
        assertEquals(0, sel(360f, 450f))
        assertEquals(1, sel(480f, 450f))
        assertEquals(2, sel(600f, 450f))
        assertEquals(0, sel(300f, 450f))
        assertEquals(2, sel(659f, 450f))
    }

    @Test
    fun `滑回菜单下方取消`() {
        assertEquals(2, sel(600f, 545f))
        assertEquals(-1, sel(600f, 560f))
        assertEquals(-1, sel(480f, 700f))
    }

    @Test
    fun `滑离左右取消边距内仍命中边缘项`() {
        assertEquals(0, sel(260f, 450f))
        assertEquals(-1, sel(240f, 450f))
        assertEquals(2, sel(700f, 450f))
        assertEquals(-1, sel(720f, 450f))
    }

    @Test
    fun `滑太高取消`() {
        assertEquals(1, sel(480f, 350f))
        assertEquals(-1, sel(480f, 290f))
    }
}
