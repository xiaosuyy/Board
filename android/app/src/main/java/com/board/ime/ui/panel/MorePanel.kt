package com.board.ime.ui.panel

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import com.board.ime.ui.KeyboardTheme
import kotlin.math.abs

/**
 * 「更多」（MORE 状态）。
 *
 * 它**替换** TOOLBAR，占用完全相同的 TopPanel 区域与高度：
 * ```
 * [⌃]  主题   翻译   语音   设置   常用语        →
 * ```
 * - 左侧收起按钮是**浮层**：压在工具列表上方（实色→透明渐隐底），
 *   横滑时工具从它底下过被遮挡，与候选栏展开图标同款效果；其余功能横向可滑动
 * - 每项 = 小图标（18dp）+ 简短文字（10sp），紧凑排布、统一视觉（未做视觉改版）
 * - 条目由 [ToolLayout.more] 驱动；未实现的功能弱化显示，点击明确提示尚未开发
 *
 * 交互：点击 = 执行；**长按拖动** = 行内排序；拖到左侧「⌃」（= 回到工具栏）按钮上或拖出
 * 面板上方 → 移入工具栏（[onMoveToToolbar]）。
 */
class MorePanel @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    enum class Action {
        CLOSE,
        THEME,
        TRANSLATE,
        VOICE,
        SETTINGS,
        PHRASES,
        CLIPBOARD,
        EMOJI,
        SWITCH_KEYBOARD,
        TOGGLE_SCRIPT,
        TOGGLE_MINIMAL,
    }

    var onAction: ((Action) -> Unit)? = null

    /** 「更多」内部排序 */
    var onReorder: ((Int, Int) -> Unit)? = null

    /** 移入工具栏 */
    var onMoveToToolbar: ((ToolId) -> Unit)? = null

    private var theme: KeyboardTheme = KeyboardTheme.from(
        context,
        com.board.ime.settings.ThemeMode.SYSTEM,
    )

    private val closeSlot = PanelIconSlot(context, PanelIcon.CHEVRON_UP)

    /** ⌃ 浮层容器：渐隐底遮挡从底下横滑过的工具，右侧 16dp 渐隐带不拦触摸 */
    private val closeOverlay = FrameLayout(context)
    private val row = LinearLayout(context)
    private val scroll = HorizontalScrollView(context)
    private val itemViews = ArrayList<ToolItemView>()
    private val capsuleRect = RectF()
    private val capsuleFaceRect = RectF()
    private val capsuleClipPath = android.graphics.Path()
    private val overlayClipPath = android.graphics.Path()
    private val overlayClipRect = RectF()

    /** 当前布局里的「更多」条目 */
    private var tools: List<ToolId> = emptyList()

    private var draggingIndex = -1
    private var dropOnToolbar = false

    /** 开关型工具开启态（重建条目时重新下发，避免本地落序后高亮丢失） */
    private var activeTools: Set<ToolId> = emptySet()

    // 边拖边变（内容坐标系）：条目槽位左缘/中心在 row 内容坐标里，
    // 手指内容坐标 = rawX - 滚动区屏幕左缘 + scrollX。
    // 自动滚动时 scrollX 变化、手指屏幕位置不变，内容坐标随之变化，
    // 被拖项 translation 同步增减，屏幕上始终贴在手指下。
    private var dragLefts: List<Float> = emptyList()
    private var dragCenters: List<Float> = emptyList()
    private var dragGrabOffset = 0f
    private var dragFingerRawX = 0f
    private var dragFingerRawY = 0f
    private var scrollScreenLeft = 0f
    private var dragTarget = -1
    private var toolbarRect: RectF? = null
    private var panelTop = 0

    private var shiftAnimator: ValueAnimator? = null
    private var settleAnimator: ValueAnimator? = null
    private var settling = false

    /** 落位动画待提交的排序（detach 时立即落盘，不丢用户拖动结果） */
    private var pendingSettleFrom = -1
    private var pendingSettleTo = -1
    private var autoScrollRunning = false
    private var lastFrameMs = 0L
    private val autoScrollFrame = Runnable { autoScrollTick() }

    init {
        clipChildren = false
        clipToPadding = false
        row.clipChildren = false
        row.clipToPadding = false
        scroll.clipChildren = false
        scroll.clipToPadding = false
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        scroll.isHorizontalScrollBarEnabled = false
        scroll.overScrollMode = OVER_SCROLL_NEVER
        scroll.addView(
            row,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        // 工具列表铺满整宽，⌃ 浮层压在它上方：横滑时工具从 ⌃ 底下过被遮挡
        addView(
            scroll,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        closeOverlay.addView(
            closeSlot,
            FrameLayout.LayoutParams(theme.toolHitSize, FrameLayout.LayoutParams.MATCH_PARENT),
        )
        // 浮层高于被拖条目（elevation 12dp），拖到 ⌃ 下同样被遮挡、高亮仍可见
        closeOverlay.elevation = 13f * resources.displayMetrics.density
        // 只借 elevation 排 z 序，不要矩形投影在工具上形成一条阴影带
        closeOverlay.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, outline: android.graphics.Outline) {
                outline.setEmpty()
            }
        }
        addView(
            closeOverlay,
            FrameLayout.LayoutParams(
                theme.toolHitSize + fadeWidthPx(),
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.START,
            ),
        )

        closeSlot.contentDescription = "收起更多工具"
        closeSlot.onSlotClick = { onAction?.invoke(Action.CLOSE) }
        rebuildItems()
        applyTheme(theme)
    }

    /** 由布局驱动：设置「更多」里的工具 */
    fun setTools(list: List<ToolId>) {
        if (tools == list) return
        // 落位动画中被刷新打断：先完成落位并落盘（本地落序 + onReorder 回调
        // 发布新布局），排序不静默丢失；落盘发布的新布局已包含本次刷新，
        // 不能再用刷新带来的旧顺序覆盖回去。
        if (settling && flushPendingSettle()) return
        if (draggingIndex >= 0) {
            // 拖动中面板刷新：先取消拖动态，避免下标指向新条目
            draggingIndex = -1
            dropOnToolbar = false
            resetDragVisuals(animate = false)
        }
        tools = list
        rebuildItems()
        applyTheme(theme)
    }

    /**
     * 立即完成落位动画并提交排序（刷新 / 主题变化 / detach 打断动画时调用）。
     * @return true 表示真的提交了一次排序（调用方不要再用旧数据覆盖）
     */
    private fun flushPendingSettle(): Boolean {
        if (!settling) return false
        val from = pendingSettleFrom
        val to = pendingSettleTo
        // 先清 settling 再取消动画：cancel 触发的 onAnimationEnd 见 !settling 直接返回，不重复提交
        settling = false
        pendingSettleFrom = -1
        pendingSettleTo = -1
        settleAnimator?.takeIf { it.isRunning }?.cancel()
        shiftAnimator?.takeIf { it.isRunning }?.cancel()
        if (from !in tools.indices || to !in tools.indices || from == to) {
            resetDragVisuals(animate = false)
            return false
        }
        tools = tools.toMutableList().apply { add(to, removeAt(from)) }
        rebuildItems()
        applyTheme(theme)
        onReorder?.invoke(from, to)
        return true
    }

    /** 开关型工具（简繁 / 简洁）的开启态，透传给对应条目 */
    fun setActiveTools(active: Set<ToolId>) {
        activeTools = active
        tools.forEachIndexed { index, tool ->
            itemViews.getOrNull(index)?.active = tool in active
        }
    }

    private fun rebuildItems() {
        row.removeAllViews()
        itemViews.clear()
        tools.forEachIndexed { index, tool ->
            val view = ToolItemView(context, tool.icon, tool.label)
            view.onItemClick = { onAction?.invoke(tool.action) }
            view.onDragStart = { _, rawX, rawY -> startDrag(index, rawX, rawY) }
            view.onDragMove = { _, rawX, rawY -> updateDropTarget(index, rawX, rawY) }
            view.onDragEnd = { _, rawX, rawY -> finishDrag(index, rawX, rawY) }
            view.onDragCancel = { cancelDrag(index) }
            view.active = tool in activeTools
            itemViews += view
            row.addView(view, LinearLayout.LayoutParams(theme.moreItemWidth, LinearLayout.LayoutParams.MATCH_PARENT))
        }
    }

    /**
     * 粉白胶囊：「更多」工具区整条进白色立体胶囊（厚度边 + 投影 + 高光），
     * 与工具栏/候选栏一致；工具横滑裁剪在胶囊左右缘内，不溢到灰底。
     */
    override fun dispatchDraw(canvas: Canvas) {
        val capsuleColor = theme.toolbarCapsuleBackground
        if (capsuleColor == null || width <= 0 || height <= 0) {
            super.dispatchDraw(canvas)
            return
        }
        val density = resources.displayMetrics.density
        capsuleRect.set(
            8f * density, 5f * density,
            width - 8f * density, height - 5f * density,
        )
        com.board.ime.ui.CapsuleSurface.draw(
            canvas, capsuleRect, capsuleRect.height() / 2f,
            capsuleColor, theme.isDark, density,
            faceOut = capsuleFaceRect,
        )
        val save = canvas.save()
        // 按胶囊面圆角裁剪：方角 clipRect 会在左右缘切出直角、盖住圆角
        val faceRadius = capsuleFaceRect.height() / 2f
        capsuleClipPath.reset()
        capsuleClipPath.addRoundRect(capsuleFaceRect, faceRadius, faceRadius, android.graphics.Path.Direction.CW)
        canvas.clipPath(capsuleClipPath)
        super.dispatchDraw(canvas)
        canvas.restoreToCount(save)
    }

    fun applyTheme(theme: KeyboardTheme) {
        // 落位动画中主题刷新：先完成落位落盘，排序不静默丢失，再套新主题
        if (settling) flushPendingSettle()
        if (draggingIndex >= 0) {
            // 主题变化会改条目宽度，拖动槽位随之失效：先取消拖动态
            draggingIndex = -1
            dropOnToolbar = false
            resetDragVisuals(animate = false)
        }
        this.theme = theme
        setBackgroundColor(Color.TRANSPARENT)
        closeSlot.applyTheme(theme)
        itemViews.forEach { it.applyTheme(theme) }
        (closeSlot.layoutParams as? FrameLayout.LayoutParams)?.let {
            it.width = theme.toolHitSize
            closeSlot.layoutParams = it
        }
        (closeOverlay.layoutParams as? FrameLayout.LayoutParams)?.let {
            it.width = theme.toolHitSize + fadeWidthPx()
            closeOverlay.layoutParams = it
        }
        // 渐隐遮挡底：⌃ 下实色（托盘本色）→ 右侧 16dp 渐隐带透明，工具滑入时自然淡出被遮。
        // GradientDrawable 三色等距会让实色段短于 ⌃ 宽，用带停靠点的 LinearGradient 精确控制。
        val bg = theme.toolbarCapsuleBackground ?: theme.keyboardBackground
        val capsuleSkin = theme.toolbarCapsuleBackground != null
        val solidEnd = theme.toolHitSize.toFloat()
        closeOverlay.background = object : android.graphics.drawable.Drawable() {
            private val paint = Paint()
            private var shaderWidth = -1f
            override fun draw(canvas: Canvas) {
                val w = bounds.width().toFloat()
                if (w <= 0f) return
                if (w != shaderWidth) {
                    shaderWidth = w
                    paint.shader = android.graphics.LinearGradient(
                        0f, 0f, w, 0f,
                        intArrayOf(bg, bg, bg and 0x00FFFFFF),
                        floatArrayOf(0f, (solidEnd / w).coerceIn(0f, 1f), 1f),
                        android.graphics.Shader.TileMode.CLAMP,
                    )
                }
                if (capsuleSkin) {
                    // 只盖胶囊面高度，且按胶囊左圆角裁剪：
                    // 方角矩形从 x=0 铺起会把胶囊左缘圆角盖成方形
                    val density = resources.displayMetrics.density
                    val faceTop = 5f * density
                    val faceBottom = bounds.bottom - 7.5f * density
                    val faceRadius = (faceBottom - faceTop) / 2f
                    overlayClipRect.set(
                        8f * density, faceTop,
                        bounds.right + faceRadius, faceBottom,
                    )
                    overlayClipPath.reset()
                    overlayClipPath.addRoundRect(
                        overlayClipRect,
                        faceRadius, faceRadius, android.graphics.Path.Direction.CW,
                    )
                    val save = canvas.save()
                    canvas.clipPath(overlayClipPath)
                    canvas.drawRect(bounds, paint)
                    canvas.restoreToCount(save)
                } else {
                    canvas.drawRect(bounds, paint)
                }
            }
            override fun setAlpha(alpha: Int) { paint.alpha = alpha }
            override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
                paint.colorFilter = colorFilter
            }
            @Deprecated("Deprecated in Java")
            override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
        }
        // 首个工具初始不被 ⌃ 盖住：内容左内边距 = ⌃ 宽 + 16dp 渐隐带，
        // 否则首项标签左部落在渐隐带下被半透明遮挡；横滑后工具进入浮层下方被遮挡
        row.setPadding(
            MoreDragMath.firstItemLeftPadding(theme.toolHitSize, fadeWidthPx()),
            0, 0, 0,
        )
        itemViews.forEach {
            (it.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                lp.width = theme.moreItemWidth
                it.layoutParams = lp
            }
        }
        requestLayout()
        invalidate()
    }

    override fun onDetachedFromWindow() {
        // detach 时彻底清拖动态：否则重挂后被拖项残留放大/偏移/高亮，
        // draggingIndex/settling 还指向旧条目，后续手势被误判。
        // 落位动画中的排序先落盘（本地落序+回调），不丢用户拖动结果。
        val wasDragging = draggingIndex >= 0 || settling
        draggingIndex = -1
        dropOnToolbar = false
        // 落位中先落盘；未落位（拖动中/原位落位）只清视觉残留
        if (!flushPendingSettle()) resetDragVisuals(animate = false)
        if (wasDragging) {
            parent?.requestDisallowInterceptTouchEvent(false)
            scroll.requestDisallowInterceptTouchEvent(false)
        }
        super.onDetachedFromWindow()
    }

    fun desiredHeight(): Int = theme.topPanelHeight

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // 先正常测量子视图（可滑动功能行 + ⌃ 浮层）
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val desired = resolveSize(theme.topPanelHeight, heightMeasureSpec)
        if (measuredHeight != desired) {
            setMeasuredDimension(measuredWidth, desired)
        }
    }

    // ---------------------------------------------------------------- 拖动

    private fun startDrag(index: Int, rawX: Float, rawY: Float) {
        if (settling || draggingIndex == index || index !in itemViews.indices) return
        draggingIndex = index
        dropOnToolbar = false
        dragTarget = index
        dragFingerRawX = rawX
        dragFingerRawY = rawY
        // 拖动时禁止横向滚动容器拦截手势（滚动改由边缘自动滚动驱动）
        parent?.requestDisallowInterceptTouchEvent(true)
        scroll.requestDisallowInterceptTouchEvent(true)
        val panelLoc = IntArray(2)
        getLocationOnScreen(panelLoc)
        panelTop = panelLoc[1]
        val slotLoc = IntArray(2)
        closeSlot.getLocationOnScreen(slotLoc)
        toolbarRect = RectF(
            slotLoc[0].toFloat(), slotLoc[1].toFloat(),
            slotLoc[0] + closeSlot.width.toFloat(), slotLoc[1] + closeSlot.height.toFloat(),
        ).apply { inset(-theme.spaceXs.toFloat(), 0f) }
        val scrollLoc = IntArray(2)
        scroll.getLocationOnScreen(scrollLoc)
        scrollScreenLeft = scrollLoc[0].toFloat()
        // 槽位取 row 内容坐标（view.left），与 scrollX 无关，滚动中不失效
        dragLefts = itemViews.map { it.left.toFloat() }
        dragCenters = itemViews.map { it.left + it.width / 2f }
        dragGrabOffset = dragCenters[index] - fingerContentX(rawX)
        shiftAnimator?.cancel()
        settleAnimator?.cancel()
        itemViews.forEachIndexed { i, view ->
            view.animate().cancel()
            // 上一轮取消动画可能停在半途：新拖动前偏移归零，不带残留让位
            view.translationX = 0f
            view.setDragging(i == index)
            view.translationY = 0f
            if (i == index) {
                // 只用 elevation 抬层级，绝不 bringToFront：
                // LinearLayout 按子视图顺序布局，bringToFront 会把被拖项
                // 移到 row 末尾槽位、其余项整体错位一格（旧版不丝滑/落点错乱根源）
                view.elevation = 12f * resources.displayMetrics.density
                view.animate().scaleX(1.1f).scaleY(1.1f)
                    .setDuration(120).setInterpolator(DecelerateInterpolator()).start()
            }
        }
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        startAutoScroll()
        updateDragPosition(rawX, rawY)
    }

    private fun fingerContentX(rawX: Float): Float =
        rawX - scrollScreenLeft + scroll.scrollX

    private fun updateDropTarget(index: Int, rawX: Float, rawY: Float) {
        if (draggingIndex != index) return
        updateDragPosition(rawX, rawY)
    }

    /**
     * 横向跟手 + 实时落点：被拖项只动 translationX（translationY 恒 0），
     * 中心夹在首/尾槽位中心之间；落点 = 离被拖中心最近的槽位，
     * 变化时其他项同时滑动让位。
     */
    private fun updateDragPosition(rawX: Float, rawY: Float) {
        val index = draggingIndex
        if (index < 0 || dragCenters.isEmpty()) return
        dragFingerRawX = rawX
        dragFingerRawY = rawY
        val visualCenter = (fingerContentX(rawX) + dragGrabOffset)
            .coerceIn(dragCenters.first(), dragCenters.last())
        itemViews.getOrNull(index)?.let { view ->
            view.translationX = visualCenter - dragCenters[index]
            view.translationY = 0f
        }
        val onToolbar = isOverToolbarTarget(rawX, rawY)
        if (onToolbar != dropOnToolbar) {
            dropOnToolbar = onToolbar
            closeSlot.setHighlighted(onToolbar)
        }
        val target = MoreDragMath.nearestSlot(dragCenters, visualCenter)
        if (target != dragTarget) {
            dragTarget = target
            shiftOthers(index, target)
        }
    }

    /** 其他条目同时让位：统一 180ms 减速动画，从各自当前偏移续接，不跳不抖 */
    private fun shiftOthers(dragIndex: Int, target: Int) {
        val targetOffsets = FloatArray(itemViews.size)
        var slot = 0
        itemViews.forEachIndexed { i, _ ->
            if (i == dragIndex) return@forEachIndexed
            if (slot == target) slot++ // 给被拖项留的空位
            targetOffsets[i] = dragLefts[slot] - dragLefts[i]
            slot++
        }
        animateOffsets(targetOffsets, excludeIndex = dragIndex)
    }

    private fun animateOffsets(targetOffsets: FloatArray, excludeIndex: Int) {
        val from = FloatArray(itemViews.size) { itemViews[it].translationX }
        shiftAnimator?.cancel()
        shiftAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = SHIFT_MS
            interpolator = DecelerateInterpolator(1.4f)
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                itemViews.forEachIndexed { i, view ->
                    if (i == excludeIndex) return@forEachIndexed
                    view.translationX = from[i] + (targetOffsets[i] - from[i]) * f
                    view.translationY = 0f
                }
            }
            start()
        }
    }

    // ------------------------------------------------------------ 边缘自动滚动

    private fun startAutoScroll() {
        if (autoScrollRunning) return
        autoScrollRunning = true
        lastFrameMs = 0L
        postOnAnimation(autoScrollFrame)
    }

    private fun stopAutoScroll() {
        autoScrollRunning = false
        removeCallbacks(autoScrollFrame)
    }

    /**
     * 手指停在滚动区左右边缘带内就持续滚动（越靠边越快），
     * 每帧滚动后用同一手指位置重算跟手/落点/让位，
     * 这样最后一个也能一路拖到最前面（反之亦然），手指不用动。
     */
    private fun autoScrollTick() {
        if (!autoScrollRunning || draggingIndex < 0) {
            autoScrollRunning = false
            return
        }
        val now = android.os.SystemClock.uptimeMillis()
        val dt = if (lastFrameMs == 0L) 16L else (now - lastFrameMs).coerceIn(1L, 50L)
        lastFrameMs = now
        val velocity = MoreDragMath.edgeScrollVelocity(
            fingerX = dragFingerRawX,
            // 左边缘带从 ⌃ 右侧起算；手指压在 ⌃ 上（或已判移入工具栏）是
            // 「移入工具栏」意图，必须显式挡住左滚——只把 viewportLeft 右移不够：
            // 手指在 ⌃ 上时深入量反而最大，会以最高速左滚
            viewportLeft = scrollScreenLeft + theme.toolHitSize,
            viewportRight = scrollScreenLeft + scroll.width,
            edgePx = EDGE_ZONE_DP * resources.displayMetrics.density,
            maxPxPerSec = MAX_SCROLL_DP_PER_SEC * resources.displayMetrics.density,
            leftScrollBlocked = dropOnToolbar ||
                dragFingerRawX <= scrollScreenLeft + theme.toolHitSize,
        )
        if (velocity != 0f) {
            val maxScroll = (row.width - scroll.width).coerceAtLeast(0)
            val next = (scroll.scrollX + velocity * dt / 1000f)
                .toInt().coerceIn(0, maxScroll)
            if (next != scroll.scrollX) {
                scroll.scrollTo(next, 0)
                updateDragPosition(dragFingerRawX, dragFingerRawY)
            }
        }
        if (autoScrollRunning && draggingIndex >= 0) postOnAnimation(autoScrollFrame)
    }

    private fun resetDragVisuals(animate: Boolean) {
        stopAutoScroll()
        shiftAnimator?.cancel()
        settleAnimator?.cancel()
        itemViews.forEach { view ->
            view.setDragging(false)
            view.elevation = 0f
            if (animate) {
                view.animate().translationX(0f).translationY(0f)
                    .scaleX(1f).scaleY(1f).setDuration(SHIFT_MS)
                    .setInterpolator(DecelerateInterpolator(1.4f)).start()
            } else {
                view.animate().cancel()
                view.translationX = 0f
                view.translationY = 0f
                view.scaleX = 1f
                view.scaleY = 1f
            }
        }
        closeSlot.setHighlighted(false)
        dragLefts = emptyList()
        dragCenters = emptyList()
        dragTarget = -1
    }

    /**
     * 移入工具栏判定（横向固定后仍可达）：手指滑到面板上方，
     * 或滑到最左「⌃」按钮上。拖到首位时在滚动区内松手即排序到首位，
     * 不会误触发（⌃ 在滚动区之外）。
     */
    private fun isOverToolbarTarget(rawX: Float, rawY: Float): Boolean {
        if (toolbarRect?.contains(rawX, rawY) == true) return true
        return rawY < panelTop
    }

    /** 拖动被取消（ACTION_CANCEL / OUTSIDE）：动画恢复原位，不提交排序 / 移入工具栏 */
    private fun cancelDrag(index: Int) {
        if (draggingIndex != index) return
        draggingIndex = -1
        dropOnToolbar = false
        resetDragVisuals(animate = true)
    }

    private fun finishDrag(index: Int, rawX: Float, rawY: Float) {
        if (draggingIndex != index) return
        // 松手坐标再算一次落点，不吃最后一帧 MOVE 的旧目标
        updateDragPosition(rawX, rawY)
        val tool = tools.getOrNull(index)
        val toToolbar = dropOnToolbar
        val target = dragTarget
        stopAutoScroll()
        if (tool == null) {
            draggingIndex = -1
            dropOnToolbar = false
            resetDragVisuals(animate = true)
            return
        }
        if (toToolbar) {
            draggingIndex = -1
            dropOnToolbar = false
            resetDragVisuals(animate = false)
            onMoveToToolbar?.invoke(tool)
            return
        }
        // 落位动画：被拖项滑进目标槽位、其他项已在让位后的位置，
        // 动画结束先在本地落序重建、再回调上层持久化——
        // 新顺序立即生效，再次拖动从新位置起拖，不依赖回调链是否刷新
        settling = true
        pendingSettleFrom = index
        pendingSettleTo = target
        draggingIndex = -1
        dropOnToolbar = false
        closeSlot.setHighlighted(false)
        shiftOthers(index, target)
        val dragged = itemViews.getOrNull(index)
        val fromX = dragged?.translationX ?: 0f
        val toX = dragLefts.getOrElse(target) { dragLefts[index] } - dragLefts[index]
        val fromScale = dragged?.scaleX ?: 1f
        settleAnimator?.cancel()
        settleAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = SHIFT_MS
            interpolator = DecelerateInterpolator(1.4f)
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                dragged?.translationX = fromX + (toX - fromX) * f
                dragged?.translationY = 0f
                val scale = fromScale + (1f - fromScale) * f
                dragged?.scaleX = scale
                dragged?.scaleY = scale
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    // 与刷新/detach 打断共用同一落盘路径，避免两处逻辑漂移；
                    // flush 内先清 settling，cancel 回调不会重复提交
                    flushPendingSettle()
                }
            })
            start()
        }
    }

    private fun fadeWidthPx(): Int = (FADE_DP * resources.displayMetrics.density).toInt()

    private companion object {
        const val FADE_DP = 16f
        const val SHIFT_MS = 180L
        const val EDGE_ZONE_DP = 56f
        const val MAX_SCROLL_DP_PER_SEC = 720f
    }
}

