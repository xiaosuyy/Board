package com.board.ime.keyboard

import kotlin.math.roundToInt

/**
 * 删除滑轨的「拖动距离 → 待删字数」映射（纯函数，便于单测）。
 *
 * 参考帧的手感：刚开始左拖时删得慢（精确控制删 1~4 个字），
 * 拖得越远删得越快（整行拖满一次删几十个字）。因此用行程比例的
 * 平方映射，而不是线性映射：
 *
 * - 拖满整条滑轨（fraction = 1）删 [maxCount] 个字；
 * - 拖一半（fraction = 0.5）删 maxCount / 4；
 * - 拖四分之一（fraction = 0.25）删 maxCount / 16。
 *
 * maxCount 由宿主按「光标前实际可删字数」封顶（见 InputController），
 * 文本短时整行拖满正好删完、短拖更精细；文本长时封顶
 * [MAX_SLIDE_DELETE_COUNT]，避免一滑误删整段。
 */
object DeleteSlideMath {

    /** 单次滑删最多删的字素簇数（文本再长也封顶，防一滑清空整段） */
    const val MAX_SLIDE_DELETE_COUNT = 48

    /**
     * 行程比例 → 待删字数。
     *
     * @param fraction 滑块已走行程占可走行程的比例（0 = 在删除键原位，1 = 拖到最左）
     * @param maxCount 拖满时删的字数（已按可删文本封顶，≤0 时恒为 0）
     */
    fun countForFraction(fraction: Float, maxCount: Int): Int {
        if (maxCount <= 0 || !fraction.isFinite() || fraction <= 0f) return 0
        val f = fraction.coerceIn(0f, 1f)
        return (f * f * maxCount).roundToInt().coerceIn(0, maxCount)
    }

    /**
     * 拖动像素 → 行程比例。
     *
     * @param dragPx 手指自按下点向左拖的距离（px，右拖为负）
     * @param travelPx 滑块可走的总行程（px，删除键中心到滑轨最左的距离）
     */
    fun fractionForDrag(dragPx: Float, travelPx: Float): Float {
        if (!dragPx.isFinite() || !travelPx.isFinite() || travelPx <= 0f) return 0f
        return (dragPx / travelPx).coerceIn(0f, 1f)
    }

    /** 拖动像素 → 待删字数（[fractionForDrag] + [countForFraction] 的组合） */
    fun countForDrag(dragPx: Float, travelPx: Float, maxCount: Int): Int =
        countForFraction(fractionForDrag(dragPx, travelPx), maxCount)
}
