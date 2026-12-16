package com.board.ime.ui.panel

import android.graphics.Color
import android.content.Context
import android.graphics.Canvas
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.Gravity
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import com.board.ime.ui.KeyboardTheme

/**
 * v + 空格 打开的快捷面板（TOOLBOX 状态）。
 *
 * 与「更多」共用同一块固定高度的 TopPanel，展示**全部**工具
 * （剪贴板 / 表情 / 简繁 / 简洁 / 主题 / 翻译 / 语音 / 常用语 /
 * 符号 / 设置 / 切换键盘），横向可滑动。
 */
class ToolboxView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : LinearLayout(context, attrs, defStyleAttr), FloatingBarAnimatable {

    enum class Action {
        CLOSE,
        CLIPBOARD,
        PHRASES,
        SYMBOLS,
        EMOJI,
        SETTINGS,
        SWITCH_KEYBOARD,
        SCRIPT,
        MINIMAL,
        THEME,
        TRANSLATE,
        VOICE,
    }

    var onAction: ((Action) -> Unit)? = null

    private var theme: KeyboardTheme = KeyboardTheme.from(
        context,
        com.board.ime.settings.ThemeMode.SYSTEM,
    )

    private val closeSlot = PanelIconSlot(context, PanelIcon.CHEVRON_DOWN)
    private val capsuleRect = RectF()
    private val capsuleFaceRect = RectF()
    private val capsuleClipPath = Path()
    private val circleRect = RectF()
    private val row = LinearLayout(context)
    private val scroll = HorizontalScrollView(context)
    private val itemViews = ArrayList<Pair<Action, ToolItemView>>()

    // ---- 悬浮模块主条窄⇄宽（闲置窄胶囊 → 工具箱展开 / 返回收窄）----
    private val barAnimator = FloatingBarAnimator(
        owner = this,
        fullLeftPx = {
            FloatingModuleGeometry.mainBarLeftPx(
                width.toFloat(), height.toFloat(), resources.displayMetrics.density,
            )
        },
        onProgress = { progress, narrowLeft ->
            if (theme.floatingModule && narrowLeft.isFinite()) {
                val fullLeft = FloatingModuleGeometry.mainBarLeftPx(
                    width.toFloat(), height.toFloat(), resources.displayMetrics.density,
                )
                row.translationX = (narrowLeft - fullLeft) * (1f - progress)
                row.alpha = 0.35f + 0.65f * progress
            } else {
                row.translationX = 0f
                row.alpha = 1f
            }
        },
    )

    override val isBarAnimating: Boolean
        get() = barAnimator.isBarAnimating

    override fun currentMainLeftPx(): Float = barAnimator.currentMainLeftPx()

    /** 内容滑入结束时刻（uptimeMillis）：滑入期拦截触摸防误触移动中的工具 */
    private var contentRevealUntilMs = 0L

    private val isContentRevealing: Boolean
        get() = contentRevealUntilMs > android.os.SystemClock.uptimeMillis()

    /** 动画拦截触摸前清子项按下/拖动态，子项收不到 CANCEL 也不残留 */
    private fun clearChildPressedStates() {
        closeSlot.clearPressedState()
        itemViews.forEach { it.second.clearPressedState() }
    }

    /**
     * 主条动画与内容滑入同写 row.alpha/translationX：起主条动画
     * 前先 cancel 滑入的 ViewPropertyAnimator，否则逐帧互相覆盖。
     */
    private fun prepareForBarAnimation() {
        row.animate().cancel()
        contentRevealUntilMs = 0L
        clearChildPressedStates()
    }

    override fun playBarExpand(fromLeftPx: Float, narrowLeftPx: Float, onEnd: () -> Unit) {
        prepareForBarAnimation()
        barAnimator.playBarExpand(fromLeftPx, narrowLeftPx, onEnd)
    }

    override fun playBarShrink(toLeftPx: Float, fromLeftPx: Float, onEnd: () -> Unit) {
        prepareForBarAnimation()
        barAnimator.playBarShrink(toLeftPx, fromLeftPx, onEnd)
    }

    override fun cancelBarAnimation() {
        prepareForBarAnimation()
        barAnimator.cancelBarAnimation()
        row.translationY = 0f
    }

    /**
     * 输入→工具箱：主条已满宽不展开，工具内容从右侧滑入淡入，
     * 与闲置→工具箱的胶囊展开是两条不同的转化动画。
     * 主条动画中调用则先落满宽再滑入（同属性不打架）；
     * 跨宿主续接展开由 TopPanelController 走 playBarExpand，不走这里。
     */
    fun playContentReveal() {
        if (!theme.floatingModule ||
            !android.animation.ValueAnimator.areAnimatorsEnabled()
        ) return
        if (isBarAnimating) cancelBarAnimation()
        row.animate().cancel()
        clearChildPressedStates()
        row.alpha = 0.35f
        row.translationX = 24f * resources.displayMetrics.density
        row.translationY = 0f
        contentRevealUntilMs = android.os.SystemClock.uptimeMillis() + CONTENT_REVEAL_MS
        row.animate().alpha(1f).translationX(0f).setDuration(CONTENT_REVEAL_MS)
            .setInterpolator(android.view.animation.PathInterpolator(0.65f, 0f, 0.35f, 1f))
            .withEndAction { contentRevealUntilMs = 0L }
            .start()
    }

