package com.board.ime.settings

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ComposeShader
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.SweepGradient
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * HSV 色轮（开源社区的经典画法，如 chiralcode ColorPicker）：
 * SweepGradient 画色相环 + RadialGradient 白→透明叠出饱和度（中心白、边缘纯色），
 * 明度用一层黑色罩的透明度实现，由外部滑杆驱动 [brightness]。
 *
 * 触摸位置 → 角度 = 色相，距圆心比例 = 饱和度。无第三方依赖。
 * 内部状态只有 hue / saturation / brightness 三个量，[color] 是它们的派生值。
 */
class ColorWheelView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private var hue: Float = 0f
    private var saturation: Float = 1f
    private var brightnessValue: Float = 1f

    /** 当前颜色（不含透明度，始终不透明） */
    var color: Int
        get() = Color.HSVToColor(floatArrayOf(hue, saturation, brightnessValue))
        set(value) {
            val hsv = FloatArray(3)
            Color.colorToHSV(value, hsv)
            hue = hsv[0]
            saturation = hsv[1]
            brightnessValue = hsv[2]
            invalidate()
        }

    /** 明度 0..1（外部滑杆驱动） */
    var brightness: Float
        get() = brightnessValue
        set(value) {
            brightnessValue = if (value.isFinite()) value.coerceIn(0f, 1f) else 1f
            onColorChanged?.invoke(color)
            invalidate()
        }

    var onColorChanged: ((Int) -> Unit)? = null

    private val wheelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { isDither = true }
    private val selectorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * resources.displayMetrics.density
        color = Color.WHITE
    }
    private val selectorShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.6f * resources.displayMetrics.density
        color = 0x33000000
    }
    private val dimPaint = Paint().apply { color = Color.BLACK }

    private var centerX = 0f
    private var centerY = 0f
    private var radius = 0f

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        centerX = w / 2f
        centerY = h / 2f
        radius = (min(w, h) / 2f - 4f * resources.displayMetrics.density)
            .coerceAtLeast(0f)
        val hueColors = IntArray(7) { i ->
            Color.HSVToColor(floatArrayOf(i * 60f, 1f, 1f))
        }
        val sweep = SweepGradient(centerX, centerY, hueColors, null)
        val radial = RadialGradient(
            centerX, centerY, radius,
            Color.WHITE, 0x00FFFFFF,
            Shader.TileMode.CLAMP,
        )
        wheelPaint.shader = ComposeShader(sweep, radial, PorterDuff.Mode.SRC_OVER)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val size = if (width > 0) width else (260 * resources.displayMetrics.density).toInt()
        setMeasuredDimension(size, size)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (radius <= 0f) return
        canvas.drawCircle(centerX, centerY, radius, wheelPaint)
        // 明度：黑色罩（alpha = (1 - 明度)）
        dimPaint.alpha = ((1f - brightnessValue) * 255f).toInt().coerceIn(0, 255)
        if (dimPaint.alpha > 0) canvas.drawCircle(centerX, centerY, radius, dimPaint)
        // 选择圈：角度 = 色相，距圆心 = 饱和度
        val angle = Math.toRadians(hue.toDouble())
        val sx = centerX + (cos(angle) * saturation * radius).toFloat()
        val sy = centerY + (sin(angle) * saturation * radius).toFloat()
        val r = 9f * resources.displayMetrics.density
        canvas.drawCircle(sx, sy, r, selectorShadowPaint)
        canvas.drawCircle(sx, sy, r, selectorPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                updateFromTouch(event.x, event.y)
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun updateFromTouch(x: Float, y: Float) {
        if (radius <= 0f) return
        val dx = (x - centerX).toDouble()
        val dy = (y - centerY).toDouble()
        val dist = sqrt(dx * dx + dy * dy)
        var degrees = Math.toDegrees(atan2(dy, dx))
        if (degrees < 0) degrees += 360.0
        hue = degrees.toFloat()
        saturation = (dist / radius).toFloat().coerceIn(0f, 1f)
        onColorChanged?.invoke(color)
        invalidate()
    }
}
