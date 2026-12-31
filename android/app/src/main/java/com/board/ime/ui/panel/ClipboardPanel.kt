package com.board.ime.ui.panel

import android.graphics.Color
import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.LinearLayout.LayoutParams
import android.widget.ScrollView
import android.widget.TextView
import com.board.ime.clipboard.ClipboardContentType
import com.board.ime.clipboard.ClipboardCounts
import com.board.ime.clipboard.ClipboardOrigin
import com.board.ime.clipboard.ClipboardOriginLabel
import com.board.ime.clipboard.ClipboardSummary
import com.board.ime.ui.KeyboardTheme

/**
 * 剪贴板内容区。
 *
 * 它**只负责内容**：标题 / 返回 / 云端筛选 / 搜索在 [ClipboardHeader]（固定在 TopPanel）；
 * 内容区本身与键盘等高（普通状态）或限定高度放在键盘上面（搜索状态），
 * 因此 TopPanel 在所有状态下都保持同一个高度。
 *
 * 内部是一个很小的状态机：
 * ```
 * LIST   分区列表：固定 / 收藏 / 最近（只看云端时是一个扁平列表）
 *        条目操作只有横滑：**左滑固定 / 取消固定，右滑删除**（跟手位移 + 底层色块）；
 *        点击条目直接上屏，没有点击菜单、没有编辑模式、没有铅笔入口。
 * CLEAR  「清空全部历史」的二次确认（含是否连固定 / 收藏一起删）
 * ```
 *
 * 性能：卡片结构固定（预览 + 固定 / 收藏 / 来源小标记），
 * **数据没变就直接跳过**，只有内容变了才在原 View 上改文本 / 可见性，
 * 不再每次 Room 发一条事件就把整个网格 removeAllViews 重建。
 */
class ClipboardPanel @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : LinearLayout(context, attrs, defStyleAttr) {

    var onInsert: ((ClipboardSummary) -> Unit)? = null
    var onTogglePin: ((ClipboardSummary) -> Unit)? = null
    var onDelete: ((ClipboardSummary) -> Unit)? = null
    var onClearHistory: ((Boolean) -> Unit)? = null

    /**
     * 按 id 异步取完整内容（「全文」和「插到输入框」用）。
     *
     * 面板自己不碰数据库 / 文件：列表只有摘要，完整内容可能在几十 MB 的文件里，
     * 必须放到后台线程读，读完再回调回主线程。
     * 回调参数为 null 表示内容已不可读（例如文件被清理了）。
     */
    var onLoadContent: ((Long, (String?) -> Unit) -> Unit)? = null

    /**
     * **图片条目**的异步缩略图（只在 `contentType == IMAGE` 时调用）。
     *
     * 参数：条目、目标像素边长、回调（**主线程**；null = 不可用，不显示任何占位）。
     * 面板自己不碰文件 / 数据库：由宿主在后台按目标尺寸**降采样**解码后回调。
     */
    var onLoadThumbnail: ((ClipboardSummary, Int, (Bitmap?) -> Unit) -> Unit)? = null

    /** 用户**查看**了某条内容（点按 / 长按）→ 取消「未读」保护（Phase 1-F） */
    var onItemSeen: ((Long) -> Unit)? = null

    /** 用户在图片预览里点「下载」→ **只有此时**才写入系统相册（Phase 1-F） */
    var onSaveImage: ((ClipboardSummary) -> Unit)? = null

    private enum class Mode { LIST, CLEAR, PREVIEW }

    private var theme: KeyboardTheme = KeyboardTheme.from(
        context,
        com.board.ime.settings.ThemeMode.SYSTEM,
    )

    private var items: List<ClipboardSummary> = emptyList()
    private var counts: ClipboardCounts = ClipboardCounts(0, 0, 0)
    private var mode = Mode.LIST

    /** 清空确认里「同时删除固定和收藏」的勾选，数据刷新重建时不丢失 */
    private var clearIncludePinned = false

    /** 图片预览用的 Bitmap（与缩略图分开管理；退出预览立即回收，不留缓存） */
    private var previewBitmap: Bitmap? = null
    private var previewToken: String? = null

    /** 底部瞬时提示（浮层，不参与布局高度） */
    private var transientMessage: TextView? = null

    /** 预览解码目标像素：以屏宽为上限，**不加载原图全尺寸** */
    private val previewMaxPx: Int get() = resources.displayMetrics.widthPixels

    private val touchSlop: Int get() = ViewConfiguration.get(context).scaledTouchSlop
    private var searching = false
    private var remoteOnly = false
    private var selected: ClipboardSummary? = null
    /** 编辑态乐观隐藏：连点 × 不误删移上来的下一条 */
    private val pendingDeleteIds = mutableSetOf<Long>()
    /** 动作条关闭后触摸锁定截止（uptime），连点不穿透列表上屏 */
    private var touchLockUntilMs = 0L
    private var swallowingGesture = false
    private var lastInsertAtMs = 0L
    private var lastInsertId = -1L
    private var pendingTheme: KeyboardTheme? = null

    /** 最近一次真正画出来的「结构 + 内容」指纹，用来跳过无意义的整树重建 */
    private var renderedKey: String? = null

    /** id → 卡片里的固定 View 引用（增量更新用） */
    private val binders = HashMap<Long, CardBinder>()

    private val sectionLabel = TextView(context)
    private val grid = LinearLayout(context)
    private val scroll = HorizontalAwareScrollView(context)

    /**
     * PREVIEW 专用的**不滚动**容器。
     *
     * 关键：`ScrollView` 测量子视图用的是 `UNSPECIFIED` 高度，所以 `MATCH_PARENT` 的 ImageView
     * 会按**图片原始高度**测量（长图就会被拉到几千 px 高 → 可以上下滚、一眼看不全）。
     * 因此预览必须挂在 ScrollView 之外，与 [scroll] 同权重互斥显示，
     * 这样 ImageView 才有**真正受限**的宽高，FIT_CENTER 才能把整张图一次缩进区域内。
     */
    private val previewHost = FrameLayout(context)
    private val emptyView = TextView(context)
    private val footer = LinearLayout(context)

