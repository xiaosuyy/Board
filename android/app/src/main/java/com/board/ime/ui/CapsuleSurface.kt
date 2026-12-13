package com.board.ime.ui

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF

/**
 * 粉白胶囊皮肤的立体表面：分层柔影 → 底部厚度侧壁（深一号）→
 * 表面 → 顶部高光带 + 下缘内阴影线 + rim。
 *
 * 键帽（KeyboardView 自绘、带按压 amount）、工具栏胶囊条、候选栏、
 * 候选展开面板共用同一套高度语言；这里是静态版（无按压形变）。
 * [rect] 为含厚度的整块范围，表面底边抬高一个厚度；
 * 返回表面矩形（写入 [faceOut]），供调用方裁剪内容。
 */
object CapsuleSurface {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f
    }
    private val shadowRect = RectF()
    private val topBarRect = RectF()
    private val path = Path()

    fun draw(
        canvas: Canvas,
        rect: RectF,
        radius: Float,
        color: Int,
        isDark: Boolean,
        density: Float,
        depthDp: Float = 2.5f,
        faceOut: RectF? = null,
    ) {
        // 退化尺寸/坏 density 直接不画：负高表面矩形会让 drawRoundRect 异常
        if (rect.width() <= 0f || rect.height() <= 0f ||
            !density.isFinite() || density <= 0f || !radius.isFinite()
        ) {
            faceOut?.set(rect)
            return
        }
        val safeRadius = radius.coerceAtLeast(0f)
        // 厚度不超过整块高度一半，矮条（如极小面板）表面不被厚度吃掉
        val depth = (depthDp * density).coerceIn(0f, rect.height() / 2f)
        // 深色胶囊面是带色相的深面（梅紫/蓝灰）：侧壁按表面亮度分档，
        // 深面压 28% 与背景拉开，亮面（浅粉底行等）压 16%
        val lum = (0.299f * Color.red(color) + 0.587f * Color.green(color) +
            0.114f * Color.blue(color)) / 255f
        val darkSurface = isDark && lum < 0.35f

        // 分层柔影：三层向下偏移、逐层变淡变宽
        for (layer in 1 downTo 0) {
            val spread = 0.9f * density * layer
            val offsetY = depth * 0.85f + 1.1f * density + 1.3f * density * layer
            val alpha = (if (darkSurface) 52 else 30) - layer * 9
            paint.color = if (darkSurface) {
                Color.argb(alpha, 0, 0, 0)
            } else {
                Color.argb(alpha, 70, 55, 80)
            }
            shadowRect.set(
                rect.left - spread,
                rect.top + offsetY,
                rect.right + spread,
                rect.bottom + offsetY - depth,
            )
            canvas.drawRoundRect(shadowRect, safeRadius, safeRadius, paint)
        }

        // 底部厚度侧壁：深一号整块，表面盖住上部只露底部一截
        paint.color = blendTowardBlack(color, if (darkSurface) 0.28f else 0.16f)
        canvas.drawRoundRect(rect, safeRadius, safeRadius, paint)

        // 表面
        val face = faceOut ?: shadowRect
        face.set(rect.left, rect.top, rect.right, rect.bottom - depth)
        val faceRadius = minOf(safeRadius, face.height() / 2f).coerceAtLeast(0f)
        paint.color = color
        canvas.drawRoundRect(face, faceRadius, faceRadius, paint)

        // 顶部高光带（裁剪到表面内）+ 下缘内阴影线 + rim
        path.reset()
        path.addRoundRect(face, faceRadius, faceRadius, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(path)
        // 无高光带：高度只靠厚度边+投影暗示
        paint.color = Color.argb(if (darkSurface) 40 else 22, 60, 40, 60)
        canvas.drawRect(face.left, face.bottom - density, face.right, face.bottom, paint)
        canvas.restore()
        rimPaint.color = if (darkSurface) {
            Color.argb(45, 255, 255, 255)
        } else {
            Color.argb(70, 255, 255, 255)
        }
        canvas.drawRoundRect(face, faceRadius, faceRadius, rimPaint)
    }

    /** 顶部条统一入口：8dp/5dp 内缩的立体白胶囊（工具栏/候选/各页眉同款） */
    fun drawTopBar(canvas: Canvas, width: Int, height: Int, color: Int, isDark: Boolean, density: Float) {
        if (width <= 0 || height <= 0 || !density.isFinite() || density <= 0f) return
        // 内缩不超过宽高一半：极窄/极矮时矩形不翻转
        val insetX = minOf(8f * density, width / 2f)
        val insetY = minOf(5f * density, height / 2f)
        topBarRect.set(insetX, insetY, width - insetX, height - insetY)
        draw(canvas, topBarRect, topBarRect.height() / 2f, color, isDark, density)
    }

    private fun blendTowardBlack(color: Int, amount: Float): Int {
        fun ch(c: Int): Int = (c * (1f - amount)).toInt().coerceIn(0, 255)
        // 保留原 alpha：侧壁与表面同透明度，不出现半透明面配实心边
        return Color.argb(
            Color.alpha(color),
            ch(Color.red(color)), ch(Color.green(color)), ch(Color.blue(color)),
        )
    }
}
