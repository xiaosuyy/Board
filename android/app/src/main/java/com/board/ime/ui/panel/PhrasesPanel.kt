package com.board.ime.ui.panel

import android.graphics.Color
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.AttributeSet
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.board.ime.database.entity.PhraseEntry
import com.board.ime.ui.KeyboardTheme

/**
 * 常用语内容区（占键盘位置，总高度与其它状态一致）。
 *
 * ```
 * ╭─────────────────────────────────────╮
 * │ ≡  您好，我现在不方便接电话，稍后…  ✎  × │
 * ╰─────────────────────────────────────╯
 * ╭─────────────────────────────────────╮
 * │ ≡  谢谢您的理解。                    ✎  × │
 * ╰─────────────────────────────────────╯
 * ```
 *
 * 四个交互**完全隔离**（不用长按、不弹浮层）：
 * - `≡`：**只有从这里开始拖动**才进入排序；
 * - 正文：单击 = 直接上屏（用完整原文，不是省略后的显示文本）；
 * - `✎`：编辑（进现有 PhraseEditActivity）；
 * - `×`：删除（软删除，带轻量确认）。
 *
 * 正文**永远一行**（`maxLines=1` + `ellipsize=END`），所以条目高度固定、不会被长文本撑高。
 */
class PhrasesPanel @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : LinearLayout(context, attrs, defStyleAttr) {

    var onUse: ((PhraseEntry) -> Unit)? = null
    var onEdit: ((PhraseEntry) -> Unit)? = null
    var onDelete: ((PhraseEntry) -> Unit)? = null
    var onReorder: ((List<String>) -> Unit)? = null

    private val scroll = ScrollView(context)
    private val list = LinearLayout(context)
    private val emptyView = TextView(context)

    private var theme: KeyboardTheme = KeyboardTheme.from(
        context,
        com.board.ime.settings.ThemeMode.SYSTEM,
    )

    private var items: List<PhraseEntry> = emptyList()

    /** 正在被拖动的条目下标（-1 = 没有） */
    private var draggingIndex = -1

    /** 拖动主手指 pointerId（-1 = 没有）；第二根手指不干扰拖动 */
    private var activeDragPointerId = -1

    /** 待确认删除的条目（phraseId）；点 × 先进入行内确认，再点「删除」才真删 */
    private var pendingDeleteId: String? = null

    /** 宿主最近一次下发的列表（乐观态对账 / 失败回滚的依据） */
    private var hostItems: List<PhraseEntry> = emptyList()

    /**
     * 乐观删除：点「删除」立即隐藏条目并退出确认态，宿主异步删完后
     * 列表里不再有它即确认；超时宿主列表里还在 = 删除失败，恢复为普通行
     * （不停在确认态、也不永久消失）。phraseId -> 超时时刻（uptimeMillis）
     */
    private val pendingDeleteDeadlines = LinkedHashMap<String, Long>()

    /**
     * 乐观排序：松手立即按新顺序重排，不等宿主异步落库后 Flow 回推
     * （否则先弹回旧位、再跳到新位）。窗口内宿主回推旧顺序视为过期发射，
     * 保持乐观顺序；回推新顺序即确认；超时仍是旧顺序 = 落库失败，回滚。
     */
    private var pendingReorderIds: List<String>? = null
    private var pendingReorderPreviousIds: List<String> = emptyList()
    private var pendingReorderDeadlineMs: Long = 0L

    private val expiryCheck = Runnable { reconcileExpired() }
    /** 拖动期间暂存的宿主列表/主题，松手后应用，不打断拖动 */
    private var stashedHostItems: List<PhraseEntry>? = null
    private var stashedTheme: KeyboardTheme? = null
    private var lastUseAtMs = 0L
    private var lastUseId: String? = null

    /** 当前极窄宽布局计划（onMeasure 按面板宽更新，buildItem 按它建行） */
    private var narrowPlan: PhrasesNarrowLogic.Plan =
        PhrasesNarrowLogic.plan(Float.MAX_VALUE)