    override fun onDetachedFromWindow() {
        // 滑入/主条动画 detach 落终态并重置行变换，alpha 不卡半透明
        row.animate().cancel()
        contentRevealUntilMs = 0L
        barAnimator.finishOnDetach()
        row.alpha = 1f
        row.translationX = 0f
        row.translationY = 0f
        clearChildPressedStates()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (oldw > 0 && w != oldw) {
            barAnimator.rebaseForWidthDelta((w - oldw).toFloat())
        }
    }

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        // 主条展开/收窄、内容滑入中工具在移动：拦截防误触；左圆钮关闭仍放行
        if (theme.floatingModule && (isBarAnimating || isContentRevealing)) {
            val density = resources.displayMetrics.density
            val circleRight = FloatingModuleGeometry.circleRightPx(
                width.toFloat(), height.toFloat(), density,
            ) + FloatingModuleGeometry.GAP_DP * density / 2f
            if (ev.x > circleRight) {
                if (ev.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
                    clearChildPressedStates()
                }
                return true
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(closeSlot, LayoutParams(theme.toolHitSize, LayoutParams.MATCH_PARENT))

        row.orientation = HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        scroll.isHorizontalScrollBarEnabled = false
        scroll.overScrollMode = OVER_SCROLL_NEVER
        scroll.addView(row, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
        addView(scroll, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))

        entries.forEach { (action, icon, label) ->
            val item = ToolItemView(context, icon, label)
            item.onItemClick = { onAction?.invoke(action) }
            itemViews += action to item
            row.addView(item, LayoutParams(theme.moreItemWidth, LayoutParams.MATCH_PARENT))
        }

        closeSlot.contentDescription = "收起工具箱"
        closeSlot.onSlotClick = { onAction?.invoke(Action.CLOSE) }
        applyTheme(theme)
    }

    /** 粉白胶囊：整条进白色立体胶囊（厚度边 + 投影 + 高光），内容裁剪在胶囊内 */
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
            drawFloating(canvas, capsuleColor, density)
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
        capsuleClipPath.reset()
        val r = capsuleFaceRect.height() / 2f
        capsuleClipPath.addRoundRect(capsuleFaceRect, r, r, Path.Direction.CW)
        canvas.clipPath(capsuleClipPath)
        super.dispatchDraw(canvas)
        canvas.restoreToCount(save)
    }

    /**
     * 悬浮模块工具箱：左侧圆形关闭钮与主条分离悬浮（与候选栏同几何），
     * 主条左缘由展开/收窄进度驱动；工具裁剪在主条内不压圆钮。
     */
    private fun drawFloating(canvas: Canvas, capsuleColor: Int, density: Float) {
        val insetY = FloatingModuleGeometry.INSET_Y_DP * density
        val mainLeft = FloatingModuleGeometry.separatedMainLeftPx(
            currentMainLeftPx(), width.toFloat(), height.toFloat(), density,
        )
        val mainRight = FloatingModuleGeometry.mainBarRightPx(
            width.toFloat(), height.toFloat(), density,
        )
        capsuleRect.set(mainLeft, insetY, mainRight, height - insetY)
        com.board.ime.ui.CapsuleSurface.draw(
            canvas, capsuleRect, capsuleRect.height() / 2f,
            capsuleColor, theme.isDark, density, glass = true,
            faceOut = capsuleFaceRect,
        )
        val circleLeft = FloatingModuleGeometry.circleLeftPx(
            width.toFloat(), height.toFloat(), density,
        )
        val circleD = FloatingModuleGeometry.circleDiameterPx(height.toFloat(), density)
        capsuleRect.set(circleLeft, insetY, circleLeft + circleD, height - insetY)
        com.board.ime.ui.CapsuleSurface.draw(
            canvas, capsuleRect, capsuleRect.height() / 2f,
            capsuleColor, theme.isDark, density, glass = true,
        )
        val save = canvas.save()
        capsuleClipPath.reset()
        val r = capsuleFaceRect.height() / 2f
        capsuleClipPath.addRoundRect(capsuleFaceRect, r, r, Path.Direction.CW)
        // 圆钮区单独放行关闭图标
        circleRect.set(circleLeft, insetY, circleLeft + circleD, height - insetY)
        capsuleClipPath.addRoundRect(
            circleRect, circleRect.height() / 2f, circleRect.height() / 2f,
            Path.Direction.CW,
        )
        canvas.clipPath(capsuleClipPath)
        super.dispatchDraw(canvas)
        canvas.restoreToCount(save)
    }

