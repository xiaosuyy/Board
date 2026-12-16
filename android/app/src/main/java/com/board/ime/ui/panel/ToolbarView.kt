package com.board.ime.ui.panel

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import com.board.ime.profile.AvatarStore
import com.board.ime.settings.BoardPreferences
import com.board.ime.ui.KeyboardTheme
import kotlin.math.max

/**
 * 工具栏（TOOLBAR 状态）—— 顶部那条很薄的功能区域。
 *
 * ```
 * [更多]              [工具 n] … [工具 2] [工具 1] [收起键盘]
 * ```
 * - 高度 = [KeyboardTheme.topPanelHeight]，与其他状态完全相同（未改动）
 * - 结构按钮固定：最左「更多」、最右「收起键盘」
 * - [ToolId] 工具**从右往左**排列（列表第 1 个最靠右），**只显示图标**，不显示文字
 * - 图标统一来自 [PanelIconPainter]，20dp、黑/白/灰 + 少量蓝色强调，无渐变/发光
 *
 * 交互：
 * - 点击 → [onToolClick]
 * - **长按后拖动** → 在工具栏内排序（[onReorder]）；拖出工具区（向左越过「更多」或拖到
 *   工具栏外）→ 移入「更多」（[onMoveToMore]）
 */
class ToolbarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    enum class Action {
        /** 收起键盘（调用系统的隐藏输入法，不模拟返回键） */
        COLLAPSE_KEYBOARD,

