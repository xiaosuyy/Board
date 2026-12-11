package com.board.ime.ui.panel

import com.board.ime.voice.VoiceState

import android.animation.ValueAnimator
import android.view.View
import android.view.animation.DecelerateInterpolator
import com.board.ime.clipboard.ClipboardCounts
import com.board.ime.clipboard.ClipboardSummary
import com.board.ime.engine.Candidate
import com.board.ime.engine.InputMode
import com.board.ime.keyboard.KeySpec
import com.board.ime.keyboard.KeyType
import com.board.ime.ui.KeyboardTheme

/**
 * 顶部面板控制器。
 *
 * 只做两件事：
 * 1. 决定 TopPanel 当前显示哪一种状态（四种互斥，**高度始终相同**）
 * 2. 把面板里的交互事件分发给宿主
 *
 * ```
 * 没有 composing  -> TOOLBAR
 * 有 composing    -> CANDIDATES
 * 点了工具栏入口  -> MORE（直到收起；显式打开的面板不被 updateInput 踢回候选栏）
 * 点了剪贴板      -> CLIPBOARD（退出后按前两条回退）
 * 剪贴板里点 🔍   -> CLIPBOARD + 搜索（TopPanel 高度不变，结果区有高度上限）
 * 剪贴板里点 ☁    -> CLIPBOARD + 只看云端（同一块区域，不改变高度）
 * ```
 *
 * 性能：
 * - `applyState()` 只在「状态 / 布局模式真的变了」时才动 View（避免每次按键都走一遍
 *   setVisibility + 布局分发）
 * - 状态切换只给 TopPanel 里那块内容做一次很克制的 alpha + 4dp 位移渐变，
 *   **键盘主体完全不参与动画**，所以不会上下跳动
 * - 系统开启「移除动画」（animator duration scale = 0）时直接跳过动画
 */