    /** 开关型工具（简繁 / 简洁）的开启态高亮 */
    fun setActiveTools(active: Set<ToolId>) {
        itemViews.forEach { (action, view) ->
            view.active = when (action) {
                Action.SCRIPT -> ToolId.SCRIPT in active
                Action.MINIMAL -> ToolId.MINIMAL in active
                else -> false
            }
        }
    }

    fun applyTheme(theme: KeyboardTheme) {
        // 对称重置滑入变换（alpha/translationX/Y），与候选栏一致；
        // 主条动画中由动画器按当前进度恢复，不闪回满宽
        row.animate().cancel()
        contentRevealUntilMs = 0L
        clearChildPressedStates()
        if (!theme.floatingModule) cancelBarAnimation()
        this.theme = theme
        if (isBarAnimating) {
            barAnimator.refresh()
        } else {
            row.alpha = 1f
            row.translationX = 0f
            row.translationY = 0f
        }
        setBackgroundColor(Color.TRANSPARENT)
        val density = resources.displayMetrics.density
        if (theme.floatingModule) {
            // 左圆钮（关闭）+ 间距 + 主条工具，与候选栏同几何不遮挡
            setPadding(0, 0, 0, 0)
            val circleD = kotlin.math.round(
                FloatingModuleGeometry.circleDiameterPx(
                    theme.topPanelHeight.toFloat(), density,
                ),
            ).toInt()
            (closeSlot.layoutParams as? LayoutParams)?.let {
                it.width = circleD
                it.leftMargin = kotlin.math.round(
                    FloatingModuleGeometry.INSET_X_DP * density,
                ).toInt()
                it.rightMargin = kotlin.math.round(
                    FloatingModuleGeometry.GAP_DP * density,
                ).toInt()
                closeSlot.layoutParams = it
            }
            (scroll.layoutParams as? LayoutParams)?.let {
                it.rightMargin = kotlin.math.round(
                    FloatingModuleGeometry.INSET_X_DP * density,
                ).toInt()
                scroll.layoutParams = it
            }
            closeSlot.pressScaleEnabled = true
        } else {
            val capsulePad = if (theme.toolbarCapsuleBackground != null) (8f * density).toInt() else 0
            setPadding(capsulePad, 0, capsulePad, 0)
            (closeSlot.layoutParams as? LayoutParams)?.let {
                it.width = theme.toolHitSize
                it.leftMargin = 0
                it.rightMargin = 0
                closeSlot.layoutParams = it
            }
            (scroll.layoutParams as? LayoutParams)?.let {
                it.rightMargin = 0
                scroll.layoutParams = it
            }
            closeSlot.pressScaleEnabled = false
        }
        closeSlot.applyTheme(theme)
        itemViews.forEach { it.second.applyTheme(theme) }
        itemViews.forEach {
            (it.second.layoutParams as? LayoutParams)?.let { lp ->
                lp.width = theme.moreItemWidth
                it.second.layoutParams = lp
            }
        }
        requestLayout()
        invalidate()
    }

    fun desiredHeight(): Int = theme.topPanelHeight

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val desired = resolveSize(theme.topPanelHeight, heightMeasureSpec)
        if (measuredHeight != desired) setMeasuredDimension(measuredWidth, desired)
    }

    private data class Entry(val action: Action, val icon: PanelIcon, val label: String)

    private companion object {
        const val CONTENT_REVEAL_MS = 220L

        val entries = listOf(
            Entry(Action.CLIPBOARD, PanelIcon.CLIPBOARD, "剪贴板"),
            Entry(Action.EMOJI, PanelIcon.EMOJI, "表情"),
            Entry(Action.SCRIPT, PanelIcon.SCRIPT, "简繁切换"),
            Entry(Action.MINIMAL, PanelIcon.MINIMAL, "简洁模式"),
            Entry(Action.THEME, PanelIcon.THEME, "主题"),
            Entry(Action.TRANSLATE, PanelIcon.TRANSLATE, "翻译"),
            Entry(Action.VOICE, PanelIcon.VOICE, "语音"),
            Entry(Action.PHRASES, PanelIcon.PHRASES, "常用语"),
            // 符号入口用 # 图标（原铅笔 EDIT 像编辑，与底行「符号」对不上）
            Entry(Action.SYMBOLS, PanelIcon.SYMBOLS, "符号"),
            Entry(Action.SETTINGS, PanelIcon.SETTINGS, "设置"),
            Entry(Action.SWITCH_KEYBOARD, PanelIcon.SWITCH_KEYBOARD, "切换键盘"),
        )
    }
}