        /** 展开「更多」（在同一个 TopPanel 区域内替换工具栏） */
        OPEN_MORE,
    }

    /** 结构按钮点击 */
    var onAction: ((Action) -> Unit)? = null

    /** 工具点击（行为与「更多」里一致） */
    var onToolClick: ((ToolId) -> Unit)? = null

    /** 工具栏内部排序：把 [from] 位置的工具移动到 [to] */
    var onReorder: ((Int, Int) -> Unit)? = null

    /** 把工具移入「更多」（含被拖出工具栏的情况） */
    var onMoveToMore: ((ToolId) -> Unit)? = null

    private var theme: KeyboardTheme = KeyboardTheme.from(
        context,
        com.board.ime.settings.ThemeMode.SYSTEM,
    )

    private val painter = PanelIconPainter(resources)
    private var pressed: Action? = null

    /** 用户头像：开关打开且设置过才替换最左侧「更多」的图标（默认关） */
    private var avatar: Bitmap? = null
    private var avatarAsMoreIcon = false
    private val avatarPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val avatarRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density
        alpha = 48
    }
    private val avatarMatrix = Matrix()
    private var avatarShader: BitmapShader? = null
    private var avatarShaderBitmap: Bitmap? = null

    private val preferences by lazy { BoardPreferences(context.applicationContext) }

    /**
     * 头像换了（设置里选图 / 同步拉取）就重新读文件；未变化时命中 AvatarStore 的缓存。
     * 「登录头像作为更多图标」开关改动同样即时重绘（设置页预览与真键盘共用本视图）。
     */
    private val avatarListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            AvatarStore.KEY_AVATAR_UPDATED_AT -> refreshAvatar()
            preferences.avatarAsMoreIconKey -> {
                avatarAsMoreIcon = preferences.avatarAsMoreIcon
                invalidate()
            }
        }
    }

    /**
     * 简洁模式：待机时只显示低调「更多」出口 + 最右「收起键盘」，隐藏工具。
     * 更多必须保留：日语 / 九键 / 密码英文下没有 v+空格工具箱，
     * 隐藏更多等于简洁模式自锁、键盘内无路退出。
     */
    private var minimal = false

    /** 当前布局（列表顺序 = 从右往左） */
    private var tools: List<ToolId> = emptyList()

    /** 处于开启态的开关型工具（简繁 / 简洁）：图标用强调色表示已开启 */
    private var activeTools: Set<ToolId> = emptySet()

    fun setActiveTools(active: Set<ToolId>) {
        if (activeTools == active) return
        activeTools = active
        invalidate()
    }

    /** 真正排得下的那部分（宽屏放不下时只画前缀，索引与 [tools] 一一对应） */
    private var laidOut: List<ToolId> = emptyList()

    private val fixedActions = ArrayList<Action>()
    private val fixedBounds = ArrayList<RectF>()
    private val toolBounds = ArrayList<RectF>()
    private val iconRect = RectF()
    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val capsuleRect = RectF()
    private val dragPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private var pressedTool = -1

    // ---- 拖动状态 ----
    private var dragIndex = -1
    private var dragTarget = -1

    // 边拖边变：其他工具的实时让位偏移（px），目标变化时 150ms 动画滑动
    private var shiftOffsets = FloatArray(0)
    private var shiftAnimator: android.animation.ValueAnimator? = null
    private var returningTool: ToolId? = null
    private var returnX = 0f
    private var returnY = 0f
    private var dragX = 0f
    private var dragY = 0f
    private var downX = 0f
    private var downY = 0f
    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val longPress = Runnable { beginDrag() }

    fun applyTheme(theme: KeyboardTheme) {
        // 主题切换会改变悬浮/非悬浮布局骨架：旧热区必须立即作废重建，
        // 否则尺寸不变时 onSizeChanged 不触发，点位仍按上一皮肤走
        cancelDrag(animateReturn = false)
        iconRevealAnimator?.cancel()
        iconReveal = 1f
        pressed = null
        pressedTool = -1
        this.theme = theme
        painter.roundedIcons = theme.toolbarCapsuleBackground != null
        painter.glassIcons = theme.floatingModule
        painter.kittyMoreIcon = theme.useKittyMoreIcon
        painter.darkMode = theme.isDark
        setBackgroundColor(Color.TRANSPARENT)
        rebuildBounds()
        requestLayout()
        invalidate()
    }

    /** 由布局驱动：设置工具栏里的工具（列表第 1 个在最右） */
    fun setTools(list: List<ToolId>) {
        if (tools == list) return
        tools = list
        cancelDrag(animateReturn = false)
        rebuildBounds()
        invalidate()
    }

    /** 简洁模式：true 时待机只显示低调「更多」+「收起键盘」 */
    fun setMinimal(value: Boolean) {
        if (minimal == value) return
        minimal = value
        contentDescription = if (value) {
            "更多（简洁模式出口），收起键盘"
        } else {
            "更多，工具栏，收起键盘"
        }
        cancelDrag(animateReturn = false)
        rebuildBounds()
        invalidate()
    }

    init {
        // 自绘工具栏的无障碍描述（更多图标本身没有 contentDescription）
        contentDescription = "更多，工具栏，收起键盘"
    }

    /** 图标淡入进度（收窄落位时表面不动、只淡入剪切板/收起图标） */
    private var iconReveal = 1f
    private var iconRevealAnimator: android.animation.ValueAnimator? = null

    fun playIconReveal() {
        iconRevealAnimator?.cancel()
        if (!android.animation.ValueAnimator.areAnimatorsEnabled()) {
            iconReveal = 1f
            invalidate()
            return
        }
        iconRevealAnimator = android.animation.ValueAnimator.ofFloat(0.25f, 1f).apply {
            duration = 200L
            interpolator = android.view.animation.PathInterpolator(0.65f, 0f, 0.35f, 1f)
            addUpdateListener {
                iconReveal = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    /** 立即显示图标（resetToIdle 打断收窄/淡入时不留半透明图标） */
    fun resetIconReveal() {
        iconRevealAnimator?.cancel()
        iconRevealAnimator = null
        iconReveal = 1f
        invalidate()
    }

    fun desiredHeight(): Int = theme.topPanelHeight

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(
            resolveSize(suggestedMinimumWidth, widthMeasureSpec),
            resolveSize(desiredHeight(), heightMeasureSpec),
        )
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (oldw > 0 && (w != oldw || h != oldh)) {
            // 尺寸变化热区/拖动槽位失效：清拖动态与按下态后重建
            cancelDrag(animateReturn = false)
            pressed = null
            pressedTool = -1
        }
        rebuildBounds()
    }

    /**
     * 实际热区边长：工具多时按可用宽度等比收窄，保证 6 个工具在窄屏
     * （360dp）也全部排得下，不再静默丢掉最后一个。
     * 总宽 = 2×side + (tools+2)×hit + (tools+1)×gap。
     */
    private fun effectiveHitSize(): Float {
        val nominal = theme.toolHitSize.toFloat()
        if (width <= 0 || minimal || tools.isEmpty()) return nominal
        if (theme.floatingModule) {
            // 悬浮模块：更多在左侧圆钮，主条内只有工具 + 收起；
            // 热区按主条可用宽收窄，工具再多也不压圆钮/间距、不静默丢弃
            val density = resources.displayMetrics.density
            val mainWidth = FloatingModuleGeometry.mainBarRightPx(
                width.toFloat(), height.toFloat(), density,
            ) - FloatingModuleGeometry.mainBarLeftPx(
                width.toFloat(), height.toFloat(), density,
            )
            val available = mainWidth - 2f * theme.toolSidePadding -
                tools.size * theme.spaceXs.toFloat()
            return minOf(nominal, available / (tools.size + 1)).coerceAtLeast(1f)
        }
        val slots = tools.size + 2
        val gaps = (tools.size + 1) * theme.spaceXs.toFloat()
        val available = width - 2f * theme.toolSidePadding - gaps
        return minOf(nominal, available / slots).coerceAtLeast(1f)
    }

    private fun hitTop(hit: Float): Float {
        val rowHeight = theme.toolRowHeight.toFloat()
        val top = (height - rowHeight) / 2f
        return top + (rowHeight - hit) / 2f
    }

    /** 工具区左边界：左边留给「更多」（悬浮模块更多在左侧圆钮，工具从主条左缘内排） */
    private fun toolLeftLimit(): Float =
        if (theme.floatingModule) {
            FloatingModuleGeometry.mainBarLeftPx(
                width.toFloat(), height.toFloat(), resources.displayMetrics.density,
            ) + theme.toolSidePadding.toFloat()
        } else {
            theme.toolSidePadding + effectiveHitSize() + theme.spaceXs.toFloat()
        }

    /**
     * 待机窄胶囊左缘：无输入且未打开更多时，背景胶囊只在右侧大致
     * 包裹工具（默认剪切板）+ 收起图标，不展开满宽。输入展开/融合
     * 动画以此为起步左缘，与待机画面严格对齐、无跳变。
     */
    fun idleCapsuleLeftPx(): Float {
        val density = resources.displayMetrics.density
        if (!theme.floatingModule || width <= 0 || height <= 0) {
            return FloatingModuleGeometry.mainBarLeftPx(
                width.toFloat(), height.toFloat(), density,
            )
        }
        val toolCount = if (minimal) 0 else tools.size
        return FloatingModuleGeometry.idleBarLeftPx(
            widthPx = width.toFloat(),
            panelHeightPx = height.toFloat(),
            density = density,
            toolCount = toolCount,
            hitPx = effectiveHitSize(),
            sidePaddingPx = theme.toolSidePadding.toFloat(),
            gapPx = theme.spaceXs.toFloat(),
        )
    }

    private fun rebuildBounds() {
        fixedActions.clear()
        fixedBounds.clear()
        toolBounds.clear()
        laidOut = emptyList()
        if (width <= 0 || height <= 0) return

        val hit = effectiveHitSize()
        val top = hitTop(hit)
        val bottom = top + hit
        val side = theme.toolSidePadding.toFloat()
        val gap = theme.spaceXs.toFloat()

        // 悬浮模块：左侧圆形「更多」底座与主条（工具 + 收起）分离，
        // 中间留明显间距；更多热区就是圆钮本身，工具不进圆钮区
        if (theme.floatingModule) {
            val density = resources.displayMetrics.density
            val circleLeft = FloatingModuleGeometry.circleLeftPx(
                width.toFloat(), height.toFloat(), density,
            )
            val circleD = FloatingModuleGeometry.circleDiameterPx(height.toFloat(), density)
            val insetY = FloatingModuleGeometry.INSET_Y_DP * density
            fixedActions += Action.OPEN_MORE
            fixedBounds += RectF(circleLeft, insetY, circleLeft + circleD, height - insetY)
            val mainRight = FloatingModuleGeometry.mainBarRightPx(
                width.toFloat(), height.toFloat(), density,
            )
            val collapseLeft = mainRight - side - hit
            // 热区 y 钳在模块 inset 内：热区高大于模块高时不溢出
            // 胶囊上下缘（点到模块外空白也触发），中心仍与模块对齐
            val hitTopClamped = maxOf(top, insetY)
            val hitBottomClamped = minOf(bottom, height - insetY)
            fixedActions += Action.COLLAPSE_KEYBOARD
            fixedBounds += RectF(
                collapseLeft, hitTopClamped, collapseLeft + hit, hitBottomClamped,
            )
            if (!minimal) {
                val visible = ArrayList<ToolId>(tools.size)
                var x = collapseLeft - hit - gap
                val leftLimit = toolLeftLimit()
                tools.forEach { tool ->
                    // epsilon 容差：等比收窄的浮点误差会让最后一个
                    // 工具差零点几 px 被误判放不下而静默丢弃
                    if (x >= leftLimit - BOUNDS_EPSILON_PX) {
                        toolBounds += RectF(
                            x, hitTopClamped, x + hit, hitBottomClamped,
                        )
                        visible += tool
                        x -= hit + gap
                    }
                }
                laidOut = visible
            }
            return
        }

        // 简洁模式：保留低调「更多」出口（左）+「收起键盘」（右），只隐藏工具
        if (minimal) {
            fixedActions += Action.OPEN_MORE
            fixedBounds += RectF(side, top, side + hit, bottom)
            val right = width - side - hit
            fixedActions += Action.COLLAPSE_KEYBOARD
            fixedBounds += RectF(right, top, right + hit, bottom)
            return
        }

        // 最左：更多
        fixedActions += Action.OPEN_MORE
        fixedBounds += RectF(side, top, side + hit, bottom)

        // 最右：收起键盘
        val right = width - side - hit
        fixedActions += Action.COLLAPSE_KEYBOARD
        fixedBounds += RectF(right, top, right + hit, bottom)

        // 工具：从右往左（第 1 个紧挨「收起键盘」左侧；切换键盘也是普通工具，可拖动 / 移入更多）
        val leftLimit = toolLeftLimit()
        val visible = ArrayList<ToolId>(tools.size)
        var x = right - hit - gap
        tools.forEach { tool ->
            if (x >= leftLimit - BOUNDS_EPSILON_PX) {
                toolBounds += RectF(x, top, x + hit, bottom)
                visible += tool
                x -= hit + gap
            }
        }
        laidOut = visible
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        // 粉白胶囊等皮肤：整条工具栏是一条立体白色胶囊（分层柔影 +
        // 底部厚度侧壁 + 顶部高光），与键帽同一套高度语言
        // 悬浮胶囊：任意皮肤都画分离模块（面色由皮肤派生）；非悬浮
        // 只有胶囊皮肤画整条胶囊条，其它皮肤顶栏透明落在托盘上
        if (theme.floatingModule) {
            drawCapsuleBar(canvas, theme.floatingModuleSurface)
        } else {
            theme.toolbarCapsuleBackground?.let { capsuleColor ->
                drawCapsuleBar(canvas, capsuleColor)
            }
        }

        // 收窄落位图标淡入：只淡图标层，胶囊表面保持不动不闪
        val iconLayer = if (iconReveal < 1f) {
            canvas.saveLayerAlpha(null, (iconReveal * 255f).toInt())
        } else {
            -1
        }

        // 结构按钮
        for (index in fixedActions.indices) {
            val action = fixedActions[index]
            val rect = fixedBounds[index]
            // iOS 式：静止时图标无底圈，按下时才出现圆形底色
            // （悬浮模块的圆形更多钮按下只缩放底座，不叠底圈）
            if (pressed == action && !(theme.floatingModule && action == Action.OPEN_MORE)) {
                pillPaint.color = theme.panelSurfacePressed
                canvas.drawCircle(
                    rect.centerX(), rect.centerY(),
                    minOf(rect.width(), rect.height()) / 2f - 3f * resources.displayMetrics.density,
                    pillPaint,
                )
            }
            val icon = when (action) {
                Action.COLLAPSE_KEYBOARD -> PanelIcon.KEYBOARD_HIDE
                Action.OPEN_MORE -> PanelIcon.MORE
            }
            // 「登录头像作为更多图标」开关（默认关）优先：开且有头像时头像替代
            // （含粉白胶囊的形象图）；关则粉白显示形象图、其它主题默认 B 图标
            if (action == Action.OPEN_MORE && avatarAsMoreIcon && avatar != null) {
                drawAvatar(canvas, rect)
            } else {
                // 窄屏热区收窄时形象图同步收小，不压到相邻工具/胶囊缘
                val iconSize = if (icon == PanelIcon.MORE) {
                    val base = minOf(theme.toolIconSize, effectiveHitSize() * 0.62f)
                    // 悬浮圆钮按下：图标随底座一起缩到 88%
                    if (theme.floatingModule && pressed == action) base * 0.88f else base
                } else theme.toolIconSize
                // 简洁模式的更多出口低调显示（降透明度），但热区不变、随时可退
                val iconColor = if (minimal && action == Action.OPEN_MORE) {
                    android.graphics.Color.argb(
                        (android.graphics.Color.alpha(theme.iconColor) * 0.45f).toInt(),
                        android.graphics.Color.red(theme.iconColor),
                        android.graphics.Color.green(theme.iconColor),
                        android.graphics.Color.blue(theme.iconColor),
                    )
                } else {
                    theme.iconColor
                }
                drawToolIcon(canvas, rect.centerX(), rect.centerY(), iconSize, icon, iconColor, pressed = pressed == action)
            }
        }

        // 工具（只画图标）
        for (index in toolBounds.indices) {
            val rect = toolBounds[index]
            val tool = laidOut.getOrNull(index) ?: continue
            if (dragIndex == index) continue // 被拖起来的那个单独画
            val shiftX = shiftOffsets.getOrElse(index) { 0f }
            // iOS 式：静止时图标无底圈，按下时才出现圆形底色
            if (pressedTool == index) {
                pillPaint.color = theme.panelSurfacePressed
                canvas.drawCircle(
                    rect.centerX() + shiftX, rect.centerY(),
                    minOf(rect.width(), rect.height()) / 2f - 3f * resources.displayMetrics.density,
                    pillPaint,
                )
            }
            drawToolIcon(
                canvas, rect.centerX() + shiftX, rect.centerY(), theme.toolIconSize, tool.icon,
                if (tool in activeTools) theme.accent else theme.iconColor,
                pressed = pressedTool == index,
            )
        }

        // 取消后滑回原位的图标
        returningTool?.let { tool ->
            dragPaint.color = theme.panelSurfacePressed
            dragPaint.alpha = 255
            canvas.drawCircle(returnX, returnY, theme.toolIconSize * 0.85f, dragPaint)
            drawToolIcon(
                canvas, returnX, returnY, theme.toolIconSize * 1.1f, tool.icon,
                if (tool in activeTools) theme.accent else theme.iconColor,
            )
        }

        // 拖动反馈：其他工具已实时让位（shiftOffsets），被拖图标跟手指走，
        // 放大 1.1 + 圆形底色作阴影/高亮
        if (dragIndex >= 0) {
            val tool = laidOut.getOrNull(dragIndex)
            if (tool != null) {
                dragPaint.color = theme.panelSurfacePressed
                dragPaint.alpha = 255
                canvas.drawCircle(
                    dragX, dragY,
                    theme.toolIconSize * 0.85f,
                    dragPaint,
                )
                drawToolIcon(
                    canvas, dragX, dragY, theme.toolIconSize * 1.1f, tool.icon,
                    if (tool in activeTools) theme.accent else theme.iconColor,
                )
            }
        }
        if (iconLayer >= 0) canvas.restoreToCount(iconLayer)
    }


    /** 粉白胶囊工具栏条：立体胶囊面（柔影 + 厚度侧壁 + 顶部高光） */
    private fun drawCapsuleBar(canvas: Canvas, capsuleColor: Int) {
        val density = resources.displayMetrics.density
        val insetX = 8f * density
        val insetY = 5f * density
        if (theme.floatingModule) {
            // 分离悬浮：左侧圆形底座独立成块；待机主条是靠右窄胶囊，
            // 只包裹工具 + 收起，不展开满宽。输入时由候选栏从此左缘
            // 丝滑展开，点更多时两模块从此位置融合。
            val mainLeft = idleCapsuleLeftPx()
            capsuleRect.set(mainLeft, insetY, width - insetX, height - insetY)
            com.board.ime.ui.CapsuleSurface.draw(
                canvas, capsuleRect, capsuleRect.height() / 2f,
                capsuleColor, theme.isDark, density, glass = theme.floatingModule,
            )
            val circleLeft = FloatingModuleGeometry.circleLeftPx(
                width.toFloat(), height.toFloat(), density,
            )
            val circleD = FloatingModuleGeometry.circleDiameterPx(height.toFloat(), density)
            // 按下缩放反馈：圆钮整体缩到 92%（图标同步，见 onDraw）
            val scale = if (pressed == Action.OPEN_MORE) 0.92f else 1f
            val shrink = circleD * (1f - scale) / 2f
            capsuleRect.set(
                circleLeft + shrink, insetY + shrink,
                circleLeft + circleD - shrink, height - insetY - shrink,
            )
            com.board.ime.ui.CapsuleSurface.draw(
                canvas, capsuleRect, capsuleRect.height() / 2f,
                capsuleColor, theme.isDark, density, glass = theme.floatingModule,
            )
            return
        }
        capsuleRect.set(insetX, insetY, width - insetX, height - insetY)
        com.board.ime.ui.CapsuleSurface.draw(
            canvas, capsuleRect, capsuleRect.height() / 2f,
            capsuleColor, theme.isDark, density, glass = theme.floatingModule,
        )
    }

    /**
     * 工具栏图标（粉白胶囊时带浮起投影：先偏移画投影色再画正色；
     * 按下/拖动时投影收近）。其它主题直接画。
     */
    private fun drawToolIcon(
        canvas: Canvas,
        centerX: Float,
        centerY: Float,
        size: Float,
        icon: PanelIcon,
        color: Int,
        pressed: Boolean = false,
    ) {
        if (theme.toolbarCapsuleBackground != null) {
            val density = resources.displayMetrics.density
            val shadowColor = if (theme.isDark) {
                Color.argb(110, 0, 0, 0)
            } else {
                Color.argb(42, 110, 70, 90)
            }
            val dy = (if (pressed) 0.5f else 1.2f) * density
            painter.draw(canvas, centerX, centerY + dy, size, icon, shadowColor)
        }
        painter.draw(canvas, centerX, centerY, size, icon, color)
    }

    // ---------------------------------------------------------------- 触摸

    override fun onTouchEvent(event: MotionEvent): Boolean {
        // 多指：第二根手指不干扰；主手指抬起（还有其他手指按着）按放下处理
        if (event.actionMasked == MotionEvent.ACTION_POINTER_DOWN) return true
        if (event.actionMasked == MotionEvent.ACTION_POINTER_UP) {
            if (event.getPointerId(event.actionIndex) != activePointerId) return true
            handler.removeCallbacks(longPress)
            if (dragIndex >= 0) {
                dragX = event.x
                dragY = event.y
                dragTarget = targetIndexFor(event.x)
                commitDrag()
                cancelDrag()
            }
            pressed = null
            pressedTool = -1
            activePointerId = MotionEvent.INVALID_POINTER_ID
            invalidate()
            return true
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activePointerId = event.getPointerId(0)
                downX = event.x
                downY = event.y
                dragX = event.x
                dragY = event.y
                val toolIndex = findToolIndex(event.x, event.y)
                if (toolIndex >= 0) {
                    pressedTool = toolIndex
                    pressed = null
                    handler.postDelayed(longPress, LONG_PRESS_MS)
                } else {
                    pressed = findAction(event.x, event.y)
                }
                invalidate()
            }

            MotionEvent.ACTION_MOVE -> {
                dragX = event.x
                dragY = event.y
                if (dragIndex >= 0) {
                    val target = targetIndexFor(event.x)
                    if (target != dragTarget) {
                        dragTarget = target
                        animateShifts()
                    }
                    invalidate()
                    return true
                }
                val moved = (event.x - downX) * (event.x - downX) + (event.y - downY) * (event.y - downY)
                if (moved > touchSlop * touchSlop) {
                    handler.removeCallbacks(longPress)
                    if (pressedTool >= 0) {
                        pressedTool = -1
                        invalidate()
                    }
                }
                // 只取消不获取：从工具/空白处滑到结构按钮上松手不触发
                // （与 ToolItemView/PanelIconSlot 的按下语义一致）
                if (pressed != null && findAction(event.x, event.y) != pressed) {
                    pressed = null
                    invalidate()
                }
            }

            MotionEvent.ACTION_UP -> {
                activePointerId = MotionEvent.INVALID_POINTER_ID
                handler.removeCallbacks(longPress)
                if (dragIndex >= 0) {
                    dragX = event.x
                    dragY = event.y
                    dragTarget = targetIndexFor(event.x)
                    commitDrag()
                    cancelDrag()
                    invalidate()
                    return true
                }
                val toolIndex = findToolIndex(event.x, event.y)
                val wasTool = pressedTool
                val wasPressed = pressed
                pressedTool = -1
                pressed = null
                invalidate()
                if (toolIndex >= 0 && toolIndex == wasTool) {
                    performClick()
                    laidOut.getOrNull(toolIndex)?.let { onToolClick?.invoke(it) }
                } else {
                    val action = findAction(event.x, event.y)
                    if (action != null && action == wasPressed) {
                        performClick()
                        onAction?.invoke(action)
                    }
                }
            }

            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_OUTSIDE -> {
                cancelDrag()
                pressed = null
                pressedTool = -1
                invalidate()
            }
        }
        return true
    }

    private fun beginDrag() {
        if (pressedTool < 0) return
        dragIndex = pressedTool
        dragTarget = pressedTool
        shiftOffsets = FloatArray(toolBounds.size)
        parent?.requestDisallowInterceptTouchEvent(true)
        pressedTool = -1
        // 用手指当前位置起拖（长按前在 slop 内移动过时不跳回按下点）
        // dragX/dragY 已由 ACTION_MOVE 持续更新
        if (dragX == 0f && dragY == 0f) {
            dragX = downX
            dragY = downY
        }
        performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        invalidate()
    }

    private fun commitDrag() {
        val tool = laidOut.getOrNull(dragIndex) ?: return
        // 悬浮模块：拖到左侧圆形更多钮/间距上（或拖出面板）= 移入更多；
        // 其余皮肤拖出左界/面板 = 移入更多
        val inside = if (theme.floatingModule) {
            // 拖出待机窄胶囊左缘（向左越过胶囊/压圆钮）= 移入更多
            dragY >= 0f && dragY <= height &&
                dragX >= idleCapsuleLeftPx() && dragX <= width
        } else {
            dragY >= 0f && dragY <= height && dragX >= toolLeftLimit()
        }
        if (inside) {
            // dragTarget 是「移除前」的插入点（计数包含被拖工具自己，见 targetIndexFor），
            // 而 ToolLayout.reorderToolbar 的 to 是「移除后」的下标：
            // 向左拖（target > index）必须减一，否则落点永远多偏一位
            // （拖到 B、C 之间会落到 C 左边）。向右拖计数不含自己，无需修正。
            val to = if (dragTarget > dragIndex) dragTarget - 1 else dragTarget
            if (to != dragIndex) onReorder?.invoke(dragIndex, to)
        } else {
            onMoveToMore?.invoke(tool)
        }
    }

    private fun cancelDrag(animateReturn: Boolean = true) {
        handler.removeCallbacks(longPress)
        if (!animateReturn) {
            // setTools/setMinimal/detach 打断：连同已在跑的滑回动画一起清，
            // 否则旧 returningTool/shiftOffsets 会画到新布局上
            shiftAnimator?.cancel()
            shiftAnimator = null
            returningTool = null
            shiftOffsets = FloatArray(0)
        }
        if (dragIndex >= 0) {
            // 取消/落位后：让位偏移动画回零（落位时数据已重建，偏移回零即新位置）
            val from = shiftOffsets.copyOf()
            val fromX = dragX
            val fromY = dragY
            val home = toolBounds.getOrNull(dragIndex)
            val returningToolCapture = laidOut.getOrNull(dragIndex)
            dragIndex = -1
            dragTarget = -1
            shiftAnimator?.cancel()
            if (animateReturn && home != null && (from.any { it != 0f } || fromX != home.centerX())) {
                // 被拖图标滑回原位期间单独绘制
                returningTool = returningToolCapture
                shiftAnimator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 180
                    interpolator = android.view.animation.DecelerateInterpolator(1.4f)
                    addUpdateListener { anim ->
                        val f = anim.animatedValue as Float
                        shiftOffsets = FloatArray(from.size) { from[it] * (1f - f) }
                        returnX = fromX + (home.centerX() - fromX) * f
                        returnY = fromY + (home.centerY() - fromY) * f
                        if (f >= 1f) returningTool = null
                        invalidate()
                    }
                    start()
                }
            } else {
                shiftOffsets = FloatArray(0)
            }
            invalidate()
        }
    }

    /** 其他工具实时让位：按「移除被拖项、插入目标位」后的视觉槽位计算偏移并动画 */
    private fun animateShifts() {
        if (dragIndex < 0 || toolBounds.isEmpty()) return
        val to = if (dragTarget > dragIndex) dragTarget - 1 else dragTarget
        val targetOffsets = FloatArray(toolBounds.size)
        var slot = 0
        for (i in toolBounds.indices) {
            if (i == dragIndex) continue
            if (slot == to) slot++
            targetOffsets[i] = toolBounds[slot].left - toolBounds[i].left
            slot++
        }
        val from = shiftOffsets.copyOf()
        if (from.size != targetOffsets.size) {
            shiftOffsets = targetOffsets
            invalidate()
            return
        }
        shiftAnimator?.cancel()
        shiftAnimator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 180
            interpolator = android.view.animation.DecelerateInterpolator(1.4f)
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                shiftOffsets = FloatArray(from.size) { from[it] + (targetOffsets[it] - from[it]) * f }
                invalidate()
            }
            start()
        }
    }

    /** 「更多」按钮：有头像时画成圆形头像（比图标略大，仍在 44dp 热区内） */
    private fun drawAvatar(canvas: Canvas, rect: RectF) {
        val bitmap = avatar ?: return
        val diameter = minOf(theme.toolIconSize * 1.3f, rect.width() * 0.66f)
        if (diameter <= 0f) return
        val radius = diameter / 2f
        val centerX = rect.centerX()
        val centerY = rect.centerY()
        val shader = if (avatarShaderBitmap === bitmap && avatarShader != null) {
            avatarShader!!
        } else {
            BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).also {
                avatarShader = it
                avatarShaderBitmap = bitmap
            }
        }
        val scale = max(diameter / bitmap.width, diameter / bitmap.height)
        avatarMatrix.reset()
        avatarMatrix.setScale(scale, scale)
        avatarMatrix.postTranslate(
            centerX - bitmap.width * scale / 2f,
            centerY - bitmap.height * scale / 2f,
        )
        shader.setLocalMatrix(avatarMatrix)
        if (theme.toolbarCapsuleBackground != null) {
            pillPaint.color = if (theme.isDark) {
                Color.argb(70, 0, 0, 0)
            } else {
                Color.argb(36, 110, 70, 90)
            }
            canvas.drawCircle(
                centerX, centerY + 1.2f * resources.displayMetrics.density, radius, pillPaint,
            )
        }
        avatarPaint.shader = shader
        canvas.drawCircle(centerX, centerY, radius, avatarPaint)
        avatarRingPaint.color = theme.iconColor
        canvas.drawCircle(centerX, centerY, radius - avatarRingPaint.strokeWidth / 2f, avatarRingPaint)
    }

    private fun refreshAvatar() {
        val bitmap = AvatarStore.loadBitmap(context.applicationContext)
        if (avatar === bitmap) return
        avatar = bitmap
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        preferences.registerListener(avatarListener)
        avatarAsMoreIcon = preferences.avatarAsMoreIcon
        refreshAvatar()
    }

    override fun onDetachedFromWindow() {
        preferences.unregisterListener(avatarListener)
        cancelDrag(animateReturn = false)
        resetIconReveal()
        pressed = null
        pressedTool = -1
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility != VISIBLE) {
            pressed = null
            pressedTool = -1
            cancelDrag(animateReturn = false)
            invalidate()
        }
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun findAction(x: Float, y: Float): Action? {
        for (index in fixedBounds.indices) {
            if (fixedBounds[index].contains(x, y)) return fixedActions[index]
        }
        return null
    }

    private fun findToolIndex(x: Float, y: Float): Int {
        for (index in toolBounds.indices) {
            if (toolBounds[index].contains(x, y)) return index
        }
        return -1
    }

    /** 落点对应的插入位置：中心在落点右侧的工具个数（工具栏从右往左） */
    private fun targetIndexFor(x: Float): Int {
        var index = 0
        toolBounds.forEach { rect -> if (rect.centerX() > x) index++ }
        return index
    }

    private companion object {
        const val LONG_PRESS_MS = 350L

        /** 热区排布浮点容差（px）：等比收窄误差不丢最后一个工具 */
        const val BOUNDS_EPSILON_PX = 0.5f
    }
}