    init {
        orientation = VERTICAL
        addView(sectionLabel, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(buildScroll(), LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        // 与 scroll 同权重；同一时刻只有一个可见（GONE 的不参与权重分配）
        previewHost.visibility = GONE
        addView(previewHost, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        addView(emptyView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(footer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        applyTheme(theme)
    }

    private fun buildScroll(): View = scroll.apply {
        isVerticalScrollBarEnabled = false
        overScrollMode = OVER_SCROLL_NEVER
        addView(grid, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        grid.orientation = VERTICAL
    }

    // ---------------------------------------------------------------- 对外

    fun applyTheme(theme: KeyboardTheme) {
        if (visibility != VISIBLE) {
            // 隐藏面板延迟刷新，显示时再刷，不卡 applyTheme 首帧
            pendingTheme = theme
            this.theme = theme
            return
        }
        pendingTheme = null
        val savedScrollY = scroll.scrollY
        this.theme = theme
        // 与键盘同色：内容区取代键盘位置，看起来仍像同一个输入法
        setBackgroundColor(Color.TRANSPARENT)

        val padding = theme.clipboardPadding
        setPadding(padding, padding / 2, padding, padding)

        sectionLabel.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, theme.clipboardSectionSize)
            setTextColor(theme.candidateMutedText)
            setPadding(0, padding / 2, 0, padding / 2)
        }
        emptyView.apply {
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_PX, theme.clipboardTextSize)
            setTextColor(theme.candidateMutedText)
            setPadding(0, padding * 4, 0, padding * 4)
        }
        renderedKey = null
        render()
        if (savedScrollY > 0) scroll.post { scroll.scrollTo(0, savedScrollY) }
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE) pendingTheme?.let { applyTheme(it) }
    }

    fun submit(newItems: List<ClipboardSummary>, counts: ClipboardCounts = this.counts) {
        items = newItems
        pendingDeleteIds.retainAll(newItems.map { it.id }.toSet())
        this.counts = counts
        // 选中的条目可能已经被删掉
        selected = selected?.let { current -> newItems.firstOrNull { it.id == current.id } }
        // CLEAR 确认没有选中条目，数据刷新不能把它踢回列表
        if (mode != Mode.LIST && mode != Mode.CLEAR && selected == null) mode = Mode.LIST
        render()
    }

    /**
     * 回到列表态（重开剪贴板时调用）：清动作条 / 全文详情 / 清空确认 /
     * 图片预览与选中条目，并清搜索 / 云端筛选残留，不停留在上次的临时视图。
     */
    fun resetToList() {
        if (mode == Mode.LIST && selected == null &&
            !searching && !remoteOnly
        ) {
            return
        }
        releasePreview()
        mode = Mode.LIST
        selected = null
        searching = false
        remoteOnly = false
        clearIncludePinned = false
        renderedKey = null
        render()
    }

    /** 搜索状态：同一个内容区，换成「搜索结果」的排版（高度由宿主控制） */
    fun setSearching(value: Boolean) {
        if (searching == value) return
        searching = value
        mode = Mode.LIST
        selected = null
        renderedKey = null
        render()
    }

    fun isSearching(): Boolean = searching

    /** 只看「其他设备同步过来」的剪贴板 */
    fun setRemoteOnly(value: Boolean) {
        if (remoteOnly == value) return
        remoteOnly = value
        mode = Mode.LIST
        selected = null
        renderedKey = null
        render()
    }

    /**
     * 返回键处理：优先退出临时视图。
     * @return true 表示已经消费掉这次返回
     */
    fun handleBack(): Boolean = when {
        // 预览：用工具栏**现有的**返回键退回图片缩略图列表（不新增返回按钮）
        mode == Mode.PREVIEW -> {
            releasePreview()
            mode = Mode.LIST
            selected = null
            renderedKey = null
            render()
            true
        }

        mode != Mode.LIST -> {
            mode = Mode.LIST
            selected = null
            renderedKey = null
            render()
            true
        }

        else -> false
    }

    /** 进入图片放大预览（图片成为主要内容；左右分类切换在预览下暂停） */
    private fun openPreview(item: ClipboardSummary) {
        onItemSeen?.invoke(item.id)
        selected = item
        mode = Mode.PREVIEW
        renderedKey = null
        render()
    }

    /** 释放预览（清空不滚动容器 + 回收 Bitmap，**不保留任何图片缓存**） */
    private fun releasePreview() {
        previewHost.removeAllViews()
        transientMessage = null
        previewBitmap?.recycle()
        previewBitmap = null
        previewToken = null
    }

    /**
     * **面板底部**的瞬时提示（下载成功 / 失败）。
     *
     * 以**浮层**方式叠在预览容器上 → **不增加 Panel 高度、不改变图片布局、不影响工具栏与手势**；
     * 约 1.7 秒后自动移除，无需用户关闭。
     * 没有可用浮层容器时（例如未来的列表页下载）退回系统 Toast —— 同样是底部短暂提示，无新依赖。
     */
    fun showTransientMessage(text: String) {
        if (previewHost.visibility != VISIBLE) {
            android.widget.Toast.makeText(context, text, android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        transientMessage?.let { previewHost.removeView(it) }
        val message = TextView(context).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_PX, theme.clipboardActionTextSize)
            setTextColor(theme.candidateText)
            background = GradientDrawable().apply {
                setColor((theme.panelSurface and 0x00FFFFFF) or (0xD8 shl 24))
                cornerRadius = theme.radiusMedium
            }
            setPadding(theme.spaceL, theme.spaceS, theme.spaceL, theme.spaceS)
        }
        previewHost.addView(
            message,
            FrameLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            ).apply { bottomMargin = theme.spaceL },
        )
        transientMessage = message
        previewHost.postDelayed({ removeTransientMessage(message) }, TRANSIENT_MESSAGE_MS)
    }

    private fun removeTransientMessage(message: TextView) {
        if (transientMessage !== message) return
        previewHost.removeView(message)
        transientMessage = null
    }

    // ---------------------------------------------------------------- 列表内容（只展示文字）

    /**
     * 当前要展示的条目：**只展示文字**（TEXT / LINK / UNKNOWN）。
     *
     * 图片 / 文件**完整保留**在数据层与同步链（`ClipboardRepository` / `SyncEngine` / `/file/`），
     * 只是不再在剪贴板 UI 中展示 —— 图片/文件改由「云端资料库」承载。
     */
    private fun visibleItems(): List<ClipboardSummary> =
        items.filter { it.contentType.isTextLike && it.id !in pendingDeleteIds }

    // 左右滑切换分类页已移除：剪贴板 UI 只有文字，不存在分类页
    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean = false

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN &&
            android.os.SystemClock.uptimeMillis() < touchLockUntilMs
        ) {
            swallowingGesture = true
        }
        if (swallowingGesture) {
            if (ev.actionMasked == MotionEvent.ACTION_UP ||
                ev.actionMasked == MotionEvent.ACTION_CANCEL
            ) {
                swallowingGesture = false
            }
            return true
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun lockTouchBriefly() {
        touchLockUntilMs = android.os.SystemClock.uptimeMillis() + ACTION_TOUCH_LOCK_MS
    }

    /** 右滑删除：先乐观隐藏再通知宿主（走原有删除/墓碑逻辑），连滑不误删下一条 */
    private fun deleteOptimistically(item: ClipboardSummary) {
        if (!pendingDeleteIds.add(item.id)) return
        renderedKey = null
        render()
        // 删除失败兜底：3s 后宿主列表里还在就恢复显示
        postDelayed({
            if (pendingDeleteIds.remove(item.id) && items.any { it.id == item.id }) {
                renderedKey = null
                render()
            }
        }, 3_000L)
        onDelete?.invoke(item)
    }

    // ---------------------------------------------------------------- 渲染

    private fun render() {
        val listKey = buildKey()
        if (listKey == renderedKey) return
        val structureUnchanged = renderedKey != null && structurePart(renderedKey!!) == structurePart(listKey)
        renderedKey = listKey

        if (structureUnchanged && mode == Mode.LIST) {
            // 结构没变，只是内容 / 标记变了：原地更新，不重建 View
            items.forEach { item -> binders[item.id]?.let { updateCard(it, item) } }
            sectionLabel.text = listLabel(visibleItems().size)
            return
        }

        footer.removeAllViews()
        footer.visibility = GONE
        // 重建前先释放上一批缩略图 / 预览图（含清空 binders），避免 Bitmap 泄漏
        releaseAllThumbnails()
        releasePreview()
        grid.removeAllViews()

        // 只有 PREVIEW 用不滚动容器；其余模式一律收起它
        if (mode != Mode.PREVIEW) previewHost.visibility = GONE

        when (mode) {
            Mode.LIST -> renderList()
            Mode.CLEAR -> renderClearConfirm()
            Mode.PREVIEW -> renderPreview()
        }
    }

    /** 结构指纹：只包含「会影响 View 树形状」的东西（不含文本内容） */
    private fun structurePart(key: String): String = key.substringBefore('#')

    private fun buildKey(): String {
        // 指纹只覆盖**当前可见**的条目
        val visible = visibleItems()
        val structure = buildString {
            append(mode.name).append('|')
            append(if (searching) '1' else '0')
            append(if (remoteOnly) '1' else '0').append('|')
            append(selected?.id ?: -1).append('|')
            visible.forEach { append(it.id).append(',').append(if (it.isPinned) 'p' else '-').append(if (it.isFavorite) 'f' else '-') }
        }
        val content = buildString {
            append('#')
            if (mode == Mode.CLEAR) {
                append(counts.plain).append('/').append(counts.pinned)
                    .append('/').append(counts.favorite).append('|')
            }
            visible.forEach {
                // 强指纹（不拼全文）：预览双 hash（不同种子/乘数）+首尾采样，
                // 同长同 hashCode 的碰撞（如 Aa→BB）也会被第二 hash 区分；
                // contentHash/contentSize/contentType 入指纹、originType 双 hash 全量计算，
                // 同 id 内容或来源变化必触发更新
                val preview = it.preview.orEmpty()
                var h2 = 5381
                for (ch in preview) h2 = h2 * 33 + ch.code
                val originType = it.originType.orEmpty()
                append(it.id).append(':')
                append(preview.length).append('/').append(preview.hashCode())
                append('/').append(h2).append('/')
                append(preview.firstOrNull()?.code ?: -1).append(',')
                append(preview.lastOrNull()?.code ?: -1).append(':')
                append(it.contentHash).append(':')
                append(it.contentSize).append(':')
                append(it.contentType.name).append(':')
                append(it.origin.name).append(':')
                append(originType.length).append('/').append(originType.hashCode())
                append('/').append(originType.fold(5381) { acc, ch -> acc * 33 + ch.code })
            }
        }
        return structure + content
    }

    private fun renderList() {
        val visible = visibleItems()
        val hasItems = visible.isNotEmpty()
        scroll.visibility = if (hasItems) VISIBLE else GONE
        emptyView.visibility = if (hasItems) GONE else VISIBLE
        // 非搜索 / 非筛选状态：分区标题由各分区自己画，顶部不再重复一行
        sectionLabel.visibility = if ((searching || remoteOnly) && hasItems) VISIBLE else GONE
        sectionLabel.text = listLabel(visible.size)
        if (!hasItems) {
            // 沿用既有空白区文案（不为“暂无文件 / 暂无图片”新增任何类别文字）
            emptyView.text = when {
                remoteOnly -> "还没有来自其他设备的剪贴板内容"
                searching -> "没有匹配的剪贴板记录"
                else -> "还没有剪贴板记录"
            }
            return
        }

        if (searching || remoteOnly) {
            addRows(visible)
        } else {
            val pinned = visible.filter { it.isPinned }
            val favorite = visible.filter { !it.isPinned && it.isFavorite }
            val recent = visible.filter { !it.isPinned && !it.isFavorite }
            addSection("固定", pinned)
            addSection("收藏", favorite)
            addSection("最近", recent)
        }

        if (!searching && !remoteOnly) {
            grid.addView(buildClearEntry())
        }
    }

    private fun listLabel(count: Int): String = when {
        remoteOnly -> "云端剪贴板 · $count 条"
        searching -> "搜索结果 · $count 条"
        else -> ""
    }

    private fun addSection(title: String, sectionItems: List<ClipboardSummary>) {
        if (sectionItems.isEmpty()) return
        grid.addView(
            TextView(context).apply {
                text = title
                setTextSize(TypedValue.COMPLEX_UNIT_PX, theme.clipboardSectionSize)
                setTextColor(theme.candidateMutedText)
                setPadding(0, theme.spaceS, 0, theme.spaceS)
            },
        )
        addRows(sectionItems)
    }

    /** 每条一条整宽长条，单行显示（太长末尾省略号），不再两列卡片网格 */
    private fun addRows(rowItems: List<ClipboardSummary>) {
        rowItems.forEach { item ->
            grid.addView(
                createCard(item),
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = theme.clipboardGridGap
                },
            )
        }
    }

