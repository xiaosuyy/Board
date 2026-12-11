package com.board.ime.ui.panel

import android.graphics.Color
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.board.ime.engine.Candidate
import com.board.ime.ui.KeyboardTheme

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
 * - 第 0 个候选沿用「当前选中」的高亮，和候选栏保持一致的视觉；
 * - 收起由上方候选栏的 `∧` 负责（这里不重复放按钮）；
 * - 数量不大，`render` 直接重建网格，但用 key 早退，避免相同内容重复重建。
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
    private val scroll = ScrollView(context)
    private val grid = LinearLayout(context)


    private var theme: KeyboardTheme = KeyboardTheme.from(
        context,
        com.board.ime.settings.ThemeMode.SYSTEM,
    )

    private var lastKey: String? = null

    /** 上一次渲染的组词串：组词一变（新一轮输入 / 选段推进）网格滚动回顶部 */
    private var lastRenderedComposing: String = ""

    /** 最近一次渲染的候选（[applyTheme] 重绘时复用；必须在 init 之前声明） */
    private var lastCandidates: List<Candidate> = emptyList()

    /** 最近一次渲染的组词串（拆解条数据源） */
    private var lastComposing: String = ""

    /** 最近一次拆解段数据：(标签, 是否焦点, 是否已选)；空 = 未进入拆解态 */
    private var lastSegmentChips: List<Triple<String, Boolean, Boolean>> = emptyList()

    init {
        orientation = VERTICAL
        header.orientation = LinearLayout.HORIZONTAL
        header.gravity = Gravity.CENTER_VERTICAL
        header.setPadding(dp(10), dp(8), dp(10), dp(2))
        addView(header, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        grid.orientation = VERTICAL
        grid.setPadding(dp(6), dp(6), dp(6), dp(6))
        scroll.addView(grid)
        scroll.isFillViewport = true
        scroll.isVerticalScrollBarEnabled = false
        scroll.overScrollMode = OVER_SCROLL_NEVER
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        applyTheme(theme)
    }

    fun applyTheme(theme: KeyboardTheme) {
        this.theme = theme
        setBackgroundColor(Color.TRANSPARENT)
        lastKey = null
        renderInternal(lastCandidates, lastComposing, lastSegmentChips)
    }

    fun render(
        candidates: List<Candidate>,
        composing: CharSequence = "",
        segmentChips: List<Triple<String, Boolean, Boolean>> = emptyList(),
    ) {
        lastCandidates = candidates
        lastComposing = composing.toString()
        lastSegmentChips = segmentChips
        renderInternal(candidates, lastComposing, segmentChips)
    }

    private fun renderInternal(
        candidates: List<Candidate>,
        composing: String,
        segmentChips: List<Triple<String, Boolean, Boolean>>,
    ) {
        // enabled / isHint 进入 key：只变标志不变文字时也必须重绘（可点性 / 提示态）
        val key = composing + "#" + segmentChips.toString() + "#" +
            candidates.joinToString("|") {
                it.label + "\u0001" + it.englishGloss.orEmpty() +
                    (if (it.enabled) "\u00011" else "\u00010") +
                    (if (it.isHint) "1" else "0")
            }
        if (key == lastKey) return
        lastKey = key
        if (composing != lastRenderedComposing) {
            lastRenderedComposing = composing
            scroll.scrollTo(0, 0)
        }

        renderHeader(composing, segmentChips)

        val visible = candidates.withIndex().toList()
        grid.removeAllViews()
        if (visible.isEmpty()) {
            if (segmentChips.isNotEmpty()) {
                grid.addView(hintCell("该音节段无候选，退格改拼音或点其它段"))
            }
            return
        }

        var row: LinearLayout? = null
        visible.forEachIndexed { position, (index, candidate) ->
            if (position % COLUMNS == 0) {
                row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                }
                grid.addView(
                    row,
                    LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
                )
            }
            row!!.addView(cell(index, candidate, highlighted = position == 0), cellParams())
        }
        // 最后一行补空位，保证每列等宽、文字左对齐位置一致
        val remainder = visible.size % COLUMNS
        if (remainder != 0) {
            repeat(COLUMNS - remainder) {
                row!!.addView(emptyCell(), cellParams())
            }
        }
    }

    /**
     * 音节拆解条：音节段 + 退格。未进入拆解态时段来自组词拼音切分，
     * 点段进入拆解；拆解态段标签为已选汉字/未选拼音，焦点段高亮。
     * 少于 2 段时不显示（无拆解必要）。
     */
    private fun renderHeader(
        composing: String,
        segmentChips: List<Triple<String, Boolean, Boolean>>,
    ) {
        header.removeAllViews()
        val chipsData = segmentChips.ifEmpty {
            com.board.ime.ime.SegmentSelection.expand(composing.split(' ', '\'').filter { it.isNotEmpty() })
                .map { Triple(it, false, false) }
        }
        if (chipsData.size < 2) {
            header.visibility = GONE
            return
        }
        header.visibility = VISIBLE
        val chips = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val chipsScroll = android.widget.HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = OVER_SCROLL_NEVER
            addView(chips)
        }
        header.addView(chipsScroll, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        chipsData.forEachIndexed { i, (label, focused, chosen) ->
            val selected = focused
            chips.addView(TextView(context).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTextColor(if (selected) theme.candidateSelectedText else theme.candidateText)
                gravity = Gravity.CENTER
                setPadding(dp(10), dp(5), dp(10), dp(5))
                background = GradientDrawable().apply {
                    setColor(
                        if (selected) theme.candidateSelectedBackground
                        else theme.panelSurfacePressed,
                    )
                    cornerRadius = dp(14).toFloat()
                }
                isClickable = true
                setOnClickListener { onSegmentTap?.invoke(i) }
                setOnLongClickListener {
                    onSegmentMergeToggle?.invoke(i)
                    true
                }
            }, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                setMargins(0, 0, dp(6), 0)
            })
        }
        // 返回图标：拆解态重选该段候选，未拆解从输入末尾删除；长按清空
        header.addView(android.widget.ImageView(context).apply {
            setImageResource(com.board.ime.R.drawable.ic_board_back)
            setColorFilter(theme.candidateText)
            scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(7), dp(7), dp(7), dp(7))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(theme.panelSurfacePressed)
            }
            isClickable = true
            contentDescription = "返回"
            setOnClickListener { onExpandedBackspace?.invoke() }
            setOnLongClickListener {
                onClearComposition?.invoke()
                true
            }
        }, LayoutParams(dp(32), dp(32)))
    }

    private fun hintCell(text: String): TextView = TextView(context).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setTextColor(theme.candidateText)
        gravity = Gravity.CENTER
        setPadding(dp(16), dp(20), dp(16), dp(20))
    }

    private fun cell(index: Int, candidate: Candidate, highlighted: Boolean): TextView = TextView(context).apply {
        text = candidate.label
        setTextSize(TypedValue.COMPLEX_UNIT_PX, theme.candidateTextSize)
        setTextColor(if (highlighted) theme.candidateSelectedText else theme.candidateText)
        typeface = Typeface.DEFAULT
        includeFontPadding = false
        gravity = Gravity.CENTER
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setPadding(theme.candidatePaddingHorizontal, 0, theme.candidatePaddingHorizontal, 0)
        minHeight = dp(44)
        background = if (highlighted) {
            GradientDrawable().apply {
                setColor(theme.candidateSelectedBackground)
                cornerRadius = theme.radiusSmall
            }
        } else {
            null
        }
        isClickable = candidate.enabled
        setOnClickListener { onCandidateSelected?.invoke(index) }
    }

    private fun emptyCell(): TextView = TextView(context).apply {
        text = ""
        isClickable = false
    }

    private fun cellParams(): LayoutParams =
        LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
            val gap = theme.spaceXs / 2
            setMargins(gap, gap, gap, gap)
        }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private companion object {
        /** 每行格数：900×1600 下每格约 80dp，2–4 字词 / 单字都放得下 */
        const val COLUMNS = 4
    }
}
