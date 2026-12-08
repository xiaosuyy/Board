package com.board.ime.ui

import android.graphics.Path
import android.graphics.RectF
import kotlin.math.atan2

/**
 * 键盘托盘轮廓：苹果的「连续圆角」（continuous corner），按 Figma 对苹果形状的
 * 逆向构造实现（corner smoothing = 0.6，即 Figma 的 iOS 预设）。
 *
 * 普通圆弧圆角是 G1 连续：直线与圆弧相切，但曲率在连接点从 0 突跳到 1/r，
 * 视觉上有一个「拐点」，这就是大圆弧看起来怪的原因。苹果的连续圆角是三段式：
 *
 *   贝塞尔肩部（曲率 0 → 1/r）→ 圆弧（曲率 1/r）→ 贝塞尔肩部（曲率 1/r → 0）
 *
 * 以名义半径 r、smoothing s = 0.6 计（Figma 公布的系数）：
 * - 曲线从距角点 1.6r 处开始离开直边（圆弧圆角是 1.0r，这就是连续圆角
 *   「同数值看起来更小、必须给更大数值」的原因）；
 * - 肩部贝塞尔控制点在距角点 1.04r 与 0.76r 处（沿入边方向）；
 * - 中央圆弧起止点在距角点 (0.546r, 0.109r) 与 (0.109r, 0.546r)，
 *   圆心在角点内侧 (r, r)，弧扫过 (1 - s) * 90° = 36°。
 *
 * [radius] 为名义半径 r；[docked] 为 true 时底边两角为直角（停靠贴边）。
 */
object TrayOutline {

    private const val SPAN = 1.6f        // 曲线离开直边的距离 / r
    private const val CTRL_FAR = 1.04f   // 肩部控制点 1 / r
    private const val CTRL_NEAR = 0.76f  // 肩部控制点 2 / r
    private const val ARC_FAR = 0.546f   // 圆弧端点沿入边分量 / r
    private const val ARC_NEAR = 0.109f  // 圆弧端点沿出边分量 / r

    fun addTrayPath(
        path: Path,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        radius: Float,
        docked: Boolean,
    ) {
        val w = right - left
        val h = bottom - top
        // 曲线占边长 1.6r，两角不能在边上重叠
        val r = radius.coerceAtMost(minOf(w, h) / (2f * SPAN)).coerceAtLeast(0f)
        if (r <= 0f) {
            path.addRect(left, top, right, bottom, Path.Direction.CW)
            return
        }
        val span = SPAN * r

        // 左上肩部起点（左边缘）
        path.moveTo(left, top + span)
        corner(path, left, top, r, ux = 0f, uy = 1f, vx = 1f, vy = 0f)
        // 顶边
        path.lineTo(right - span, top)
        corner(path, right, top, r, ux = -1f, uy = 0f, vx = 0f, vy = 1f)
        if (docked) {
            path.lineTo(right, bottom)
            path.lineTo(left, bottom)
        } else {
            // 右边缘
            path.lineTo(right, bottom - span)
            corner(path, right, bottom, r, ux = 0f, uy = -1f, vx = -1f, vy = 0f)
            // 底边
            path.lineTo(left + span, bottom)
            corner(path, left, bottom, r, ux = 1f, uy = 0f, vx = 0f, vy = -1f)
            // 左边缘回到起点
            path.lineTo(left, top + span)
        }
        path.close()
    }

    /**
     * 一个连续圆角：角点在 (px, py)，u 为「沿入边远离角点」的单位向量，
     * v 为「沿出边远离角点」的单位向量。调用前当前点必须在入边的肩部起点
     * (px + 1.6r*u)；返回后当前点在出边的肩部终点 (px + 1.6r*v)。
     */
    private fun corner(
        path: Path,
        px: Float, py: Float,
        r: Float,
        ux: Float, uy: Float,
        vx: Float, vy: Float,
    ) {
        // 肩部 1：直边 → 圆弧起点
        val a1x = px + ARC_FAR * r * ux + ARC_NEAR * r * vx
        val a1y = py + ARC_FAR * r * uy + ARC_NEAR * r * vy
        path.cubicTo(
            px + CTRL_FAR * r * ux, py + CTRL_FAR * r * uy,
            px + CTRL_NEAR * r * ux, py + CTRL_NEAR * r * uy,
            a1x, a1y,
        )
        // 中央圆弧：圆心在角点内侧 (r*u + r*v)
        val cx = px + r * ux + r * vx
        val cy = py + r * uy + r * vy
        val a2x = px + ARC_NEAR * r * ux + ARC_FAR * r * vx
        val a2y = py + ARC_NEAR * r * uy + ARC_FAR * r * vy
        val start = Math.toDegrees(atan2((a1y - cy).toDouble(), (a1x - cx).toDouble()))
        var sweep = Math.toDegrees(atan2((a2y - cy).toDouble(), (a2x - cx).toDouble())) - start
        while (sweep <= 0.0) sweep += 360.0
        path.arcTo(
            RectF(cx - r, cy - r, cx + r, cy + r),
            start.toFloat(),
            sweep.toFloat(),
        )
        // 肩部 2：圆弧终点 → 直边
        path.cubicTo(
            px + CTRL_NEAR * r * vx, py + CTRL_NEAR * r * vy,
            px + CTRL_FAR * r * vx, py + CTRL_FAR * r * vy,
            px + SPAN * r * vx, py + SPAN * r * vy,
        )
    }
}
