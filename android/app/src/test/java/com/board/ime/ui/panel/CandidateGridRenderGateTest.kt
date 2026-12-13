package com.board.ime.ui.panel

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 展开网格隐藏不重建：隐藏攒脏、显示补刷一次、可见即时渲染 */
class CandidateGridRenderGateTest {

    @Test
    fun `hidden requests coalesce into one flush on show`() {
        val gate = CandidateGridRenderGate()
        repeat(50) { assertFalse(gate.onRenderRequested(visible = false)) }
        assertTrue("变为可见应补刷一次", gate.onVisibilityChanged(visible = true))
        assertFalse("补刷后不再重复刷", gate.onVisibilityChanged(visible = true))
    }

    @Test
    fun `visible requests render immediately and leave nothing pending`() {
        val gate = CandidateGridRenderGate()
        assertTrue(gate.onRenderRequested(visible = true))
        assertFalse(gate.onVisibilityChanged(visible = true))
        assertFalse(gate.onVisibilityChanged(visible = false))
    }

    @Test
    fun `hide then show without updates does not flush`() {
        val gate = CandidateGridRenderGate()
        assertFalse(gate.onVisibilityChanged(visible = false))
        assertFalse(gate.onVisibilityChanged(visible = true))
    }
}