/** 更多面板拖动的纯计算（JVM 单测覆盖，真机像素表现另行验证） */
internal object MoreDragMath {

    /** 离 [x] 最近的槽位下标（等距时取靠前者，避免在边界来回跳） */
    fun nearestSlot(centers: List<Float>, x: Float): Int {
        var best = 0
        var bestDist = Float.MAX_VALUE
        centers.forEachIndexed { i, center ->
            val dist = abs(center - x)
            if (dist < bestDist) {
                bestDist = dist
                best = i
            }
        }
        return best
    }

    /** 首项左内边距：⌃ 宽 + 渐隐带宽，首项标签不落在渐隐带下 */
    fun firstItemLeftPadding(closeSlotWidthPx: Int, fadeWidthPx: Int): Int =
        closeSlotWidthPx + fadeWidthPx

    /**
     * 边缘自动滚动速度（px/s，负=向左滚）：手指进入左右边缘带后
     * 按深入程度线性加速，带外为 0。
     * [leftScrollBlocked] 为 true（手指压在 ⌃ 上 / 已判移入工具栏）时左滚恒为 0，
     * 右滚不受影响。
     */
    fun edgeScrollVelocity(
        fingerX: Float,
        viewportLeft: Float,
        viewportRight: Float,
        edgePx: Float,
        maxPxPerSec: Float,
        leftScrollBlocked: Boolean = false,
    ): Float {
        if (edgePx <= 0f || viewportRight - viewportLeft <= 0f) return 0f
        val leftDepth = (viewportLeft + edgePx - fingerX) / edgePx
        if (leftDepth > 0f) {
            return if (leftScrollBlocked) 0f
            else -maxPxPerSec * leftDepth.coerceAtMost(1f)
        }
        val rightDepth = (fingerX - (viewportRight - edgePx)) / edgePx
        if (rightDepth > 0f) return maxPxPerSec * rightDepth.coerceAtMost(1f)
        return 0f
    }

}
