package com.board.ime.ui.panel

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import com.board.ime.R
import com.board.ime.engine.Candidate
import com.board.ime.engine.CandidateDisplay
import com.board.ime.engine.InputMode
import com.board.ime.profile.AvatarStore
import com.board.ime.settings.BoardPreferences
import com.board.ime.ui.CapsuleFont
import com.board.ime.ui.KeyboardTheme
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * 候选栏（CANDIDATES 状态）。
 *
 * **默认只有一行**，中英文完全同构：
 * ```
 * 中文：  [nihao] │ 你好 │ 你还 │ 你 │ 尼 │ 泥 │ 逆 …
 * 英文：  [hel]   │ help │ hello …
 * ```
 * - 正在输入的拼音 / 单词就是这一行的**第一项**（纯文字，无底色块）
 * - 整行横向可滑动；滑动不改变键盘与 TopPanel 高度
 *
 * **P3：候选可带英文释义**（设置 → 外观 → 候选英文释义）。开启后每个候选
 * 在自己的格子里显示两行：中文（主）+ 英文（辅）：
 * ```
 * [ 苹果 ]  [ 工作 ]  [ 银行 ]
 * [ apple]  [ work ]  [ bank ]
 * ```
 * - 中文与英文属于**同一个候选 View**，一起滚动、一起点击、共享同一个 index；
 * - 没有释义的候选保持单行（不显示空白第二行）；
 * - 候选格宽 = max(中文宽, 英文宽) + 左右内边距；英文不换行 / 不省略，靠横向滚动看全；
 * - 面板总高度不变：两行仍在固定的 56dp 面板内完成。
 *
 * 性能：整行子 View 只在 `init` 里创建一次，之后每次候选更新只改
 * 文本 / 颜色 / 可见性（**不再 removeAllViews + 重新创建**），
 * 因此连续快速输入时不会产生大量 View 分配与 GC。
 * 候选格宽度只在 `onMeasure`（内容 / 字号 / 开关变化）时计算，滚动与每帧绘制都不重算。
 */
class CandidateBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : HorizontalScrollView(context, attrs, defStyleAttr), FloatingBarAnimatable {

    var onCandidateSelected: ((index: Int) -> Unit)? = null
    var onComposingClicked: (() -> Unit)? = null

    /** 点右侧「∨ / ∧」：展开 / 收起全部候选（对齐微信候选栏的展开按钮） */
    var onExpandToggled: (() -> Unit)? = null

    /** 悬浮模块皮肤：点左侧独立圆形「更多」钮（与候选主条分离） */
    var onMoreRequested: (() -> Unit)? = null

    /** 是否处于「展开全部候选」状态（决定右侧按钮画 ∨ 还是 ∧） */
    var expanded: Boolean = false
        private set

    fun setExpanded(value: Boolean) {
        if (expanded == value) return
        expanded = value
        invalidate()
    }

    /** 简洁模式：不显示拼音 pill、候选无选中色、无分割线，悬浮更多圆钮完全消失 */
    var minimal: Boolean = false
        private set

    fun setMinimal(value: Boolean) {
        if (minimal == value) return
        minimal = value
        moreTouching = false
        updateRowPadding()
        lastRenderedKey = null
        renderInternal()
        invalidate()
    }

    /** 悬浮主条满宽左缘：简洁模式无更多圆钮，主条收拢到面板左内缩 */
    private fun fullMainLeftPx(): Float =
        if (minimal) {
            FloatingModuleGeometry.INSET_X_DP * resources.displayMetrics.density
        } else {
            FloatingModuleGeometry.mainBarLeftPx(
                width.toFloat(), height.toFloat(), resources.displayMetrics.density,
            )
        }

    /** 行首内边距：悬浮非简洁让出圆钮+间距，简洁不留空位 */
    private fun updateRowPadding() {
        val floatingReserve = if (theme.floatingModule && !minimal) {
            kotlin.math.round(
                FloatingModuleGeometry.circleDiameterPx(
                    theme.topPanelHeight.toFloat(), resources.displayMetrics.density,
                ) + FloatingModuleGeometry.GAP_DP * resources.displayMetrics.density,
            ).toInt()
        } else 0
        row.setPadding(
            theme.panelHorizontalPadding + floatingReserve,
            0,
            theme.panelHorizontalPadding + actionWidthPx +
                (8f * resources.displayMetrics.density).toInt(),
            0,
        )
    }

    /**
     * 首个候选 / 联想词高亮（设置开关，默认开）：关时首个候选无选中遮罩、
     * 无特殊字体颜色，整个候选 / 联想列统一普通色。监听偏好即时生效
     * （设置页预览与真键盘共用本视图）。
     */
    private var firstHighlight = true

    private val preferences by lazy { BoardPreferences(context.applicationContext) }

    private var avatar: Bitmap? = null
    private var avatarAsMoreIcon = false
    private val avatarPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val avatarMatrix = Matrix()
    // 头像 shader 按 bitmap 缓存，逐帧只更新 localMatrix
    private var avatarShader: BitmapShader? = null
    private var avatarShaderBitmap: Bitmap? = null

    /** 内容滑入结束时刻（uptimeMillis）：滑入期拦截触摸防误选移动中的候选 */
    private var contentRevealUntilMs = 0L

    /** 内容实际左右缘（行坐标，onLayout 更新）：渐隐判定用 */
    private var contentLeftPx = 0f
    private var contentRightPx = 0f

    private fun refreshAvatar() {
        avatarAsMoreIcon = preferences.avatarAsMoreIcon
        val bitmap = AvatarStore.loadBitmap(context.applicationContext)
        if (avatar !== bitmap) avatar = bitmap
        invalidate()
    }