class TopPanelController(
    private val toolbar: ToolbarView,
    private val candidateBar: CandidateBar,
    private val morePanel: MorePanel,
    private val toolboxView: ToolboxView,
    private val clipboardHeader: ClipboardHeader,
    private val clipboardPanel: ClipboardPanel,
    private val voiceHeader: VoiceHeader,
    private val translationHeader: TranslationHeader,
    private val translationPanel: TranslationPanel,
    private val phrasesHeader: PhrasesHeader,
    private val phrasesPanel: PhrasesPanel,
    private val emojiHeader: EmojiHeader,
    private val emojiPanel: EmojiPanel,
    private val candidateGridPanel: CandidateGridPanel,
) {

    var onMoreAction: ((MorePanel.Action) -> Unit)? = null
    var onCandidateSelected: ((Int) -> Unit)? = null

    /** 点音节段：进入拆解选词 / 切换焦点段 */
    var onSegmentTap: ((index: Int) -> Unit)? = null

    /** 长按音节段：合并 / 拆分切分 */
    var onSegmentMergeToggle: ((index: Int) -> Unit)? = null

    /** 展开面板退格：删最后一个拼音字母 */
    var onExpandedBackspace: (() -> Unit)? = null

    /** 展开面板退格长按：清空整串组词 */
    var onClearComposition: (() -> Unit)? = null
    var onComposingClicked: (() -> Unit)? = null

    /** 点剪贴板条目：直接插进输入框 */
    var onClipboardInsert: ((ClipboardSummary) -> Unit)? = null
    /** 「全文」按 id 取内容（IO 线程读，回主线程回调） */
    var onClipboardLoadContent: ((Long, (String?) -> Unit) -> Unit)? = null
    /** 图片条目的**低分辨率缩略图**（按目标像素降采样解码；不落盘、不缓存） */
    var onClipboardLoadThumbnail: ((ClipboardSummary, Int, (android.graphics.Bitmap?) -> Unit) -> Unit)? = null
    /** 用户查看了某条（点按 / 长按 / 预览）→ 取消未读保护（Phase 1-F） */
    var onClipboardItemSeen: ((Long) -> Unit)? = null
    /** 预览里点「下载」→ 保存到系统相册（Phase 1-F，**仅用户主动点击时**） */
    var onClipboardSaveImage: ((ClipboardSummary) -> Unit)? = null
    var onClipboardTogglePin: ((ClipboardSummary) -> Unit)? = null
    var onClipboardToggleFavorite: ((ClipboardSummary) -> Unit)? = null
    var onClipboardDelete: ((ClipboardSummary) -> Unit)? = null

    /** 清空全部历史；参数为 true 表示连固定 / 收藏一起删 */
    var onClipboardClearHistory: ((Boolean) -> Unit)? = null

    /** 面板下面那块区域怎么摆（键盘 / 内容区 / 两者） */
    var onPanelLayoutChanged: ((PanelLayoutMode) -> Unit)? = null

    /** 刚进入剪贴板：宿主可以趁机同步一次系统剪贴板 */
    var onClipboardOpened: (() -> Unit)? = null

    /** 搜索关键字变化：宿主据此重新过滤 Room 里的历史 */
    var onSearchQueryChanged: ((String) -> Unit)? = null

    /** 剪贴板筛选变化（只看云端 / 看全部） */
    var onClipboardFilterChanged: ((Boolean) -> Unit)? = null

    /** 「收起键盘」：宿主调用 InputMethodService 的隐藏能力 */
    var onCollapseKeyboard: (() -> Unit)? = null

    /** 「切换键盘」：宿主切换 全键盘 / 九键 / 日语 并持久化 */
    var onSwitchKeyboard: (() -> Unit)? = null

    /** 简洁模式：待机只显示收起键；输入不显示拼音、候选无选中色与分割线 */
    var minimalMode: Boolean = false

    /** 开关型工具的开启态（简繁 / 简洁）：工具栏与「更多」同步高亮 */
    var toolActiveStates: Map<ToolId, Boolean> = emptyMap()
        set(value) {
            field = value
            val active = value.filterValues { it }.keys
            toolbar.setActiveTools(active)
            morePanel.setActiveTools(active)
            toolboxView.setActiveTools(active)
        }

    // ---------------------------------------------------------------- 语音

    /** 语音面板里的「←」：取消当前识别 */
    var onVoiceCancel: (() -> Unit)? = null

    /** 语音面板里的「✓」：结束收音（已返回的结果照常上屏） */
    var onVoiceStop: (() -> Unit)? = null

    /** 打开语音面板（与其它状态共用同一个固定高度） */
    fun showVoice() {
        state = TopPanelState.VOICE
        applyState()
    }

    /**
     * 语音面板处于「异常提示」时为 true。
     *
     * 这类提示（没有识别服务 / 没有麦克风权限 / 服务暂不可用）由**用户明确退出**才消失：
     * 输入视图刷新、onStartInputView、layout 变化都不得把它冲掉，否则用户什么也看不到
     * （真机上 Toast 还会被系统抑制，等于完全静默失败）。
     */
    private var voiceSticky = false

    /** 刷新语音面板（partial 预览 / 状态文字） */
    fun updateVoice(state: VoiceState, text: String) {
        voiceSticky = state == VoiceState.ERROR
        voiceHeader.render(state, text)
    }

    /** 实时音量（0..1）。声波已移至空格键绘制，顶部面板不再显示，此处保留空实现供宿主统一调用。 */
    fun updateVoiceVolume(volume: Float) {
        // 顶部面板不再显示声波；音量由宿主直接驱动空格键声波（KeyboardView.voiceVolume）。
    }

    /** 关闭语音面板（用户返回 / 识别成功 / 切换其它工具） */
    fun closeVoice() {
        voiceSticky = false
        if (this.state != TopPanelState.VOICE) return
        voiceHeader.render(VoiceState.IDLE, "")
        this.state = derivedState()
        applyState()
    }

    // ---------------------------------------------------------------- 常用语

    var onPhrasesClose: (() -> Unit)? = null
    var onPhrasesAdd: (() -> Unit)? = null
    var onPhrasesUse: ((com.board.ime.database.entity.PhraseEntry) -> Unit)? = null
    var onPhrasesEdit: ((com.board.ime.database.entity.PhraseEntry) -> Unit)? = null
    var onPhrasesDelete: ((com.board.ime.database.entity.PhraseEntry) -> Unit)? = null
    var onPhrasesReorder: ((List<String>) -> Unit)? = null

    /** 打开常用语面板（固定高度不变，内容区占键盘位置） */
    fun showPhrases() {
        state = TopPanelState.PHRASES
        applyState()
    }

    fun closePhrases() {
        if (this.state != TopPanelState.PHRASES) return
        this.state = derivedState()
        applyState()
    }

    /** 列表数据变化（由宿主持有 Flow 后推过来；不在按键时调用） */
    fun updatePhrases(items: List<com.board.ime.database.entity.PhraseEntry>) {
        phrasesPanel.render(items)
    }

    // ---------------------------------------------------------------- 表情

    /** 点选一个 emoji / 符号（宿主负责上屏并记住最近使用） */
    var onEmojiInsert: ((String) -> Unit)? = null

    /** 按关键字搜表情（拼音 / 首字母 / 英文 / 中文 / 符号名） */
    var onEmojiSearch: ((String) -> List<String>)? = null

    /** 全部 emoji（按 Unicode 顺序） */
    var onEmojiAll: (() -> List<String>)? = null

    /** 最近使用过的 emoji */
    var onEmojiRecent: (() -> List<String>)? = null

    private var emojiSearching = false
    private var emojiQuery = ""
    private var emojiResults: List<String> = emptyList()

    val isEmojiSearching: Boolean
        get() = state == TopPanelState.EMOJI && emojiSearching

    // ---------------------------------------------------------------- v + 空格 快捷面板

    /** 快捷面板里的「符号」：宿主切换键盘到符号层 */
    var onToolboxSymbols: (() -> Unit)? = null

    /** 打开快捷面板（剪贴板 / 常用语 / 符号 / 表情），键盘仍留在下方可继续输入 */
    fun showToolbox() {
        setClipboardEditing(false)
        stopSearch(notify = false)
        state = TopPanelState.TOOLBOX
        applyState()
    }

    fun closeToolbox() {
        if (state != TopPanelState.TOOLBOX) return
        state = derivedState()
        applyState()
    }

    /** 打开表情面板（固定高度不变；先显示最近 + 全部） */
    fun showEmoji() {
        emojiSearching = false
        emojiQuery = ""
        emojiHeader.setSearching(false)
        emojiHeader.setQuery("")
        renderEmoji()
        state = TopPanelState.EMOJI
        applyState()
    }

    fun closeEmoji() {
        if (state != TopPanelState.EMOJI) return
        resetEmojiState()
        state = derivedState()
        applyState()
    }

    /** 表情面板里的返回：搜索中先退出搜索，再关闭面板 */
    fun handleEmojiBack() {
        if (state != TopPanelState.EMOJI) return
        if (emojiSearching) {
            stopEmojiSearch()
        } else {
            closeEmoji()
        }
    }

    private fun toggleEmojiSearch() {
        if (emojiSearching) stopEmojiSearch() else startEmojiSearch()
    }

    private fun startEmojiSearch() {
        emojiSearching = true
        emojiQuery = ""
        emojiHeader.setSearching(true)
        emojiHeader.setQuery("")
        renderEmoji()
        applyState()
    }

    private fun stopEmojiSearch() {
        if (!emojiSearching) return
        emojiSearching = false
        emojiQuery = ""
        emojiHeader.setSearching(false)
        emojiHeader.setQuery("")
        renderEmoji()
        applyState()
    }

    private fun resetEmojiState() {
        emojiSearching = false
        emojiQuery = ""
        emojiResults = emptyList()
        emojiHeader.setSearching(false)
        emojiHeader.setQuery("")
    }

    private fun renderEmoji() {
        val items = if (emojiQuery.isEmpty()) {
            val recent = onEmojiRecent?.invoke().orEmpty()
            val all = onEmojiAll?.invoke().orEmpty()
            (recent + all).distinct()
        } else {
            onEmojiSearch?.invoke(emojiQuery).orEmpty()
        }
        emojiResults = items
        emojiPanel.render(
            items,
            emptyText = if (emojiQuery.isEmpty()) "暂无表情" else "没有找到相关表情",
        )
    }

    private fun handleEmojiSearchKey(key: KeySpec): Boolean {
        if (state != TopPanelState.EMOJI || !emojiSearching) return false
        return when (key.type) {
            KeyType.CHARACTER, KeyType.SYMBOL -> {
                appendEmojiQuery(key.text ?: key.displayText)
                true
            }

            KeyType.SPACE -> {
                appendEmojiQuery(" ")
                true
            }

            // 逗号 / 句号对搜索没有意义，但也不能漏给编辑器（会往输入框里打字）
            KeyType.COMMA, KeyType.PERIOD -> true

            KeyType.BACKSPACE -> {
                if (emojiQuery.isEmpty()) {
                    stopEmojiSearch()
                } else {
                    emojiQuery = emojiQuery.dropLast(1)
                    emojiHeader.setQuery(emojiQuery)
                    renderEmoji()
                }
                true
            }

            KeyType.ENTER -> {
                emojiResults.firstOrNull()?.let { onEmojiInsert?.invoke(it) }
                true
            }

            else -> false
        }
    }

    private fun appendEmojiQuery(text: String) {
        if (text.isEmpty() || emojiQuery.length >= MAX_EMOJI_QUERY_LENGTH) return
        emojiQuery += text
        emojiHeader.setQuery(emojiQuery)
        renderEmoji()
    }

    // ---------------------------------------------------------------- 翻译

    var onTranslationClose: (() -> Unit)? = null
    var onTranslationRun: (() -> Unit)? = null
    var onTranslationCopy: (() -> Unit)? = null
    var onTranslationReplace: (() -> Unit)? = null
    var onTranslationCycleSource: (() -> Unit)? = null
    var onTranslationCycleTarget: (() -> Unit)? = null
    var onTranslationOpenSettings: (() -> Unit)? = null
    var onTranslationInfo: (() -> Unit)? = null

    /** 打开翻译面板（固定高度不变，内容区占键盘位置） */
    fun showTranslation() {
        state = TopPanelState.TRANSLATION
        applyState()
    }

    /** 退出翻译面板：回到常规状态（**翻译数据由调用方负责清空**） */
    fun closeTranslation() {
        if (this.state != TopPanelState.TRANSLATION) return
        this.state = derivedState()
        applyState()
    }

    fun updateTranslation(
        state: com.board.ime.translation.TranslationUiState,
        sourceText: String,
        resultText: String,
        source: com.board.ime.translation.TranslationLanguage,
        target: com.board.ime.translation.TranslationLanguage,
        message: String,
    ) {
        translationPanel.render(state, sourceText, resultText, source, target, message)
    }

    /** 服务商透明：例如「百度翻译」 */
    fun setTranslationServiceName(name: String) {
        translationHeader.setServiceName(name)
    }

    /** 布局变化（宿主负责持久化） */
    var onToolLayoutChanged: ((ToolLayout) -> Unit)? = null

    /** 工具栏已满（最多 6 个），无法再加入 */
    var onToolbarFull: (() -> Unit)? = null

    /** 当前工具栏 / 「更多」布局；赋值即驱动两个面板重排 */
    var toolLayout: ToolLayout = ToolLayout.DEFAULT
        set(value) {
            field = value
            toolbar.setTools(value.toolbar)
            // 「更多」只放工具栏外面的工具，不与外面重复；
            // v+空格工具箱才是全部工具（ToolboxView 固定全集）
            morePanel.setTools(value.more)
            // 工具集重建后重新下发开关态，避免高亮丢失
            toolActiveStates = toolActiveStates
        }

    private fun publishToolLayout(layout: ToolLayout) {
        if (layout == toolLayout) return
        toolLayout = layout
        onToolLayoutChanged?.invoke(layout)
    }

    /** 工具栏里的工具点击：剪贴板就地打开，切换键盘就地切换，其余与「更多」走同一条路 */
    private fun dispatchToolAction(action: MorePanel.Action) {
        when (action) {
            MorePanel.Action.CLIPBOARD -> showClipboard()
            MorePanel.Action.SWITCH_KEYBOARD -> onSwitchKeyboard?.invoke()
            else -> onMoreAction?.invoke(action)
        }
    }

    private var state: TopPanelState = TopPanelState.TOOLBAR
    private var composing: CharSequence = ""

    /** 最近一次 updateInput 是否带候选（无 composing 但有候选时关面板也要回候选栏） */
    private var searching = false
    private var query = ""
    private var remoteOnly = false

    /** 上一次真正应用到 View 上的状态，用来跳过无意义的 setVisibility */
    private var appliedState: TopPanelState? = null
    private var appliedLayout: PanelLayoutMode? = null

    /** 状态切换动画的位移（取 token 里的最小间距，约 4dp） */
    private var enterOffsetPx: Float = 8f

    val currentState: TopPanelState
        get() = state

    val isSearching: Boolean
        get() = searching

    val searchQuery: String
        get() = query

    /** 是否只看云端（REMOTE 来源）剪贴板 */
    val isRemoteOnly: Boolean
        get() = remoteOnly

    init {
        toolbar.onAction = { action ->
            when (action) {
                ToolbarView.Action.OPEN_MORE -> showMore()
                ToolbarView.Action.COLLAPSE_KEYBOARD -> onCollapseKeyboard?.invoke()
            }
        }
        toolbar.onToolClick = { tool -> dispatchToolAction(tool.action) }
        toolbar.onReorder = { from, to -> publishToolLayout(toolLayout.reorderToolbar(from, to)) }
        toolbar.onMoveToMore = { tool -> publishToolLayout(toolLayout.moveToMore(tool)) }
        morePanel.onReorder = { from, to -> publishToolLayout(toolLayout.reorderMore(from, to)) }
        morePanel.onMoveToToolbar = { tool ->
            val next = toolLayout.moveToToolbar(tool)
            if (next == null) {
                onToolbarFull?.invoke()
            } else {
                publishToolLayout(next)
            }
        }
        morePanel.onAction = { action ->
            when (action) {
                MorePanel.Action.CLOSE -> closeMore()
                MorePanel.Action.CLIPBOARD -> showClipboard()
                MorePanel.Action.SWITCH_KEYBOARD -> {
                    onSwitchKeyboard?.invoke()
                    closeMore()
                }
                else -> onMoreAction?.invoke(action)
            }
        }
        toolboxView.onAction = { action ->
            when (action) {
                ToolboxView.Action.CLOSE -> closeToolbox()
                ToolboxView.Action.CLIPBOARD -> showClipboard()
                ToolboxView.Action.PHRASES -> onMoreAction?.invoke(MorePanel.Action.PHRASES)
                ToolboxView.Action.EMOJI -> onMoreAction?.invoke(MorePanel.Action.EMOJI)
                ToolboxView.Action.SETTINGS -> {
                    closeToolbox()
                    onMoreAction?.invoke(MorePanel.Action.SETTINGS)
                }
                ToolboxView.Action.SYMBOLS -> {
                    closeToolbox()
                    onToolboxSymbols?.invoke()
                }
                ToolboxView.Action.SWITCH_KEYBOARD -> {
                    closeToolbox()
                    onSwitchKeyboard?.invoke()
                }
                ToolboxView.Action.SCRIPT ->
                    onMoreAction?.invoke(MorePanel.Action.TOGGLE_SCRIPT)
                ToolboxView.Action.MINIMAL ->
                    onMoreAction?.invoke(MorePanel.Action.TOGGLE_MINIMAL)
                ToolboxView.Action.THEME -> onMoreAction?.invoke(MorePanel.Action.THEME)
                ToolboxView.Action.TRANSLATE ->
                    onMoreAction?.invoke(MorePanel.Action.TRANSLATE)
                ToolboxView.Action.VOICE -> onMoreAction?.invoke(MorePanel.Action.VOICE)
            }
        }
        candidateBar.onCandidateSelected = { index -> onCandidateSelected?.invoke(index) }
        candidateBar.onComposingClicked = { onComposingClicked?.invoke() }
        candidateBar.onExpandToggled = { toggleCandidatesExpanded() }
        candidateGridPanel.onCandidateSelected = { index -> onCandidateSelected?.invoke(index) }
        candidateGridPanel.onSegmentTap = { onSegmentTap?.invoke(it) }
        candidateGridPanel.onSegmentMergeToggle = { onSegmentMergeToggle?.invoke(it) }
        candidateGridPanel.onExpandedBackspace = { onExpandedBackspace?.invoke() }
        candidateGridPanel.onClearComposition = { onClearComposition?.invoke() }

        clipboardHeader.onBack = { handleClipboardBack() }
        clipboardPanel.onEditModeChanged = { editing -> clipboardHeader.setEditing(editing) }
        voiceHeader.onBack = { onVoiceCancel?.invoke() }
        voiceHeader.onPrimary = { onVoiceStop?.invoke() }

        translationHeader.onBack = { onTranslationClose?.invoke() }
        translationHeader.onInfo = { onTranslationInfo?.invoke() }
        translationPanel.onTranslate = { onTranslationRun?.invoke() }
        translationPanel.onCopy = { onTranslationCopy?.invoke() }
        translationPanel.onReplace = { onTranslationReplace?.invoke() }
        translationPanel.onCycleSource = { onTranslationCycleSource?.invoke() }
        translationPanel.onCycleTarget = { onTranslationCycleTarget?.invoke() }
        translationPanel.onOpenSettings = { onTranslationOpenSettings?.invoke() }

        phrasesHeader.onBack = { onPhrasesClose?.invoke() }
        phrasesHeader.onAdd = { onPhrasesAdd?.invoke() }
        phrasesPanel.onUse = { entry -> onPhrasesUse?.invoke(entry) }
        phrasesPanel.onEdit = { entry -> onPhrasesEdit?.invoke(entry) }
        phrasesPanel.onDelete = { entry -> onPhrasesDelete?.invoke(entry) }
        phrasesPanel.onReorder = { order -> onPhrasesReorder?.invoke(order) }

        emojiHeader.onBack = { handleEmojiBack() }
        emojiHeader.onToggleSearch = { toggleEmojiSearch() }
        emojiPanel.onPick = { emoji -> onEmojiInsert?.invoke(emoji) }
        clipboardHeader.onToggleEdit = { toggleClipboardEdit() }
        clipboardHeader.onToggleSearch = { toggleSearch() }
        clipboardHeader.onClearSearch = { stopSearch() }
        // 云朵图标：直接进入「云端资料库」（不再作为剪贴板 remote-only 过滤开关）
        clipboardHeader.onToggleRemoteFilter = { onOpenLibrary?.invoke() }

        clipboardPanel.onInsert = { item -> onClipboardInsert?.invoke(item) }
        clipboardPanel.onTogglePin = { item -> onClipboardTogglePin?.invoke(item) }
        clipboardPanel.onToggleFavorite = { item -> onClipboardToggleFavorite?.invoke(item) }
        clipboardPanel.onDelete = { item -> onClipboardDelete?.invoke(item) }
        clipboardPanel.onLoadContent = { id, onLoaded -> onClipboardLoadContent?.invoke(id, onLoaded) }
        clipboardPanel.onLoadThumbnail = { item, maxPx, onLoaded ->
            onClipboardLoadThumbnail?.invoke(item, maxPx, onLoaded)
        }
        clipboardPanel.onItemSeen = { id -> onClipboardItemSeen?.invoke(id) }
        clipboardPanel.onSaveImage = { item -> onClipboardSaveImage?.invoke(item) }
        clipboardPanel.onClearHistory = { includeProtected ->
            onClipboardClearHistory?.invoke(includeProtected)
        }
        applyState()
    }

    fun updateInput(
        candidates: List<Candidate>,
        mode: InputMode,
        composing: CharSequence,
        statusText: String?,
        segmentChips: List<Triple<String, Boolean, Boolean>> = emptyList(),
    ) {
        this.composing = composing
        candidateBar.render(candidates, mode, composing, statusText)
        candidateGridPanel.render(candidates, composing, segmentChips)

        when {
            state == TopPanelState.CLIPBOARD || state == TopPanelState.VOICE ||
                state == TopPanelState.EMOJI -> Unit
            // 展开态：还有拼音就继续留在展开态（选完「许」后接着选「鹏 / 程」）
            state == TopPanelState.CANDIDATES_EXPANDED &&
                (composing.isNotEmpty() || candidates.isNotEmpty()) -> Unit
            // 一开始输入就切到候选栏；没有拼音但有候选（译模式整行译文）也要显示
            composing.isNotEmpty() || candidates.isNotEmpty() -> state = TopPanelState.CANDIDATES
            // 输入结束（composing 清空）后从候选栏 / 展开态退回工具栏
            state == TopPanelState.CANDIDATES ||
                state == TopPanelState.CANDIDATES_EXPANDED -> state = TopPanelState.TOOLBAR
            else -> Unit
        }
        applyState()
    }

    /** 候选栏右侧 `∨ / ∧`：在「候选栏」与「全部展开」之间切换 */
    private fun toggleCandidatesExpanded() {
        state = if (state == TopPanelState.CANDIDATES_EXPANDED) {
            derivedState()
        } else {
            TopPanelState.CANDIDATES_EXPANDED
        }
        applyState()
    }

    /** 外部（返回键 / 输入结束）收起展开态 */
    fun collapseCandidates() {
        if (state != TopPanelState.CANDIDATES_EXPANDED) return
        state = derivedState()
        applyState()
    }

    fun showMore() {
        if (state == TopPanelState.MORE) return
        state = TopPanelState.MORE
        applyState()
    }

    fun closeMore() {
        if (state != TopPanelState.MORE) return
        state = derivedState()
        applyState()
    }

    fun showClipboard() {
        if (state == TopPanelState.CLIPBOARD) return
        setClipboardEditing(false)
        stopSearch(notify = false)
        // 每次打开都回列表，不停留在上次的详情 / 动作条 / 预览页
        remoteOnly = false
        clipboardHeader.setRemoteFilter(false)
        state = TopPanelState.CLIPBOARD
        applyState()
        onClipboardOpened?.invoke()
        onClipboardFilterChanged?.invoke(false)
    }

    /**
     * 剪贴板面板**底部**的瞬时提示（下载成功 / 失败）。
     * 浮层实现：不改变面板高度、不影响工具栏与左右分类手势。
     */
    fun showClipboardMessage(text: String) {
        clipboardPanel.showTransientMessage(text)
    }

    fun closeClipboard() {
        if (state != TopPanelState.CLIPBOARD) return
        setClipboardEditing(false)
        stopSearch(notify = false)
        remoteOnly = false
        clipboardHeader.setRemoteFilter(false)
        state = derivedState()
        applyState()
        onClipboardFilterChanged?.invoke(false)
    }

    /**
     * 剪贴板里的返回：先退临时视图（动作条 / 全文 / 清空确认），
     * 再退搜索 / 云端筛选，最后才关闭剪贴板本身。
     */
    fun handleClipboardBack() {
        if (state != TopPanelState.CLIPBOARD) return
        if (clipboardPanel.handleBack()) return
        if (searching) {
            stopSearch()
            return
        }
        if (remoteOnly) {
            setRemoteOnly(false)
            return
        }
        closeClipboard()
    }

    /** 输入框切换 / 失去焦点：回到初始状态（语音异常提示除外，见 voiceSticky） */
    fun resetToIdle() {
        composing = ""
        candidateBar.clear()
        setClipboardEditing(false)
        stopSearch(notify = false)
        remoteOnly = false
        clipboardHeader.setRemoteFilter(false)
        resetEmojiState()
        // 语音不可用的提示必须留到用户明确退出为止，不能被输入视图刷新冲掉
        state = if (voiceSticky) TopPanelState.VOICE else TopPanelState.TOOLBAR
        applyState()
    }

    fun submitClipboard(items: List<ClipboardSummary>, counts: ClipboardCounts) {
        clipboardPanel.submit(items, counts)
    }

    fun applyTheme(theme: KeyboardTheme) {
        enterOffsetPx = theme.spaceS.toFloat()
        toolbar.setMinimal(minimalMode)
        candidateBar.setMinimal(minimalMode)
        toolbar.applyTheme(theme)
        candidateBar.applyTheme(theme)
        morePanel.applyTheme(theme)
        toolboxView.applyTheme(theme)
        clipboardHeader.applyTheme(theme)
        clipboardPanel.applyTheme(theme)
        voiceHeader.applyTheme(theme)
        translationHeader.applyTheme(theme)
        translationPanel.applyTheme(theme)
        phrasesHeader.applyTheme(theme)
        phrasesPanel.applyTheme(theme)
        emojiHeader.applyTheme(theme)
        emojiPanel.applyTheme(theme)
        candidateGridPanel.applyTheme(theme)
    }

    // ---------------------------------------------------------------- 搜索 / 筛选

    /** 打开 / 关闭搜索（同一个 TopPanel，只是原地换画法） */
    private fun toggleSearch() {
        if (searching) stopSearch() else startSearch()
    }

    private fun startSearch() {
        if (searching) return
        setClipboardEditing(false)
        searching = true
        query = ""
        clipboardHeader.setSearching(true)
        clipboardHeader.setQuery(query)
        clipboardPanel.setSearching(true)
        onSearchQueryChanged?.invoke(query)
        applyState()
    }

    private fun stopSearch(notify: Boolean = true) {
        if (!searching) return
        searching = false
        query = ""
        clipboardHeader.setSearching(false)
        clipboardHeader.setQuery(query)
        clipboardPanel.setSearching(false)
        if (notify) onSearchQueryChanged?.invoke(query)
        applyState()
    }

    /** 只看「其他设备同步过来」的剪贴板 */
    /** 云朵图标 → 打开「云端资料库」（由宿主实现导航；Clipboard 数据层不变） */
    var onOpenLibrary: (() -> Unit)? = null

    private fun toggleRemoteFilter() {
        if (searching) return
        setRemoteOnly(!remoteOnly)
    }

    private fun setRemoteOnly(value: Boolean) {
        if (remoteOnly == value) return
        remoteOnly = value
        clipboardHeader.setRemoteFilter(value)
        clipboardPanel.setRemoteOnly(value)
        onClipboardFilterChanged?.invoke(value)
    }

    /**
     * 搜索状态下的按键：算命中的键返回 true，宿主就不再把它交给输入引擎。
     * 这样键盘仍然摆在原位，TopPanel 也完全不变。
     */
    fun handleSearchKey(key: KeySpec): Boolean {
        if (state == TopPanelState.EMOJI) return handleEmojiSearchKey(key)
        if (!searching || state != TopPanelState.CLIPBOARD) return false
        return when (key.type) {
            KeyType.CHARACTER, KeyType.SYMBOL -> {
                val text = key.text ?: key.displayText
                if (text.isEmpty()) return false
                appendQuery(text)
                true
            }

            KeyType.SPACE -> {
                appendQuery(" ")
                true
            }

            KeyType.COMMA -> {
                appendQuery("，")
                true
            }

            KeyType.PERIOD -> {
                appendQuery("。")
                true
            }

            KeyType.BACKSPACE -> {
                // 搜索词已空也必须消费：漏给编辑器会删掉输入框里的文字
                // （长按退格连发同理，留在搜索态内逐个消费）
                if (query.isNotEmpty()) {
                    query = query.dropLast(1)
                    onQueryChanged()
                }
                true
            }

            KeyType.ENTER -> true
            else -> false
        }
    }

    private fun appendQuery(text: String) {
        if (query.length >= MAX_QUERY_LENGTH) return
        query += text
        onQueryChanged()
    }

    private fun onQueryChanged() {
        clipboardHeader.setQuery(query)
        onSearchQueryChanged?.invoke(query)
    }

    // ---------------------------------------------------------------- 内部

    private fun toggleClipboardEdit() {
        if (searching) return
        setClipboardEditing(!clipboardPanel.isEditing())
    }

    private fun setClipboardEditing(editing: Boolean) {
        clipboardPanel.setEditMode(editing)
        clipboardHeader.setEditing(editing)
    }

    private fun derivedState(): TopPanelState =
        if (composing.isNotEmpty()) TopPanelState.CANDIDATES
        else TopPanelState.TOOLBAR

    private fun applyState() {
        val previousState = appliedState
        val layout = when {
            state == TopPanelState.TRANSLATION -> PanelLayoutMode.TRANSLATION_ONLY
            state == TopPanelState.PHRASES -> PanelLayoutMode.PHRASES_ONLY
            state == TopPanelState.CANDIDATES_EXPANDED -> PanelLayoutMode.CANDIDATES_ONLY
            state == TopPanelState.EMOJI ->
                if (emojiSearching) PanelLayoutMode.EMOJI_WITH_KEYBOARD else PanelLayoutMode.EMOJI_ONLY
            state != TopPanelState.CLIPBOARD -> PanelLayoutMode.KEYBOARD_ONLY
            searching -> PanelLayoutMode.CLIPBOARD_WITH_KEYBOARD
            else -> PanelLayoutMode.CLIPBOARD_ONLY
        }

        if (previousState != state) {
            appliedState = state
            val candidateVisible = state == TopPanelState.CANDIDATES ||
                state == TopPanelState.CANDIDATES_EXPANDED
            toolbar.visibility = visibleIf(state == TopPanelState.TOOLBAR)
            voiceHeader.visibility = visibleIf(state == TopPanelState.VOICE)
            candidateBar.visibility = visibleIf(candidateVisible)
            candidateBar.setExpanded(state == TopPanelState.CANDIDATES_EXPANDED)
            morePanel.visibility = visibleIf(state == TopPanelState.MORE)
            toolboxView.visibility = visibleIf(state == TopPanelState.TOOLBOX)
            clipboardHeader.visibility = visibleIf(state == TopPanelState.CLIPBOARD)
            translationHeader.visibility = visibleIf(state == TopPanelState.TRANSLATION)
            phrasesHeader.visibility = visibleIf(state == TopPanelState.PHRASES)
            emojiHeader.visibility = visibleIf(state == TopPanelState.EMOJI)
            animateIn(visiblePanelChild())
        }

        if (appliedLayout != layout) {
            appliedLayout = layout
            onPanelLayoutChanged?.invoke(layout)
        }
    }

    private fun visiblePanelChild(): View? = when (state) {
        TopPanelState.TOOLBAR -> toolbar
        TopPanelState.CANDIDATES -> candidateBar
        TopPanelState.CANDIDATES_EXPANDED -> candidateBar
        TopPanelState.MORE -> morePanel
        TopPanelState.TOOLBOX -> toolboxView
        TopPanelState.CLIPBOARD -> clipboardHeader
        TopPanelState.VOICE -> voiceHeader
        TopPanelState.TRANSLATION -> translationHeader
        TopPanelState.PHRASES -> phrasesHeader
        TopPanelState.EMOJI -> emojiHeader
    }

    /**
     * 状态切换动画：**只动 TopPanel 里刚进来的那块内容**，
     * 150ms 的 alpha 淡入 + 4dp 轻微上移；键盘主体完全不参与。
     * 系统开启「移除动画」时（duration scale = 0）直接跳过。
     */
    private fun animateIn(view: View?) {
        if (view == null) return
        if (!ValueAnimator.areAnimatorsEnabled()) {
            view.alpha = 1f
            view.translationY = 0f
            return
        }
        view.animate().cancel()
        view.alpha = 0f
        view.translationY = enterOffsetPx
        view.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(ENTER_DURATION_MS)
            .setInterpolator(android.view.animation.OvershootInterpolator(0.6f))
            .start()
    }

    private fun visibleIf(condition: Boolean): Int = if (condition) View.VISIBLE else View.GONE

    private companion object {
        const val MAX_QUERY_LENGTH = 64
        const val MAX_EMOJI_QUERY_LENGTH = 32
        const val ENTER_DURATION_MS = 200L
    }
}
