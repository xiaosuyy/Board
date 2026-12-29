package com.board.ime.keyboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 删除滑轨「拖动距离 → 待删字数」映射：
 * 小拖精确（删得慢）、大拖整段（删得快），单调不回退，
 * 坏值（NaN / 负数 / 零行程）一律按 0 处理不误删。
 */
class DeleteSlideMathTest {

    @Test
    fun `no drag deletes nothing`() {
        assertEquals(0, DeleteSlideMath.countForFraction(0f, 48))
        assertEquals(0, DeleteSlideMath.countForDrag(0f, 800f, 48))
        assertEquals(0, DeleteSlideMath.countForDrag(-120f, 800f, 48))
    }

    @Test
    fun `full travel deletes max count`() {
        assertEquals(48, DeleteSlideMath.countForFraction(1f, 48))
        assertEquals(17, DeleteSlideMath.countForFraction(1f, 17))
        // 超过行程也封顶，不多删
        assertEquals(48, DeleteSlideMath.countForFraction(1.6f, 48))
        assertEquals(48, DeleteSlideMath.countForDrag(1600f, 800f, 48))
    }

    @Test
    fun `small drag is precise and big drag accelerates`() {
        // 四分之一行程只删 1/16，半行程删 1/4（平方映射）
        assertEquals(3, DeleteSlideMath.countForFraction(0.25f, 48))
        assertEquals(12, DeleteSlideMath.countForFraction(0.5f, 48))
        assertEquals(27, DeleteSlideMath.countForFraction(0.75f, 48))
        // 短文本封顶时同样精细：可删 4 字，半行程删 1 字
        assertEquals(1, DeleteSlideMath.countForFraction(0.5f, 4))
        assertEquals(4, DeleteSlideMath.countForFraction(1f, 4))
    }

    @Test
    fun `count is monotonic with drag distance`() {
        var previous = 0
        for (step in 0..40) {
            val count = DeleteSlideMath.countForDrag(step * 20f, 800f, 48)
            assertTrue("step=$step count=$count prev=$previous", count >= previous)
            previous = count
        }
        assertEquals(48, previous)
    }

    @Test
    fun `sliding back reduces count`() {
        val far = DeleteSlideMath.countForDrag(600f, 800f, 48)
        val near = DeleteSlideMath.countForDrag(200f, 800f, 48)
        assertTrue(far > near)
        assertEquals(3, near)
    }

    @Test
    fun `bad values delete nothing`() {
        assertEquals(0, DeleteSlideMath.countForFraction(Float.NaN, 48))
        assertEquals(0, DeleteSlideMath.countForFraction(0.5f, 0))
        assertEquals(0, DeleteSlideMath.countForFraction(0.5f, -3))
        assertEquals(0f, DeleteSlideMath.fractionForDrag(100f, 0f))
        assertEquals(0f, DeleteSlideMath.fractionForDrag(Float.NaN, 800f))
        assertEquals(0, DeleteSlideMath.countForDrag(100f, Float.NaN, 48))
    }
}
