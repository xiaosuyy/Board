package com.board.ime.ui.panel

import android.content.Context
import android.graphics.Canvas
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Shader
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.View
import com.board.ime.ui.KeyboardTheme

/**
 * 固定尺寸的单图标按钮（「更多」里的收起按钮、剪贴板卡片的删除按钮）。
 * 图标来自 [PanelIconPainter]，因此与工具栏图标完全同源、同尺寸。
 */
internal class PanelIconSlot @JvmOverloads constructor(
    context: Context,
    private var icon: PanelIcon,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    var onSlotClick: (() -> Unit)? = null
        set(value) {
            field = value
            // 无点击动作的纯标记图标（固定/收藏徽标）不吞触摸、不进无障碍焦点；
            // 有动作的 ⋮/× 等可聚焦，TalkBack 双击走 performClick
            isClickable = value != null
            isFocusable = value != null
        }

    /**
     * 危险动作（编辑模式 × 删除等不可逆/破坏性动作）才设 true：
     * 长按后松手**不触发**，给犹豫后松手留反悔机会。
     * 普通动作（页眉返回/搜索/收起/编辑/下载…）默认 false：
     * 按住多久松手都触发，与系统按钮一致，不再长按吞点击。
     */
    var dangerousAction: Boolean = false

    private val painter = PanelIconPainter(resources)
    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private var iconColor: Int = 0
    private var pressedColor: Int = 0
    private var iconSizePx: Float = 0f
    private var pillRadiusPx: Float = 0f
    private var pressed = false
    private var downTimeMs = 0L
    private var highlighted = false
    private var capsuleSkin = false
    private var capsuleDark = false

    /** 悬浮模块圆形更多钮：按下整体缩放（与工具栏/候选栏圆钮一致） */
    var pressScaleEnabled = false

    /** 头像作为更多图标时替代 MORE 图标（与工具栏同一开关/同一图） */
    private var avatar: Bitmap? = null
    private val avatarPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val avatarMatrix = Matrix()
    // 头像 shader 按 bitmap 缓存复用，逐帧只更新 localMatrix 不分配
    private var avatarShader: BitmapShader? = null
    private var avatarShaderBitmap: Bitmap? = null

    fun setAvatar(bitmap: Bitmap?) {
        if (avatar === bitmap) return
        avatar = bitmap
        invalidate()
    }

    /** 图标可以中途换（例如收藏 / 取消收藏） */
    fun setIcon(icon: PanelIcon) {
        if (this.icon == icon) return
        this.icon = icon
        invalidate()
    }

    fun setTint(color: Int) {
        iconColor = color
        invalidate()
    }

    /**
     * 只改**图标的视觉尺寸**（点击区域仍由 layout 决定）。
     * 预览里的下载图标用它保持“很小”（约 17dp），不出现明显的大按钮。
     */
    fun setIconSize(px: Float) {
        if (iconSizePx == px) return
        iconSizePx = px
        invalidate()
    }

    /** 拖动经过时的高亮（与按下态同一套视觉，不引入新样式） */
    fun setHighlighted(value: Boolean) {
        if (highlighted == value) return
        highlighted = value
        invalidate()
    }

    /** 动画拦截触摸时清按下/高亮态，子项收不到 ACTION_CANCEL 也不残留 */
    fun clearPressedState() {
        pressed = false
        highlighted = false
        downTimeMs = 0L
        isPressed = false
        invalidate()
    }

    fun applyTheme(theme: KeyboardTheme, tint: Int = theme.iconColor) {
        iconColor = tint
        pressedColor = theme.panelSurfacePressed
        iconSizePx = theme.toolIconSize
        pillRadiusPx = theme.panelPillCornerRadius * 2f
        capsuleSkin = theme.toolbarCapsuleBackground != null
        painter.roundedIcons = capsuleSkin
        painter.glassIcons = theme.floatingModule
        painter.kittyMoreIcon = theme.useKittyMoreIcon
        painter.darkMode = theme.isDark
        capsuleDark = theme.isDark
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val save = if (pressScaleEnabled && pressed) {
            canvas.save().also {
                canvas.scale(0.92f, 0.92f, width / 2f, height / 2f)
            }
        } else -1
        // Liquid Glass：静止时一层极淡的圆形玻璃底，按下 / 高亮时换按下色圆角底
        if (pressed || highlighted) {
            pillPaint.color = pressedColor
            // 胶囊皮肤：按下底收进白胶囊面内，不溢出顶部白背景
            val insetY = if (capsuleSkin) 7f * resources.displayMetrics.density else 0f
            canvas.drawRoundRect(
                0f,
                insetY,
                width.toFloat(),
                height.toFloat() - insetY,
                pillRadiusPx,
                pillRadiusPx,
                pillPaint,
            )
        }
        // iOS 预测栏的图标静止时没有底圈：只在按下 / 高亮时才出现底色
        // 粉白胶囊：图标浮起投影（按下/高亮时收近）
        if (capsuleSkin) {
            val dy = (if (pressed || highlighted) 0.5f else 1.2f) *
                resources.displayMetrics.density
            val shadowColor = if (capsuleDark) {
                android.graphics.Color.argb(110, 0, 0, 0)
            } else {
                android.graphics.Color.argb(42, 110, 70, 90)
            }
            painter.draw(canvas, width / 2f, height / 2f + dy, iconSizePx, icon, shadowColor)
        }
        val bmp = avatar
        if (icon == PanelIcon.MORE && bmp != null) {
            val diameter = minOf(iconSizePx * 1.3f, width * 0.66f)
            if (diameter > 0f) {
                val shader = if (avatarShaderBitmap === bmp && avatarShader != null) {
                    avatarShader!!
                } else {
                    BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).also {
                        avatarShader = it
                        avatarShaderBitmap = bmp
                    }
                }
                val scale = maxOf(diameter / bmp.width, diameter / bmp.height)
                avatarMatrix.reset()
                avatarMatrix.setScale(scale, scale)
                avatarMatrix.postTranslate(
                    width / 2f - bmp.width * scale / 2f,
                    height / 2f - bmp.height * scale / 2f,
                )
                shader.setLocalMatrix(avatarMatrix)
                avatarPaint.shader = shader
                canvas.drawCircle(width / 2f, height / 2f, diameter / 2f, avatarPaint)
                avatarPaint.shader = null
            }
        } else {
            painter.draw(canvas, width / 2f, height / 2f, iconSizePx, icon, iconColor)
        }
        if (save >= 0) canvas.restoreToCount(save)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        // 纯标记（无 onSlotClick）：不消费，事件落到父卡片（点徽标 = 点卡片）
        if (onSlotClick == null) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pressed = true
                downTimeMs = event.downTime
                invalidate()
            }

            MotionEvent.ACTION_MOVE -> {
                // 滑出按钮范围即取消按下态，滑回也不恢复（与系统按钮一致）
                if (pressed && (event.x < 0 || event.y < 0 || event.x > width || event.y > height)) {
                    pressed = false
                    invalidate()
                }
            }

            MotionEvent.ACTION_UP -> {
                val wasPressed = pressed
                pressed = false
                invalidate()
                // 普通动作长按松手照常触发（返回/搜索/收起按住不放手不该吞点击）；
                // 只有危险动作保留「长按松手不触发」的反悔保护
                if (PanelIconSlotLogic.shouldTriggerClick(
                        dangerousAction = dangerousAction,
                        wasPressed = wasPressed,
                        pressedDurationMs = event.eventTime - downTimeMs,
                        longPressTimeoutMs = ViewConfiguration.getLongPressTimeout().toLong(),
                        inside = event.x >= 0 && event.y >= 0 &&
                            event.x <= width && event.y <= height,
                    )
                ) {
                    performClick()
                }
            }

            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_OUTSIDE -> {
                pressed = false
                invalidate()
            }
        }
        return true
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility != VISIBLE && pressed) {
            pressed = false
            invalidate()
        }
    }

    override fun onDetachedFromWindow() {
        // detach 时清掉按下态，避免重挂后残留高亮/误判长按时长
        pressed = false
        downTimeMs = 0L
        super.onDetachedFromWindow()
    }

    /**
     * 与 [onSlotClick] 互斥：外部 setOnClickListener 一律忽略（传 null 清理无害），
     * 保证 performClick 只走 onSlotClick 一条路径，不会双触发。
     * isClickable/isFocusable 由 onSlotClick 的 setter 统一管理。
     */
    override fun setOnClickListener(listener: OnClickListener?) {
        // 故意不调用 super：不保存监听器
    }

    override fun performClick(): Boolean {
        // super 只发无障碍事件；OnClickListener 已被上面屏蔽，不会与 onSlotClick 双触发
        super.performClick()
        onSlotClick?.invoke()
        return true
    }
}

/** PanelIconSlot 点击判定的纯逻辑（JVM 单测覆盖） */
internal object PanelIconSlotLogic {

    /**
     * 松手是否触发点击：
     * - 必须仍在按下态（未滑出）且松手点在按钮内；
     * - 普通动作不看按压时长，长按松手照常触发；
     * - 危险动作按压达到长按阈值后松手不触发（反悔保护）。
     */
    fun shouldTriggerClick(
        dangerousAction: Boolean,
        wasPressed: Boolean,
        pressedDurationMs: Long,
        longPressTimeoutMs: Long,
        inside: Boolean,
    ): Boolean {
        if (!wasPressed || !inside) return false
        if (dangerousAction && pressedDurationMs >= longPressTimeoutMs) return false
        return true
    }
}