    // ---------------------------------------------------------------- 卡片

    /** 卡片里会被增量更新的几个 View */
    private class CardBinder(
        val card: View,
        val preview: TextView,
        val pinSlot: View,
        val starSlot: View,
        /** 来源小字（本地 / 云端 · Windows）：**次要文字**，不是分类标题、不带图标 */
        val originLabel: TextView,
        /** 图片条目右侧的小缩略图（非图片条目 GONE，不占空间、不改变文字排版） */
        val thumb: ImageView,
    ) {
        var item: ClipboardSummary? = null

        /** 横滑底层色块与两端标签（右滑删除 / 左滑固定） */
        var underlay: View? = null
        var underlayBg: GradientDrawable? = null
        var deleteLabel: View? = null
        var pinLabel: View? = null
        var pinLabelText: TextView? = null

        /** 徽标是否想显示（实际显隐由 adaptCardWidth 按可用宽决定） */
        var wantPin: Boolean = false
        var wantStar: Boolean = false

        /** 当前缩略图对应的内容 hash（换条目 / 换图片时据此重新加载） */
        var thumbHash: String? = null

        /** 当前显示的缩略图 Bitmap，由本面板负责回收 */
        var thumbBitmap: Bitmap? = null
    }

    /**
     * 缩略图边长（px）：
     * **不超过「卡片最小内容高度」**（`minHeight - 上下 padding`），因此加图**绝不会把卡片撑高**；
     * 同时不超过 [THUMBNAIL_MAX_DP]。视觉目标是“提示这是哪张图”，不是卡片主体。
     */
    private fun thumbnailSizePx(): Int {
        // 长条单行：缩略图不超过条高减上下小边距，不撑高
        val byCard = theme.clipboardCardMinHeight - theme.spaceS * 2
        val byMax = (THUMBNAIL_MAX_DP * resources.displayMetrics.density).toInt()
        return minOf(byCard, byMax).coerceAtLeast(0)
    }

