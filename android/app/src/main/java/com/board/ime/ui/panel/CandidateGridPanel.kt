package com.board.ime.ui.panel

import android.graphics.Color
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.board.ime.engine.Candidate
import com.board.ime.engine.CandidateDisplay
import com.board.ime.engine.InputMode
import com.board.ime.engine.rime.ShuangpinScheme
import com.board.ime.settings.BoardPreferences
import com.board.ime.settings.KeyboardKind
import com.board.ime.ui.CapsuleFont
import com.board.ime.ui.KeyboardTheme
import kotlin.math.ceil

/**
 * 候选「全部展开」内容区（占键盘位置，总高度与其它状态一致）。
 *
 * 对齐大厂展开面板：候选平铺成网格，顶部是拼音音节拆解条——
 * 长拼音被拆成音节段（如 wo shi zhong guo ren），点任意段进入
 * 拆解选词：候选只针对该段，选完该段变汉字、焦点自动移到下一段，
 * 全部选完整串上屏；已选段可再点重选，长按段合并/拆分切分。
 * 右侧返回图标：拆解态重选该段候选，未拆解从输入末尾删除，长按清空。
 *
 * - 点击任意格 = 选中该候选（下标与候选栏**完全一致**，走同一条 [onCandidateSelected]）；
 * - 高亮与候选栏同一份判定（[CandidateDisplay]）：悬浮皮肤只藏
 *   isRawInput 原样输入且高亮不顺延给纠错，其它皮肤首格高亮；
 * - 候选带英文释义时格内第二行显示释义（与候选栏一致）；长候选按文本宽度跨列，
 *   不再被单格省略号截断；
 * - 音节条只在**全拼中文**下显示：双拼 / 英文 / 日语 / 九键的组词串切不出
 *   可点的拼音段，显示出来点了也没反应（控制器直接忽略），干脆不显示；
 * - 音节条横滚位置在重渲染时保留，焦点段变化时把焦点段滚入可视区；
 * - 收起由上方候选栏的 `∧` 负责（这里不重复放按钮）；
 * - 格子 / 行 / 音节段 View 全部池化复用，重渲染不新建 View；
 * - 隐藏（未展开）时 [render] 只存最新数据、不重建网格：候选每敲一键
 *   都更新，展开面板不可见时逐键重建上百个格子纯属浪费；
 *   变为可见时用最新数据刷一次。
 */
class CandidateGridPanel @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : LinearLayout(context, attrs, defStyleAttr) {

    var onCandidateSelected: ((index: Int) -> Unit)? = null

    /** 点音节段：进入拆解选词 / 切换焦点段 */
    var onSegmentTap: ((index: Int) -> Unit)? = null

    /** 长按音节段：与下一段合并 / 拆回单音节 */
    var onSegmentMergeToggle: ((index: Int) -> Unit)? = null

    /** 拆解条右侧退格：删最后一个拼音字母 */
    var onExpandedBackspace: (() -> Unit)? = null

    /** 退格长按：清空整串组词 */
    var onClearComposition: (() -> Unit)? = null

    private val header = LinearLayout(context)
    private val chipsScroll = HorizontalScrollView(context)
    private val chipsRow = LinearLayout(context)
    private val backButton = ImageView(context)
    private val scroll = ScrollView(context)
    private val grid = LinearLayout(context)

    private var theme: KeyboardTheme = KeyboardTheme.from(
        context,
        com.board.ime.settings.ThemeMode.SYSTEM,
    )

    private val preferences by lazy { BoardPreferences(context.applicationContext) }

    /**
     * 首个候选高亮（设置开关，默认开）：关时展开网格首格无遮罩底、
     * 无特殊字体颜色，与候选栏一致。监听偏好即时生效。
     */
    private var firstHighlight = true