    private val highlightListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == preferences.firstCandidateHighlightKey) {
            val enabled = preferences.firstCandidateHighlightEnabled
            if (firstHighlight != enabled) {
                firstHighlight = enabled
                lastRenderedKey = null
                renderInternal()
            }
        }
        if (key == AvatarStore.KEY_AVATAR_UPDATED_AT ||
            key == preferences.avatarAsMoreIconKey
        ) refreshAvatar()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        preferences.registerListener(highlightListener)
        refreshAvatar()
        val enabled = preferences.firstCandidateHighlightEnabled
        if (firstHighlight != enabled) {
            firstHighlight = enabled
            lastRenderedKey = null
            renderInternal()
        }
    }

    override fun onDetachedFromWindow() {
        preferences.unregisterListener(highlightListener)
        // 内容滑入/主条动画 detach 落终态并重置行变换：
        // 收窄落终态的 alpha=0.35 或滑入中途的 alpha/位移
        // 不能卡到重挂后（候选半透明/错位）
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

    override fun onLayout(
        changed: Boolean, left: Int, top: Int, right: Int, bottom: Int,
    ) {
        super.onLayout(changed, left, top, right, bottom)
        // 内容实际左右缘（行坐标）：渐隐只在内容真的进入渐隐区时画，
        // 不拿行尾 padding 当内容
        var contentLeft = Float.MAX_VALUE
        var contentRight = 0f
        for (i in 0 until row.childCount) {
            val child = row.getChildAt(i)
            if (child.visibility != VISIBLE) continue
            if (child.left.toFloat() < contentLeft) contentLeft = child.left.toFloat()
            if (child.right.toFloat() > contentRight) contentRight = child.right.toFloat()
        }
        contentLeftPx = if (contentLeft == Float.MAX_VALUE) 0f else contentLeft
        contentRightPx = contentRight
    }

    // ---- 悬浮模块主条窄⇄宽（待机窄胶囊 → 输入展开候选栏）----
    private val barAnimator = FloatingBarAnimator(
        owner = this,
        fullLeftPx = { fullMainLeftPx() },
        onProgress = { progress, narrowLeft ->
            if (theme.floatingModule && narrowLeft.isFinite()) {
                val fullLeft = fullMainLeftPx()
                // 候选随胶囊展开从右侧滑入落位，与表面左缘同一进度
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

    /** 动画拦截触摸前清子项按下态，子项收不到 CANCEL 也不残留 */
    private fun clearChildPressedStates() {
        pillView.isPressed = false
        hintView.isPressed = false
        candidateViews.forEach { it.isPressed = false }
    }

    /**
     * 主条动画与内容滑入同写 row.alpha/translationX：起主条动画
     * 前先 cancel 滑入的 ViewPropertyAnimator，否则两者逐帧互相
     * 覆盖，内容抖动/透明度错乱。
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
     * 工具箱→输入：主条已满宽不展开，候选内容从右侧滑入淡入，
     * 与闲置→输入的胶囊展开是两条不同的转化动画。
     * 主条动画中调用则先落满宽再滑入（同属性不打架）；
     * 跨宿主续接展开由 TopPanelController 走 playBarExpand，不走这里。
     */
    fun playContentReveal() {
        if (!theme.floatingModule || !android.animation.ValueAnimator.areAnimatorsEnabled()) return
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

    private val isContentRevealing: Boolean
        get() = contentRevealUntilMs > android.os.SystemClock.uptimeMillis()

    private var theme: KeyboardTheme = KeyboardTheme.from(
        context,
        com.board.ime.settings.ThemeMode.SYSTEM,
    )

    private val row = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    // 必须先于 init 声明：init 会调用 applyTheme() -> render()
    private var candidates: List<Candidate> = emptyList()
    private var composing: CharSequence = ""
    private var statusText: String? = null
    private var lastRenderedKey: String? = null
    private var lastPill: String? = null

    /** 预创建并复用的子 View（顺序固定：pill │ 候选0 │ 候选1 …） */
    private val pillView = TextView(context)
    private val firstDivider = View(context)
    private val candidateViews = ArrayList<CandidateItemView>(MAX_CANDIDATES)
    private val candidateDividers = ArrayList<View>(MAX_CANDIDATES)
    private val hintView = TextView(context)

    /** 中文候选 View：一个候选 = 一个整体 View（可含英文第二行），点击 / 滚动都不可拆分 */
    private class CandidateItemView(context: Context) : View(context) {

        private val chinesePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT
        }
        private val englishPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT
        }

        private var chineseText: String = ""
        private var englishText: String? = null
        private var horizontalPadding: Int = 0
        private var minWidthPx: Int = 0
        private var panelHeightPx: Int = 0

        fun applyStyle(
            textSizePx: Float,
            englishTextSizePx: Float,
            minWidth: Int,
            padding: Int,
            panelHeight: Int,
            typeface: Typeface = Typeface.DEFAULT,
        ) {
            if (chinesePaint.typeface != typeface) {
                chinesePaint.typeface = typeface
                englishPaint.typeface = typeface
                requestLayout()
                invalidate()
            }
            var changed = false
            if (chinesePaint.textSize != textSizePx) {
                chinesePaint.textSize = textSizePx
                changed = true
            }
            if (englishPaint.textSize != englishTextSizePx) {
                englishPaint.textSize = englishTextSizePx
                changed = true
            }
            if (minWidthPx != minWidth) {
                minWidthPx = minWidth
                changed = true
            }
            if (horizontalPadding != padding) {
                horizontalPadding = padding
                changed = true
            }
            if (panelHeightPx != panelHeight) {
                panelHeightPx = panelHeight
                changed = true
            }
            if (changed) requestLayout()
        }

        /** 更新两行文本与颜色；文本变化才 requestLayout（颜色变化只 invalidate） */
        fun setContent(
            chinese: String,
            english: String?,
            chineseColor: Int,
            englishColor: Int,
        ) {
            val normalizedEnglish = english?.takeIf { CandidateItemMetrics.showsEnglishLine(it) }
            if (chineseText != chinese || englishText != normalizedEnglish) {
                chineseText = chinese
                englishText = normalizedEnglish
                requestLayout()
            }
            chinesePaint.color = chineseColor
            englishPaint.color = englishColor
            invalidate()
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val chineseWidth = ceil(chinesePaint.measureText(chineseText).toDouble()).toInt()
            val englishWidth = if (CandidateItemMetrics.showsEnglishLine(englishText)) {
                ceil(englishPaint.measureText(englishText!!).toDouble()).toInt()
            } else {
                0
            }
            val desiredWidth = CandidateItemMetrics.requiredWidth(
                chineseWidth = chineseWidth,
                englishWidth = englishWidth,
                horizontalPadding = horizontalPadding,
                minWidth = minWidthPx,
            )
            setMeasuredDimension(
                desiredWidth,
                resolveSize(panelHeightPx, heightMeasureSpec),
            )
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (chineseText.isEmpty()) return

            val chineseMetrics = chinesePaint.fontMetrics
            val chineseHeight = chineseMetrics.descent - chineseMetrics.ascent
            val showEnglish = CandidateItemMetrics.showsEnglishLine(englishText)
            val englishMetrics = englishPaint.fontMetrics
            val englishHeight = if (showEnglish) {
                englishMetrics.descent - englishMetrics.ascent
            } else {
                0f
            }
            val totalHeight = chineseHeight + englishHeight
            val top = (height - totalHeight) / 2f
            val centerX = width / 2f

            canvas.drawText(chineseText, centerX, top - chineseMetrics.ascent, chinesePaint)
            if (showEnglish) {
                canvas.drawText(
                    englishText!!,
                    centerX,
                    top + chineseHeight - englishMetrics.ascent,
                    englishPaint,
                )
            }
        }
    }

    /** 选中背景：一个实例复用给所有候选（切换选中态时只是换引用，不新建 drawable） */
    private var selectedBackground: GradientDrawable? = null

    /**
     * 选中背景的「内缩版」：chip 视觉高度保持 32dp，但候选 View 撑满 56dp 面板，
     * 这样**点击区域 = 面板高度（56dp）**，而视觉仍是原来的小圆角块。
     */
    private var selectedBackgroundInset: InsetDrawable? = null

    /**
     * 两行候选的选中背景：内缩更小，圆角块包住「中文 + 英文」两行（仍不超出固定面板高度）。
     */
    private var selectedBackgroundTwoLine: InsetDrawable? = null

    /**
     * 右侧「展开全部候选」按钮：不新增 View、不使用渐变。
     *
     * 在行尾预留 [actionWidthPx] 宽的空带，在里面画一个 `∨`（展开）/ `∧`（收起）；
     * 按钮钉在**可视区右端**，点击判定见 [onTouchEvent]。不遮挡候选文字、
     * 不占用候选点击区域（空带本身不是候选）。
     */
    private val actionWidthPx = resources.getDimensionPixelSize(R.dimen.kb_candidate_action_width)

    /** 与工具栏「收起键盘」完全同源的同款图标渲染器（大小 / 线宽 / 圆角一致） */
    private val painter = PanelIconPainter(resources)

    /** 右侧展开按钮这一条是否正在被按下（只用于 tap 判定，不影响横向滑动） */
    private var actionTouching = false

    /** 悬浮模块圆形更多钮是否正在被按下（缩放反馈 + tap 判定） */
    private var moreTouching = false

    /** 右侧展开按钮左侧的渐隐画笔：候选在进入按钮区前先淡出，不再用实色遮罩（实色与半透明托盘必然色差） */
    private val hintFadePaint = Paint().apply { style = Paint.Style.FILL }
    private val capsuleRect = RectF()
    private val capsuleFaceRect = RectF()
    private var hintFadeShaderKey: Long = Long.MIN_VALUE
    private val leftFadePaint = Paint().apply { style = Paint.Style.FILL }
    private var leftFadeShaderKey: Long = Long.MIN_VALUE

    init {
        isHorizontalScrollBarEnabled = false
        overScrollMode = OVER_SCROLL_NEVER
        row.setPadding(
            theme.panelHorizontalPadding,
            0,
            // 末候选尾 padding 额外 8dp：滑到尾时末候选不贴展开箭头/渐隐区
            theme.panelHorizontalPadding + actionWidthPx +
                (8f * resources.displayMetrics.density).toInt(),
            0,
        )
        addView(
            row,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        row.addView(pillView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, theme.candidateChipHeight))
        row.addView(firstDivider, dividerParams())
        repeat(MAX_CANDIDATES) { index ->
            if (index > 0) {
                val divider = View(context)
                candidateDividers += divider
                row.addView(divider, dividerParams())
            }
            val view = CandidateItemView(context)
            candidateViews += view
            row.addView(
                view,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.MATCH_PARENT),
            )
        }
        row.addView(
            hintView,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.MATCH_PARENT),
        )

        firstHighlight = preferences.firstCandidateHighlightEnabled
        applyTheme(theme)
    }

    fun applyTheme(theme: KeyboardTheme) {
        // 对称重置滑入变换（alpha/translationX/Y 三者都清，
        // 旧式漏 translationX，滑入中途切主题候选错位残留）；
        // 主条动画中则由动画器按当前进度恢复变换，不闪回满宽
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
        painter.roundedIcons = theme.toolbarCapsuleBackground != null
        painter.glassIcons = theme.floatingModule
        painter.kittyMoreIcon = theme.useKittyMoreIcon
        painter.darkMode = theme.isDark
        setBackgroundColor(Color.TRANSPARENT)
        // 悬浮模块：行首让出圆形更多钮+间距（简洁模式无圆钮不让）；
        // 横滚裁剪在主条内（见 drawFloating），候选不会滑到圆钮下
        updateRowPadding()

        selectedBackground = GradientDrawable().apply {
            setColor(theme.candidateSelectedBackground)
            // 「候选 Chip 圆角」是外观设置里的独立项；之前写死 radiusSmall 导致调了没反应
            cornerRadius = theme.candidateCornerRadius
        }
        selectedBackgroundInset = insetChip(selectedBackground!!, theme.candidateChipHeight)
        // 两行模式：内缩更小，圆角块包住两行；仍受固定面板高度约束（不会撑高）
        val twoLineHeight = (theme.topPanelHeight - theme.spaceXs * 2)
            .coerceAtLeast(theme.candidateChipHeight)
        selectedBackgroundTwoLine = insetChip(selectedBackground!!, twoLineHeight)

        val capsuleTypeface = CapsuleFont.resolve(
            context, theme.useHandwrittenFont, Typeface.DEFAULT, owner = this,
        ) { if (this.theme.useHandwrittenFont) applyTheme(this.theme) }
        pillView.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, theme.pinyinTextSize)
            setTextColor(theme.candidateText)
            typeface = capsuleTypeface
            includeFontPadding = false
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(theme.candidatePaddingHorizontal, 0, theme.candidatePaddingHorizontal, 0)
            // 拼音串直接落在候选栏上，不再垫底色块（用户反馈像一层遮罩）
            background = null
            isClickable = true
            setOnClickListener { onComposingClicked?.invoke() }
            layoutParams = (layoutParams as LinearLayout.LayoutParams).apply {
                // 视觉仍是 32dp pill（背景内缩），点击区域撑满 56dp 面板
                height = LinearLayout.LayoutParams.MATCH_PARENT
            }
        }

        candidateViews.forEach { view ->
            view.applyStyle(
                textSizePx = theme.candidateTextSize,
                englishTextSizePx = theme.candidateEnglishTextSize,
                minWidth = theme.candidateMinWidth,
                padding = theme.candidatePaddingHorizontal,
                panelHeight = theme.topPanelHeight,
                typeface = capsuleTypeface,
            )
            view.layoutParams = (view.layoutParams as LinearLayout.LayoutParams).apply {
                // 点击区域撑满面板；视觉高度由选中背景的内缩控制
                height = LinearLayout.LayoutParams.MATCH_PARENT
            }
            view.isClickable = true
            view.setOnClickListener { onCandidateSelected?.invoke(view.tag as? Int ?: -1) }
        }
        hintView.apply {
            typeface = capsuleTypeface
            setTextSize(TypedValue.COMPLEX_UNIT_PX, theme.functionKeyTextSize)
            setTextColor(theme.candidateMutedText)
            gravity = Gravity.CENTER_VERTICAL
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        candidateDividers.forEach { divider ->
            divider.setBackgroundColor(theme.divider)
            val params = divider.layoutParams as LinearLayout.LayoutParams
            params.width = dividerWidth()
            params.height = dividerHeight()
        }
        firstDivider.setBackgroundColor(theme.divider)
        val firstParams = firstDivider.layoutParams as LinearLayout.LayoutParams
        firstParams.width = dividerWidth()
        firstParams.height = dividerHeight()

        lastRenderedKey = null
        render(candidates, InputMode.ENGLISH, composing, statusText)
    }

    fun desiredHeight(): Int = theme.topPanelHeight

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val desired = resolveSize(theme.topPanelHeight, heightMeasureSpec)
        if (measuredHeight != desired) {
            setMeasuredDimension(measuredWidth, desired)
        }
    }

    /**
     * @param candidates 候选词（第一个视为「当前选中」）
     * @param mode 当前输入状态（保留参数：中英文现在共用同一行布局）
     * @param composing 正在输入的内容（拼音 / 单词）
     * @param statusText 引擎状态提示，仅在没有候选时显示
     */
    fun render(
        candidates: List<Candidate>,
        mode: InputMode,
        composing: CharSequence,
        statusText: String?,
    ) {
        this.candidates = candidates
        this.composing = composing
        this.statusText = statusText
        renderInternal()
    }

    fun clear() {
        candidates = emptyList()
        composing = ""
        statusText = null
        lastRenderedKey = null
        // 输入框切换 / 失去焦点后回到行首：否则下次组词 pill 恰好相同（或无 pill 的
        // 联想候选）时横滚位置会残留在旧位置，首选候选不在可视区。
        lastPill = null
        lastSegmentFocus = -1
        scrollTo(0, 0)
        renderInternal()
    }

    /** 上一次的拆解焦点段下标（-1 = 不在拆解态） */
    private var lastSegmentFocus = -1

    /**
     * 拆解焦点段变化（点段切换 / 选完一段自动推进）时横滚回行首：
     * 候选已换成新焦点段的，但 pill（混合串）可能不变，
     * 只靠 pill 变化回首会让新候选停留在旧的横滚位置。
     */
    fun setSegmentFocus(index: Int) {
        if (index == lastSegmentFocus) return
        lastSegmentFocus = index
        if (index >= 0) scrollTo(0, 0)
    }

    private fun renderInternal() {
        val list = candidates.orEmpty()
        val hint = statusText

        // 正在输入的内容作为第一项；如果它已经等于第一个候选（英文模式）就不再重复
        val composingValue = composing.toString()
        val pill = composingValue.takeIf {
            it.isNotEmpty() && list.firstOrNull()?.text != it
        }

        // 释义 / enabled / isHint / isRawInput 也进入 key：它们决定颜色、选中底、
        // 可点性与悬浮皮肤下藏不藏原样，只变标志不变文字时也必须重绘；
        // 普通刷新（相同内容）仍然早退
        val key = (pill ?: "") + "|" +
            list.joinToString("|") {
                it.label + "\u0001" + it.englishGloss.orEmpty() +
                    (if (it.enabled) "\u00011" else "\u00010") +
                    (if (it.isHint) "1" else "0") +
                    (if (it.isRawInput) "1" else "0")
            } +
            "#" + hint.orEmpty()
        if (key == lastRenderedKey) return
        val wasEmpty = lastRenderedKey.isNullOrEmpty() || lastRenderedKey == "|#"
        lastRenderedKey = key

        // 粉白胶囊：候选首次出现时整行淡入上浮（120ms）；连打更新不动画，避免闪烁。
        // 悬浮模块由窄胶囊展开动画统一驱动，不叠加淡入（会与展开进度打架）。
        if (theme.toolbarCapsuleBackground != null && !theme.floatingModule &&
            wasEmpty && list.isNotEmpty()
        ) {
            row.animate().cancel()
            row.alpha = 0.35f
            row.translationY = 6f * resources.displayMetrics.density
            row.animate().alpha(1f).translationY(0f).setDuration(120L)
                .setInterpolator(android.view.animation.DecelerateInterpolator())
                .start()
        } else if (list.isEmpty() && !isBarAnimating) {
            row.animate().cancel()
            contentRevealUntilMs = 0L
            row.alpha = 1f
            row.translationX = 0f
            row.translationY = 0f
        }

        // ---- 拼音 pill ----
        // 简洁模式：不显示正在输入的拼音 / 单词，只留候选词
        val showPill = pill != null && !minimal && !theme.floatingModule
        pillView.visibility = if (showPill) VISIBLE else GONE
        if (pill != null) pillView.text = pill
        firstDivider.visibility = if (showPill && list.isNotEmpty()) VISIBLE else GONE

        // ---- 候选 ----
        // 悬浮皮肤「候选只出词」：只藏 isRawInput 来源标记的原样输入，
        // 绝不按 text == composing 猜——九键 composing 就是首选词、
        // 日语 composing 是假名、自定义词也可能等于组词串，按文字比对
        // 会误藏真候选。生词只剩原样时不藏，候选栏不整条空白。
        // 高亮与空格语义一致：英文空格上屏原样、不选纠错，原样首项
        // 被藏后高亮不顺延给第一个可见纠错（见 CandidateDisplay）。
        val hiddenIndices = CandidateDisplay.hiddenIndices(list, theme.floatingModule)
        val highlightIndex = CandidateDisplay.highlightIndex(list, theme.floatingModule)
        val shown = list.take(MAX_CANDIDATES)
        var anyVisibleBefore = false
        for (index in candidateViews.indices) {
            val view = candidateViews[index]
            val candidate = shown.getOrNull(index)
            val divider = candidateDividers.getOrNull(index - 1)
            if (candidate == null || index in hiddenIndices) {
                view.visibility = GONE
                view.tag = null
                divider?.visibility = GONE
                continue
            }
            // 简洁模式：候选之间不画分割线；首个可见候选前也不画
            // （原样首项被藏时不能在行首留一条孤线）
            if (divider != null) {
                divider.visibility = if (minimal || !anyVisibleBefore) GONE else VISIBLE
            }
            anyVisibleBefore = true
            view.visibility = VISIBLE
            // 候选 index：与引擎给出的候选列表下标完全一致（英文释义不参与）
            view.tag = index
            // 首选高亮开关关：首个候选与其它候选完全同色、无遮罩底
            val selected = index == highlightIndex && firstHighlight
            val chineseColor = when {
                candidate.isHint -> theme.candidateMutedText
                // 简洁模式：候选无选中色，首个候选也用普通文字色
                selected && !minimal -> theme.candidateSelectedText
                else -> theme.candidateText
            }
            // 中文（label）与英文（englishGloss）属于同一个 View：一起绘制 / 一起点击
            view.setContent(
                chinese = candidate.label,
                english = candidate.englishGloss,
                chineseColor = chineseColor,
                englishColor = theme.candidateMutedText,
            )
            val twoLine = CandidateItemMetrics.showsEnglishLine(candidate.englishGloss)
            view.background = when {
                minimal -> null
                selected && twoLine -> selectedBackgroundTwoLine
                selected -> selectedBackgroundInset
                else -> null
            }
            view.isClickable = candidate.enabled
        }

        // ---- 状态提示（只在没有候选时）----
        hintView.visibility = if (list.isEmpty() && !hint.isNullOrBlank()) VISIBLE else GONE
        if (!hint.isNullOrBlank()) hintView.text = hint

        // 只有「正在输入的内容」变化时才回到行首，避免每次候选更新都触发滚动
        if (pill != lastPill) {
            lastPill = pill
            scrollTo(0, 0)
        }
    }

    private fun dividerParams(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(dividerWidth(), dividerHeight()).apply {
            gravity = Gravity.CENTER_VERTICAL
            // 候选间距收紧到 spaceXs：一屏尽量多显示几个候选（对齐搜狗/讯飞
            // 一屏 9 个候选的密度），总量提升仍靠“一页更多候选 + 横向滑动”。
            val gap = theme.spaceXs
            setMargins(gap, 0, gap, 0)
        }

    /** 把 chip 背景上下内缩到 [visualHeight]：视觉高度受控，但 View 本身撑满面板（点击区域更大） */
    private fun insetChip(shape: GradientDrawable, visualHeight: Int): InsetDrawable {
        val inset = ((theme.topPanelHeight - visualHeight) / 2).coerceAtLeast(0)
        return InsetDrawable(shape, 0, inset, 0, inset)
    }

    /**
     * 右侧渐隐带（箭头区左侧）：渐变在本地坐标 [-fadeWidth, 0] 建一次
     * 按面色+带宽缓存，绘制时平移画布到箭头区左缘——旧式把滚动位置
     * 编进渐变坐标，横滚/动画逐帧新建 LinearGradient 分配。
     * 只在内容真的进入渐隐区时调用（调用方判定）。
     */
    private fun drawRightFade(
        canvas: Canvas, stripLeft: Float, top: Float, bottom: Float,
        fadeWidth: Float, fadeBase: Int,
    ) {
        val key = ((fadeBase.toLong() and 0xFFFFFFFFL) shl 32) or
            (fadeWidth.toBits().toLong() and 0xFFFFFFFFL)
        if (key != hintFadeShaderKey) {
            hintFadeShaderKey = key
            hintFadePaint.shader = android.graphics.LinearGradient(
                -fadeWidth, 0f, 0f, 0f,
                intArrayOf(fadeBase and 0x00FFFFFF, fadeBase),
                floatArrayOf(0f, 1f),
                android.graphics.Shader.TileMode.CLAMP,
            )
        }
        val save = canvas.save()
        canvas.translate(stripLeft, 0f)
        canvas.drawRect(-fadeWidth, top, 0f, bottom, hintFadePaint)
        canvas.restoreToCount(save)
    }

    /** 左侧渐隐带（主条左缘）：本地坐标 [0, fadeWidth] 缓存渐变，同上 */
    private fun drawLeftFade(
        canvas: Canvas, leftEdge: Float, top: Float, bottom: Float,
        fadeWidth: Float, surface: Int,
    ) {
        val key = ((surface.toLong() and 0xFFFFFFFFL) shl 32) or
            (fadeWidth.toBits().toLong() and 0xFFFFFFFFL)
        if (key != leftFadeShaderKey) {
            leftFadeShaderKey = key
            leftFadePaint.shader = android.graphics.LinearGradient(
                0f, 0f, fadeWidth, 0f,
                intArrayOf(surface, surface and 0x00FFFFFF),
                floatArrayOf(0f, 1f),
                android.graphics.Shader.TileMode.CLAMP,
            )
        }
        val save = canvas.save()
        canvas.translate(leftEdge, 0f)
        canvas.drawRect(0f, top, fadeWidth, bottom, leftFadePaint)
        canvas.restoreToCount(save)
    }

    /**
     * 右侧滚动提示：只有「还能向右滚」时才画一个极简 `›`。
     *
     * 状态每次绘制时从 [canScrollHorizontally] 现算，因此：滑到最右自动消失、
     * 回到最左自动重现、候选内容变化后也自动正确，无需额外状态同步。
     * 提示画在行尾预留的空带里，不覆盖候选文字、不占用候选点击区域。
     */
    override fun dispatchDraw(canvas: Canvas) {
        if (theme.floatingModule && width > 0 && height > 0) {
            drawFloating(canvas)
            return
        }
        // 粉白胶囊：候选栏整条放进白色立体胶囊（厚度边 + 投影 + 高光），
        // 固定在可视区（不随横滚移动），与工具栏胶囊条同款
        val capsuleColor = theme.toolbarCapsuleBackground
        if (capsuleColor != null && width > 0 && height > 0) {
            val density = resources.displayMetrics.density
            capsuleRect.set(
                scrollX + 8f * density, 5f * density,
                scrollX + width - 8f * density, height - 5f * density,
            )
            com.board.ime.ui.CapsuleSurface.draw(
                canvas, capsuleRect, capsuleRect.height() / 2f,
                capsuleColor, theme.isDark, density, glass = theme.floatingModule,
                faceOut = capsuleFaceRect,
            )
        }
        // 展开态即使候选暂时为空（删到无候选 / 该段无候选）也必须画 ∧：
        // 否则用户被困在展开态，没有收起入口。
        if (candidates.isEmpty() && !expanded) {
            super.dispatchDraw(canvas)
            return
        }
        // 右侧固定「展开全部候选」按钮区：候选滚动到这里之前先被裁掉 + 渐隐，
        // 按钮下方什么都不铺——托盘/胶囊面原样透出，颜色与整体严格一致。
        val stripRight = (scrollX + width).toFloat()
        val stripLeft = stripRight - theme.panelHorizontalPadding - actionWidthPx
        val fadeWidth = 16f * resources.displayMetrics.density
        val save = canvas.save()
        canvas.clipRect(scrollX.toFloat(), 0f, stripLeft, height.toFloat())
        super.dispatchDraw(canvas)
        canvas.restoreToCount(save)
        // 渐隐带：从透明渐变到背景本色（胶囊皮肤渐变到胶囊面色），
        // 候选字在带内自然淡出；内容没进箭头区时不画，
        // 不在空胶囊/末候选尾巴上盖一条渐变
        if (contentRightPx + row.translationX > stripLeft - fadeWidth) {
            val fadeBase = capsuleColor ?: theme.keyboardBackground
            if (capsuleColor != null) {
                drawRightFade(
                    canvas, stripLeft, capsuleFaceRect.top, capsuleFaceRect.bottom,
                    fadeWidth, fadeBase,
                )
            } else {
                drawRightFade(
                    canvas, stripLeft, 0f, height.toFloat(), fadeWidth, fadeBase,
                )
            }
        }
        val cx = stripLeft + actionWidthPx / 2f
        val cy = height / 2f
        val icon = if (expanded) PanelIcon.CHEVRON_UP else PanelIcon.CHEVRON_DOWN
        if (capsuleColor != null) {
            val shadowColor = if (theme.isDark) {
                Color.argb(110, 0, 0, 0)
            } else {
                Color.argb(42, 110, 70, 90)
            }
            painter.draw(
                canvas, cx, cy + 1.2f * resources.displayMetrics.density,
                theme.toolIconSize, icon, shadowColor,
            )
        }
        painter.draw(canvas, cx, cy, theme.toolIconSize, icon, theme.candidateMutedText)
    }

    /**
     * 悬浮模块候选栏：左侧圆形「更多」钮与主条（候选 + 主条内右侧展开箭头）
     * 分离悬浮，中间明显间距；两者同面色同高度，融合时无色差。
     * 候选横滚裁剪在主条内（左缘不进圆钮区、进入箭头区前渐隐），
     * 圆钮固定在可视区左端，永不被候选遮挡。
     */
    private fun drawFloating(canvas: Canvas) {
        val density = resources.displayMetrics.density
        val surface = theme.floatingModuleSurface
        // 展开/收窄动画中主条左缘由进度驱动：待机窄胶囊靠右，
        // 输入时向左展开为候选栏宽，结束输入反向收窄
        val mainLeft = if (minimal) {
            FloatingModuleGeometry.INSET_X_DP * density
        } else {
            FloatingModuleGeometry.separatedMainLeftPx(
                currentMainLeftPx(), width.toFloat(), height.toFloat(), density,
            )
        }
        val mainRight = FloatingModuleGeometry.mainBarRightPx(
            width.toFloat(), height.toFloat(), density,
        )
        capsuleRect.set(
            scrollX + mainLeft,
            FloatingModuleGeometry.INSET_Y_DP * density,
            scrollX + mainRight,
            height - FloatingModuleGeometry.INSET_Y_DP * density,
        )
        com.board.ime.ui.CapsuleSurface.draw(
            canvas, capsuleRect, capsuleRect.height() / 2f,
            surface, theme.isDark, density, glass = theme.floatingModule,
            faceOut = capsuleFaceRect,
        )
        // 圆形更多钮（按下缩放反馈）；简洁模式完全不画
        val circleLeft = FloatingModuleGeometry.circleLeftPx(
            width.toFloat(), height.toFloat(), density,
        )
        val circleD = FloatingModuleGeometry.circleDiameterPx(height.toFloat(), density)
        val scale = if (moreTouching) 0.92f else 1f
        val shrink = circleD * (1f - scale) / 2f
        if (!minimal) {
            capsuleRect.set(
                scrollX + circleLeft + shrink,
                FloatingModuleGeometry.INSET_Y_DP * density + shrink,
                scrollX + circleLeft + circleD - shrink,
                height - FloatingModuleGeometry.INSET_Y_DP * density - shrink,
            )
            com.board.ime.ui.CapsuleSurface.draw(
                canvas, capsuleRect, capsuleRect.height() / 2f,
                surface, theme.isDark, density, glass = theme.floatingModule,
            )
        }

        val showChevron = candidates.isNotEmpty() || expanded
        val stripRight = scrollX + mainRight
        val stripLeft = stripRight - theme.panelHorizontalPadding - actionWidthPx
        val clipRight = if (showChevron) stripLeft else stripRight
        val save = canvas.save()
        // 左裁剪在主条左缘：候选横滚时不滑进间距/圆钮区，圆钮不被遮挡
        canvas.clipRect(scrollX + mainLeft, 0f, clipRight, height.toFloat())
        super.dispatchDraw(canvas)
        canvas.restoreToCount(save)
        // 主条左缘渐隐：只在已横滚（scrollX>0）且内容真的进入
        // 左渐隐区时画；静止在行首时不盖首个候选左缘
        run {
            val fadeWidth = 16f * density
            val leftEdge = scrollX + mainLeft
            if (scrollX > 0 &&
                contentLeftPx + row.translationX < leftEdge + fadeWidth
            ) {
                drawLeftFade(
                    canvas, leftEdge, capsuleFaceRect.top, capsuleFaceRect.bottom,
                    fadeWidth, surface,
                )
            }
        }

        if (showChevron) {
            val fadeWidth = 16f * density
            // 右渐隐只在内容进入箭头区时画，候选少时不盖末候选/空表面
            if (contentRightPx + row.translationX > stripLeft - fadeWidth) {
                drawRightFade(
                    canvas, stripLeft, capsuleFaceRect.top, capsuleFaceRect.bottom,
                    fadeWidth, surface,
                )
            }
            val icon = if (expanded) PanelIcon.CHEVRON_UP else PanelIcon.CHEVRON_DOWN
            // 展开箭头随主条展开淡入、收窄淡出，不在窄胶囊上突然出现
            val chevronColor = Color.argb(
                (Color.alpha(theme.candidateMutedText) * barAnimator.progress).toInt(),
                Color.red(theme.candidateMutedText),
                Color.green(theme.candidateMutedText),
                Color.blue(theme.candidateMutedText),
            )
            painter.draw(
                canvas, stripLeft + actionWidthPx / 2f, height / 2f,
                theme.toolIconSize, icon, chevronColor,
            )
        }
        // 更多图标居圆钮中心；简洁模式图标/头像完全不画
        if (minimal) return
        val moreSize = theme.toolIconSize * if (moreTouching) 0.88f else 1f
        val bmp = avatar
        if (avatarAsMoreIcon && bmp != null) {
            val diameter = minOf(moreSize * 1.3f, circleD * 0.66f)
            if (diameter > 0f) {
                val cx = scrollX + circleLeft + circleD / 2f
                val cy = height / 2f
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
                avatarMatrix.postTranslate(cx - bmp.width * scale / 2f, cy - bmp.height * scale / 2f)
                shader.setLocalMatrix(avatarMatrix)
                avatarPaint.shader = shader
                canvas.drawCircle(cx, cy, diameter / 2f, avatarPaint)
                avatarPaint.shader = null
            }
        } else {
            painter.draw(
                canvas, scrollX + circleLeft + circleD / 2f, height / 2f,
                moreSize, PanelIcon.MORE, theme.iconColor,
            )
        }
    }

    /**
     * 右侧按钮的点击判定。
     *
     * 按钮画在 [dispatchDraw] 的保留条里、不是子 View；而候选格子在 `scrollX = 0` 时会一直
     * 铺到右端（行尾 padding 在**可滚动内容**的末尾，不在可视区右侧），所以必须在这里
     * **先于子 View** 拦截：落在条内 → 展开 / 收起；其余位置 → 原样交给
     * [HorizontalScrollView]（横向滑动不受影响）。
     */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (theme.floatingModule && width > 0) {
            val density = resources.displayMetrics.density
            val circleLeft = FloatingModuleGeometry.circleLeftPx(
                width.toFloat(), height.toFloat(), density,
            )
            val circleD = FloatingModuleGeometry.circleDiameterPx(height.toFloat(), density)
            val insetY = FloatingModuleGeometry.INSET_Y_DP * density
            // 圆形更多钮（含与主条间距带左半）：按下/松手都必须落在钮内，
            // 滑出即取消，滑到键盘区松手不误触发
            val inCircle = !minimal && ev.x >= 0f &&
                ev.x <= circleLeft + circleD + FloatingModuleGeometry.GAP_DP * density / 2f &&
                ev.y >= insetY && ev.y <= height - insetY
            val wasMoreTouching = moreTouching
            if (wasMoreTouching || inCircle) {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> if (inCircle) {
                        moreTouching = true
                        invalidate()
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val touching = moreTouching && inCircle
                        if (touching != moreTouching) {
                            moreTouching = touching
                            invalidate()
                        }
                    }
                    MotionEvent.ACTION_UP -> {
                        if (moreTouching && inCircle) {
                            moreTouching = false
                            invalidate()
                            performClick()
                            onMoreRequested?.invoke()
                        } else if (moreTouching) {
                            moreTouching = false
                            invalidate()
                        }
                    }
                    MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_OUTSIDE -> {
                        moreTouching = false
                        invalidate()
                    }
                }
                if (wasMoreTouching || inCircle) {
                    return true
                }
            }
            // 主条展开/收窄、内容滑入中候选在移动：拦截触摸防误选，
            // 圆钮已在上面放行
            if (isBarAnimating || isContentRevealing) {
                if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                    clearChildPressedStates()
                }
                return true
            }
            // 展开箭头在主条内右侧（同样要求松手在区内）
            val mainRight = FloatingModuleGeometry.mainBarRightPx(
                width.toFloat(), height.toFloat(), density,
            )
            val inChevron = (candidates.isNotEmpty() || expanded) &&
                ev.x >= mainRight - theme.panelHorizontalPadding - actionWidthPx &&
                ev.x < mainRight && ev.y >= 0f && ev.y <= height.toFloat()
            if (actionTouching || inChevron) {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> if (inChevron) actionTouching = true
                    MotionEvent.ACTION_MOVE -> if (!inChevron) actionTouching = false
                    MotionEvent.ACTION_UP -> {
                        if (actionTouching && inChevron) {
                            actionTouching = false
                            onExpandToggled?.invoke()
                        } else actionTouching = false
                    }
                    MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_OUTSIDE ->
                        actionTouching = false
                }
                return true
            }
            return super.dispatchTouchEvent(ev)
        }
        val inActionStrip = (candidates.isNotEmpty() || expanded) &&
            ev.x >= width - theme.panelHorizontalPadding - actionWidthPx
        if (inActionStrip) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    actionTouching = true
                    return true
                }

                MotionEvent.ACTION_UP -> {
                    if (actionTouching) {
                        actionTouching = false
                        onExpandToggled?.invoke()
                    }
                    return true
                }

                MotionEvent.ACTION_CANCEL -> actionTouching = false
            }
            return true
        }
        actionTouching = false
        return super.dispatchTouchEvent(ev)
    }

    private fun dividerWidth(): Int =
        resources.displayMetrics.density.roundToInt().coerceAtLeast(1)

    private fun dividerHeight(): Int = (theme.candidateChipHeight * 0.55f).roundToInt()

    private companion object {
        const val CONTENT_REVEAL_MS = 220L

        /**
         * 候选栏**单行**最多渲染多少个候选（横向滑动的上限，不是屏幕同时可见的数量）。
         *
         * 可见数量由屏幕宽度决定（约 6～8 个），这里决定的是"横向滑一滑还能看到多少"。
         * 底层 Rime 的 `menu/page_size` 已设为 200（「全部展开」面板一次性铺出更多候选），
         * 但横向单行铺 200 个既不现实也没必要，这里取 50：前 50 个横向滑动，
         * 想要看更多就点右侧 ∨ 展开成网格（CandidateGridPanel 渲染全部 100 个）。
         */
        const val MAX_CANDIDATES = 50
    }
}