    private fun releaseThumbBitmap(binder: CardBinder) {
        binder.thumbBitmap?.recycle()
        binder.thumbBitmap = null
    }

    /** 释放当前所有缩略图（并清空卡片索引），条目被替换 / 面板离开窗口时调用 */
    private fun releaseAllThumbnails() {
        binders.values.forEach { binder ->
            binder.thumb.setImageDrawable(null)
            releaseThumbBitmap(binder)
            binder.thumbHash = null
        }
        binders.clear()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // detach 时清了 binders/缩略图并置空 renderedKey：重挂主动重建，
        // 不依赖宿主恰好再 submit 一次（否则卡片在、缩略图/增量索引不在）
        if (renderedKey == null) render()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        // 面板离开窗口：**立即释放**缩略图，不保留任何图片缓存；
        // 下次显示时按需重新生成（renderedKey 置空以触发重建）。
        releaseAllThumbnails()
        releasePreview()
        renderedKey = null
    }

    /**
     * 一条剪贴板条目 = 横滑容器：底层色块（左露出「删除」/ 右露出「固定」）+ 前景卡片。
     * 操作只有横滑：左滑固定/取消固定、右滑删除；点击直接上屏。无 ⋮、无长按菜单。
     */
    private fun createCard(item: ClipboardSummary): View {
        // 监听一律读 binder.item（增量更新后是最新条目），不捕获创建时的旧 item
        lateinit var binder: CardBinder
        val card = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = theme.clipboardCardMinHeight
            background = cardBackground(false)
            setPadding(theme.clipboardPadding, theme.spaceS, theme.clipboardPadding, theme.spaceS)
            isClickable = true
        }

        // 图片缩略图：长条左侧小图 + 单行名称；非图片条目 GONE 不占位。
        // 不单独可点（横滑/点击都归卡片，避免手势被子 View 截走）。
        val thumb = ImageView(context).apply {
            visibility = GONE
            scaleType = ImageView.ScaleType.FIT_CENTER
            isClickable = false
        }
        val thumbSize = thumbnailSizePx()
        card.addView(
            thumb,
            LayoutParams(thumbSize, thumbSize).apply { marginEnd = theme.spaceL },
        )

