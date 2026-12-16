package com.board.ime.ui

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import androidx.annotation.ColorInt
import kotlin.math.min

/**
 * 键盘背景板：仿 iOS 原生键盘的「实体圆角托盘」。
 *
 * 这里铺**一层带轻微垂直渐变的玻璃面**（基色 = 键盘背景色，已含不透明度）：
 * 顶部略亮、底部回到本色，模拟 Liquid Glass 的镜面边缘；渐变足够轻，
 * 候选栏 / 工具栏 / 键盘三块区域之间不会出现可见分界。
 *
 * 顶部的高光由 [KeyboardTrayOverlayDrawable] 以 foreground 形式叠在最上层完成，
 * 与底色解耦，不会破坏背景的统一。
 *
 * [docked] 为 true 时只圆上面两角（停靠铺满屏底），false 时四角全圆（悬浮键盘）。
 */
class KeyboardTrayDrawable(
    @ColorInt private val surfaceColor: Int,
    private val isDark: Boolean,
    private val radiusPx: Float,
    density: Float,
    private val docked: Boolean,
    /** 顶部透明区高度（悬浮模块：工具栏/候选栏区无键盘背景，只悬浮模块） */
    private val topInsetPx: Float = 0f,
) : Drawable() {

    private val surfacePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = surfaceColor
    }
    private val path = Path()

    /**
     * Liquid Glass 镜面渐变：顶部略亮、底部回到本色（深色再略压暗），
     * 模拟玻璃边缘受光。只在尺寸变化时重建 Shader，绘制期零分配。
     */
    private var glassShader: android.graphics.LinearGradient? = null
    private var glassShaderHeight = -1f

    override fun draw(canvas: Canvas) {
        val b = bounds
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        if (w <= 0f || h <= 0f) return

        val r = radiusPx

        if (glassShader == null || glassShaderHeight != h) {
            val top = androidx.core.graphics.ColorUtils.blendARGB(
                surfaceColor, android.graphics.Color.WHITE, if (isDark) 0.04f else 0.05f,
            )
            val bottom = androidx.core.graphics.ColorUtils.blendARGB(
                surfaceColor, android.graphics.Color.BLACK, if (isDark) 0.06f else 0.015f,
            )
            glassShader = android.graphics.LinearGradient(
                0f, 0f, 0f, h,
                intArrayOf(top, surfaceColor, bottom),
                floatArrayOf(0f, 0.35f, 1f),
                android.graphics.Shader.TileMode.CLAMP,
            )
            glassShaderHeight = h
        }
        surfacePaint.shader = glassShader

        path.reset()
        TrayOutline.addTrayPath(path, 0f, topInsetPx, w, h, r, docked)
        canvas.drawPath(path, surfacePaint)
    }

    override fun getOutline(outline: Outline) {
        val b = bounds
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        val r = radiusPx
        path.reset()
        TrayOutline.addTrayPath(path, 0f, topInsetPx, w, h, r, docked)
        outline.setConvexPath(path)
    }

    override fun setAlpha(alpha: Int) {
        surfacePaint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        surfacePaint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

}
