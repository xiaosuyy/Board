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
import com.board.ime.profile.AvatarStore
import com.board.ime.settings.BoardPreferences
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

    // ---- 悬浮模块分离⇄融合动画 ----
    /** 融合进度：0=左圆钮与主条分离，1=两模块并拢成整条功能栏 */
    private var floatingProgress = 1f
    private var floatingAnimator: ValueAnimator? = null

    /**
     * 分离态主条左缘（目标端点）：闲置打开更多时为待机窄胶囊左缘
     * （靠右），输入打开时为满宽主条左缘。回原状态时几何与原画面
     * 严格对齐。NaN=满宽。
     */
    private var floatingSeparatedMainLeftPx = Float.NaN

    /**
     * 端点混合（位置偏移法）：动画中途反向/目标端点变化（窄端点
     * 展开中打字改回候选栏满宽端点等）时，记录打断瞬间主条/圆钮
     * 位置与新目标轨迹的偏移，偏移随进度 smoothstep 衰减到 0。
     * 当前位置严格连续、落位正好对齐新端点，多次反向同样连续；
     * 若改为混合端点值本身，中间窄度轨迹会让主条先 overshoot
     * 到窄位再回来。
     */
    private var floatingMainOffsetPx = 0f
    private var floatingShiftOffsetPx = 0f
    private var floatingRevealOffset = 0f
    private var floatingBlendStartProgress = 0f
    private var floatingBlendTargetProgress = 1f
    private var pendingFloatingEnd: (() -> Unit)? = null
    private var sizeChangeFinishPosted = false

    private fun targetSeparatedMainLeftPx(): Float =
        if (floatingSeparatedMainLeftPx.isFinite()) floatingSeparatedMainLeftPx
        else FloatingModuleGeometry.mainBarLeftPx(
            width.toFloat(), height.toFloat(), resources.displayMetrics.density,
        )

    private fun floatingBlendRemaining(): Float =
        if (floatingMainOffsetPx == 0f && floatingShiftOffsetPx == 0f &&
            floatingRevealOffset == 0f
        ) {
            0f
        } else {
            FloatingModuleGeometry.blendRemaining(
                floatingProgress, floatingBlendStartProgress,
                floatingBlendTargetProgress,
            )
        }

    private fun clearFloatingBlend() {
        floatingMainOffsetPx = 0f
        floatingShiftOffsetPx = 0f
        floatingRevealOffset = 0f
    }

    /** 当前有效主条左缘（目标端点轨迹 + 端点混合偏移） */
    private fun effectiveMainLeftPx(): Float =
        FloatingModuleGeometry.mainLeftAtPx(
            width.toFloat(), height.toFloat(),
            resources.displayMetrics.density, floatingProgress,
            targetSeparatedMainLeftPx(),
        ) + floatingMainOffsetPx * floatingBlendRemaining()

    /** 当前有效圆钮位移（目标端点轨迹 + 端点混合偏移） */
    private fun effectiveCircleShiftPx(): Float =
        (FloatingModuleGeometry.circleShiftPx(
            floatingProgress, width.toFloat(), height.toFloat(),
            resources.displayMetrics.density, targetSeparatedMainLeftPx(),
        ) + floatingShiftOffsetPx * floatingBlendRemaining()).coerceAtLeast(0f)

    private fun effectiveCircleLeftPx(): Float =
        FloatingModuleGeometry.INSET_X_DP * resources.displayMetrics.density +
            effectiveCircleShiftPx()

    /** 当前是否已并拢（按有效位置的实际间距+桥颈判定） */
    private fun effectiveIsMerged(): Boolean {
        // 融合终态恒为一条单表面：端点混合偏移/几何误差不得让
        // 终态停在两模块叠压双层（圆钮被胶囊左缘压出双层）
        if (floatingProgress >= 1f) return true
        val density = resources.displayMetrics.density
        val gap = effectiveMainLeftPx() - (effectiveCircleLeftPx() +
            FloatingModuleGeometry.circleDiameterPx(height.toFloat(), density))
        return FloatingModuleGeometry.isMergedGap(gap, height.toFloat(), density)
    }

    private fun effectiveRevealStart(): Float =
        (FloatingModuleGeometry.revealStartFor(
            width.toFloat(), height.toFloat(),
            resources.displayMetrics.density, targetSeparatedMainLeftPx(),
        ) + floatingRevealOffset * floatingBlendRemaining()).coerceIn(0f, 0.9f)

    /**
     * 当前主条左缘（动画中途被打断转其它状态时作起步左缘，防跳变）。
     * 已并拢时对外返回主条左缘（圆钮+间距右侧的满宽主条左缘），
     * 不是整条表面左缘——转边宿主的主条从这里连续出发，
     * 不会把整条左缘当窄端点再弹回满宽。
     */
    fun currentMainLeftPx(): Float {
        val density = resources.displayMetrics.density
        return if (effectiveIsMerged()) {
            FloatingModuleGeometry.mainBarLeftPx(
                width.toFloat(), height.toFloat(), density,
            )
        } else {
            effectiveMainLeftPx()
        }
    }

    /** 动画拦截触摸前清子项按下/拖动态，子项收不到 CANCEL 也不残留 */
    private fun clearChildTouchStates() {
        itemViews.forEach {
            it.animate().cancel()
            it.clearPressedState()
        }
        closeSlot.animate().cancel()
        closeSlot.clearPressedState()
    }

    /**
     * 融合/分离与拖动落位冲突时先落位：settle 动画与融合变换
     * 同写条目 translation/scale，不先 flush 就会互相打架；
     * 拖动中则取消拖动态。落位排序先落盘，不静默丢失。
     */
    private fun flushDragForFloating() {
        if (settling) flushPendingSettle()
        if (draggingIndex >= 0) {
            draggingIndex = -1
            dropOnToolbar = false
            resetDragVisuals(animate = false)
        }
        shiftAnimator?.cancel()
        settleAnimator?.cancel()
    }

    /** 中途打断融合/分离（打字让位等）：停动画落分离端点，不回调旧 onEnd */
    fun stopFloating() {
        flushDragForFloating()
        floatingAnimator?.cancel()
        floatingAnimator = null
        pendingFloatingEnd = null
        clearFloatingBlend()
        clearChildTouchStates()
        itemViews.forEach { it.setLayerType(LAYER_TYPE_NONE, null) }
        floatingProgress = 0f
        floatingExpandedTarget = false
        applyFloatingItemTransforms()
        closeSlot.translationX = 0f
        invalidate()
    }

    /** 动画目标是否为融合态（动画中再点圆钮据此反向） */
    var floatingExpandedTarget: Boolean = true
        private set

    /** 收缩动画中再点圆钮：请宿主重新展开（反向续接当前进度） */
    var onFloatingReopen: (() -> Unit)? = null

    /** 动画中途 detach：进度已落终态，请宿主校正各层可见性防残留覆盖 */
    var onFloatingInterrupted: (() -> Unit)? = null

    private var floatingTouchPointerId = MotionEvent.INVALID_POINTER_ID
    // 液态桥颈绘制复用对象：逐帧零分配
    private val bridgePath = android.graphics.Path()
    private val bridgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val moduleRect = RectF()
    private val moduleFaceRect = RectF()

    private val preferences by lazy { BoardPreferences(context.applicationContext) }
    private val avatarListener =
        android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == AvatarStore.KEY_AVATAR_UPDATED_AT ||
                key == preferences.avatarAsMoreIconKey
            ) refreshCloseAvatar()
        }

    private fun refreshCloseAvatar() {
        closeSlot.setAvatar(
            if (theme.floatingModule && preferences.avatarAsMoreIcon) {
                AvatarStore.loadBitmap(context.applicationContext)
            } else null,
        )
    }

    val isFloatingAnimating: Boolean
        get() = floatingAnimator?.isRunning == true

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

    /**
     * 悬浮模块两模块液态融合⇄分离：单个进度驱动靠近/桥颈/图标显露，
     * easeInOutCubic 双向统一；中途反向从当前进度续接，目标端点
     * 变化时有效端点从旧端点混合到新端点（位置连续、落位对齐），
     * 时长按剩余距离平方根缩放，反复点击不跳变、不抖动。
     * [fromMainLeftPx] 为跨宿主续接的当前主条左缘（另一宿主展开/
     * 收窄动画中途打开更多）：它就是本次融合的分离端点，主条从
     * 当前表面位置连续出发，不先弹回窄胶囊位、也不向窄端点右退；
     * 反向分离时再由端点混合过渡到回程目标端点（窄/满宽）。
     * 系统关闭动画时直接落终态。
     */
    fun playFloating(
        expand: Boolean,
        separatedMainLeftPx: Float = Float.NaN,
        fromMainLeftPx: Float = Float.NaN,
        onEnd: () -> Unit = {},
    ) {
        // 落位/拖动先 flush/cancel，不与融合变换同写条目属性
        flushDragForFloating()
        val target = if (expand) 1f else 0f
        val density = resources.displayMetrics.density
        // 打断瞬间有效位置（旧端点轨迹+旧偏移），端点变化时据此算新偏移
        val currentMain = effectiveMainLeftPx()
        val currentShift = effectiveCircleShiftPx()
        val currentReveal = effectiveRevealStart()
        val newTarget = if (separatedMainLeftPx.isFinite()) {
            separatedMainLeftPx
        } else {
            targetSeparatedMainLeftPx()
        }
        when {
            // 跨宿主续接起步：当前表面左缘就是本次融合端点。
            // 若把端点再混合到窄胶囊端点，主条会先向右退向窄位
            // 再左扩融合；保留当前左缘轨迹单调，反向分离时
            // 偏移混合再过渡到回程目标。
            fromMainLeftPx.isFinite() && expand && floatingProgress == 0f &&
                !isFloatingAnimating -> {
                clearFloatingBlend()
                floatingSeparatedMainLeftPx = fromMainLeftPx
            }
            // 反向/目标端点变化：记录当前位置与新轨迹的偏移并衰减，
            // 位置严格连续。进度为 0 且未动画时画面是底层待机态，
            // 端点直接对齐新目标，偏移反而会让主条从旧位置起步。
            isFloatingAnimating || floatingProgress > 0f -> {
                floatingSeparatedMainLeftPx = newTarget
                floatingMainOffsetPx = currentMain - FloatingModuleGeometry.mainLeftAtPx(
                    width.toFloat(), height.toFloat(), density,
                    floatingProgress, newTarget,
                )
                floatingShiftOffsetPx = currentShift -
                    FloatingModuleGeometry.circleShiftPx(
                        floatingProgress, width.toFloat(), height.toFloat(),
                        density, newTarget,
                    )
                floatingRevealOffset = currentReveal -
                    FloatingModuleGeometry.revealStartFor(
                        width.toFloat(), height.toFloat(), density, newTarget,
                    )
                floatingBlendStartProgress = floatingProgress
                floatingBlendTargetProgress = target
            }
            else -> {
                clearFloatingBlend()
                if (separatedMainLeftPx.isFinite()) {
                    floatingSeparatedMainLeftPx = separatedMainLeftPx
                }
            }
        }
        floatingExpandedTarget = expand
        // 先取消旧动画再登记新结束回调：旧动画 cancel/end 回调
        // 与新回调竞态时不得吞掉或误触发新回调（偶发可见性不校正）
        pendingFloatingEnd = null
        floatingAnimator?.cancel()
        floatingAnimator = null
        pendingFloatingEnd = onEnd
        // 动画拦截触摸：先清子项按下/拖动态，长按计时不在动画中途触发
        clearChildTouchStates()
        // 从分离态打开：工具滚动归零，首个工具落在圆钮预留区右侧，
        // 不带着上次横滚位置一展开就压/藏在更多图标后面；
        // 中途反向续接（进度非 0）不重置，避免画面跳变
        if (expand && floatingProgress == 0f) scroll.scrollTo(0, 0)
        if (!ValueAnimator.areAnimatorsEnabled() || floatingProgress == target) {
            clearFloatingBlend()
            setFloatingProgress(target)
            val end = pendingFloatingEnd
            pendingFloatingEnd = null
            end?.invoke()
            return
        }
        val from = floatingProgress
        // 时长按剩余距离平方根缩放：小距离反向不拖尾、速度衔接更自然；
        // 基础时长按目标端点窄度连续取（窄起步路程更长）
        val baseDuration = FloatingModuleGeometry.fusionDurationMsFor(
            width.toFloat(), height.toFloat(), density, targetSeparatedMainLeftPx(),
        )
        val duration = (baseDuration *
            kotlin.math.sqrt(kotlin.math.abs(target - from).toDouble()))
            .toLong().coerceAtLeast(90L)
        // 图标逐帧 alpha/缩放/位移：硬件层缓存图标绘制，只做合成
        itemViews.forEach { it.setLayerType(LAYER_TYPE_HARDWARE, null) }
        floatingAnimator = ValueAnimator.ofFloat(from, target).apply {
            this.duration = duration
            // easeInOutCubic 双向统一：起步/落位速度都为 0，
            // 与窄⇄宽展开同曲线族；旧 easeOutQuint 起步冲、尾段冻结
            interpolator = android.view.animation.PathInterpolator(0.65f, 0f, 0.35f, 1f)
            addUpdateListener { setFloatingProgress(it.animatedValue as Float) }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: android.animation.Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: android.animation.Animator) {
                    itemViews.forEach { it.setLayerType(LAYER_TYPE_NONE, null) }
                    if (!cancelled) {
                        clearFloatingBlend()
                        val end = pendingFloatingEnd
                        pendingFloatingEnd = null
                        end?.invoke()
                    }
                }
            })
            start()
        }
        // 首帧立即按当前进度+有效端点画一次，端点混合起步位置不残留旧帧
        setFloatingProgress(floatingProgress)
    }

    /** 停融合动画并落到指定进度（切到其它面板/主题变化时防残留） */
    fun resetFloating(progress: Float = 1f) {
        flushDragForFloating()
        floatingAnimator?.cancel()
        floatingAnimator = null
        pendingFloatingEnd = null
        clearFloatingBlend()
        clearChildTouchStates()
        floatingExpandedTarget = progress >= 1f
        setFloatingProgress(progress)
    }

    private fun setFloatingProgress(progress: Float) {
        floatingProgress = progress
        applyFloatingItemTransforms()
        if (theme.floatingModule) {
            // 圆钮图标随圆钮模块一起靠近/弹回，与桥颈、主条同一进度驱动
            closeSlot.translationX = effectiveCircleShiftPx()
        }
        // 只重绘顶部面板带：两模块+桥颈+图标显露都在这一带内，
        // 键盘区不参与；逐帧无分配（绘制对象全部复用）
        if (width > 0 && height > 0) invalidate(0, 0, width, height)
        else invalidate()
    }

    /**
     * 图标随融合显露：桥颈成形后从圆钮侧依次浮现（淡入+左移入+缩放），
     * 分离时反向隐去；与模块靠近/桥颈同一进度，严格同步。
     */
    private fun applyFloatingItemTransforms() {
        if (!theme.floatingModule) return
        val density = resources.displayMetrics.density
        val count = itemViews.size
        val revealStart = effectiveRevealStart()
        itemViews.forEachIndexed { index, view ->
            if (index == draggingIndex) return@forEachIndexed
            // itemProgress 已含 smoothstep 缓动，这里线性映射，避免双重缓动拖尾；
            // 显露起点随端点窄度连续后移，端点混合时图标透明度不跳
            val eased = FloatingModuleGeometry.itemProgress(
                floatingProgress, index, count, revealStart,
            )
            val translationX = -(1f - eased) * 18f * density
            val scale = 0.86f + 0.14f * eased
            // 值未变不写属性：显露区间外的大量帧省掉子视图失效重绘
            if (view.alpha != eased) view.alpha = eased
            if (view.translationX != translationX) view.translationX = translationX
            if (view.scaleX != scale) {
                view.scaleX = scale
                view.scaleY = scale
            }
        }
    }

    /**
     * 融合/收缩动画中拦截触摸防误触移动中的图标；
     * 唯独圆钮区放行语义：展开中点圆钮=收起，收缩中点圆钮=重新展开，
     * 反复点击从当前进度反向续接。
     */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (theme.floatingModule && isFloatingAnimating) {
            val density = resources.displayMetrics.density
            val circleLeft = effectiveCircleLeftPx()
            val circleD = FloatingModuleGeometry.circleDiameterPx(height.toFloat(), density)
            val insetY = FloatingModuleGeometry.INSET_Y_DP * density
            fun inCircle(x: Float, y: Float): Boolean =
                x >= circleLeft && x <= circleLeft + circleD &&
                    y >= insetY && y <= height - insetY
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    // 拦截开始前子项可能已按下：清 pressed/拖动态，
                    // 它们收不到这次手势的 CANCEL/UP
                    clearChildTouchStates()
                    floatingTouchPointerId =
                        if (inCircle(ev.x, ev.y)) ev.getPointerId(0)
                        else MotionEvent.INVALID_POINTER_ID
                }
                MotionEvent.ACTION_UP -> {
                    if (floatingTouchPointerId != MotionEvent.INVALID_POINTER_ID &&
                        ev.getPointerId(0) == floatingTouchPointerId &&
                        inCircle(ev.x, ev.y)
                    ) {
                        if (floatingExpandedTarget) {
                            onAction?.invoke(Action.CLOSE)
                        } else {
                            onFloatingReopen?.invoke()
                        }
                    }
                    floatingTouchPointerId = MotionEvent.INVALID_POINTER_ID
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    if (ev.getPointerId(ev.actionIndex) == floatingTouchPointerId) {
                        floatingTouchPointerId = MotionEvent.INVALID_POINTER_ID
                    }
                }
                MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_OUTSIDE ->
                    floatingTouchPointerId = MotionEvent.INVALID_POINTER_ID
            }
            return true
        }
        return super.dispatchTouchEvent(ev)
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
        applyFloatingItemTransforms()
    }

    /**
     * 粉白胶囊：「更多」工具区整条进白色立体胶囊（厚度边 + 投影 + 高光），
     * 与工具栏/候选栏一致；工具横滑裁剪在胶囊左右缘内，不溢到灰底。
     */
    override fun dispatchDraw(canvas: Canvas) {
        val capsuleColor = if (theme.floatingModule) {
            theme.floatingModuleSurface
        } else {
            theme.toolbarCapsuleBackground
        }
        if (capsuleColor == null || width <= 0 || height <= 0) {
            super.dispatchDraw(canvas)
            return
        }
        val density = resources.displayMetrics.density
        if (theme.floatingModule) {
            drawFloatingModules(canvas, capsuleColor, density)
            return
        }
        capsuleRect.set(
            8f * density, 5f * density,
            width - 8f * density, height - 5f * density,
        )
        com.board.ime.ui.CapsuleSurface.draw(
            canvas, capsuleRect, capsuleRect.height() / 2f,
            capsuleColor, theme.isDark, density, glass = theme.floatingModule,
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

    /**
     * 两模块液态融合/分离绘制（单进度驱动，逐帧零分配）：
     * - 未并拢：左圆钮与主条互相靠近，中间液态桥颈拉丝连接
     *   （颈部收窄、临并拢变宽；分离时拉长变细断开）
     * - 已并拢：一条连续表面，左缘放松回落到内缩位
     * 图标/圆钮图标裁剪在模块并集内随融合显露，圆钮永不被工具遮挡
     * （工具滚动视口在圆钮+间距右侧，见 applyTheme）。
     */
    private fun drawFloatingModules(canvas: Canvas, capsuleColor: Int, density: Float) {
        val p = floatingProgress
        val insetX = FloatingModuleGeometry.INSET_X_DP * density
        val insetY = FloatingModuleGeometry.INSET_Y_DP * density
        val circleD = FloatingModuleGeometry.circleDiameterPx(height.toFloat(), density)
        val circleLeft = effectiveCircleLeftPx()
        val mainLeft = effectiveMainLeftPx()
        val merged = effectiveIsMerged()

        // 桥颈先画（在两模块表面之下，端部被模块盖住只露颈部）
        if (!merged) {
            val faceTop = insetY
            // 玻璃面无厚度侧壁，面底就是模块底
            val faceBottom = height - insetY
            val faceHalf = (faceBottom - faceTop) / 2f
            val gap = (mainLeft - (circleLeft + circleD)).coerceAtLeast(0f)
            val neckHalf = FloatingModuleGeometry.bridgeNeckHalfPx(faceHalf, gap, density)
            // 无桥时清空路径：否则裁剪并集会带上上一帧的旧桥颈形状
            if (neckHalf <= 0f) bridgePath.reset()
            if (neckHalf > 0f) {
                val cy = (faceTop + faceBottom) / 2f
                val x1 = circleLeft + circleD - circleD * 0.18f
                val x2 = mainLeft + circleD * 0.18f
                val dx = x2 - x1
                bridgePath.reset()
                bridgePath.moveTo(x1, faceTop + faceHalf * 0.12f)
                // 控制点沿颈部水平展开：旧式双控制点同在中点会捏出尖点，
                // 颈部曲线不连续；展开后上下缘都是平滑凹弧（水滴颈）
                bridgePath.cubicTo(
                    x1 + dx * 0.38f, cy - neckHalf,
                    x2 - dx * 0.38f, cy - neckHalf,
                    x2, faceTop + faceHalf * 0.12f,
                )
                bridgePath.lineTo(x2, faceBottom - faceHalf * 0.12f)
                bridgePath.cubicTo(
                    x2 - dx * 0.38f, cy + neckHalf,
                    x1 + dx * 0.38f, cy + neckHalf,
                    x1, faceBottom - faceHalf * 0.12f,
                )
                bridgePath.close()
                bridgePaint.color = capsuleColor
                canvas.drawPath(bridgePath, bridgePaint)
            }
        }

        if (merged) {
            capsuleRect.set(
                // 整条左缘与圆钮同 shift（窄版位移不同于满宽版）
                circleLeft, insetY,
                width - insetX, height - insetY,
            )
            com.board.ime.ui.CapsuleSurface.draw(
                canvas, capsuleRect, capsuleRect.height() / 2f,
                capsuleColor, theme.isDark, density, glass = theme.floatingModule,
                faceOut = capsuleFaceRect,
            )
        } else {
            // 主条模块（右移/左移由 mainLeft 驱动）
            capsuleRect.set(mainLeft, insetY, width - insetX, height - insetY)
            com.board.ime.ui.CapsuleSurface.draw(
                canvas, capsuleRect, capsuleRect.height() / 2f,
                capsuleColor, theme.isDark, density, glass = theme.floatingModule,
                faceOut = capsuleFaceRect,
            )
            // 圆钮模块（靠近时右移、分离弹回）
            moduleRect.set(
                circleLeft, insetY, circleLeft + circleD, height - insetY,
            )
            com.board.ime.ui.CapsuleSurface.draw(
                canvas, moduleRect, moduleRect.height() / 2f,
                capsuleColor, theme.isDark, density, glass = theme.floatingModule,
                faceOut = moduleFaceRect,
            )
        }

        // 工具层与圆钮层分开裁剪：整条并拢后表面虽覆盖圆钮区，
        // 工具横滚/显露位移仍不得进入圆钮+间距预留区，否则首个
        // 工具图标会滑到更多图标底下重叠（clipChildren=false 且
        // 旧裁剪是整条/模块并集，圆钮区对工具层是放行的）。
        val drawingTime = android.os.SystemClock.uptimeMillis()
        val toolClipLeft = maxOf(
            FloatingModuleGeometry.toolViewportLeftPx(
                width.toFloat(), height.toFloat(), density,
            ),
            // 窄胶囊展开途中主条左缘还在预留区右侧：工具不许画到
            // 主条表面之外；并拢后主条面左缘回到内缩，取预留区为准
            if (merged) 0f else capsuleFaceRect.left,
        )
        var save = canvas.save()
        canvas.clipRect(
            toolClipLeft, insetY,
            width - insetX, height - insetY,
        )
        drawChild(canvas, scroll, drawingTime)
        canvas.restoreToCount(save)
        // 圆钮层只画在圆钮模块内（靠近/弹回位移由 circleLeft 驱动，
        // 与 closeSlot.translationX 同步），不与工具层串画
        save = canvas.save()
        canvas.clipRect(
            circleLeft, insetY,
            circleLeft + circleD, height - insetY,
        )
        drawChild(canvas, closeOverlay, drawingTime)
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
        clearChildTouchStates()
        this.theme = theme
        setBackgroundColor(Color.TRANSPARENT)
        closeSlot.applyTheme(theme)
        itemViews.forEach { it.applyTheme(theme) }
        // 悬浮模块：收起钮就是左侧圆形更多钮本身（同图标、同位置），
        // 再点即两模块分离；其它皮肤收起钮在左侧 ⌃ 浮层
        closeSlot.setIcon(if (theme.floatingModule) PanelIcon.MORE else PanelIcon.CHEVRON_UP)
        closeSlot.contentDescription = "收起更多工具"
        closeSlot.pressScaleEnabled = theme.floatingModule
        refreshCloseAvatar()
        val density = resources.displayMetrics.density
        // 布局尺寸四舍五入与绘制浮点几何对齐，截断会留 1px 缝/重叠
        val circleD = kotlin.math.round(
            FloatingModuleGeometry.circleDiameterPx(
                theme.topPanelHeight.toFloat(), density,
            ),
        ).toInt()
        (closeSlot.layoutParams as? FrameLayout.LayoutParams)?.let {
            it.width = if (theme.floatingModule) circleD else theme.toolHitSize
            it.gravity = Gravity.START or Gravity.CENTER_VERTICAL
            it.leftMargin = if (theme.floatingModule) {
                kotlin.math.round(FloatingModuleGeometry.INSET_X_DP * density).toInt()
            } else 0
            closeSlot.layoutParams = it
        }
        (closeOverlay.layoutParams as? FrameLayout.LayoutParams)?.let {
            if (theme.floatingModule) {
                it.width = circleD +
                    kotlin.math.round(FloatingModuleGeometry.INSET_X_DP * density).toInt() +
                    kotlin.math.round(FloatingModuleGeometry.GAP_DP * density).toInt()
                it.gravity = Gravity.START
            } else {
                it.width = theme.toolHitSize + fadeWidthPx()
                it.gravity = Gravity.START
            }
            closeOverlay.layoutParams = it
        }
        // 悬浮模块：工具滚动视口在圆钮+间距右侧，工具横滑永不进圆钮区、
        // 圆钮永不被遮挡；其它皮肤视口铺满（⌃ 浮层遮挡式）
        (scroll.layoutParams as? FrameLayout.LayoutParams)?.let {
            it.leftMargin = if (theme.floatingModule) {
                // 与绘制裁剪同一几何：融合态工具视口让出圆钮+间距
                kotlin.math.round(
                    FloatingModuleGeometry.toolViewportLeftPx(
                        0f, theme.topPanelHeight.toFloat(), density,
                    ),
                ).toInt()
            } else 0
            scroll.layoutParams = it
        }
        if (!theme.floatingModule) closeSlot.translationX = 0f
        if (theme.floatingModule) {
            // 融合表面由 dispatchDraw 按进度绘制，浮层不再需要渐隐遮挡底
            closeOverlay.background = null
            // 视口已在圆钮右侧：行首小内边距即可，行尾留呼吸位
            row.setPadding((4f * density).toInt(), 0, (12f * density).toInt(), 0)
            itemViews.forEach {
                (it.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                    lp.width = theme.moreItemWidth
                    it.layoutParams = lp
                }
            }
            applyFloatingItemTransforms()
            requestLayout()
            invalidate()
            return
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
            // 从悬浮皮肤切走：清掉融合动画的图标变换残留
            it.alpha = 1f
            it.translationX = 0f
            it.scaleX = 1f
            it.scaleY = 1f
        }
        requestLayout()
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        preferences.registerListener(avatarListener)
        refreshCloseAvatar()
    }

    override fun onDetachedFromWindow() {
        preferences.unregisterListener(avatarListener)
        val wasAnimating = isFloatingAnimating
        floatingAnimator?.cancel()
        floatingAnimator = null
        pendingFloatingEnd = null
        clearFloatingBlend()
        clearChildTouchStates()
        floatingTouchPointerId = MotionEvent.INVALID_POINTER_ID
        if (wasAnimating) {
            // 进度落终态并请宿主校正可见性：否则重挂后停在半延展表面，
            // 图标半透明、融合层覆盖工具栏且触摸语义错乱
            setFloatingProgress(if (floatingExpandedTarget) 1f else 0f)
            onFloatingInterrupted?.invoke()
        }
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

    /**
     * 尺寸变化（旋转/分屏）：右锚定的窄端点随宽度重基，左锚定的
     * 满宽端点不动；融合/分离动画落终态（下一帧执行，避免在
     * layout 中改可见性），不拿旧宽度端点继续动画落位跳变。
     * 拖动槽位/落位同样失效：落位先落盘，拖动取消。
     */
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (oldw <= 0 || (w == oldw && h == oldh)) return
        val delta = (w - oldw).toFloat()
        val density = resources.displayMetrics.density
        val fullLeft = FloatingModuleGeometry.mainBarLeftPx(
            w.toFloat(), h.toFloat(), density,
        )
        if (floatingSeparatedMainLeftPx.isFinite() &&
            floatingSeparatedMainLeftPx > fullLeft + 1f
        ) {
            floatingSeparatedMainLeftPx += delta
        }
        if (settling) flushPendingSettle()
        if (draggingIndex >= 0) {
            draggingIndex = -1
            dropOnToolbar = false
            resetDragVisuals(animate = false)
            clearChildTouchStates()
        }
        if (isFloatingAnimating && !sizeChangeFinishPosted) {
            sizeChangeFinishPosted = true
            post {
                sizeChangeFinishPosted = false
                if (!isFloatingAnimating) return@post
                floatingAnimator?.cancel()
                floatingAnimator = null
                clearFloatingBlend()
                clearChildTouchStates()
                itemViews.forEach { it.setLayerType(LAYER_TYPE_NONE, null) }
                setFloatingProgress(if (floatingExpandedTarget) 1f else 0f)
                val end = pendingFloatingEnd
                pendingFloatingEnd = null
                end?.invoke()
            }
        }
    }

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
        // 融合/分离动画中不许起拖（长按计时残留也不行），与落位互斥
        if (settling || isFloatingAnimating || draggingIndex == index ||
            index !in itemViews.indices
        ) return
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
            // 左边缘带从收起钮右侧起算（悬浮模块视口本身已在圆钮右侧，
            // scrollScreenLeft 即主条左缘）；手指压在收起钮上（或已判移入
            // 工具栏）是「移入工具栏」意图，必须显式挡住左滚
            viewportLeft = scrollScreenLeft +
                if (theme.floatingModule) 0f else theme.toolHitSize.toFloat(),
            viewportRight = scrollScreenLeft + scroll.width,
            edgePx = EDGE_ZONE_DP * resources.displayMetrics.density,
            maxPxPerSec = MAX_SCROLL_DP_PER_SEC * resources.displayMetrics.density,
            leftScrollBlocked = dropOnToolbar ||
                dragFingerRawX <= scrollScreenLeft +
                    if (theme.floatingModule) 0f else theme.toolHitSize.toFloat(),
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
        // 收起钮在左侧（悬浮模块为左侧圆钮，工具视口在其右侧不重叠）：
        // 拖到圆钮上或拖出面板上方 = 移入工具栏，拖到首槽位不误判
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
