package com.board.ime.ui.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipboardSwipeLogicTest {

    private fun decide(dx: Float, velocity: Float = 0f) = ClipboardSwipeLogic.decide(
        dxPx = dx,
        velocityXPxPerSec = velocity,
        thresholdPx = 160f,
        flingVelocityPxPerSec = 1800f,
        minFlingDxPx = 50f,
    )

    @Test
    fun `左滑过阈值固定右滑过阈值删除`() {
        assertEquals(ClipboardSwipeLogic.Action.PIN, decide(-170f))
        assertEquals(ClipboardSwipeLogic.Action.DELETE, decide(170f))
        assertEquals(ClipboardSwipeLogic.Action.PIN, decide(-160f))
        assertEquals(ClipboardSwipeLogic.Action.DELETE, decide(160f))
    }

    @Test
    fun `未过阈值慢松手回弹不执行`() {
        assertEquals(ClipboardSwipeLogic.Action.NONE, decide(-100f, -300f))
        assertEquals(ClipboardSwipeLogic.Action.NONE, decide(100f, 300f))
        assertEquals(ClipboardSwipeLogic.Action.NONE, decide(0f))
    }

    @Test
    fun `快速fling未拖满阈值也执行`() {
        assertEquals(ClipboardSwipeLogic.Action.PIN, decide(-60f, -2400f))
        assertEquals(ClipboardSwipeLogic.Action.DELETE, decide(60f, 2400f))
    }

    @Test
    fun `反向fling不执行`() {
        assertEquals(ClipboardSwipeLogic.Action.NONE, decide(-100f, 2400f))
        assertEquals(ClipboardSwipeLogic.Action.NONE, decide(100f, -2400f))
    }

    @Test
    fun `位移太小即使fling快也不误触`() {
        assertEquals(ClipboardSwipeLogic.Action.NONE, decide(-30f, -3000f))
        assertEquals(ClipboardSwipeLogic.Action.NONE, decide(30f, 3000f))
    }

    @Test
    fun `跟手位移阈值内一比一超阈值阻尼且有上限`() {
        assertEquals(100f, ClipboardSwipeLogic.resisted(100f, 160f, 500f), 0.01f)
        assertEquals(-100f, ClipboardSwipeLogic.resisted(-100f, 160f, 500f), 0.01f)
        val beyond = ClipboardSwipeLogic.resisted(260f, 160f, 500f)
        assertTrue(beyond > 160f && beyond < 260f)
        assertEquals(500f, ClipboardSwipeLogic.resisted(5000f, 160f, 500f), 0.01f)
        assertEquals(-500f, ClipboardSwipeLogic.resisted(-5000f, 160f, 500f), 0.01f)
    }
}