        // 正文单行：太长末尾省略号，绝不撑高长条
        val preview = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, theme.clipboardTextSize)
            setTextColor(theme.candidateText)
            maxLines = 1
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            gravity = Gravity.CENTER_VERTICAL
            minWidth = 0
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        }
        card.addView(preview)

        // 固定 / 收藏 / 来源标记与正文同行右侧
        val pinSlot = PanelIconSlot(context, PanelIcon.PIN).apply {
            applyTheme(theme, theme.accent)
            setOnClickListener(null)
            isClickable = false
            visibility = GONE
        }
        val starSlot = PanelIconSlot(context, PanelIcon.STAR).apply {
            applyTheme(theme, theme.accent)
            setOnClickListener(null)
            isClickable = false
            visibility = GONE
        }
        card.addView(
            pinSlot,
            LayoutParams(theme.clipboardBadgeSize.toInt(), theme.clipboardBadgeSize.toInt()).apply {
                marginStart = theme.spaceS
            },
        )
        card.addView(
            starSlot,
            LayoutParams(theme.clipboardBadgeSize.toInt(), theme.clipboardBadgeSize.toInt()).apply {
                marginStart = theme.spaceXs
            },
        )
        val originLabel = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, theme.clipboardSectionSize * 0.92f)
            setTextColor(theme.candidateMutedText)
            maxLines = 1
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = (ORIGIN_MAX_WIDTH_DP * resources.displayMetrics.density).toInt()
            includeFontPadding = false
            setPadding(theme.spaceS, 0, 0, 0)
            visibility = GONE
        }
        card.addView(originLabel)

        // ---- 底层色块：右滑露出左侧红「删除」，左滑露出右侧强调色「固定/取消固定」 ----
        val density = resources.displayMetrics.density
        fun underLabel(icon: PanelIcon, text: String): LinearLayout =
            LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding((18 * density).toInt(), 0, (18 * density).toInt(), 0)
                addView(
                    PanelIconSlot(context, icon).apply {
                        applyTheme(theme, Color.WHITE)
                        isClickable = false
                    },
                    LayoutParams(theme.toolHitSize, theme.toolHitSize),
                )
                addView(TextView(context).apply {
                    this.text = text
                    setTextSize(TypedValue.COMPLEX_UNIT_PX, theme.clipboardTextSize)
                    setTextColor(Color.WHITE)
                    includeFontPadding = false
                })
            }
        val deleteLabel = underLabel(PanelIcon.TRASH, "删除")
        val pinLabel = underLabel(PanelIcon.PIN, "固定")
        val pinLabelText = pinLabel.getChildAt(1) as TextView
        val underlayBg = GradientDrawable().apply { cornerRadius = theme.clipboardCardRadius }
        val underlay = FrameLayout(context).apply {
            background = underlayBg
            alpha = 0f
            addView(
                deleteLabel,
                FrameLayout.LayoutParams(
                    LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT,
                    Gravity.START or Gravity.CENTER_VERTICAL,
                ),
            )
            addView(
                pinLabel,
                FrameLayout.LayoutParams(
                    LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT,
                    Gravity.END or Gravity.CENTER_VERTICAL,
                ),
            )
        }

        val container = FrameLayout(context).apply {
            addView(underlay, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            addView(card, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }

        binder = CardBinder(card, preview, pinSlot, starSlot, originLabel, thumb)
        binder.underlay = underlay
        binder.underlayBg = underlayBg
        binder.deleteLabel = deleteLabel
        binder.pinLabel = pinLabel
        binder.pinLabelText = pinLabelText
        binders[item.id] = binder
        card.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            if (right - left != oldRight - oldLeft) adaptCardWidth(binder)
        }
        installSwipe(card, binder) { binder.item ?: item }
        updateCard(binder, item)
        return container
    }

    /** 横滑时同步底层色块：方向决定颜色与露出的标签，进度决定标签明暗/缩放 */
    private fun paintUnderlay(binder: CardBinder, translationX: Float) {
        val underlay = binder.underlay ?: return
        if (translationX == 0f) {
            underlay.alpha = 0f
            return
        }
        underlay.alpha = 1f
        val deleting = translationX > 0f
        binder.underlayBg?.setColor(if (deleting) DELETE_RED else theme.accent)
        binder.deleteLabel?.visibility = if (deleting) VISIBLE else INVISIBLE
        binder.pinLabel?.visibility = if (deleting) INVISIBLE else VISIBLE
        val threshold = swipeThresholdPx(binder.card.width)
        val progress = (abs(translationX) / threshold).coerceIn(0f, 1f)
        val label = if (deleting) binder.deleteLabel else binder.pinLabel
        label?.alpha = 0.45f + 0.55f * progress
        val scale = 0.92f + 0.08f * progress
        label?.scaleX = scale
        label?.scaleY = scale
    }

    private fun swipeThresholdPx(cardWidth: Int): Float {
        val density = resources.displayMetrics.density
        return minOf(SWEEP_THRESHOLD_DP * density, cardWidth * 0.28f)
            .coerceAtLeast(40f * density)
    }

    /**
     * 跟手横滑：位移 1:1 跟随手指（超阈值后橡皮筋阻尼），方向锁定后
     * 禁止父级 ScrollView 拦截；纵向先行则让给滚动。松手按位移/速度判定：
     * 过阈值或快速 fling 执行固定/删除，否则回弹。点击（无位移、短按）直接上屏。
     */
    private fun installSwipe(card: View, binder: CardBinder, currentItem: () -> ClipboardSummary) {
        var downRawX = 0f
        var downRawY = 0f
        var downAtMs = 0L
        var locked = false
        var yielded = false
        var tracker: android.view.VelocityTracker? = null

        fun resetGesture() {
            locked = false
            yielded = false
            tracker?.recycle()
            tracker = null
            card.isPressed = false
        }

        fun animateTo(target: Float, durationMs: Long, onEnd: (() -> Unit)? = null) {
            card.animate().cancel()
            card.animate()
                .translationX(target)
                .setDuration(durationMs)
                .setInterpolator(android.view.animation.DecelerateInterpolator(1.6f))
                .setUpdateListener { paintUnderlay(binder, card.translationX) }
                .withEndAction {
                    paintUnderlay(binder, card.translationX)
                    onEnd?.invoke()
                }
                .start()
        }

        fun settle(dx: Float, velocityX: Float) {
            val width = card.width.toFloat().coerceAtLeast(1f)
            val density = resources.displayMetrics.density
            val action = ClipboardSwipeLogic.decide(
                dxPx = dx,
                velocityXPxPerSec = velocityX,
                thresholdPx = swipeThresholdPx(card.width),
                flingVelocityPxPerSec = SWEEP_FLING_DP_PER_SEC * density,
                minFlingDxPx = 20f * density,
            )
            val item = currentItem()
            when (action) {
                ClipboardSwipeLogic.Action.DELETE -> {
                    onItemSeen?.invoke(item.id)
                    animateTo(width, 190L) {
                        card.translationX = 0f
                        paintUnderlay(binder, 0f)
                        deleteOptimistically(item)
                    }
                }
                ClipboardSwipeLogic.Action.PIN -> {
                    onItemSeen?.invoke(item.id)
                    val wasPinned = item.isPinned
                    animateTo(-width, 190L) {
                        onTogglePin?.invoke(item)
                        // 宿主刷新会重建列表（条目移区）；若没刷新（失败/无变化）把卡片弹回，不留空白行
                        card.postDelayed({
                            if (card.isAttachedToWindow && card.translationX != 0f &&
                                binder.item?.isPinned == wasPinned
                            ) {
                                animateTo(0f, 220L)
                            }
                        }, 420L)
                    }
                }
                ClipboardSwipeLogic.Action.NONE -> animateTo(0f, 220L)
            }
        }

        card.setOnTouchListener { view, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    card.animate().cancel()
                    if (card.translationX != 0f) {
                        card.translationX = 0f
                        paintUnderlay(binder, 0f)
                    }
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    downAtMs = ev.eventTime
                    locked = false
                    yielded = false
                    tracker?.recycle()
                    tracker = android.view.VelocityTracker.obtain().also { it.addMovement(ev) }
                    view.isPressed = true
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    tracker?.addMovement(ev)
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    if (!locked && !yielded) {
                        when {
                            abs(dx) > touchSlop && abs(dx) > abs(dy) * 1.15f -> {
                                locked = true
                                view.isPressed = false
                                // 方向已锁定横向：父级滚动不得再拦截，保证全程跟手
                                var parent = view.parent
                                while (parent != null) {
                                    parent.requestDisallowInterceptTouchEvent(true)
                                    parent = parent.parent
                                }
                            }
                            abs(dy) > touchSlop && abs(dy) >= abs(dx) -> {
                                yielded = true
                                view.isPressed = false
                            }
                        }
                    }
                    if (locked) {
                        val tx = ClipboardSwipeLogic.resisted(
                            dxPx = dx,
                            thresholdPx = swipeThresholdPx(card.width),
                            maxPx = card.width * 0.62f,
                        )
                        card.translationX = tx
                        paintUnderlay(binder, tx)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val dx = ev.rawX - downRawX
                    val wasLocked = locked
                    val wasYielded = yielded
                    var velocityX = 0f
                    tracker?.let {
                        it.addMovement(ev)
                        it.computeCurrentVelocity(1000)
                        velocityX = it.xVelocity
                    }
                    resetGesture()
                    when {
                        wasLocked -> settle(dx, velocityX)
                        // 点击直接上屏：无位移、短按（长按松手不上屏，避免误触）
                        !wasYielded && ev.eventTime - downAtMs < 450L &&
                            abs(dx) <= touchSlop && abs(ev.rawY - downRawY) <= touchSlop -> {
                            view.performClick()
                            insert(currentItem())
                        }
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    val wasLocked = locked
                    resetGesture()
                    if (wasLocked) animateTo(0f, 220L)
                    true
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    // 第二根手指落下：放弃本次横滑，弹回原位
                    val wasLocked = locked
                    resetGesture()
                    yielded = true
                    if (wasLocked) animateTo(0f, 220L)
                    true
                }
                else -> true
            }
        }
    }

    /**
     * 极窄宽自适应：正文保底宽永远保底，剩余宽度依次分给
     * 固定徽标、收藏徽标、来源小字；不够就先收缩来源（限宽省略），
     * 再隐藏收藏、固定徽标。
     * 卡片宽未知（首帧测量前）时可选件一律隐藏，首帧不溢出；
     * 极端窄宽下正文保底宽与 ⋮ 本身也收缩，总宽不超卡片。
     */
    private fun adaptCardWidth(binder: CardBinder) {
        val card = binder.card
        val width = card.width
        if (width <= 0) {
            if (binder.pinSlot.visibility != GONE) binder.pinSlot.visibility = GONE
            if (binder.starSlot.visibility != GONE) binder.starSlot.visibility = GONE
            if (binder.originLabel.visibility != GONE) binder.originLabel.visibility = GONE
            return
        }
        val density = resources.displayMetrics.density
        val thumbTotalWidth = if (binder.thumb.visibility == VISIBLE) {
            thumbnailSizePx() + theme.spaceL
        } else {
            0
        }
        val plan = ClipboardCardWidthLogic.plan(
            cardWidthPx = width,
            paddingPx = card.paddingLeft + card.paddingRight,
            thumbTotalWidthPx = thumbTotalWidth,
            previewMinDesiredPx = (PREVIEW_MIN_WIDTH_DP * density).toInt(),
            actionDesiredPx = 0,
            badgeWidthPx = theme.clipboardBadgeSize.toInt(),
            pinMarginPx = theme.spaceS,
            starMarginPx = theme.spaceXs,
            originMinPx = (ORIGIN_MIN_WIDTH_DP * density).toInt(),
            originMaxDesiredPx = (ORIGIN_MAX_WIDTH_DP * density).toInt(),
            originPaddingPx = theme.spaceS,
            wantPin = binder.wantPin,
            wantStar = binder.wantStar,
        )
        val pinVisibility = if (plan.showPin) VISIBLE else GONE
        if (binder.pinSlot.visibility != pinVisibility) binder.pinSlot.visibility = pinVisibility
        val starVisibility = if (plan.showStar) VISIBLE else GONE
        if (binder.starSlot.visibility != starVisibility) binder.starSlot.visibility = starVisibility
        if (plan.originMaxWidthPx <= 0) {
            if (binder.originLabel.visibility != GONE) binder.originLabel.visibility = GONE
        } else {
            if (binder.originLabel.visibility != VISIBLE) binder.originLabel.visibility = VISIBLE
            if (binder.originLabel.maxWidth != plan.originMaxWidthPx) {
                binder.originLabel.maxWidth = plan.originMaxWidthPx
            }
        }
        if (binder.preview.minWidth != plan.previewMinWidthPx) {
            binder.preview.minWidth = plan.previewMinWidthPx
        }
        if (binder.thumb.visibility == VISIBLE) {
            val lp = binder.thumb.layoutParams
            val thumbWidth = (plan.thumbTotalWidthPx - theme.spaceL).coerceAtLeast(0)
            if (lp != null && lp.width != thumbWidth) {
                lp.width = thumbWidth
                binder.thumb.layoutParams = lp
            }
        }
    }

    /** 只在原 View 上改内容（增量路径也走这里） */
    private fun updateCard(binder: CardBinder, item: ClipboardSummary) {
        binder.item = item
        // 列表不再持有完整内容，只有摘要；完整内容点「全文」时按 id 取
        binder.preview.text = item.preview.orEmpty().replace(NEWLINES, " ")
        binder.card.contentDescription =
            item.preview.orEmpty() + "。左滑" + (if (item.isPinned) "取消固定" else "固定") + "，右滑删除"
        // 徽标显隐由 adaptCardWidth 按可用宽决定，这里只记意愿
        binder.wantPin = item.isPinned
        binder.wantStar = item.isFavorite
        // 来源小字：只读 origin（数据层逻辑不变），LOCAL→本地 / CLOUD→云端[ · 设备名]
        // 颜色：本机 = 现有次要灰；云端 = 现有蓝色强调色（不新增颜色、不加图标/背景/字号/间距）
        binder.originLabel.text = ClipboardOriginLabel.of(item.origin, item.originType)
        binder.originLabel.setTextColor(
            if (item.origin == ClipboardOrigin.REMOTE) theme.accent else theme.candidateMutedText,
        )
        // 图片条目：只在卡片右侧原有留白处放一张小缩略图；非图片条目完全不显示（不占空间）
        if (item.contentType == ClipboardContentType.IMAGE) {
            binder.thumb.visibility = VISIBLE
            if (binder.thumbHash != item.contentHash) {
                binder.thumbHash = item.contentHash
                binder.thumb.setImageDrawable(null)
                releaseThumbBitmap(binder)
                val token = item.contentHash
                val callback: (Bitmap?) -> Unit = callback@{ bitmap ->
                    // 回调回来时条目可能已被替换 / 移除：丢弃并回收，绝不挂到错误的卡片上
                    if (binder.thumbHash != token || binder.item?.contentHash != token) {
                        bitmap?.recycle()
                        return@callback
                    }
                    // 先换上新的，再回收旧的（避免“视图还挂着已回收的 Bitmap”）
                    val previous = binder.thumbBitmap
                    binder.thumbBitmap = bitmap
                    binder.thumb.setImageBitmap(bitmap)
                    if (previous != null && previous !== bitmap) previous.recycle()
                }
                onLoadThumbnail?.invoke(item, thumbnailSizePx(), callback)
            }
        } else if (binder.thumb.visibility != GONE) {
            binder.thumb.visibility = GONE
            binder.thumb.setImageDrawable(null)
            binder.thumbHash = null
            releaseThumbBitmap(binder)
        }

        binder.card.background = cardBackground(false)
        // 左滑标签随固定状态切换文案：已固定时左滑 = 取消固定
        binder.pinLabelText?.text = if (item.isPinned) "取消固定" else "固定"
        if (binder.card.translationX != 0f) {
            binder.card.translationX = 0f
            paintUnderlay(binder, 0f)
        }
        // 缩略图显隐已定稿后再按可用宽收缩标记（增量路径卡片已有宽度时生效；
        // 首次创建宽度为 0，由布局监听在拿到宽度后补跑）
        adaptCardWidth(binder)
    }

    // ---------------------------------------------------------------- 图片预览（Phase 1-F）

    /**
     * 图片放大预览。
     *
     * - **保留工具栏**：本面板本来就在工具栏**下方**，高度不变，不新增全屏 Activity；
     * - 预览区域 = 工具栏以下的剩余区域（`MATCH_PARENT`，被 ScrollView 视口约束，不会撑出去）；
     * - `FIT_CENTER` = contain：保持原比例、不裁切、不超出区域；
     * - 右下角一个**很小的**下载按钮 —— 只有用户主动点击才会写系统相册；
     * - **不新增标题 / 文字 / 面包屑 / 指示器**。
     */
    private fun renderPreview() {
        val item = selected ?: return
        // **预览脱离 ScrollView**：隐藏列表滚动容器，改用不滚动的 previewHost，
        // 这样 ImageView 拿到的是“工具栏以下”的**确定宽高**，长图也会被整体缩进区域内。
        scroll.visibility = GONE
        previewHost.visibility = VISIBLE
        previewHost.removeAllViews()
        emptyView.visibility = GONE
        sectionLabel.visibility = GONE

        val image = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        val container = FrameLayout(context).apply {
            addView(
                image,
                FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
            )
        }
        // 预览只留很小的安全边距：让图片尽可能占满可用区域，又不贴边
        val margin = (PREVIEW_MARGIN_DP * resources.displayMetrics.density).toInt()
        container.setPadding(margin, margin, margin, margin)

        // 下载：图标很小（17dp），点击区域稍大（32dp）；
        // 背景只做 70% 半透明 —— 不遮挡主体，也不会在浅色照片上“消失”，更不像一个大按钮。
        val hit = (DOWNLOAD_HIT_DP * resources.displayMetrics.density).toInt()
        val download = PanelIconSlot(context, PanelIcon.DOWNLOAD).apply {
            applyTheme(theme, theme.candidateText)
            setIconSize(DOWNLOAD_ICON_DP * resources.displayMetrics.density)
            background = GradientDrawable().apply {
                setColor((theme.panelSurface and 0x00FFFFFF) or (0xB0 shl 24))
                cornerRadius = theme.radiusMedium
            }
            contentDescription = "保存到相册"
            onSlotClick = { onSaveImage?.invoke(item) }
        }
        container.addView(
            download,
            FrameLayout.LayoutParams(hit, hit, Gravity.END or Gravity.BOTTOM),
        )
        previewHost.addView(
            container,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )

        // 按目标像素降采样解码（不加载原图全尺寸）；回调回来时若已退出预览则丢弃并回收
        val token = item.contentHash
        previewToken = token
        val callback: (Bitmap?) -> Unit = callback@{ bitmap ->
            if (previewToken != token) {
                bitmap?.recycle()
                return@callback
            }
            val previous = previewBitmap
            previewBitmap = bitmap
            image.setImageBitmap(bitmap)
            if (previous != null && previous !== bitmap) previous.recycle()
        }
        onLoadThumbnail?.invoke(item, previewMaxPx, callback)
    }

    // ---------------------------------------------------------------- 清空确认

    private fun renderClearConfirm() {
        scroll.visibility = VISIBLE
        emptyView.visibility = GONE
        sectionLabel.visibility = VISIBLE
        sectionLabel.text = "清空全部历史"

        val checkbox = CheckBox(context).apply {
            setTextColor(theme.candidateText)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, theme.clipboardTextSize)
            text = "同时删除固定和收藏（${counts.pinned + counts.favorite} 条）"
            buttonTintList = android.content.res.ColorStateList.valueOf(theme.accent)
            isChecked = clearIncludePinned
            setOnCheckedChangeListener { _, checked -> clearIncludePinned = checked }
        }

        grid.addView(
            LinearLayout(context).apply {
                orientation = VERTICAL
                background = cardBackground(false)
                setPadding(
                    theme.clipboardPadding,
                    theme.clipboardPadding,
                    theme.clipboardPadding,
                    theme.clipboardPadding,
                )
                addView(
                    TextView(context).apply {
                        text = "清空全部历史？"
                        setTextSize(TypedValue.COMPLEX_UNIT_PX, theme.clipboardTextSize * 1.15f)
                        setTextColor(theme.candidateText)
                    },
                )
                addView(
                    TextView(context).apply {
                        text = "固定和收藏默认保留，只会删除 ${counts.plain} 条普通记录。此操作不可撤销。"
                        setTextSize(TypedValue.COMPLEX_UNIT_PX, theme.clipboardTextSize)
                        setTextColor(theme.candidateMutedText)
                        setPadding(0, theme.spaceS, 0, 0)
                    },
                )
                addView(checkbox)
            },
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
        )

        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, theme.clipboardPadding / 2, 0, 0)
        }
        row.addView(actionButton("取消") { mode = Mode.LIST; renderedKey = null; render() })
        row.addView(
            actionButton("清空") {
                onClearHistory?.invoke(checkbox.isChecked)
                mode = Mode.LIST
                renderedKey = null
                render()
            },
        )
        footer.addView(
            HorizontalScrollView(context).apply {
                isHorizontalScrollBarEnabled = false
                overScrollMode = OVER_SCROLL_NEVER
                addView(row, FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
            },
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
        )
        footer.visibility = VISIBLE
    }

    // ---------------------------------------------------------------- 小工具

    private fun insert(item: ClipboardSummary) {
        // 连点防重：双击不把同一条插两遍
        val now = android.os.SystemClock.uptimeMillis()
        if (lastInsertId == item.id && now - lastInsertAtMs < 300L) return
        lastInsertId = item.id
        lastInsertAtMs = now
        onInsert?.invoke(item)
    }

    private fun buildClearEntry(): View = TextView(context).apply {
        text = "清空全部历史"
        gravity = Gravity.CENTER
        setTextSize(TypedValue.COMPLEX_UNIT_PX, theme.clipboardActionTextSize)
        setTextColor(theme.candidateMutedText)
        background = cardBackground(false)
        isClickable = true
        setPadding(0, theme.clipboardPadding, 0, theme.clipboardPadding)
        setOnClickListener {
            clearIncludePinned = false
            mode = Mode.CLEAR
            renderedKey = null
            render()
        }
    }

    private fun actionButton(label: String, action: () -> Unit): TextView = TextView(context).apply {
        text = label
        gravity = Gravity.CENTER
        setTextSize(TypedValue.COMPLEX_UNIT_PX, theme.clipboardActionTextSize)
        setTextColor(theme.candidateText)
        background = cardBackground(false)
        isClickable = true
        minimumHeight = theme.clipboardActionHeight
        setPadding(
            theme.clipboardPadding,
            theme.clipboardPadding / 2,
            theme.clipboardPadding,
            theme.clipboardPadding / 2,
        )
        layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            marginEnd = theme.clipboardGridGap
        }
        setOnClickListener {
            val before = mode
            action()
            // 动作条/详情/确认关闭回列表：300ms 触摸锁定，连点不穿透上屏
            if (before != Mode.LIST && mode == Mode.LIST) lockTouchBriefly()
        }
    }

    private fun cardBackground(highlight: Boolean): StateListDrawable {
        fun shape(color: Int) = GradientDrawable().apply {
            setColor(color)
            cornerRadius = theme.clipboardCardRadius
            if (highlight) setStroke(theme.dividerHeight * 2, theme.accent)
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), shape(theme.panelSurfacePressed))
            addState(intArrayOf(), shape(if (highlight) theme.candidateSelectedBackground else theme.panelSurface))
        }
    }

    private companion object {

        val NEWLINES = Regex("[\\r\\n]+")

        /** 来源标记最大宽（dp）：超长设备名省略 */
        const val ORIGIN_MAX_WIDTH_DP = 96f

        /** 来源小字最小可读宽（dp）；可用宽不足时整行隐藏保正文与 ⋮ */
        const val ORIGIN_MIN_WIDTH_DP = 28f

        /** 正文保底宽（dp） */
        const val PREVIEW_MIN_WIDTH_DP = 64f

        /** 缩略图边长上限（dp）；实际还会被「卡片最小内容高度」再压一次 */
        const val THUMBNAIL_MAX_DP = 40f

        /** 预览图片四周的安全边距（dp）：很小，既不贴边也不浪费空间 */
        const val PREVIEW_MARGIN_DP = 10f

        /** 预览右下角下载图标的**视觉**尺寸（dp）——很小，只提示“可保存” */
        const val DOWNLOAD_ICON_DP = 17f

        /** 下载图标的**点击**区域（dp）：略大于图标，但不是一个明显的大按钮 */
        const val DOWNLOAD_HIT_DP = 32f

        /** 底部瞬时提示的显示时长（毫秒）：约 1.7s，自动消失 */
        const val TRANSIENT_MESSAGE_MS = 1700L
        const val ACTION_TOUCH_LOCK_MS = 300L
        /** 横滑触发阈值（dp）：位移达到即执行（极窄宽时按卡宽比例再压） */
        const val SWEEP_THRESHOLD_DP = 64f

        /** 快速横滑 fling 速度阈值（dp/s）：位移未达阈值但甩得快也执行 */
        const val SWEEP_FLING_DP_PER_SEC = 750f

        /** 右滑删除底层红 */
        const val DELETE_RED = 0xFFE5484D.toInt()
    }
}