    private val highlightListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == preferences.firstCandidateHighlightKey) {
            val enabled = preferences.firstCandidateHighlightEnabled
            if (firstHighlight != enabled) {
                firstHighlight = enabled
                lastKey = null
                if (renderGate.onRenderRequested(visibility == VISIBLE)) {
                    renderInternal(lastCandidates, lastComposing, lastSegmentChips, lastMode)
                }
            }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        preferences.registerListener(highlightListener)
        val enabled = preferences.firstCandidateHighlightEnabled
        if (firstHighlight != enabled) {
            firstHighlight = enabled
            lastKey = null
            if (renderGate.onRenderRequested(visibility == VISIBLE)) {
                renderInternal(lastCandidates, lastComposing, lastSegmentChips, lastMode)
            }
        }
    }

    override fun onDetachedFromWindow() {
        preferences.unregisterListener(highlightListener)
        super.onDetachedFromWindow()
    }

    private var lastKey: String? = null

    /** 隐藏期间攒下的待渲染标记（见 [CandidateGridRenderGate]） */
    private val renderGate = CandidateGridRenderGate()

    /** 上一次渲染的组词串：组词一变（新一轮输入 / 选段推进）网格滚动回顶部 */
    private var lastRenderedComposing: String = ""

    /** 最近一次渲染的候选（[applyTheme] 重绘时复用；必须在 init 之前声明） */
    private var lastCandidates: List<Candidate> = emptyList()

    /** 最近一次渲染的组词串（拆解条数据源） */
    private var lastComposing: String = ""

    /** 最近一次拆解段数据：(标签, 是否焦点, 是否已选)；空 = 未进入拆解态 */
    private var lastSegmentChips: List<Triple<String, Boolean, Boolean>> = emptyList()

    private var lastMode: InputMode = InputMode.CHINESE

    /** 上一次音节条的焦点段下标：焦点变化才把焦点段滚入可视区，普通重渲染保留横滚 */
    private var lastHeaderFocus = -1

    /** 音节条横滚恢复的代次：新一轮渲染作废上一轮未执行的恢复 */
    private var headerScrollToken = 0

    // ---- View 池（格子 / 行 / 音节段复用，避免每次候选更新整树新建） ----
    private val cellPool = ArrayDeque<TextView>()
    private val rowPool = ArrayDeque<LinearLayout>()
    private val chipPool = ArrayDeque<TextView>()

    /** 量候选文本宽度决定跨列数（只在重渲染时用，不在绘制路径） */
    private val measurePaint = Paint()
    private val capsuleRect = RectF()
    private val capsuleFaceRect = RectF()
    private val capsulePath = Path()

    init {
        orientation = VERTICAL
        header.orientation = LinearLayout.HORIZONTAL
        header.gravity = Gravity.CENTER_VERTICAL
        header.setPadding(dp(10), dp(8), dp(10), dp(2))
        chipsRow.orientation = LinearLayout.HORIZONTAL
        chipsScroll.isHorizontalScrollBarEnabled = false
        chipsScroll.overScrollMode = OVER_SCROLL_NEVER
        chipsScroll.addView(chipsRow)
        header.addView(chipsScroll, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        // 返回图标：拆解态重选该段候选，未拆解从输入末尾删除；长按清空
        backButton.apply {
            setImageResource(com.board.ime.R.drawable.ic_board_back)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(7), dp(7), dp(7), dp(7))
            isClickable = true
            contentDescription = "返回"
            setOnClickListener { onExpandedBackspace?.invoke() }
            setOnLongClickListener {
                onClearComposition?.invoke()
                true
            }
        }
        header.addView(backButton, LayoutParams(dp(32), dp(32)))
        addView(header, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        grid.orientation = VERTICAL
        grid.setPadding(dp(6), dp(6), dp(6), dp(6))
        scroll.addView(grid)
        scroll.isFillViewport = true
        scroll.isVerticalScrollBarEnabled = false
        scroll.overScrollMode = OVER_SCROLL_NEVER
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        firstHighlight = preferences.firstCandidateHighlightEnabled
        applyTheme(theme)
    }

    /**
     * 粉白胶囊：展开面板整块放进白色立体胶囊面（厚度边 + 投影 + 高光），
     * 内容裁剪到表面圆角内，滚动时不溢出胶囊。其它主题原样。
     *
     * 悬浮模块不画这块满宽玻璃：展开网格占的是键盘区，底下已有恒
     * 不透明的托盘托底，玻璃只属于顶栏圆钮/主条模块；再叠一整块
     * 半透面只会把网格区糊成第二层背景板。内容直接落在托盘上，
     * 格子/音节条的面色（panelSurface 家族）仍随模块面色走。
     */
    override fun dispatchDraw(canvas: Canvas) {
        val capsuleColor = theme.toolbarCapsuleBackground
        if (capsuleColor == null || theme.floatingModule || width <= 0 || height <= 0) {
            super.dispatchDraw(canvas)
            return
        }
        val density = resources.displayMetrics.density
        capsuleRect.set(
            8f * density, 6f * density,
            width - 8f * density, height - 8f * density,
        )
        val radius = 24f * density
        com.board.ime.ui.CapsuleSurface.draw(
            canvas, capsuleRect, radius, capsuleColor, theme.isDark, density, glass = false,
            depthDp = 3f, faceOut = capsuleFaceRect,
        )
        capsulePath.reset()
        capsulePath.addRoundRect(
            capsuleFaceRect,
            minOf(radius, capsuleFaceRect.height() / 2f),
            minOf(radius, capsuleFaceRect.height() / 2f),
            Path.Direction.CW,
        )
        val save = canvas.save()
        canvas.clipPath(capsulePath)
        super.dispatchDraw(canvas)
        canvas.restoreToCount(save)
    }

    private fun capsuleTypeface(bold: Boolean = false): Typeface {
        // 高频逐格调用：只取缓存不登记回调（登记在 applyTheme 按 owner 去重做一次）
        val base = if (theme.useHandwrittenFont) {
            CapsuleFont.cachedOrNull() ?: Typeface.DEFAULT
        } else {
            Typeface.DEFAULT
        }
        return if (bold && base != Typeface.DEFAULT) Typeface.create(base, Typeface.BOLD)
        else if (bold) Typeface.DEFAULT_BOLD else base
    }

    fun applyTheme(theme: KeyboardTheme) {
        this.theme = theme
        // 触发后台预加载，就绪后若可见则重绘（owner 去重，多次 applyTheme 只留一个回调）
        if (theme.useHandwrittenFont) {
            CapsuleFont.get(context, owner = this) {
                if (this.theme.useHandwrittenFont && visibility == VISIBLE) {
                    lastKey = null
                    renderInternal(lastCandidates, lastComposing, lastSegmentChips, lastMode)
                }
            }
        }
        setBackgroundColor(Color.TRANSPARENT)
        // 粉白胶囊时内容内缩进胶囊面内（胶囊左右内缩 8dp），避免格子贴边被裁；
        // 悬浮模块无胶囊面（见 dispatchDraw），用标准内缩落在托盘上
        if (theme.toolbarCapsuleBackground != null && !theme.floatingModule) {
            header.setPadding(dp(18), dp(14), dp(18), dp(2))
            grid.setPadding(dp(14), dp(6), dp(14), dp(14))
        } else {
            header.setPadding(dp(10), dp(8), dp(10), dp(2))
            grid.setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        backButton.setImageResource(
            if (theme.toolbarCapsuleBackground != null) {
                com.board.ime.R.drawable.ic_board_capsule_back
            } else {
                com.board.ime.R.drawable.ic_board_back
            },
        )
        backButton.setColorFilter(theme.candidateText)
        backButton.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(theme.panelSurfacePressed)
        }
        lastKey = null
        // 隐藏时不重建：主题已存下，显示时按新主题刷一次（lastKey 已清，必重绘）
        if (renderGate.onRenderRequested(visibility == VISIBLE)) {
            renderInternal(lastCandidates, lastComposing, lastSegmentChips, lastMode)
        }
    }

    override fun setVisibility(visibility: Int) {
        val wasVisible = this.visibility == VISIBLE
        super.setVisibility(visibility)
        if (renderGate.onVisibilityChanged(visibility == VISIBLE)) {
            renderInternal(lastCandidates, lastComposing, lastSegmentChips, lastMode)
        }
        // 展开衔接：网格占键盘位置出现时轻微上浮淡入，不硬切（高度不变）
        if (visibility == VISIBLE && !wasVisible &&
            android.animation.ValueAnimator.areAnimatorsEnabled()
        ) {
            animate().cancel()
            alpha = 0f
            translationY = 8f * resources.displayMetrics.density
            animate().alpha(1f).translationY(0f).setDuration(180L)
                .setInterpolator(android.view.animation.DecelerateInterpolator())
                .start()
        } else if (visibility != VISIBLE) {
            animate().cancel()
            alpha = 1f
            translationY = 0f
        }
    }

    fun render(
        candidates: List<Candidate>,
        composing: CharSequence = "",
        segmentChips: List<Triple<String, Boolean, Boolean>> = emptyList(),
        mode: InputMode = InputMode.CHINESE,
    ) {
        lastCandidates = candidates
        lastComposing = composing.toString()
        lastSegmentChips = segmentChips
        lastMode = mode
        // 未展开（隐藏）时只存数据：逐键重建不可见网格是纯浪费，
        // 显示时由 setVisibility 用这份最新数据刷一次
        if (renderGate.onRenderRequested(visibility == VISIBLE)) {
            renderInternal(candidates, lastComposing, segmentChips, mode)
        }
    }

    /** 音节条是否可用：只有全拼中文的组词串能切成可点的拼音段 */
    private fun segmentStripSupported(mode: InputMode): Boolean =
        mode == InputMode.CHINESE &&
            preferences.shuangpin == ShuangpinScheme.OFF &&
            preferences.keyboardKind == KeyboardKind.QWERTY

    private fun renderInternal(
        candidates: List<Candidate>,
        composing: String,
        segmentChips: List<Triple<String, Boolean, Boolean>>,
        mode: InputMode,
    ) {
        val stripSupported = segmentStripSupported(mode)
        // enabled / isHint / isRawInput 进入 key：只变标志不变文字时也必须重绘
        // （可点性 / 提示态 / 悬浮皮肤下藏不藏原样）；
        // mode / 双拼 / 键盘种类决定音节条显隐，同样进 key
        val key = composing + "#" + segmentChips.toString() + "#" + mode.name +
            (if (stripSupported) "#strip" else "#nostrip") + "#" +
            candidates.joinToString("|") {
                it.label + "\u0001" + it.englishGloss.orEmpty() +
                    (if (it.enabled) "\u00011" else "\u00010") +
                    (if (it.isHint) "1" else "0") +
                    (if (it.isRawInput) "1" else "0")
            }
        if (key == lastKey) return
        lastKey = key
        if (composing != lastRenderedComposing) {
            lastRenderedComposing = composing
            scroll.scrollTo(0, 0)
        }

        renderHeader(composing, segmentChips, stripSupported)
        renderGrid(candidates, segmentChips)
    }

    private fun renderGrid(
        candidates: List<Candidate>,
        segmentChips: List<Triple<String, Boolean, Boolean>>,
    ) {
        recycleGrid()
        // 与候选栏同一份规则（CandidateDisplay）：悬浮皮肤只藏 isRawInput
        // 原样输入、真候选不按文字与 composing 相等误藏、生词只剩原样
        // 时保留显示；高亮不顺延给纠错（英文空格上屏原样）。
        // 下标仍用原列表下标，点击映射与候选栏完全一致。
        val hiddenIndices = CandidateDisplay.hiddenIndices(candidates, theme.floatingModule)
        val highlightIndex = CandidateDisplay.highlightIndex(candidates, theme.floatingModule)
        if (candidates.indices.all { it in hiddenIndices }) {
            if (segmentChips.isNotEmpty()) {
                val hint = obtainCell()
                bindHintCell(hint, "该音节段无候选，退格改拼音或点其它段")
                grid.addView(hint)
            }
            return
        }

        // 按文本宽度跨列打包：长候选（长词 / 整句 / 带释义）占 2–4 列，
        // 不再挤在单格里被省略号截断；短候选仍是 4 列等宽。
        var row: LinearLayout? = null
        var remaining = 0
        candidates.forEachIndexed { index, candidate ->
            if (index in hiddenIndices) return@forEachIndexed
            var span = spanFor(candidate)
            if (row == null || span > remaining) {
                if (row != null && remaining > 0) {
                    row!!.addView(obtainEmptyCell(), cellParams(remaining))
                }
                row = obtainRow()
                grid.addView(
                    row,
                    LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
                )
                remaining = COLUMNS
                span = span.coerceAtMost(COLUMNS)
            }
            val cell = obtainCell()
            bindCell(cell, index, candidate, isHighlightTarget = index == highlightIndex)
            row!!.addView(cell, cellParams(span))
            remaining -= span
        }
        if (row != null && remaining > 0) {
            row!!.addView(obtainEmptyCell(), cellParams(remaining))
        }
    }

    /** 候选需要的列数：按主文本 / 释义中较宽者量宽（与候选栏格宽规则一致） */
    private fun spanFor(candidate: Candidate): Int {
        val panelWidth = if (width > 0) width else resources.displayMetrics.widthPixels
        // 按网格实际左右内边距算列宽（胶囊皮肤内缩更大），否则列宽高估、长词被挤
        val unit = (panelWidth - grid.paddingLeft - grid.paddingRight).toFloat() / COLUMNS
        if (unit <= 0f) return 1
        // 量宽必须用实际绘制字体，手写体更宽，用系统字体量会少算列数
        measurePaint.typeface = capsuleTypeface()
        measurePaint.textSize = theme.candidateTextSize
        val labelWidth = measurePaint.measureText(candidate.label)
        val gloss = candidate.englishGloss?.takeIf {
            CandidateItemMetrics.showsEnglishLine(it)
        }
        val glossWidth = if (gloss != null) {
            measurePaint.textSize = theme.candidateEnglishTextSize
            measurePaint.measureText(gloss)
        } else {
            0f
        }
        val needed = maxOf(labelWidth, glossWidth) + theme.candidatePaddingHorizontal * 2
        return ceil(needed / unit).toInt().coerceIn(1, COLUMNS)
    }

    /**
     * 音节拆解条：音节段 + 退格。未进入拆解态时段来自组词拼音切分，
     * 点段进入拆解；拆解态段标签为已选汉字/未选拼音，焦点段高亮、已选段强调色区分。
     * 少于 2 段时不显示（无拆解必要）；非全拼中文不显示（段不可点）。
     */
    private fun renderHeader(
        composing: String,
        segmentChips: List<Triple<String, Boolean, Boolean>>,
        stripSupported: Boolean,
    ) {
        val chipsData = when {
            segmentChips.isNotEmpty() -> segmentChips
            stripSupported -> com.board.ime.ime.SegmentSelection
                .expand(composing.split(' ', '\'').filter { it.isNotEmpty() })
                .map { Triple(it, false, false) }
            else -> emptyList()
        }
        if (chipsData.size < 2) {
            header.visibility = GONE
            lastHeaderFocus = -1
            recycleChips()
            return
        }
        header.visibility = VISIBLE

        // 横滚保留：重建段 View 前记住位置，建完恢复；焦点段变化时再滚入可视区
        val savedScrollX = chipsScroll.scrollX
        val focusIndex = chipsData.indexOfFirst { it.second }
        val focusChanged = focusIndex != lastHeaderFocus
        lastHeaderFocus = focusIndex

        recycleChips()
        chipsData.forEachIndexed { i, (label, focused, chosen) ->
            val chip = obtainChip()
            bindChip(chip, i, label, focused, chosen)
            chipsRow.addView(chip, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                setMargins(0, 0, dp(6), 0)
            })
        }
        // 恢复横滚 / 焦点滚入必须等布局完成（首帧 chipsRow 宽度还是 0 或旧值）：
        // 布局回调与 post 兜底二选一执行，token 防止过期恢复覆盖新位置。
        val token = ++headerScrollToken
        var restored = false
        fun restoreScroll() {
            if (restored || token != headerScrollToken) return
            if (chipsScroll.width <= 0 || chipsRow.width <= 0) return
            restored = true
            val maxScroll = (chipsRow.width - chipsScroll.width).coerceAtLeast(0)
            chipsScroll.scrollTo(savedScrollX.coerceIn(0, maxScroll), 0)
            if (focusChanged && focusIndex >= 0) {
                val chip = chipsRow.getChildAt(focusIndex) ?: return
                val viewport = chipsScroll.width
                when {
                    chip.left < chipsScroll.scrollX ->
                        chipsScroll.smoothScrollTo(chip.left, 0)
                    chip.right > chipsScroll.scrollX + viewport ->
                        chipsScroll.smoothScrollTo(chip.right - viewport, 0)
                }
            }
        }
        chipsRow.addOnLayoutChangeListener(object : OnLayoutChangeListener {
            override fun onLayoutChange(
                v: View, left: Int, top: Int, right: Int, bottom: Int,
                oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int,
            ) {
                chipsRow.removeOnLayoutChangeListener(this)
                restoreScroll()
            }
        })
        chipsScroll.post { restoreScroll() }
    }

    private fun bindChip(chip: TextView, index: Int, label: String, focused: Boolean, chosen: Boolean) {
        chip.text = label
        chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        // 焦点段：选中底 + 选中字色；已选段：强调色 + 粗体（与未选段明确区分）；
        // 未选段：普通字色。颜色全部取现有主题色，不新增样式。
        chip.setTextColor(
            when {
                focused -> theme.candidateSelectedText
                chosen -> theme.accent
                else -> theme.candidateText
            },
        )
        chip.typeface = capsuleTypeface(bold = chosen && !focused)
        chip.gravity = Gravity.CENTER
        chip.setPadding(dp(10), dp(5), dp(10), dp(5))
        val background = (chip.background as? GradientDrawable) ?: GradientDrawable()
        background.cornerRadius = dp(14).toFloat()
        background.setColor(
            if (focused) theme.candidateSelectedBackground else theme.panelSurfacePressed,
        )
        chip.background = background
        chip.isClickable = true
        chip.setOnClickListener { onSegmentTap?.invoke(index) }
        chip.setOnLongClickListener {
            onSegmentMergeToggle?.invoke(index)
            true
        }
    }

    private fun bindCell(
        cell: TextView,
        index: Int,
        candidate: Candidate,
        isHighlightTarget: Boolean,
    ) {
        // 高亮格由 CandidateDisplay 判定（与候选栏一致：hint / 禁用格不
        // 高亮，悬浮皮肤藏原样后不顺延给纠错）；首选高亮开关关时
        // 高亮格与其它格完全同色、无遮罩底
        val highlighted = isHighlightTarget && firstHighlight
        val gloss = candidate.englishGloss?.takeIf {
            CandidateItemMetrics.showsEnglishLine(it)
        }
        cell.text = if (gloss == null) {
            candidate.label
        } else {
            // 英文释义第二行：小字号 + 次要色，与候选栏两行候选一致
            val label = candidate.label
            SpannableString(label + "\n" + gloss).apply {
                val start = label.length + 1
                val ratio = if (theme.candidateTextSize > 0f) {
                    theme.candidateEnglishTextSize / theme.candidateTextSize
                } else {
                    0.8f
                }
                setSpan(
                    RelativeSizeSpan(ratio),
                    start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
                setSpan(
                    ForegroundColorSpan(theme.candidateMutedText),
                    start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
        }
        cell.setTextSize(TypedValue.COMPLEX_UNIT_PX, theme.candidateTextSize)
        cell.setTextColor(
            when {
                candidate.isHint -> theme.candidateMutedText
                highlighted -> theme.candidateSelectedText
                else -> theme.candidateText
            },
        )
        cell.typeface = capsuleTypeface()
        cell.includeFontPadding = false
        cell.gravity = Gravity.CENTER
        // 长候选允许换行（跨列后仍放不下的整句最多两行 + 释义一行）
        cell.maxLines = if (gloss == null) 2 else 3
        cell.ellipsize = TextUtils.TruncateAt.END
        cell.setPadding(theme.candidatePaddingHorizontal, 0, theme.candidatePaddingHorizontal, 0)
        cell.minHeight = dp(44)
        cell.background = if (highlighted) {
            val background = GradientDrawable()
            background.setColor(theme.candidateSelectedBackground)
            background.cornerRadius = theme.radiusSmall
            background
        } else {
            null
        }
        cell.isClickable = candidate.enabled
        cell.setOnClickListener { onCandidateSelected?.invoke(index) }
    }

    private fun bindHintCell(cell: TextView, text: String) {
        cell.text = text
        cell.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        cell.setTextColor(theme.candidateText)
        cell.typeface = capsuleTypeface()
        cell.gravity = Gravity.CENTER
        cell.maxLines = 2
        cell.ellipsize = TextUtils.TruncateAt.END
        cell.setPadding(dp(16), dp(20), dp(16), dp(20))
        cell.minHeight = 0
        cell.background = null
        cell.isClickable = false
        cell.setOnClickListener(null)
    }

    // ---------------------------------------------------------------- View 池

    private fun obtainCell(): TextView =
        if (cellPool.isEmpty()) TextView(context) else cellPool.removeLast()

    private fun obtainEmptyCell(): TextView = obtainCell().apply {
        text = ""
        background = null
        isClickable = false
        setOnClickListener(null)
        minHeight = dp(44)
    }

    private fun obtainRow(): LinearLayout =
        (if (rowPool.isEmpty()) LinearLayout(context) else rowPool.removeLast()).apply {
            orientation = LinearLayout.HORIZONTAL
        }

    private fun obtainChip(): TextView =
        if (chipPool.isEmpty()) TextView(context) else chipPool.removeLast()

    /** 网格重建前把旧行 / 旧格回收进池（hint 格是 grid 的直接子 View，同样回收） */
    private fun recycleGrid() {
        for (i in 0 until grid.childCount) {
            val child = grid.getChildAt(i)
            if (child is LinearLayout) {
                for (j in 0 until child.childCount) {
                    (child.getChildAt(j) as? TextView)?.let { cellPool.addLast(it) }
                }
                child.removeAllViews()
                rowPool.addLast(child)
            } else if (child is TextView) {
                cellPool.addLast(child)
            }
        }
        grid.removeAllViews()
    }

    private fun recycleChips() {
        for (i in 0 until chipsRow.childCount) {
            (chipsRow.getChildAt(i) as? TextView)?.let { chipPool.addLast(it) }
        }
        chipsRow.removeAllViews()
    }

    private fun cellParams(span: Int): LayoutParams =
        LayoutParams(0, LayoutParams.WRAP_CONTENT, span.toFloat()).apply {
            val gap = theme.spaceXs / 2
            setMargins(gap, gap, gap, gap)
        }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private companion object {
        /** 每行列数：900×1600 下每列约 80dp，2–4 字词 / 单字都放得下，长候选跨列 */
        const val COLUMNS = 4
    }
}

/**
 * 展开网格的渲染门（纯逻辑，便于单测）：
 * 可见时请求即渲染；隐藏时只记脏、多次请求合并成一次，
 * 变为可见且脏时才需要补刷。隐藏期间的数据由面板字段保存最新一份。
 */
class CandidateGridRenderGate {

    private var dirty = false

    /** @return 现在是否应该真的重建网格 */
    fun onRenderRequested(visible: Boolean): Boolean {
        if (visible) {
            dirty = false
            return true
        }
        dirty = true
        return false
    }

    /** @return 变为可见且有攒下的更新时 true（补刷一次后清脏） */
    fun onVisibilityChanged(visible: Boolean): Boolean {
        if (!visible || !dirty) return false
        dirty = false
        return true
    }
}