    init {
        orientation = VERTICAL
        setPadding(dp(8), dp(4), dp(8), dp(4))

        list.orientation = VERTICAL
        scroll.addView(list)
        scroll.isFillViewport = true
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))

        emptyView.apply {
            gravity = Gravity.CENTER
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(12), dp(24), dp(12), dp(24))
            visibility = GONE
        }
        addView(emptyView, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))

        applyTheme(theme)
    }

    fun applyTheme(theme: KeyboardTheme) {
        if (draggingIndex >= 0) {
            stashedTheme = theme
            return
        }
        val savedScrollY = scroll.scrollY
        this.theme = theme
        setBackgroundColor(Color.TRANSPARENT)
        emptyView.setTextColor(theme.candidateMutedText)
        renderInternal()
        if (savedScrollY > 0) scroll.post { scroll.scrollTo(0, savedScrollY) }
    }

    /** 面板关闭/切框：清待确认删除与拖动态，不残留到下次打开 */
    fun resetTransient() {
        pendingDeleteId = null
        stashedHostItems = null
        stashedTheme = null
        if (draggingIndex >= 0) {
            draggingIndex = -1
            activeDragPointerId = -1
            renderInternal()
        }
    }

    /**
     * 宿主数据下发：先与乐观删除/排序对账，再重建。
     * 常用语数量很小，且只在数据真正变化时调用（不是每次按键）。
     */
    fun render(items: List<PhraseEntry>) {
        if (draggingIndex >= 0) {
            // 拖动中宿主回推先暂存，松手后对账，不重建打断拖动
            stashedHostItems = items
            return
        }
        hostItems = items
        val now = android.os.SystemClock.uptimeMillis()
        val deleteDecision = PhrasesOptimisticLogic.reconcileDelete(
            hostIds = items.map { it.phraseId },
            pendingDeadlines = pendingDeleteDeadlines,
            nowMs = now,
        )
        pendingDeleteDeadlines.clear()
        pendingDeleteDeadlines.putAll(deleteDecision.stillPendingDeadlines)
        val reorderDecision = PhrasesOptimisticLogic.reconcileReorder(
            hostIds = deleteDecision.visibleIds,
            pendingIds = pendingReorderIds,
            previousIds = pendingReorderPreviousIds,
            deadlineMs = pendingReorderDeadlineMs,
            nowMs = now,
        )
        if (!reorderDecision.stillPending) pendingReorderIds = null
        val byId = items.associateBy { it.phraseId }
        this.items = reorderDecision.visibleIds.mapNotNull { byId[it] }
        renderInternal()
        // 仍有乐观态在等确认就（重）排期到期对账：面板收起期间 detach 会
        // removeCallbacks，重开时宿主重推列表走这里也能把恢复排回来，
        // 不会条目永远隐藏 / 顺序永远不回滚。已过期的 deadline 排 50ms 后对账。
        scheduleExpiryCheck()
    }

    /** 宿主确认删除落库失败：立即恢复该条目为普通行，不等乐观窗口到期 */
    fun onOptimisticDeleteFailed(phraseId: String) {
        if (pendingDeleteDeadlines.remove(phraseId) == null) return
        render(hostItems)
    }

    /** 宿主确认排序落库失败：立即回滚到宿主顺序，不等乐观窗口到期 */
    fun onOptimisticReorderFailed(order: List<String>) {
        if (pendingReorderIds != order) return
        pendingReorderIds = null
        render(hostItems)
    }

    /** 按当前显示列表重建行（乐观态内部刷新走这里，不与宿主数据对账） */
    private fun renderInternal() {
        list.removeAllViews()
        draggingIndex = -1
        activeDragPointerId = -1
        // 待确认删除的条目已被删掉 / 不在列表里时，清掉确认态，避免悬空
        if (pendingDeleteId != null && items.none { it.phraseId == pendingDeleteId }) {
            pendingDeleteId = null
        }

        if (items.isEmpty()) {
            scroll.visibility = GONE
            emptyView.visibility = VISIBLE
            emptyView.text = "还没有常用语\n点击右上角 ＋ 添加常用语"
            return
        }
        scroll.visibility = VISIBLE
        emptyView.visibility = GONE

        items.forEachIndexed { index, entry ->
            list.addView(buildItem(entry, index), LayoutParams(
                LayoutParams.MATCH_PARENT,
                LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = theme.clipboardGridGap })
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildItem(entry: PhraseEntry, index: Int): View {
        val wrapper = LinearLayout(context).apply {
            orientation = VERTICAL
            tag = entry.phraseId
        }

        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            // 与剪贴板一致的整宽长条卡片；固定高度，正文永远一行不撑高
            background = stripBackground(false)
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, dp(ROW_HEIGHT_DP))
            setPadding(dp(4), 0, dp(4), 0)
        }

        // ≡ 拖动手柄：**只有**从这里开始触摸才排序
        val handle = TextView(context).apply {
            text = "≡"
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 18f)
            setTextColor(theme.candidateMutedText)
            gravity = Gravity.CENTER
            tag = TAG_HANDLE
            layoutParams = LayoutParams(dp(narrowPlan.handleDp), LayoutParams.MATCH_PARENT)
        }
        handle.setOnTouchListener(makeDragListener(index))

        // 正文：单击上屏（用完整原文）
        val text = TextView(context).apply {
            this.text = entry.text.replace(NEWLINES, " ")
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(theme.candidateText)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LayoutParams(0, LayoutParams.MATCH_PARENT, 1f)
            setOnClickListener {
                val now = android.os.SystemClock.uptimeMillis()
                if (lastUseId == entry.phraseId && now - lastUseAtMs < 300L) {
                    return@setOnClickListener
                }
                lastUseId = entry.phraseId
                lastUseAtMs = now
                onUse?.invoke(entry)
            }
        }

        val edit = PanelIconSlot(context, PanelIcon.EDIT).apply {
            tag = TAG_EDIT
            visibility = if (narrowPlan.hideEdit) GONE else VISIBLE
            layoutParams = LayoutParams(dp(narrowPlan.slotDp), LayoutParams.MATCH_PARENT)
            applyTheme(theme, theme.candidateMutedText)
            contentDescription = "编辑常用语"
            onSlotClick = { onEdit?.invoke(entry) }
        }

        val remove = PanelIconSlot(context, PanelIcon.TRASH).apply {
            tag = TAG_REMOVE
            layoutParams = LayoutParams(dp(narrowPlan.slotDp), LayoutParams.MATCH_PARENT)
            applyTheme(theme, theme.candidateMutedText)
            contentDescription = "删除常用语"
            // 危险动作：长按松手不触发，保留反悔保护
            dangerousAction = true
            // 删除先行内确认（与类注释的「带轻量确认」一致）：点 × 只切换到确认态，
            // 不直接删除，避免误触丢常用语（软删除虽可同步墓碑，用户侧无撤销入口）。
            onSlotClick = {
                pendingDeleteId = entry.phraseId
                renderInternal()
            }
        }

        row.addView(handle)
        row.addView(text)
        if (pendingDeleteId == entry.phraseId) {
            // 确认态：正文不可点上屏，右侧换成「取消 / 删除」
            text.setOnClickListener(null)
            text.isClickable = false
            if (narrowPlan.hideHandleWhenConfirm) handle.visibility = GONE
            row.addView(confirmButton("取消", theme.candidateMutedText) {
                pendingDeleteId = null
                renderInternal()
            })
            row.addView(confirmButton("删除", theme.accent) {
                // 乐观删除：立即退出确认态并隐藏条目，不等宿主异步落库；
                // 失败（超时宿主列表里还在）由对账恢复为普通行
                pendingDeleteId = null
                pendingDeleteDeadlines[entry.phraseId] =
                    android.os.SystemClock.uptimeMillis() + OPTIMISTIC_TIMEOUT_MS
                items = items.filterNot { it.phraseId == entry.phraseId }
                renderInternal()
                scheduleExpiryCheck()
                onDelete?.invoke(entry)
            })
        } else {
            row.addView(edit)
            row.addView(remove)
        }
        wrapper.addView(row)
        return wrapper
    }

    /** 长条卡片背景：与剪贴板同圆角同表面色（玻璃风格一致） */
    private fun stripBackground(pressed: Boolean): GradientDrawable = GradientDrawable().apply {
        setColor(if (pressed) theme.panelSurfacePressed else theme.panelSurface)
        cornerRadius = theme.clipboardCardRadius
    }

    /** 行内确认按钮（与正文同字号，颜色取现有主题色，不新增样式） */
    private fun confirmButton(label: String, color: Int, action: () -> Unit): TextView =
        TextView(context).apply {
            text = label
            tag = TAG_CONFIRM
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, narrowPlan.confirmTextSp)
            setTextColor(color)
            gravity = Gravity.CENTER
            maxLines = 1
            layoutParams = LayoutParams(dp(narrowPlan.confirmDp), LayoutParams.MATCH_PARENT)
            isClickable = true
            setOnClickListener { action() }
        }

    /**
     * 从手柄开始拖动排序。
     *
     * 不要求长按：**按下手柄即可拖动**，正文/编辑/删除都不受影响。
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun makeDragListener(index: Int): OnTouchListener {
        var downRawY = 0f
        var wrapperView: View? = null
        var rowView: View? = null

        fun finishDrag(view: View, rawY: Float?, commit: Boolean) {
            view.parent?.requestDisallowInterceptTouchEvent(false)
            val from = draggingIndex
            draggingIndex = -1
            activeDragPointerId = -1
            val to = if (commit && rawY != null && from >= 0) {
                targetIndexFor(rawY, from)
            } else {
                from
            }
            if (to != from && from >= 0) {
                // 乐观排序：松手立即按新顺序重建，不先弹回旧位等宿主异步回推再跳；
                // 落库失败由对账超时回滚（见 pendingReorderIds）
                val previousIds = items.map { it.phraseId }
                val newIds = PhrasesOptimisticLogic.movedIds(previousIds, from, to)
                val byId = items.associateBy { it.phraseId }
                pendingReorderIds = newIds
                pendingReorderPreviousIds = previousIds
                pendingReorderDeadlineMs =
                    android.os.SystemClock.uptimeMillis() + OPTIMISTIC_TIMEOUT_MS
                items = newIds.mapNotNull { byId[it] }
                wrapperView = null
                rowView = null
                renderInternal()
                scheduleExpiryCheck()
                onReorder?.invoke(newIds)
            } else {
                wrapperView?.translationY = 0f
                wrapperView?.elevation = 0f
                rowView?.background = stripBackground(false)
                wrapperView = null
                rowView = null
            }
            // 应用拖动期间暂存的主题/宿主列表
            stashedTheme?.let { stashedTheme = null; applyTheme(it) }
            stashedHostItems?.let { stashedHostItems = null; render(it) }
        }

        return OnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    // 已有条目在拖（另一根手指按了别的手柄）：拒绝，不覆盖 draggingIndex
                    if (draggingIndex != -1) return@OnTouchListener false
                    // 拖动排序期间禁止父 ScrollView 拦截竖拖
                    view.parent?.requestDisallowInterceptTouchEvent(true)
                    draggingIndex = index
                    activeDragPointerId = event.getPointerId(0)
                    downRawY = event.rawY
                    // 高亮设在真正显示的长条 row 上（wrapper 背景会被 row 不透明底盖住）；
                    // wrapper 抬 elevation，拖过相邻卡时不被盖住
                    wrapperView = list.getChildAt(index)
                    rowView = (wrapperView as? LinearLayout)?.getChildAt(0)
                    rowView?.background = stripBackground(true)
                    wrapperView?.elevation = dp(DRAG_ELEVATION_DP).toFloat()
                    true
                }

                MotionEvent.ACTION_POINTER_DOWN -> {
                    // 同手柄第二根手指：吞掉，不切换主手指
                    draggingIndex == index
                }

                MotionEvent.ACTION_MOVE -> {
                    if (draggingIndex != index) return@OnTouchListener false
                    val pointerIndex = event.findPointerIndex(activeDragPointerId)
                    if (pointerIndex < 0) return@OnTouchListener true
                    // rawY 是主手指的屏幕坐标；多指时按 pointer 偏移校正
                    val rawY = event.rawY +
                        (event.getY(pointerIndex) - event.getY(0))
                    // 夹在列表范围内：拖出面板很远时条目不飞出屏幕找不回来
                    val maxTravel = (list.height).toFloat().coerceAtLeast(0f)
                    wrapperView?.translationY =
                        (rawY - downRawY).coerceIn(-maxTravel, maxTravel)
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (draggingIndex != index) return@OnTouchListener false
                    finishDrag(view, event.rawY, commit = true)
                    true
                }

                MotionEvent.ACTION_POINTER_UP -> {
                    if (draggingIndex != index) return@OnTouchListener false
                    // 主手指抬起（另一根还按着）：按放下处理；副手指抬起忽略
                    if (event.getPointerId(event.actionIndex) == activeDragPointerId) {
                        val rawY = event.rawY +
                            (event.getY(event.actionIndex) - event.getY(0))
                        finishDrag(view, rawY, commit = true)
                    }
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    if (draggingIndex != index) return@OnTouchListener false
                    // 取消只复位，不提交排序
                    finishDrag(view, null, commit = false)
                    true
                }

                else -> false
            }
        }
    }

    /** 按手指位置找目标插入下标（用每条的屏幕中心判断，稳定直观） */
    private fun targetIndexFor(rawY: Float, from: Int): Int {
        val location = IntArray(2)
        var target = from
        for (i in 0 until list.childCount) {
            val child = list.getChildAt(i) ?: continue
            child.getLocationOnScreen(location)
            val center = location[1] + child.height / 2f
            if (rawY >= center && i >= target) target = i
            if (rawY < center && i < target) target = i
        }
        return target.coerceIn(0, (items.size - 1).coerceAtLeast(0))
    }

    // ------------------------------------------------------------ 乐观态对账

    private fun scheduleExpiryCheck() {
        removeCallbacks(expiryCheck)
        val deadlines = pendingDeleteDeadlines.values +
            listOfNotNull(pendingReorderIds?.let { pendingReorderDeadlineMs })
        if (deadlines.isEmpty()) return
        val delay = (deadlines.min() - android.os.SystemClock.uptimeMillis())
            .coerceIn(50L, OPTIMISTIC_TIMEOUT_MS)
        postDelayed(expiryCheck, delay)
    }

    /** 乐观窗口到期：与宿主列表对账（删除失败恢复普通行 / 排序失败回滚） */
    private fun reconcileExpired() {
        render(hostItems)
        scheduleExpiryCheck()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // detach 期间到期的乐观态立刻对账恢复；未到期的重新排期。
        // 待恢复状态本身在 detach 时保留（见下），这里只补上被摘掉的定时器。
        if (pendingDeleteDeadlines.isNotEmpty() || pendingReorderIds != null) {
            reconcileExpired()
        }
    }

    override fun onDetachedFromWindow() {
        // 只摘定时器，**保留**待恢复的乐观删除/排序状态：落库失败时
        // 收起再打开，onAttachedToWindow / render 会重新排期或立即恢复，
        // 条目不会永远隐藏、顺序不会永远停在乐观态。
        removeCallbacks(expiryCheck)
        // 清拖动态残留：重挂后不残留偏移/抬高/高亮，draggingIndex 不指向旧条目
        if (draggingIndex >= 0) {
            draggingIndex = -1
            activeDragPointerId = -1
            parent?.requestDisallowInterceptTouchEvent(false)
            for (i in 0 until list.childCount) {
                val wrapper = list.getChildAt(i) ?: continue
                wrapper.translationY = 0f
                wrapper.elevation = 0f
                ((wrapper as? LinearLayout)?.getChildAt(0))?.background =
                    stripBackground(false)
            }
        }
        super.onDetachedFromWindow()
    }

    // ------------------------------------------------------------ 极窄宽

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // 首帧测量就按面板宽收缩手柄/按钮，极窄宽（悬浮/分屏）不溢出、不挤没正文
        if (MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED) {
            applyNarrowWidths(MeasureSpec.getSize(widthMeasureSpec))
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private fun applyNarrowWidths(panelWidthPx: Int) {
        if (panelWidthPx <= 0) return
        val density = resources.displayMetrics.density
        narrowPlan = PhrasesNarrowLogic.plan(panelWidthPx / density)
        val padPx = dp(narrowPlan.panelPaddingDp)
        if (paddingLeft != padPx || paddingRight != padPx) {
            setPadding(padPx, paddingTop, padPx, paddingBottom)
        }
        for (i in 0 until list.childCount) {
            val wrapper = list.getChildAt(i) as? LinearLayout ?: continue
            val row = wrapper.getChildAt(0) as? LinearLayout ?: continue
            val isConfirmRow = wrapper.tag == pendingDeleteId
            for (j in 0 until row.childCount) {
                val child = row.getChildAt(j)
                val widthDp = when (child.tag) {
                    TAG_HANDLE -> narrowPlan.handleDp
                    TAG_EDIT, TAG_REMOVE -> narrowPlan.slotDp
                    TAG_CONFIRM -> narrowPlan.confirmDp
                    else -> null
                } ?: continue
                val lp = child.layoutParams
                if (lp != null && lp.width != dp(widthDp)) lp.width = dp(widthDp)
                when (child.tag) {
                    TAG_HANDLE -> child.visibility =
                        if (isConfirmRow && narrowPlan.hideHandleWhenConfirm) GONE else VISIBLE
                    TAG_EDIT -> child.visibility =
                        if (narrowPlan.hideEdit) GONE else VISIBLE
                    TAG_CONFIRM -> (child as? TextView)?.setTextSize(
                        android.util.TypedValue.COMPLEX_UNIT_SP,
                        narrowPlan.confirmTextSp,
                    )
                }
            }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private companion object {
        val NEWLINES = Regex("[\\r\\n]+")
        const val ROW_HEIGHT_DP = 46
        const val DRAG_ELEVATION_DP = 6

        /** 乐观删除/排序等宿主确认的窗口；超时按失败恢复/回滚 */
        const val OPTIMISTIC_TIMEOUT_MS = 4_000L

        const val TAG_HANDLE = "phrases_handle"
        const val TAG_EDIT = "phrases_edit"
        const val TAG_REMOVE = "phrases_remove"
        const val TAG_CONFIRM = "phrases_confirm"
    }
}

/** 常用语乐观删除/排序对账的纯逻辑（JVM 单测覆盖） */
internal object PhrasesOptimisticLogic {

    data class DeleteDecision(
        val visibleIds: List<String>,
        val stillPendingDeadlines: Map<String, Long>,
    )

    /**
     * 乐观删除对账：
     * - 宿主列表已无该条目 = 删除确认，清 pending；
     * - 窗口内宿主列表还有 = 异步未完成，继续隐藏；
     * - 超时宿主列表还有 = 删除失败，恢复显示（普通行，不回确认态）。
     */
    fun reconcileDelete(
        hostIds: List<String>,
        pendingDeadlines: Map<String, Long>,
        nowMs: Long,
    ): DeleteDecision {
        if (pendingDeadlines.isEmpty()) return DeleteDecision(hostIds, emptyMap())
        val stillPending = pendingDeadlines.filter { (id, deadline) ->
            id in hostIds && nowMs < deadline
        }
        return DeleteDecision(
            visibleIds = hostIds.filterNot { it in stillPending },
            stillPendingDeadlines = stillPending,
        )
    }

    data class ReorderDecision(
        val visibleIds: List<String>,
        val stillPending: Boolean,
    )

    /**
     * 乐观排序对账：
     * - 宿主回推新顺序 = 落库确认；
     * - 窗口内回推旧顺序 = 过期发射，保持乐观顺序不弹回；
     * - 超时仍旧顺序 = 落库失败，回滚到宿主顺序；
     * - 窗口内条目集变化（增删）= 以宿主为准，不硬套乐观顺序。
     */
    fun reconcileReorder(
        hostIds: List<String>,
        pendingIds: List<String>?,
        previousIds: List<String>,
        deadlineMs: Long,
        nowMs: Long,
    ): ReorderDecision {
        if (pendingIds == null) return ReorderDecision(hostIds, stillPending = false)
        if (hostIds == pendingIds) return ReorderDecision(hostIds, stillPending = false)
        if (nowMs >= deadlineMs) return ReorderDecision(hostIds, stillPending = false)
        if (hostIds == previousIds) return ReorderDecision(pendingIds, stillPending = true)
        return ReorderDecision(hostIds, stillPending = false)
    }

    fun movedIds(ids: List<String>, from: Int, to: Int): List<String> {
        if (from == to || from !in ids.indices || to !in ids.indices) return ids
        return ids.toMutableList().apply { add(to, removeAt(from)) }
    }
}

/** 常用语极窄宽布局计划的纯逻辑（JVM 单测覆盖） */
internal object PhrasesNarrowLogic {

    data class Plan(
        val handleDp: Int,
        val slotDp: Int,
        val confirmDp: Int,
        val confirmTextSp: Float,
        val panelPaddingDp: Int,
        val hideEdit: Boolean,
        val hideHandleWhenConfirm: Boolean,
    )

    /** 面板越窄，手柄/按钮越收；最窄档隐藏编辑（正文上屏与删除保底） */
    fun plan(widthDp: Float): Plan = when {
        widthDp >= 240f -> Plan(36, 40, 40, 15f, 8, hideEdit = false, hideHandleWhenConfirm = false)
        widthDp >= 180f -> Plan(30, 34, 38, 14f, 6, hideEdit = false, hideHandleWhenConfirm = false)
        widthDp >= 140f -> Plan(26, 30, 36, 13f, 4, hideEdit = false, hideHandleWhenConfirm = true)
        else -> Plan(22, 28, 34, 12f, 4, hideEdit = true, hideHandleWhenConfirm = true)
    }

    /** 一行固定件总宽（dp，不含正文）：极窄档也必须给正文留出空间 */
    fun fixedWidthDp(plan: Plan, confirmRow: Boolean): Int {
        val handle = if (confirmRow && plan.hideHandleWhenConfirm) 0 else plan.handleDp
        val right = if (confirmRow) {
            plan.confirmDp * 2
        } else {
            (if (plan.hideEdit) 0 else plan.slotDp) + plan.slotDp
        }
        return plan.panelPaddingDp * 2 + 8 + handle + right
    }
}