/** 剪贴板卡片极窄宽分配的纯逻辑（JVM 单测覆盖） */
internal object ClipboardCardWidthLogic {

    data class Plan(
        val showPin: Boolean,
        val showStar: Boolean,
        /** 来源小字限宽；0 = 隐藏 */
        val originMaxWidthPx: Int,
        val previewMinWidthPx: Int,
        val actionWidthPx: Int,
        val thumbTotalWidthPx: Int,
    )

    /**
     * 分配顺序：内边距 → ⋮/×（极端窄时收缩）→ 缩略图（收缩）→ 正文保底宽
     * （极端窄时收缩）→ 固定徽标 → 收藏徽标 → 来源小字（限宽/隐藏）。
     * 任何宽度下固定件总宽不超卡片宽，首帧不溢出。
     */
    fun plan(
        cardWidthPx: Int,
        paddingPx: Int,
        thumbTotalWidthPx: Int,
        previewMinDesiredPx: Int,
        actionDesiredPx: Int,
        badgeWidthPx: Int,
        pinMarginPx: Int,
        starMarginPx: Int,
        originMinPx: Int,
        originMaxDesiredPx: Int,
        originPaddingPx: Int,
        wantPin: Boolean,
        wantStar: Boolean,
    ): Plan {
        val inner = (cardWidthPx - paddingPx).coerceAtLeast(0)
        val actionWidth = minOf(actionDesiredPx, inner).coerceAtLeast(0)
        val thumbTotal = minOf(thumbTotalWidthPx, (inner - actionWidth).coerceAtLeast(0))
            .coerceAtLeast(0)
        val forPreviewAndOptional = (inner - actionWidth - thumbTotal).coerceAtLeast(0)
        val previewMin = minOf(previewMinDesiredPx, forPreviewAndOptional).coerceAtLeast(0)
        var avail = forPreviewAndOptional - previewMin
        // 正文保底宽被压缩时可选件全隐藏，先保正文与 ⋮
        val squeezed = previewMin < previewMinDesiredPx
        val showPin = !squeezed && wantPin && avail >= badgeWidthPx + pinMarginPx
        if (showPin) avail -= badgeWidthPx + pinMarginPx
        val showStar = !squeezed && wantStar && avail >= badgeWidthPx + starMarginPx
        if (showStar) avail -= badgeWidthPx + starMarginPx
        val originAvail = avail - originPaddingPx
        val originMax = if (!squeezed && originAvail >= originMinPx) {
            minOf(originMaxDesiredPx, originAvail)
        } else {
            0
        }
        return Plan(
            showPin = showPin,
            showStar = showStar,
            originMaxWidthPx = originMax,
            previewMinWidthPx = previewMin,
            actionWidthPx = actionWidth,
            thumbTotalWidthPx = thumbTotal,
        )
    }
}

