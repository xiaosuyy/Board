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
    private val specularPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    // 液态玻璃面渐变：单位渐变缓存（按颜色），绘制时用矩阵映射到面高，逐帧零分配
    private var glassShader: android.graphics.LinearGradient? = null
    private var glassShaderColor: Int = 0
    private val glassMatrix = android.graphics.Matrix()

    fun draw(
        canvas: Canvas,
        rect: RectF,
        radius: Float,
        color: Int,
        isDark: Boolean,
        density: Float,
        depthDp: Float = 2.5f,
        faceOut: RectF? = null,
        glass: Boolean = false,
    ) {
        // 退化尺寸/坏 density 直接不画：负高表面矩形会让 drawRoundRect 异常
        if (rect.width() <= 0f || rect.height() <= 0f ||
            !density.isFinite() || density <= 0f || !radius.isFinite()
        ) {
            faceOut?.set(rect)
            return
        }
        val safeRadius = radius.coerceAtLeast(0f)
        // 液态玻璃无厚度侧壁：侧壁整块矩形会在圆形钮后露出方形底座，
        // 玻璃只靠面+边框+inset 高光+柔影。其它胶囊保留厚度。
        // 厚度不超过整块高度一半，矮条（如极小面板）表面不被厚度吃掉
        val depth = if (glass) 0f else {
            (depthDp * density).coerceIn(0f, rect.height() / 2f)
        }
        // 深色胶囊面是带色相的深面（梅紫/蓝灰）：侧壁按表面亮度分档，
        // 深面压 28% 与背景拉开，亮面（浅粉底行等）压 16%
        val lum = (0.299f * Color.red(color) + 0.587f * Color.green(color) +
            0.114f * Color.blue(color)) / 255f
        val darkSurface = isDark && lum < 0.35f

        if (glass) {
            // 玻璃柔影：单层、与模块同形（圆钮就是真圆影，不扩散成方形底）
            paint.color = Color.argb(if (isDark) 46 else 26, 30, 35, 55)
            shadowRect.set(
                rect.left, rect.top + 2f * density,
                rect.right, rect.bottom + 2f * density,
            )
            val shadowRadius = minOf(safeRadius, shadowRect.height() / 2f)
            canvas.drawRoundRect(shadowRect, shadowRadius, shadowRadius, paint)
        } else {
            // 分层柔影：向下偏移、逐层变淡变宽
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
        }

        // 底部厚度侧壁：深一号整块，表面盖住上部只露底部一截（玻璃跳过）
        if (!glass) {
            paint.color = blendTowardBlack(color, if (darkSurface) 0.28f else 0.16f)
            canvas.drawRoundRect(rect, safeRadius, safeRadius, paint)
        }

        // 表面：液态玻璃时半透明垂直渐变（顶部受光亮、底部折射回本色）
        val face = faceOut ?: shadowRect
        face.set(rect.left, rect.top, rect.right, rect.bottom - depth)
        val faceRadius = minOf(safeRadius, face.height() / 2f).coerceAtLeast(0f)
        if (glass) {
            // 磨砂玻璃：只靠模块自身半透明基面 + 雾面渐变（顶部受光雾白、
            // 底部渐透）形成 frosted 质感，不做整窗背景模糊；
            // 渐变单位缓存+矩阵映射，逐帧零分配
            paint.color = color
            canvas.drawRoundRect(face, faceRadius, faceRadius, paint)
            val frostKey = if (isDark) 1 else 0
            if (glassShader == null || glassShaderColor != frostKey) {
                glassShaderColor = frostKey
                glassShader = android.graphics.LinearGradient(
                    0f, 0f, 0f, 1f,
                    intArrayOf(
                        Color.argb(if (isDark) 26 else 64, 255, 255, 255),
                        Color.argb(if (isDark) 10 else 26, 255, 255, 255),
                        Color.argb(if (isDark) 4 else 10, 255, 255, 255),
                    ),
                    floatArrayOf(0f, 0.55f, 1f),
                    android.graphics.Shader.TileMode.CLAMP,
                )
            }
            glassMatrix.reset()
            glassMatrix.setScale(1f, face.height().coerceAtLeast(1f))
            glassMatrix.postTranslate(0f, face.top)
            glassShader?.setLocalMatrix(glassMatrix)
            paint.shader = glassShader
            canvas.drawRoundRect(face, faceRadius, faceRadius, paint)
            paint.shader = null
        } else {
            paint.color = color
            canvas.drawRoundRect(face, faceRadius, faceRadius, paint)
        }

        // 下缘内阴影线：只画圆角内侧线段，不再 clipPath 整面
        // （逐帧省一次 save/clip/restore，线端也不会在圆角外露方角）
        if (!glass) {
            specularPaint.strokeWidth = density
            specularPaint.color = Color.argb(if (darkSurface) 40 else 22, 60, 40, 60)
            canvas.drawLine(
                face.left + faceRadius, face.bottom - density,
                face.right - faceRadius, face.bottom - density, specularPaint,
            )
        }
        rimPaint.color = when {
            glass && isDark -> Color.argb(61, 255, 255, 255)
            glass -> Color.argb(179, 255, 255, 255)
            darkSurface -> Color.argb(45, 255, 255, 255)
            else -> Color.argb(70, 255, 255, 255)
        }
        canvas.drawRoundRect(face, faceRadius, faceRadius, rimPaint)
        if (glass) {
            // GitHub 项目库 specular: inset 0 1px 0 / inset 0 -1px 0
            specularPaint.strokeWidth = density
            specularPaint.color = Color.argb(if (isDark) 71 else 230, 255, 255, 255)
            canvas.drawLine(face.left + faceRadius, face.top + density, face.right - faceRadius, face.top + density, specularPaint)
            specularPaint.color = Color.argb(if (isDark) 15 else 64, 255, 255, 255)
            canvas.drawLine(face.left + faceRadius, face.bottom - density, face.right - faceRadius, face.bottom - density, specularPaint)
        }
    }

    private fun blendTowardWhite(color: Int, amount: Float): Int {
        fun ch(c: Int): Int = (c + (255 - c) * amount).toInt().coerceIn(0, 255)
        return Color.argb(
            Color.alpha(color),
            ch(Color.red(color)), ch(Color.green(color)), ch(Color.blue(color)),
        )
    }

    /** 顶部条统一入口：8dp/5dp 内缩的立体白胶囊（工具栏/候选/各页眉同款） */
    fun drawTopBar(
        canvas: Canvas, width: Int, height: Int, color: Int, isDark: Boolean,
        density: Float, glass: Boolean = false,
    ) {
        if (width <= 0 || height <= 0 || !density.isFinite() || density <= 0f) return
        // 内缩不超过宽高一半：极窄/极矮时矩形不翻转
        val insetX = minOf(8f * density, width / 2f)
        val insetY = minOf(5f * density, height / 2f)
        topBarRect.set(insetX, insetY, width - insetX, height - insetY)
        draw(canvas, topBarRect, topBarRect.height() / 2f, color, isDark, density, glass = glass)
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
