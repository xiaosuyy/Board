package com.board.ime.ui.panel

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import com.board.ime.ui.CapsuleFont
import com.board.ime.ui.KeyboardTheme

/**
 * 「更多」/ v+空格 快捷面板里的单个功能入口：小图标 + 简短文字，整块垂直居中。
 *
 * 支持长按拖动（只有「更多」会用到；快捷面板不注入拖动回调即可）。
 */
internal class ToolItemView @JvmOverloads constructor(
    context: Context,
    private val icon: PanelIcon,
    private val label: String,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    var onItemClick: (() -> Unit)? = null

    init {
        // 图标 + 文字自绘，TalkBack 读标签而不是无名按钮
        contentDescription = label
        isClickable = true
        isFocusable = true
    }

    /** 开关型工具的开启态：图标与文字用强调色 */
    var active: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }
    var onDragStart: ((Int, Float, Float) -> Unit)? = null
    var onDragMove: ((Int, Float, Float) -> Unit)? = null
    var onDragEnd: ((Int, Float, Float) -> Unit)? = null

    /** 拖动被系统取消（ACTION_CANCEL / OUTSIDE）：只清理状态，**不提交**排序 / 移动 */
    var onDragCancel: ((Int) -> Unit)? = null

    private val painter = PanelIconPainter(resources)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        textAlign = Paint.Align.CENTER
    }
    private val pressedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private var theme: KeyboardTheme = KeyboardTheme.from(
        context,
        com.board.ime.settings.ThemeMode.SYSTEM,
    )
    private var pressed = false
    private var dragging = false
    private var downX = 0f
    private var downY = 0f
    private var downRawX = 0f
    private var downRawY = 0f
    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val longPress = Runnable {
        if (!dragging && onDragStart != null) {
            dragging = true
            parent?.requestDisallowInterceptTouchEvent(true)
            onDragStart?.invoke(0, downRawX, downRawY)
            invalidate()
        }
    }

    fun applyTheme(theme: KeyboardTheme) {
        this.theme = theme
        painter.roundedIcons = theme.toolbarCapsuleBackground != null
        painter.glassIcons = theme.floatingModule
        textPaint.textSize = theme.moreLabelSize
        textPaint.typeface = CapsuleFont.resolve(
            context, theme.useHandwrittenFont, android.graphics.Typeface.DEFAULT, owner = this,
        ) {
            if (this.theme.useHandwrittenFont) {
                CapsuleFont.get(context)?.let { textPaint.typeface = it }
                invalidate()
            }
        }
        invalidate()
    }

    fun setDragging(value: Boolean) {
        if (dragging == value) return
        dragging = value
        invalidate()
    }

    /**
     * 动画拦截触摸时清子项状态：按下/长按计时/拖动态一并取消，
     * 不回调拖动取消（宿主已统一清理），避免拦截后子项收不到
     * ACTION_CANCEL 而残留高亮、或长按计时在动画中途触发拖动。
     */
    fun clearPressedState() {
        handler.removeCallbacks(longPress)
        pressed = false
        dragging = false
        activePointerId = MotionEvent.INVALID_POINTER_ID
        isPressed = false
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (pressed || dragging) {
            pressedPaint.color = theme.panelSurfacePressed
            // 粉白胶囊：按下底收进胶囊面内，不溢出白背景
            val insetY = if (theme.toolbarCapsuleBackground != null) {
                7f * resources.displayMetrics.density
            } else {
                0f
            }
            canvas.drawRoundRect(
                0f,
                insetY,
                width.toFloat(),
                height.toFloat() - insetY,
                theme.panelPillCornerRadius * 2f,
                theme.panelPillCornerRadius * 2f,
                pressedPaint,
            )
        }

        val color = if (active) theme.accent else theme.iconColor
        textPaint.color = color
        val alpha = 255

        val metrics = textPaint.fontMetrics
        val labelHeight = metrics.descent - metrics.ascent
        val gap = 2f * resources.displayMetrics.density
        val blockHeight = theme.moreIconSize + gap + labelHeight
        val blockTop = height / 2f - blockHeight / 2f

        // 粉白胶囊：图标+文字浮起投影（先偏移画投影色），按下/拖动时收近
        if (theme.toolbarCapsuleBackground != null) {
            val density = resources.displayMetrics.density
            val dy = (if (pressed || dragging) 0.5f else 1.2f) * density
            val shadowColor = if (theme.isDark) {
                android.graphics.Color.argb(110, 0, 0, 0)
            } else {
                android.graphics.Color.argb(42, 110, 70, 90)
            }
            painter.draw(
                canvas, width / 2f, blockTop + theme.moreIconSize / 2f + dy,
                theme.moreIconSize, icon, shadowColor,
            )
            textPaint.color = shadowColor
            canvas.drawText(
                label, width / 2f,
                blockTop + theme.moreIconSize + gap - metrics.ascent + dy,
                textPaint,
            )
            textPaint.color = color
        }
        painter.draw(
            canvas,
            width / 2f,
            blockTop + theme.moreIconSize / 2f,
            theme.moreIconSize,
            icon,
            withAlpha(color, alpha),
        )
        textPaint.alpha = alpha
        canvas.drawText(
            label,
            width / 2f,
            blockTop + theme.moreIconSize + gap - metrics.ascent,
            textPaint,
        )
        textPaint.alpha = 255
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        (color and 0x00FFFFFF) or (alpha shl 24)

    /** 主手指的屏幕坐标（第二根手指按下后 event.rawX 仍指 pointer 0，不能直接用） */
    private fun activeRawX(event: MotionEvent): Float {
        val index = event.findPointerIndex(activePointerId)
        return if (index >= 0) event.getX(index) + (event.rawX - event.x) else event.rawX
    }

    private fun activeRawY(event: MotionEvent): Float {
        val index = event.findPointerIndex(activePointerId)
        return if (index >= 0) event.getY(index) + (event.rawY - event.y) else event.rawY
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activePointerId = event.getPointerId(0)
                downX = event.x
                downY = event.y
                downRawX = event.rawX
                downRawY = event.rawY
                pressed = true
                invalidate()
                if (onDragStart != null) handler.postDelayed(longPress, LONG_PRESS_MS)
            }

            MotionEvent.ACTION_MOVE -> {
                if (dragging) {
                    onDragMove?.invoke(0, activeRawX(event), activeRawY(event))
                    return true
                }
                val moved = (event.x - downX) * (event.x - downX) + (event.y - downY) * (event.y - downY)
                if (moved > touchSlop * touchSlop) {
                    handler.removeCallbacks(longPress)
                    pressed = false
                    invalidate()
                    return true
                }
                val inside = event.x >= 0 && event.y >= 0 && event.x <= width && event.y <= height
                if (pressed != inside) {
                    pressed = inside
                    invalidate()
                }
            }

            MotionEvent.ACTION_POINTER_UP -> {
                // 第二根手指抬起不结束拖动；主手指抬起才算放下
                if (event.getPointerId(event.actionIndex) != activePointerId) return true
                handler.removeCallbacks(longPress)
                pressed = false
                if (dragging) {
                    dragging = false
                    onDragEnd?.invoke(0, activeRawX(event), activeRawY(event))
                }
                activePointerId = MotionEvent.INVALID_POINTER_ID
                invalidate()
                return true
            }

            MotionEvent.ACTION_UP -> {
                activePointerId = MotionEvent.INVALID_POINTER_ID
                handler.removeCallbacks(longPress)
                if (dragging) {
                    dragging = false
                    pressed = false
                    onDragEnd?.invoke(0, activeRawX(event), activeRawY(event))
                    invalidate()
                    return true
                }
                val inside = event.x >= 0 && event.y >= 0 && event.x <= width && event.y <= height
                pressed = false
                invalidate()
                if (inside) {
                    performClick()
                    onItemClick?.invoke()
                }
            }

            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_OUTSIDE -> {
                activePointerId = MotionEvent.INVALID_POINTER_ID
                handler.removeCallbacks(longPress)
                pressed = false
                if (dragging) {
                    dragging = false
                    // 取消不是放下：走 onDragCancel 只清理，不提交排序 / 移动
                    onDragCancel?.invoke(0)
                    invalidate()
                    return true
                }
                invalidate()
            }
        }
        return true
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility != VISIBLE) {
            // 面板切走时清长按计时/拖动态：否则隐藏期间长按触发、
            // 或重显时 dragging 残留把下一次触摸误判为拖动
            handler.removeCallbacks(longPress)
            pressed = false
            activePointerId = MotionEvent.INVALID_POINTER_ID
            if (dragging) {
                dragging = false
                onDragCancel?.invoke(0)
            }
            invalidate()
        }
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacks(longPress)
        // 清拖动态残留：重挂后不残留按压高亮，长按计时/主手指不指向旧手势；
        // 拖动中被摘下按取消处理（只清理、不提交排序），宿主已清拖动态时为无操作
        pressed = false
        activePointerId = MotionEvent.INVALID_POINTER_ID
        if (dragging) {
            dragging = false
            onDragCancel?.invoke(0)
        }
        invalidate()
        super.onDetachedFromWindow()
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private companion object {
        const val LONG_PRESS_MS = 350L
    }
}