/**
 * 横向感知 ScrollView：明确横向拖动时绝不拦截（交给条目横滑跟手），
 * 纵向拖动照常滚动。没有它，斜向滑动会被滚动抢走、横滑断续。
 */
private class HorizontalAwareScrollView(context: Context) : ScrollView(context) {
    private var downX = 0f
    private var downY = 0f
    private var horizontal = false

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                horizontal = false
            }
            MotionEvent.ACTION_MOVE -> {
                if (horizontal) return false
                val dx = abs(ev.x - downX)
                val dy = abs(ev.y - downY)
                val slop = ViewConfiguration.get(context).scaledTouchSlop
                if (dx > slop && dx > dy * 1.15f) {
                    horizontal = true
                    return false
                }
            }
        }
        return super.onInterceptTouchEvent(ev)
    }
}

/** 剪贴板横滑判定纯逻辑（JVM 单测覆盖）：左滑固定、右滑删除 */
internal object ClipboardSwipeLogic {

    enum class Action { NONE, PIN, DELETE }

    /**
     * 松手判定：位移过阈值执行；或位移已过最小距离且同向 fling 速度够快也执行
     * （快速甩滑不必拖满阈值）；反向 fling（拖过去又甩回来）不执行、回弹。
     */
    fun decide(
        dxPx: Float,
        velocityXPxPerSec: Float,
        thresholdPx: Float,
        flingVelocityPxPerSec: Float,
        minFlingDxPx: Float,
    ): Action {
        if (dxPx <= -thresholdPx) return Action.PIN
        if (dxPx >= thresholdPx) return Action.DELETE
        if (dxPx <= -minFlingDxPx && velocityXPxPerSec <= -flingVelocityPxPerSec) {
            return Action.PIN
        }
        if (dxPx >= minFlingDxPx && velocityXPxPerSec >= flingVelocityPxPerSec) {
            return Action.DELETE
        }
        return Action.NONE
    }

    /**
     * 跟手位移：阈值内 1:1 跟随手指；超过阈值橡皮筋阻尼（越拖越沉），
     * 上限 [maxPx]，既跟手又有「已触发」的触感分界。
     */
    fun resisted(dxPx: Float, thresholdPx: Float, maxPx: Float): Float {
        val sign = if (dxPx < 0f) -1f else 1f
        val magnitude = abs(dxPx)
        val value = if (magnitude <= thresholdPx) {
            magnitude
        } else {
            thresholdPx + (magnitude - thresholdPx) * 0.45f
        }
        return sign * minOf(value, maxPx)
    }
}
