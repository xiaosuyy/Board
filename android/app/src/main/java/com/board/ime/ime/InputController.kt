package com.board.ime.ime

import android.os.SystemClock
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StrikethroughSpan
import android.util.Log
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import com.board.ime.engine.Candidate
import com.board.ime.engine.EngineKey
import com.board.ime.engine.EngineResult
import com.board.ime.engine.InputEngine
import com.board.ime.engine.InputMode
import com.board.ime.keyboard.DeleteSlideMath
import com.board.ime.keyboard.KeySpec
import com.board.ime.keyboard.KeyType
import com.board.ime.keyboard.KeyboardLayout
import com.board.ime.keyboard.KeyboardLayouts
import com.board.ime.settings.KeyboardKind

/**
 * 输入控制器。
 *
 * 是「键盘 UI」和「输入引擎」之间唯一的桥：
 * - 维护六种输入状态（English / Chinese / Japanese / Number / NumberPad / Symbol）与 Shift / 符号页 等 UI 状态；
 * - 把按键翻译成 [EngineKey] 交给引擎，把引擎结果写进 [InputConnection]；
 * - 决定当前应该显示哪一层键盘布局（View 只负责显示）。
 *
 * 架构约束（不要破坏）：
 * ```
 * KeyboardView -> InputController -> InputEngine -> RimeEngine -> librime
 * ```
 * 这里不出现任何 librime / View 类型。
 */
class InputController(
    private val engine: InputEngine,
    initialLetterMode: InputMode = InputMode.ENGLISH,
    initialKeyboardKind: KeyboardKind = KeyboardKind.QWERTY,
) {

    var inputConnection: InputConnection? = null
        private set

    var editorInfo: EditorInfo? = null
        private set

    init {
        // 英文中段编辑尾随空格：把光标后字符透传给拉丁引擎
        val provider: () -> Char? = {
            runCatching { inputConnection?.getTextAfterCursor(1, 0)?.firstOrNull() }.getOrNull()
        }
        when (val e = engine) {
            is com.board.ime.engine.BasicEngine -> e.nextCharProvider = provider
            is com.board.ime.engine.RimeEngine -> e.nextCharProvider = provider
            else -> Unit
        }
    }

    /** 状态变化回调，由输入法服务用来刷新键盘与候选栏 */
    var onStateChanged: (() -> Unit)? = null

    /** 单调时钟（单测可注入假时间验证双击 / 缓存过期） */
    internal var clock: () -> Long = { SystemClock.uptimeMillis() }

    /**
     * 逐字选词上屏后，我们会立刻 setComposingText 保留未选完的拼音；
     * 紧随其后的 commit 选区回调（composingStart/End = -1）不能把它当作
     * 「应用侧取消了 composing」而清空。在此时间戳前忽略这类回调。
     */
    private var suppressSelectionResetUntil: Long = 0L

    /** 提示回调（未实现的功能键）：由服务弹一条轻提示 */
    var onHint: ((String) -> Unit)? = null

    /** 读取系统剪贴板文本（由服务注入，按住 v 下滑粘贴用） */
    var clipboardText: (() -> CharSequence?)? = null

    /** 候选栏第三个位置的表情推荐（由服务注入，不把表情数据层引入控制器） */
    data class EmojiCandidate(val emoji: String, val display: String, val commit: String)

    var emojiSuggest: ((String) -> EmojiCandidate?)? = null
    var onEmojiCommitted: ((String) -> Unit)? = null

    /** 日期 / 时间 / 星期等紧跟首选的候选（由服务注入，纯本地计算） */
    data class SmartCandidate(val display: String, val commit: String)

    var smartSuggest: ((String) -> List<SmartCandidate>)? = null

    /**
     * 自定义词候选（由服务注入）：命中的词条排在所有候选最前面。
     *
     * 走这条路的词条是 Rime `custom_phrase` 放不下的（含换行的长句），
     * 普通自定义词仍由 Rime 自己匹配，避免同一个词出现两次。
     */
    var customSuggest: ((String) -> List<SmartCandidate>)? = null

    /** 每次上屏（引擎提交）通知一次，由服务记录学习词的最后使用时间 */
    var onWordCommitted: ((String) -> Unit)? = null

    /** 联想词存储（由服务注入；null = 联想不可用） */
    var associationStore: AssociationStore? = null

    /** 上一个上屏的词（联想的学习上下文与预测起点） */
    private var lastAssociatedToken: String? = null

    /** 联想展示时的光标锚点：首次选区回调记下上屏后位置，之后光标移走即失效 */
    private var associationAnchorSelection: Int? = null

    /** 当前待展示的联想词（无组词、引擎无候选时填充候选栏） */
    private var associationWords: List<String> = emptyList()
        set(value) {
            field = value
            // 新一组联想（或清空）后旧锚点作废，等下一次选区回调重新记锚
            associationAnchorSelection = null
        }

    /** 当前输入框是否允许联想（密码 / 邮箱 / 网址 / 无联想 / 禁止个性化学习时关闭） */
    private var associationAllowed: Boolean = true

    /** 设置里的「联想词」开关（宿主注入读配置） */
    var associationEnabled: (() -> Boolean)? = null

    private fun associationActive(): Boolean =
        associationAllowed && associationEnabled?.invoke() != false

    /** 断开联想上下文：标点 / 回车 / 直达上屏 / 光标移动后不再展示、也不跨句学习 */
    private fun clearAssociation() {
        associationWords = emptyList()
        lastAssociatedToken = null
    }

    /** 光标移动/切层/退格后双击空格计时失效，避免在别处误补句号 */
    private fun invalidateDoubleSpace() {
        lastPlainSpaceAt = 0L
        lastCandidatePickSpaceAt = 0L
    }

    /** 每点一个符号（符号层）通知一次，由服务记录「最近使用符号」 */
    var onSymbolCommitted: ((String) -> Unit)? = null

    /** 最近使用符号（按最近优先）；由服务从偏好注入 */
    var recentSymbolsProvider: (() -> List<String>)? = null

    /** 只输入一个 v 再按空格：打开快捷面板（剪贴板 / 常用语 / 符号 / 表情） */
    var onVSpaceToolbox: (() -> Unit)? = null

    /** 九键底部行的语音键（由服务注入，触发语音输入） */
    var onVoice: (() -> Unit)? = null

    /**
     * 译模式的实时译文候选（由服务异步注入）。
     *
     * @param source 译文对应的原文；服务用它判断结果是否已经过期
     * @param committedChars 译文覆盖的、光标前**已上屏**的字符数（0 = 只覆盖正在组词的部分）
     */
    data class LiveTranslation(
        val source: String,
        val display: String,
        val commit: String,
        val committedChars: Int,
        /** 原文已删、译文上屏失败后的重试：不再按原文新鲜度拦截 */
        val retryAfterDelete: Boolean = false,
    )

    var liveTranslation: LiveTranslation? = null
        private set

    /** 刚上屏的译文原文：服务若把译文本身再当原文注入，忽略，避免重复翻译 */
    private var lastCommittedTranslation: String? = null

    fun setLiveTranslation(value: LiveTranslation?) {
        // 隐私门兜底：密码 / 邮箱 / 网址 / 无联想 / 禁止个性化学习框永不展示（更不外发）译文
        if (value != null && injectedCandidatesBlocked) {
            if (liveTranslation != null) { liveTranslation = null; notifyStateChanged() }
            return
        }
        if (value != null && value.source == lastCommittedTranslation) {
            if (liveTranslation != null) { liveTranslation = null; notifyStateChanged() }
            return
        }
        if (liveTranslation == value) return
        liveTranslation = value
        notifyStateChanged()
    }

    /** 中英文自动空格设置（由服务从偏好注入；null = 关闭） */
    var autoSpace: (() -> AutoSpaceConfig)? = null

    /** 双击空格 = 句号 + 空格（由服务从偏好注入；null = 关闭） */
    var doubleSpacePeriod: (() -> Boolean)? = null

    /** 英文句首自动大写（由服务从偏好注入；null = 关闭） */
    var autoCapitalize: (() -> Boolean)? = null

    /** 符号层输完一个符号后自动回字母层（由服务从偏好注入；null = 关闭） */
    var symbolAutoReturn: (() -> Boolean)? = null

    /** 当前输入框是否密码类（本次会话据此关学习 / 联想并强制英文） */
    private var passwordEditor = false

    /** 当前输入框声明 NO_SUGGESTIONS（只关联想/注入候选/学习，基本拼音候选照常） */
    private var noSuggestionsEditor = false

    /** 当前输入框声明禁止个性化学习：只关学习与注入候选，基本拼音候选照常 */
    private var noPersonalizedLearning = false

    /**
     * 本次会话强制英文层的编辑器：密码 / 邮箱 / 验证码（混合码切字母层也不能进拼音组词）。
     * 网址框不在内：浏览器地址栏兼搜索框，必须能切中文；其隐私门仍走 [emailOrUrlEditor]。
     * 搜索 / 文件名 / 用户名等普通文本与 NO_SUGGESTIONS / 禁止个性化学习框同样不强制，
     * 中文组词照常、英文逐字直输（联想门关时）。
     */
    private val forceEnglishEditor: Boolean
        get() = passwordEditor || emailEditor || otpEditor

    /**
     * 本次会话实际可用的字母层：强制英文框恒英文（本次会话强制，
     * 不写回用户偏好 [letterMode]，离开这些框自动恢复中文偏好）。
     * 服务层画中/EN 高亮也读它，避免邮箱框里显示中文高亮却打英文。
     */
    val effectiveLetterMode: InputMode
        get() = if (forceEnglishEditor) InputMode.ENGLISH else letterMode

    /** 语言键是否被当前编辑器锁定英文（密码 / 邮箱 / 验证码）：View 置灰显示 EN */
    val languageLocked: Boolean
        get() = forceEnglishEditor

    /**
     * 当前输入框是否允许引擎联想（与接线给引擎的 suggestionsEnabled 同步保存）。
     * 关闭时（密码 / 邮箱 / 网址 / NO_SUGGESTIONS / OTP / 禁止个性化学习）
     * 英文字母逐字直上屏不进 composing，见 [onCharacter]。
     */
    private var suggestionsEnabled: Boolean = true

    /**
     * 中英文自动空格是否可用：数字类 / 密码 / 邮箱 / 网址 / OTP 框禁用，
     * 否则「第 5」式前导空格、词后尾随空格会污染验证码 / 密码 / 地址。
     */
    private val autoSpaceAllowed: Boolean
        get() = !numberLikeEditor && !passwordEditor && !emailOrUrlEditor && !otpEditor

    /**
     * 自定义 / 智能 / emoji / 译文等注入候选是否被隐私门关闭。
     *
     * 邮箱 / 网址框与密码 / 无联想 / 禁止个性化学习同门：注入候选不展示、
     * 不抢空格 / 回车，学习词 / 最近符号 / emoji 最近也不记账，译模式
     * 不读取更不外发当前行。基本拼音 / 英文组词候选与邮箱域名补全不受影响
     * （域名补全单独走 [emailDomainBlocked]）。
     */
    private val injectedCandidatesBlocked: Boolean
        get() = passwordEditor || otpEditor || emailOrUrlEditor || noSuggestionsEditor ||
            noPersonalizedLearning

    /** 邮箱域名补全是否被关：邮箱框本身正是它的主场，只认密码 / 无联想 / 禁止学习 */
    private val emailDomainBlocked: Boolean
        get() = passwordEditor || otpEditor || noSuggestionsEditor || noPersonalizedLearning

    /** 当前输入框是验证码类（autofill 提示 / hint 识别）：给数字盘且按敏感框关注入与学习 */
    private var otpEditor = false

    /** 当前输入框是数字密码型（TYPE_NUMBER_VARIATION_PASSWORD）：隐私同密码框，布局给数字盘 */
    private var numericPasswordEditor = false

    /**
     * 数字层逐字直上屏后影子记录的连续数字串（仅用于数字自定义词候选）：
     * 数字本身已 commit、不进 composing，宿主多框跳格不受组词拖累；
     * 候选展示 / 点选前都会回读光标前文本核对，跳格 / 移光标 / 粘贴后自动失效。
     */
    private var directDigitRun: String = ""

    /** 当前输入框是否邮箱类（强制英文直输 + 域名补全） */
    private var emailEditor = false

    /** 当前输入框是否网址类（不强制英文，中文搜索词与英文域名都可打） */
    private var urlEditor = false

    /** 邮箱 / 网址共同隐私门：关英文联想与全部注入候选，避免把地址当正文处理 */
    private val emailOrUrlEditor: Boolean
        get() = emailEditor || urlEditor

    /** 当前输入框是否数字/电话类：符号页底行 123 回九宫格而非横排数字层 */
    private var numberLikeEditor = false

    /** 上次「普通空格上屏」的时间（双击空格判句号用） */
    private var lastPlainSpaceAt = 0L

    /** 上次「空格选词上屏」的时间（中文双击空格补「。」用：选词的空格不落空格，需单独记时） */
    private var lastCandidatePickSpaceAt = 0L

    /** 当前 Shift 是否由自动大写点亮（是则语境变化时可自动熄灭，手动 Shift 不受影响） */
    private var shiftFromAutoCap = false

    /** 本次符号层是否从字母层进入（符号输完回弹只认这条路径） */
    private var symbolFromLetters = false

    /** `v` + 数字层表达式（如 v1+2*3）的原始输入；null = 不在表达式模式 */
    private var expression: String? = null

    private sealed interface DisplayAction {
        data class Engine(val index: Int) : DisplayAction
        data class Direct(val commit: String, val emoji: String? = null) : DisplayAction

        /** 自定义词（排第一）：空格 / 回车应选它，而不是引擎首选 */
        data class Custom(val commit: String) : DisplayAction

        /** 数字自定义词：数字已逐字直上屏，点选时删掉光标前 [code] 再上屏词条；空格 / 回车不抢 */
        data class NumericCustom(val commit: String, val code: String) : DisplayAction

        /** 智能候选（日期 / 时间 / 表达式结果）：排首位时空格可选它 */
        data class Smart(val commit: String) : DisplayAction
        data object LiveTranslation : DisplayAction

        /** 联想词：上屏后预测的下一个词，点选直接上屏并链式给出下一组联想 */
        data class Association(val word: String) : DisplayAction

        /** 邮箱域名补全：点选把 @ 后已打的 [suffixLength] 个字符替换为完整域名 */
        data class EmailDomain(val domain: String, val suffixLength: Int) : DisplayAction

        /** 拆解选词：点选第 [index] 个焦点段候选 */
        data class Segment(val index: Int) : DisplayAction
    }

    /** 与当前 [candidates] 一一对应的动作：点第几个候选时是选引擎词还是直接上屏 */
    private var displayActions: List<DisplayAction> = emptyList()

    /** 最近一次渲染的候选快照：点选按快照下标执行，不重建，避免与用户所见错位 */
    private var snapshotCandidates: List<Candidate>? = null
    private var snapshotActions: List<DisplayAction> = emptyList()

    private fun invalidateSnapshot() { snapshotCandidates = null; snapshotActions = emptyList() }

    /**
     * 拆解选词状态（展开面板点音节段进入）。非空时组词区显示混合串
     * （已选汉字 + 未选拼音），候选只针对焦点段。
     */
    private var segmentSelection: SegmentSelection? = null

    /** 焦点段候选及其覆盖段数，与 [candidates] 在拆解态下一一对应 */
    private var segmentCandidates: List<Pair<Candidate, Int>> = emptyList()

    /** 最近一次拆解选词选中的段下标（返回图标重选该段用） */
    private var lastPickedSegment: Int? = null

    /** 已选段点按重开前的已选文本：再次点该段可恢复，不必重选 */
    private var reopenedSegmentRestore: Pair<Int, String>? = null

    /** 拆解选词是否可用（全拼中文；双拼 preedit 与原始键位不一致，不支持） */
    var segmentSelectionSupported: (() -> Boolean)? = null

    val segmentActive: Boolean get() = segmentSelection != null

    /** 拆解条渲染数据：(标签, 是否焦点, 是否已选) */
    val segmentChips: List<Triple<String, Boolean, Boolean>>
        get() = segmentSelection?.let { selection ->
            selection.segments.mapIndexed { index, segment ->
                Triple(
                    segment.chosen?.takeIf { it.isNotEmpty() } ?: segment.pinyin,
                    index == selection.focus,
                    segment.isChosen,
                )
            }
        }.orEmpty()

    var shiftActive: Boolean = false
        private set

    var capsLock: Boolean = false
        private set

    /** 当前输入状态（六种之一） */
    var mode: InputMode = InputMode.ENGLISH
        private set

    /** 数字 / 符号层背后"记住的字母层"，按 ABC 时回到这里 */
    var letterMode: InputMode = InputMode.ENGLISH
        private set

    /**
     * 当前键盘布局种类（全键盘 / 九键 / 日语）。
     *
     * 它与 [mode] 正交：决定「字母层」用哪套键位（QWERTY 与日语都用 letters，
     * 九键用 t9），以及「中/EN」键切换的语言范围（九键 / 全键盘在中英之间，
     * 日语在日英之间）。
     */
    var keyboardKind: KeyboardKind = initialKeyboardKind
        private set

    init {
        letterMode = if (initialLetterMode.isLetterMode) initialLetterMode else InputMode.ENGLISH
        mode = letterMode
        engine.mode = mode
    }

    /** 符号层页码：0 = 常用中文标点，1 = iOS #+= 半角，2 = 更多符号 */
    private var symbolPage: Int = 0

    /** 当前符号页码（换引擎种类重建控制器时由宿主捕获并恢复） */
    val currentSymbolPage: Int get() = symbolPage

    /** 搜索态临时英文全键盘（九键搜拼音）结束时要恢复的字母层；null = 未临时切换 */
    private var searchRestoreLetterMode: InputMode? = null

    /** 上一次编辑器类别（restarting 时判类别是否变化：同类保留层，异类按新类型落层） */
    private data class EditorCategory(
        val password: Boolean,
        val numericPassword: Boolean,
        val otp: Boolean,
        val email: Boolean,
        val url: Boolean,
        val numberLike: Boolean,
    )

    private var lastEditorCategory: EditorCategory? = null

    private fun editorCategoryOf(info: EditorInfo?): EditorCategory = EditorCategory(
        password = EditorClassification.isPassword(info),
        numericPassword = EditorClassification.isNumericPassword(info),
        otp = EditorClassification.isOtp(info),
        email = EditorClassification.isEmail(info),
        url = EditorClassification.isUrl(info),
        numberLike = info != null && (EditorClassification.isNumberLike(info) ||
            EditorClassification.isNumericPassword(info) || EditorClassification.isOtp(info)),
    )

    private fun applyEditorCategory(category: EditorCategory) {
        passwordEditor = category.password
        numericPasswordEditor = category.numericPassword
        otpEditor = category.otp
        emailEditor = category.email
        urlEditor = category.url
        numberLikeEditor = category.numberLike
    }

    /**
     * 候选列表：引擎候选 + 紧跟首选的日期/时间候选 + 第三个位置的 emoji 推荐。
     *
     * 选择时通过 [displayActions] 换算回引擎下标，或直接提交日期 / 金额 / emoji。
     * 表达式模式（v1+2*3）下只显示计算结果。
     */
    val candidates: List<Candidate>
        get() = buildCandidates().also {
            snapshotCandidates = it
            snapshotActions = displayActions
        }

    private fun buildCandidates(): List<Candidate> {
        if (segmentSelection != null) {
            displayActions = segmentCandidates.indices.map { DisplayAction.Segment(it) }
            return segmentCandidates.map { it.first }
        }
        val exp = expression
        if (exp != null) {
            val suggestions = smartSuggestions(exp)
            displayActions = suggestions.map { DisplayAction.Smart(it.commit) }
            return suggestions.map { Candidate(text = it.display) }
        }

        val base = engine.candidates()
        val translation = if (injectedCandidatesBlocked) null else liveTranslation
        val custom = if (injectedCandidatesBlocked) emptyList()
        else customSuggest?.invoke(engine.composing.toString()).orEmpty()

        val out = ArrayList<Candidate>(base.size + custom.size + 6)
        val actions = ArrayList<DisplayAction>(base.size + custom.size + 6)

        // 邮箱域名补全接管时域名排第一（空格选首选与显示一致），自定义词随后
        val emailDomains = emailDomainSuggestions()
        if (emailDomains.isNotEmpty()) {
            emailDomains.forEach { domain ->
                out += Candidate(text = domain)
                actions += DisplayAction.EmailDomain(domain, emailSuffixLength)
            }
            custom.forEach { suggestion ->
                out += Candidate(text = suggestion.display)
                actions += DisplayAction.Custom(suggestion.commit)
            }
            displayActions = actions
            return out
        }

        // 命中的自定义词排第一（用户显式定义的词优先于词库）
        custom.forEach { suggestion ->
            out += Candidate(text = suggestion.display)
            actions += DisplayAction.Custom(suggestion.commit)
        }

        if (base.isEmpty()) {
            // 数字自定义词：数字已直上屏无组词，靠影子数字串精确匹配出候选
            numericCustomCandidates().forEach { candidate ->
                out += candidate
                actions += DisplayAction.NumericCustom(candidate.text, directDigitRun)
            }
            // 引擎无候选时智能候选（日期/时间）仍应显示
            smartSuggestions(engine.composing.toString()).forEach { suggestion ->
                out += Candidate(text = suggestion.display)
                actions += DisplayAction.Smart(suggestion.commit)
            }
            if (translation != null) {
                // 没有组词（例如整行已上屏）时，译文自己占候选栏
                out += Candidate(text = translation.display)
                actions += DisplayAction.LiveTranslation
            }
            // 联想词：刚上屏一个词、还没开始打下一个词时，预测下一个词填充候选栏
            if (out.isEmpty() && associationActive() && !hasComposition &&
                (mode == InputMode.CHINESE || mode == InputMode.ENGLISH)
            ) {
                associationWords.forEach { word ->
                    out += Candidate(text = word)
                    actions += DisplayAction.Association(word)
                }
            }
            if (out.isEmpty()) {
                displayActions = emptyList()
                return out
            }
            displayActions = actions
            return out
        }

        out += base[0]
        actions += DisplayAction.Engine(0)

        // 译模式：译文紧跟首选，点它 / 回车即可替换原文
        if (translation != null) {
            out += Candidate(text = translation.display)
            actions += DisplayAction.LiveTranslation
        }

        // 日期 / 时间 / 星期：首选后面紧跟真实值（riqi → 日期、2026年11月14日、2026-11-14）
        smartSuggestions(engine.composing.toString()).forEach { suggestion ->
            out += Candidate(text = suggestion.display)
            actions += DisplayAction.Smart(suggestion.commit)
        }

        // 其余候选保持引擎顺序：学习词的加成衰减由 librime 用户词典的
        // 动态权重负责，Board 层不再二次降级（曾按 30 天未用把候选排到
        // 全部普通候选之后，会把精确词压到纠错派生词后面，已删除）。
        (1 until base.size).forEach { index ->
            out += base[index]
            actions += DisplayAction.Engine(index)
        }

        val emoji = emojiSuggestion(base)
        if (emoji != null) {
            val index = minOf(EMOJI_CANDIDATE_SLOT, out.size)
            out.add(index, Candidate(text = emoji.display))
            actions.add(index, DisplayAction.Direct(emoji.commit, emoji.emoji))
        }

        displayActions = actions
        return out
    }

    private fun emojiSuggestion(base: List<Candidate>): EmojiCandidate? {
        if (injectedCandidatesBlocked) return null
        val suggest = emojiSuggest ?: return null
        val head = base.firstOrNull()?.text ?: return null
        if (head.isEmpty()) return null
        return suggest(head)
    }

    /**
     * 候选栏渲染与点击之间会各算一次；同一次组词必须拿到同一份结果，
     * 否则跨过整分钟时「显示 15:52、提交 15:53」。
     */
    private var smartCacheKey: String? = null
    private var smartCacheValue: List<SmartCandidate> = emptyList()
    private var smartCacheAt: Long = 0L

    /**
     * 影子数字串命中的数字自定义词候选。展示前回读光标前文本核对：
     * 宿主跳格 / 用户移光标 / 粘贴覆盖后光标前不再是这串数字，立即失效，
     * 避免点选时删错框里的字。
     */
    private fun numericCustomCandidates(): List<Candidate> {
        val run = directDigitRun
        if (run.isEmpty() || injectedCandidatesBlocked) return emptyList()
        if (mode != InputMode.NUMBER && mode != InputMode.NUMBER_PAD) return emptyList()
        val connection = inputConnection ?: return emptyList()
        val before = runCatching {
            connection.getTextBeforeCursor(run.length, 0)?.toString()
        }.getOrNull()
        if (before != run) {
            directDigitRun = ""
            return emptyList()
        }
        val rime = engine as? com.board.ime.engine.RimeEngine ?: return emptyList()
        return rime.numericCustomCandidatesFor(run)
    }

    private fun smartSuggestions(raw: String): List<SmartCandidate> {
        if (injectedCandidatesBlocked) return emptyList()
        // 日期/时间/金额命令只在中文语境注入，英文/日语组词不污染补全；
        // 表达式模式（v 开头）同样走这里，mode 此时为 NUMBER，放行。
        if (expression == null && mode != InputMode.CHINESE) return emptyList()
        // 缓存只保一小段时间：日期/时间候选不能跨分钟、跨午夜还显示旧值；
        // 同一次组词内的渲染与点选仍拿到同一份结果。
        val now = clock()
        if (raw == smartCacheKey && now - smartCacheAt <= SMART_CACHE_TTL_MS) {
            return smartCacheValue
        }
        val value = smartSuggest?.invoke(raw).orEmpty()
        smartCacheKey = raw
        smartCacheValue = value
        smartCacheAt = now
        return value
    }

    val composing: CharSequence
        get() = segmentSelection?.displayText() ?: expression ?: engine.composing

    val hasComposition: Boolean
        get() = segmentSelection != null || expression != null ||
            engine.composing.isNotEmpty()

    /** 当前应该显示的键盘布局 */
    val currentLayout: KeyboardLayout
        get() = when (mode) {
            // 手动 123：iOS 横排数字层（表达式模式固定英文行，运算符都在那一行）
            InputMode.NUMBER -> KeyboardLayouts.numbersRow(
                chinese = expression == null && effectiveLetterMode == InputMode.CHINESE,
                // 日语 123 带「」ー・（表达式模式仍固定英文行，运算符都在那一行）
                japanese = expression == null && effectiveLetterMode == InputMode.JAPANESE,
            )
            // 数字 / 电话输入框：九宫格数字盘
            InputMode.NUMBER_PAD -> KeyboardLayouts.numericPad
            InputMode.SYMBOL -> when {
                symbolPage == 2 -> KeyboardLayouts.symbolsExtraLayout(fromNumericPad = numberLikeEditor)
                symbolPage == 1 -> KeyboardLayouts.symbolsMoreLayout(fromNumericPad = numberLikeEditor)
                else -> KeyboardLayouts.symbolsMainWithRecent(recentSymbols(), fromNumericPad = numberLikeEditor)
            }
            // 字母层：九键（中文）用 t9，其余（中文 / 英文 / 日语）用全键盘 letters。
            // 九键切到英文时回全键盘（对齐微信九键），日语本身就是 QWERTY 键位。
            else -> if (keyboardKind == KeyboardKind.T9 && mode == InputMode.CHINESE) {
                KeyboardLayouts.t9
            } else {
                KeyboardLayouts.letters
            }
        }

    private fun recentSymbols(): List<String> = recentSymbolsProvider?.invoke().orEmpty()

    private var lastShiftTapAt = 0L

    // ------------------------------------------------------------ 生命周期

    /**
     * @param keepLayer 系统「重启本次输入」（onStartInputView restarting=true）时保留当前层，
     *   避免输数字 / 切到符号层后被弹回字母层。新进入输入框（restarting=false）仍回到字母层。
     */
    fun onStartInput(connection: InputConnection?, info: EditorInfo?, keepLayer: Boolean = false) {
        // 滑删预览未收尾就切编辑器：先在旧连接上恢复文本，预览不残留不误删
        cancelSlideDelete(notify = false)
        inputConnection = connection
        editorInfo = info
        engine.reset()
        expression = null
        segmentSelection = null
        segmentCandidates = emptyList()
        lastPickedSegment = null
        reopenedSegmentRestore = null
        liveTranslation = null
        lastCommittedTranslation = null
        invalidateSnapshot()
        clearModifiers(clearCaps = true)
        if (!keepLayer) {
            // 重新进入输入框时回到字母层，数字 / 符号层不跨输入框保留
            symbolPage = 0
            // 一律回到「用户偏好的字母层」：上一个输入框可能是密码框（被临时切成了英文），
            // 那个临时状态不能被带到下一个普通输入框。
            mode = letterMode
        }
        // 密码 / 验证码输入框：**本次会话**强制英文，不写回用户偏好。
        // 默认中文之后必须这么做，否则会在密码框里组拼音、甚至把中文当密码上屏。
        // 例外：数字密码型与验证码框给九宫格数字盘（隐私门照常关死），
        // 否则验证码只能在英文层手动切 123、数字还攒组词堆第一格。
        val category = editorCategoryOf(info)
        applyEditorCategory(category)
        lastEditorCategory = category
        noSuggestionsEditor = EditorClassification.declaresNoSuggestions(info)
        if (!keepLayer) directDigitRun = ""
        // 只动字母层：keepLayer（换引擎种类）时停在 123 / 符号层不被拽回英文
        if (passwordEditor && !numericPasswordEditor && !otpEditor && mode.isLetterMode) {
            mode = InputMode.ENGLISH
        }
        // 邮箱框本次会话强制英文层（同密码框，不写回偏好）：
        // 中文偏好进邮箱不再拼音组词。只动字母层，重启保留的 123 / 符号层不拽走。
        // 网址框不强制：按用户偏好字母层开局（中文打搜索词，切 EN 直输域名）。
        if (emailEditor && !numericPasswordEditor && !otpEditor && mode.isLetterMode) {
            mode = InputMode.ENGLISH
        }
        // 数字 / 电话 / 数字密码 / 验证码输入框：自动给九宫格数字盘，
        // 与手动点 123 的横排数字层区分。keepLayer 时若旧层是非字母层
        // （123 / 符号 / 数字盘）真保留；旧层是字母层则仍落数字盘，
        // 不能换个引擎种类就把数字框变成字母层。
        if (info != null && numberLikeEditor && (!keepLayer || mode.isLetterMode)) {
            mode = InputMode.NUMBER_PAD
        }
        engine.mode = mode
        // 禁止个性化学习必须在接线引擎前算好：它同样关引擎学习（不只是联想展示）
        noPersonalizedLearning = EditorClassification.noPersonalizedLearning(info)
        // 邮箱 / 网址 / 无联想 / 禁止个性化学习：只关引擎联想、注入候选与学习，
        // 基本拼音/双拼/九键/日语候选照常（NO_SUGGESTIONS 搜索框也要能打中文）；
        // 密码框另把显式门接线到 RimeEngine，候选与学习一并关死
        val suggestions = info == null || (
            !passwordEditor && !otpEditor && !emailOrUrlEditor && !noSuggestionsEditor &&
                !noPersonalizedLearning
            )
        suggestionsEnabled = suggestions
        when (val e = engine) {
            is com.board.ime.engine.BasicEngine -> {
                e.suggestionsEnabled = suggestions
                e.passwordEditor = passwordEditor
            }
            is com.board.ime.engine.RimeEngine -> {
                e.suggestionsEnabled = suggestions
                e.passwordEditor = passwordEditor
            }
            else -> Unit
        }
        lastPlainSpaceAt = 0L
        lastCandidatePickSpaceAt = 0L
        // 联想词：与英文联想同一套隐私门槛
        associationAllowed = suggestions
        lastAssociatedToken = null
        associationWords = emptyList()
        smartCacheKey = null
        smartCacheValue = emptyList()
        notifyStateChanged()
    }

    /**
     * 系统 restarting（旋转/分屏重连同一编辑器）：只换连接与隐私门，
     * 保留组词/分段/表达式/层，不重置引擎。
     */
    fun onRestartInput(connection: InputConnection?, info: EditorInfo?) {
        cancelSlideDelete(notify = false)
        inputConnection = connection
        editorInfo = info
        val previous = lastEditorCategory
        val category = editorCategoryOf(info)
        applyEditorCategory(category)
        lastEditorCategory = category
        noSuggestionsEditor = EditorClassification.declaresNoSuggestions(info)
        noPersonalizedLearning = EditorClassification.noPersonalizedLearning(info)
        val suggestions = info == null || (
            !passwordEditor && !otpEditor && !emailOrUrlEditor && !noSuggestionsEditor &&
                !noPersonalizedLearning
            )
        suggestionsEnabled = suggestions
        when (val e = engine) {
            is com.board.ime.engine.BasicEngine -> {
                e.suggestionsEnabled = suggestions
                e.passwordEditor = passwordEditor
            }
            is com.board.ime.engine.RimeEngine -> {
                e.suggestionsEnabled = suggestions
                e.passwordEditor = passwordEditor
            }
            else -> Unit
        }
        associationAllowed = suggestions
        // restarting 类别判定：同类（旋转 / 分屏重连同一编辑器）保留当前层
        // 原样不动；类别变了（宿主复用同一连接切字段类型）按新类型落层，
        // 不能把字母层留在数字框、把数字盘留在普通文本框、把中文留在密码框。
        val categoryChanged = previous != null && previous != category
        if (!categoryChanged && previous != null) {
            notifyStateChanged()
            return
        }
        if (numberLikeEditor) {
            // 变成数字 / 电话 / 日期时间 / 数字密码 / 验证码框：组词先提交，落数字盘
            if (mode != InputMode.NUMBER_PAD) {
                commitCompositionForDeploy()
                directDigitRun = ""
                mode = InputMode.NUMBER_PAD
                engine.mode = InputMode.NUMBER_PAD
            }
        } else if (passwordEditor || emailEditor) {
            // 变成密码 / 邮箱框：字母层切英文（组词按原样提交），
            // 停在 123 / 符号层不拽走
            if (mode.isLetterMode && mode != InputMode.ENGLISH) {
                commitCompositionForDeploy()
                mode = InputMode.ENGLISH
                engine.mode = InputMode.ENGLISH
            }
        } else if (previous != null) {
            // 变回普通文本框：数字盘 / 强制英文的临时层恢复用户偏好字母层，
            // 手动切的 123 / 符号层保留
            when {
                mode == InputMode.NUMBER_PAD -> {
                    mode = effectiveLetterMode
                    engine.mode = mode
                }
                (previous.password || previous.email || previous.otp) &&
                    mode == InputMode.ENGLISH && letterMode != InputMode.ENGLISH -> {
                    mode = letterMode
                    engine.mode = mode
                }
            }
        }
        notifyStateChanged()
    }

    // 编辑器类别判定统一走 EditorClassification（与服务共用同一口径，
    // OTP 词边界 / 翻译自动外发门 / 语音门都在那一份里）。

    fun onFinishInput() {
        // 键盘隐藏 / 结束输入：滑删预览先恢复，不带走任何文字
        cancelSlideDelete(notify = false)
        directDigitRun = ""
        lastEditorCategory = null
        searchRestoreLetterMode = null
        // 分段按混合串上屏、表达式作废清组词，不把原始分段串/表达式留在旧框
        if (segmentSelection != null) commitSegmentMixed()
        if (expression != null) cancelExpression()
        liveTranslation = null
        lastCommittedTranslation = null
        inputConnection?.finishComposingText()
        inputConnection = null
        editorInfo = null
        expression = null
        segmentSelection = null
        segmentCandidates = emptyList()
        lastPickedSegment = null
        reopenedSegmentRestore = null
        invalidateSnapshot()
        engine.reset()
        clearModifiers(clearCaps = true)
        notifyStateChanged()
    }

    /**
     * 选区 / composing 区域变化。
     *
     * 当应用侧主动取消了 composing 区域（例如用户点到了别处、或光标被移走），
     * 同步清空引擎状态，避免 composing 与实际内容不一致。
     */
    fun onSelectionChanged(
        composingStart: Int,
        composingEnd: Int,
        newSelStart: Int = -1,
        newSelEnd: Int = -1,
    ) {
        // 删除滑轨预览期间：渲染触发的选区回调全部忽略（宽限内）；
        // 宽限外宿主把预览区取消（点到别处）说明预览文字已作为普通文本
        // 留在原地，会话作废——绝不能再「恢复」吸收的文字造成重复
        val slideSession = slideDeleteSession
        if (slideSession != null) {
            if (clock() < suppressSelectionResetUntil) return
            if (composingStart < 0 && composingEnd < 0 && slideSession.regionTouched) {
                slideDeleteSession = null
            } else {
                return
            }
        }
        // 逐字选词上屏后由我们自己 setComposingText 留下未选完的拼音；
        // 紧随其后的 commit 选区回调不应把它清掉。
        // 宽限只护住仍有组词的逐字选词回调；组词已空说明是真实移走，不吞
        if (clock() < suppressSelectionResetUntil &&
            (engine.composing.isNotEmpty() || segmentSelection != null || expression != null)
        ) return
        if (composingStart < 0 && composingEnd < 0 &&
            (engine.composing.isNotEmpty() || segmentSelection != null || expression != null)
        ) {
            // 应用侧取消组词（点到别处 / 光标移走）：分段、表达式、联想、译文
            // 一并失效，否则下一键会把旧混合串写回新光标处「复活」。
            segmentSelection = null
            segmentCandidates = emptyList()
            lastPickedSegment = null
            reopenedSegmentRestore = null
            expression = null
            liveTranslation = null
            directDigitRun = ""
            invalidateDoubleSpace()
            clearAssociation()
            engine.reset()
            notifyStateChanged()
            return
        }
        // 无组词时光标被点到别处：联想是按旧光标上下文预测的，必须失效，
        // 否则空格 / 回车会把联想词上屏到新光标处。首次选区回调是上屏后的
        // 落点（记为锚点），之后选区位置变化 / 出现选区即判定光标移走。
        if (associationWords.isNotEmpty() && newSelStart >= 0) {
            val anchor = associationAnchorSelection
            when {
                newSelEnd != newSelStart -> {
                    clearAssociation()
                    invalidateDoubleSpace()
                    notifyStateChanged()
                }
                anchor == null -> associationAnchorSelection = newSelStart
                anchor != newSelStart -> {
                    clearAssociation()
                    invalidateDoubleSpace()
                    notifyStateChanged()
                }
            }
        }
    }

    /** 清一次性 Shift；CapsLock 默认保留（点候选/切层不该清锁定），生命周期入口显式清 */
    fun clearModifiers(clearCaps: Boolean = false) {
        shiftActive = false
        if (clearCaps) capsLock = false
        shiftFromAutoCap = false
        autoCapDismissed = false
        lastShiftTapAt = 0L
        lastShiftTapTurnedOn = false
    }

    /** 由设置页切换中 / 英时调用 */
    fun setLetterMode(value: InputMode) {
        val normalized = if (value.isLetterMode) value else InputMode.ENGLISH
        letterMode = normalized
        if (!forceEnglishEditor && mode.isLetterMode && mode != normalized) {
            switchMode(normalized)
            // 切语言提交组词时预测出的联想属于旧语言，清掉防空格误选
            clearAssociation()
        }
    }

    /** 由候选栏的模式标签调用：切换底层语言并回到字母层 */
    fun toggleLanguage() {
        // 密码 / 邮箱 / 验证码框本次会话恒英文，中/EN 键不切（也不改偏好）；
        // 给一句提示而不是点了没反应（键面同时置灰显示 EN）
        if (forceEnglishEditor) {
            onHint?.invoke("当前输入框固定英文")
            return
        }
        // 搜索态用户手动切语言 = 接管键盘，结束搜索不再自动恢复
        searchRestoreLetterMode = null
        // 日语键盘的「日/EN」键只在 日语 ↔ 英文 之间切换；全键盘 / 九键的「中/EN」在中英之间切换。
        val next = when (keyboardKind) {
            KeyboardKind.JAPANESE ->
                if (letterMode == InputMode.JAPANESE) InputMode.ENGLISH else InputMode.JAPANESE

            else -> letterMode.toggled()
        }
        letterMode = next
        switchMode(next)
        // 同 applyKeyboardKind：旧语言联想不带到新语言候选栏
        clearAssociation()
    }

    /**
     * 由工具栏「切换键盘」图标调用：切到指定键盘种类并回到对应字母层。
     *
     * 先按原样结束当前组词（避免跨键盘残留拼音 / 罗马字），再切换布局与语言。
     * 日语键盘默认回日语、九键默认回中文、全键盘保留当前中英。
     */
    fun applyKeyboardKind(kind: KeyboardKind) {
        if (keyboardKind == kind) return
        val target = when (kind) {
            KeyboardKind.QWERTY ->
                if (letterMode == InputMode.JAPANESE) InputMode.CHINESE else letterMode

            KeyboardKind.T9 -> InputMode.CHINESE
            KeyboardKind.JAPANESE -> InputMode.JAPANESE
        }
        if (segmentSelection != null) {
            commitSegmentMixed()
        } else if (expression != null) {
            commitCompositionAsIs()
        } else {
            commitCompositionInternal(preferCandidate = true)
        }
        // 联想词不跨键盘种类残留：上面提交组词刚预测出的下一组联想、以及
        // 学习上下文（lastAssociatedToken）都属于旧种类（如中文联想带到日语 /
        // 九键），切完必须清掉，否则新种类候选栏里还挂着旧联想、空格还会选它，
        // 下一个词还会与旧词跨种类学成词对。
        clearAssociation()
        // 组词已按旧种类提交完毕，现在才改种类（提交路径按 keyboardKind
        // 分支时读到的必须是组词时的旧种类）
        keyboardKind = kind
        invalidateSnapshot()
        // letterMode 始终跟种类走：密码框里切种类若不更新，下一个
        // 普通框会以旧语言 + 新种类开局（如日语种类下打中文）
        letterMode = target
        searchRestoreLetterMode = null
        if (!mode.isLetterMode) {
            // 切键盘种类保留非字母层：停在 123 / 符号页（含页码）/ 数字盘
            // 不跳回字母层，只换种类与背后记住的字母层
            engine.mode = mode
        } else if (numericPasswordEditor || otpEditor) {
            // 数字密码 / 验证码框切种类仍停数字盘
            mode = InputMode.NUMBER_PAD
            engine.mode = InputMode.NUMBER_PAD
        } else if (forceEnglishEditor) {
            // 密码 / 邮箱框切种类仍停英文层（letterMode 已更新为新种类
            // 的偏好，下一个普通框按新种类开局，本框不被带进中文）
            mode = InputMode.ENGLISH
            engine.mode = InputMode.ENGLISH
        } else {
            mode = target
            engine.mode = target
        }
        clearModifiers()
        notifyStateChanged()
    }

    /**
     * 换引擎种类重建控制器后恢复旧层：宿主在销毁旧控制器前捕获
     * mode / symbolPage / letterMode，新控制器先恢复再 onStartInput(keepLayer=true)，
     * 否则 keepLayer 保留的是新控制器默认字母层，123 / 符号页全丢。
     */
    fun restoreLayer(mode: InputMode, symbolPage: Int, letterMode: InputMode) {
        this.letterMode = if (letterMode.isLetterMode) letterMode else InputMode.ENGLISH
        this.mode = mode
        this.symbolPage = symbolPage.coerceIn(0, 2)
        engine.mode = mode
    }

    /**
     * 剪贴板 / 表情搜索开始：九键中文下临时切英文全键盘，
     * 搜索词能打拼音字母 / 英文，不只九键数字。有组词时不切
     * （切引擎模式会清组词），用户可点中/EN 手动切。
     */
    fun beginSearchKeyboard() {
        if (searchRestoreLetterMode != null) return
        if (keyboardKind != KeyboardKind.T9 || mode != InputMode.CHINESE) return
        if (hasComposition) return
        searchRestoreLetterMode = letterMode
        letterMode = InputMode.ENGLISH
        mode = InputMode.ENGLISH
        engine.mode = InputMode.ENGLISH
        clearModifiers()
        notifyStateChanged()
    }

    /** 搜索结束：恢复搜索前的字母层（用户搜索中手动切过语言则不恢复，见 toggleLanguage） */
    fun endSearchKeyboard() {
        val restore = searchRestoreLetterMode ?: return
        searchRestoreLetterMode = null
        letterMode = restore
        // 搜索中途切到密码 / 邮箱等强制英文框：只恢复偏好，不把当前层拽回中文
        if (!forceEnglishEditor && mode.isLetterMode && mode != restore) {
            mode = restore
            engine.mode = restore
        }
        clearModifiers()
        notifyStateChanged()
    }

    // ------------------------------------------------------------ 按键

    fun onKey(key: KeySpec) {
        // 滑删预览未收尾时任何按键先取消预览恢复文本，再处理按键
        if (slideDeleteSession != null) cancelSlideDelete(notify = false)
        // 一开始打下一个词，联想展示立即让位给引擎候选
        if (key.type == KeyType.CHARACTER || key.type == KeyType.T9_DIGIT ||
            key.type == KeyType.LANGUAGE
        ) {
            associationWords = emptyList()
        }
        when (key.type) {
            KeyType.CHARACTER -> onCharacter(key)
            KeyType.T9_DIGIT -> onT9Digit(key)
            KeyType.SYMBOL -> onLiteral(key.text)
            KeyType.SHIFT -> onShift()
            KeyType.BACKSPACE -> onBackspace()
            KeyType.SPACE -> onSpace()
            KeyType.ENTER -> onEnter()
            KeyType.COMMA -> onLiteral(commaText)
            KeyType.PERIOD -> onLiteral(periodText)
            KeyType.PUNCTUATION -> onLiteral(commaText)
            KeyType.ENTER_NEWLINE -> onEnterNewline()
            KeyType.NOT_IMPLEMENTED -> onHint?.invoke("该功能尚未开发")
            // 语言键：切换底层语言；若当前在字母层则同时切换布局
            KeyType.LANGUAGE -> toggleLanguage()
            KeyType.TO_NUMBERS -> if (!enterExpressionIfRequested()) switchMode(if (numberLikeEditor) InputMode.NUMBER_PAD else InputMode.NUMBER)
            KeyType.TO_LETTERS -> switchMode(effectiveLetterMode)
            KeyType.TO_SYMBOLS -> showSymbolPage(0)
            KeyType.TO_MORE_SYMBOLS -> showSymbolPage(1)
            KeyType.TO_EXTRA_SYMBOLS -> showSymbolPage(2)
            KeyType.TO_MAIN_SYMBOLS -> showSymbolPage(0)
            KeyType.VOICE -> onVoice?.invoke()
            KeyType.RESET -> discardComposition()
        }
    }

    /** 快捷面板（v + 空格）里的「符号」：直接切到常用符号页 */
    fun showSymbols() {
        showSymbolPage(0)
    }

    /** 切换符号页；已经在符号层时只需要刷新，不能再走 [switchMode]（它会在模式相同时直接返回） */
    private fun showSymbolPage(page: Int) {
        symbolPage = page
        if (mode != InputMode.SYMBOL) {
            // 记住是不是从字母层进来的（符号输完自动回弹只认这条路径，数字层进来不回弹）
            symbolFromLetters = mode.isLetterMode
            switchMode(InputMode.SYMBOL)
        } else {
            notifyStateChanged()
        }
    }

    /** 长按退格时由键盘重复调用 */
    fun onKeyRepeat(key: KeySpec) {
        if (key.type == KeyType.BACKSPACE) onBackspace()
    }

    // ------------------------------------------------------------ 删除滑轨

    /**
     * 一次删除滑轨会话（长按删除键出滑轨、左拖预览、松手删除）。
     *
     * 预览原理：待删文字被放进 composing 区并标红 + 删除线，
     * 光标停在预览区起点（即删除点），与参考帧一致：
     * - 待删部分在组词内：预览区 = 保留组词 + 红字组词尾；
     * - 待删超出组词：已上屏尾巴先被「吸收」进预览区
     *   （[absorbed] 记录吸收的原文，取消时原样恢复）；
     * - 松手提交 = 清空预览区（吸收部分随之真正删除），
     *   组词内删除则恢复原组词后逐字退格让引擎同步；
     * - 取消 / 切层 / 键盘隐藏 = 渲染回 0 字，文本一字不差恢复。
     *
     * [committedBefore] 为 null 表示宿主取不到光标前文本（降级）：
     * 不做预览，只按字数在松手时删除。
     */
    private class SlideDeleteSession(
        val composingText: String,
        val committedBefore: String?,
        val maxCount: Int,
    ) {
        var currentCount: Int = 0
        var absorbed: String = ""
        var regionTouched: Boolean = false
        val degraded: Boolean get() = committedBefore == null
    }

    private var slideDeleteSession: SlideDeleteSession? = null

    /** 删除滑轨会话是否进行中（服务 / 视图据此防串扰） */
    val slideDeleteActive: Boolean get() = slideDeleteSession != null

    /**
     * 预览文字样式（红字 + 删除线）。单测 JVM 里 SpannableString 是桩、
     * 构造后文本丢失，故做成可注入（与 [clock] 同套路），测试注入恒等函数。
     */
    internal var slidePreviewStyler: (String, Int) -> CharSequence = { text, deleteStart ->
        if (deleteStart >= text.length) {
            text
        } else {
            SpannableString(text).apply {
                // SPAN_COMPOSING：宿主结束组词时自动摘掉样式，不残留红字删除线
                val flags = Spanned.SPAN_EXCLUSIVE_EXCLUSIVE or Spanned.SPAN_COMPOSING
                setSpan(ForegroundColorSpan(SLIDE_PREVIEW_RED), deleteStart, text.length, flags)
                setSpan(StrikethroughSpan(), deleteStart, text.length, flags)
            }
        }
    }

    /**
     * 长按删除键时开启滑轨会话。
     *
     * @return 拖满滑轨可删的字数（已按光标前实际文本封顶）；
     *   -1 = 不启用滑删（密码 / OTP / 数字敏感框、拆解 / 表达式组词、
     *   有选中文本、光标前无字可删等），调用方回落原长按连删。
     */
    fun beginSlideDelete(): Int {
        slideDeleteSession?.let { return it.maxCount }
        // 密码 / OTP / 数字敏感框不启用：预览会把敏感文本标红展示，
        // 且数字框的逐格回跳语义与整段删除冲突，保留原长按连删
        if (passwordEditor || otpEditor || numberLikeEditor || numericPasswordEditor) return -1
        // 拆解选词 / 表达式 / pending @ 的组词结构复杂，滑删不接管
        if (segmentSelection != null || expression != null || hasPendingAtSign()) return -1
        val connection = inputConnection ?: return -1
        val selected = runCatching { connection.getSelectedText(0) }.getOrNull()
        if (!selected.isNullOrEmpty()) return -1
        val composingText = engine.composing.toString()
        val before = runCatching {
            connection.getTextBeforeCursor(SLIDE_CAPTURE_CHARS, 0)?.toString()
        }.getOrNull()
        associationWords = emptyList()
        invalidateDoubleSpace()
        if (before == null) {
            // 宿主取不到文本：降级按字数删、不预览
            slideDeleteSession = SlideDeleteSession(
                composingText,
                null,
                DeleteSlideMath.MAX_SLIDE_DELETE_COUNT,
            )
            return DeleteSlideMath.MAX_SLIDE_DELETE_COUNT
        }
        // 光标前文本通常包含组词尾巴；不包含时（个别宿主光标在组词起点）
        // 把整段当已上屏，组词单独算，两边尾巴仍是待删序列的后缀
        val committed = if (composingText.isNotEmpty() && before.endsWith(composingText)) {
            before.dropLast(composingText.length)
        } else {
            before
        }
        val available = graphemeCountCapped(committed, DeleteSlideMath.MAX_SLIDE_DELETE_COUNT) +
            graphemeCountCapped(composingText, DeleteSlideMath.MAX_SLIDE_DELETE_COUNT)
        if (available <= 0) return -1
        val maxCount = minOf(DeleteSlideMath.MAX_SLIDE_DELETE_COUNT, available)
        slideDeleteSession = SlideDeleteSession(composingText, committed, maxCount)
        return maxCount
    }

    /**
     * 滑块移动时更新待删字数预览（右滑回即减少，渲染回更短的红字区）。
     *
     * @return 实际生效的待删字数（已按会话上限封顶）
     */
    fun updateSlideDelete(count: Int): Int {
        val session = slideDeleteSession ?: return 0
        val applied = count.coerceIn(0, session.maxCount)
        if (!session.degraded) renderSlidePreview(session, applied)
        session.currentCount = applied
        return applied
    }

    /** 松手：真正删除预览的 [count] 个字（0 = 等同取消，一字不删） */
    fun commitSlideDelete(count: Int) {
        val session = slideDeleteSession ?: return
        val applied = count.coerceIn(0, session.maxCount)
        if (applied <= 0) {
            cancelSlideDelete()
            return
        }
        val connection = inputConnection
        val composingGraphemes =
            graphemeCountCapped(session.composingText, DeleteSlideMath.MAX_SLIDE_DELETE_COUNT)
        if (session.degraded) {
            slideDeleteSession = null
            if (applied <= composingGraphemes) {
                repeat(applied) { dispatch(EngineKey.Backspace) }
            } else {
                if (session.composingText.isNotEmpty()) {
                    engine.reset()
                    connection?.setComposingText("", CURSOR_AT_END)
                    connection?.finishComposingText()
                }
                repeat(applied - composingGraphemes) { deleteBackward() }
            }
        } else {
            renderSlidePreview(session, applied)
            slideDeleteSession = null
            if (applied <= composingGraphemes) {
                // 预览区是「保留组词 + 红字组词尾」：恢复原组词后逐字退格，
                // 引擎状态与宿主文本同步推进，不留残影
                connection?.setComposingText(session.composingText, CURSOR_AT_END)
                repeat(applied) { dispatch(EngineKey.Backspace) }
                if (engine.composing.isEmpty()) connection?.finishComposingText()
            } else {
                // 红字区 = 已吸收的已上屏尾 + 全部组词：清空预览区即完成删除
                connection?.setComposingText("", CURSOR_AT_END)
                connection?.finishComposingText()
                engine.reset()
            }
        }
        directDigitRun = ""
        associationWords = emptyList()
        invalidateDoubleSpace()
        suppressSelectionResetUntil = clock() + SLIDE_SELECTION_GRACE_MS
        notifyStateChanged()
    }

    /**
     * 取消滑删（手势取消 / 切层 / 键盘隐藏 / 滑回原点松手）：
     * 预览渲染回 0 字，吸收的已上屏尾与组词一字不差恢复，不误删。
     */
    fun cancelSlideDelete(notify: Boolean = true) {
        val session = slideDeleteSession ?: return
        slideDeleteSession = null
        if (!session.degraded && session.regionTouched) {
            renderSlidePreview(session, 0)
        }
        suppressSelectionResetUntil = clock() + SLIDE_SELECTION_GRACE_MS
        if (notify) notifyStateChanged()
    }

    /** 把宿主预览区渲染成「待删 [count] 字」的状态（见 [SlideDeleteSession]） */
    private fun renderSlidePreview(session: SlideDeleteSession, count: Int) {
        val connection = inputConnection ?: return
        val committed = session.committedBefore ?: return
        if (count == session.currentCount) return
        val composingGraphemes =
            graphemeCountCapped(session.composingText, DeleteSlideMath.MAX_SLIDE_DELETE_COUNT)
        val composingDelete = minOf(count, composingGraphemes)
        val committedDelete = count - composingDelete
        val keptComposing = session.composingText.dropLast(
            graphemeTailLength(session.composingText, composingDelete),
        )
        val absorbedNew = committed.takeLast(graphemeTailLength(committed, committedDelete))
        val deleteText = absorbedNew + session.composingText.takeLast(
            graphemeTailLength(session.composingText, composingDelete),
        )
        val regionText = keptComposing + deleteText
        // 本次渲染触发的选区回调（commitText 清区间的 -1 等）不能把会话打断
        suppressSelectionResetUntil = clock() + SLIDE_SELECTION_GRACE_MS
        connection.beginBatchEdit()
        try {
            if (absorbedNew != session.absorbed) {
                // 先把上次吸收的已上屏尾恢复成普通文本（commitText 替换整个
                // 预览区），再吸收新的尾巴。两者都是已上屏文本的后缀，
                // 删掉新尾巴的长度即与目标状态精确对齐（变长变短都成立）
                connection.commitText(session.absorbed, CURSOR_AT_END)
                if (absorbedNew.isNotEmpty()) {
                    connection.deleteSurroundingText(absorbedNew.length, 0)
                }
                session.absorbed = absorbedNew
            }
            if (regionText.isEmpty()) {
                connection.setComposingText("", CURSOR_AT_END)
                connection.finishComposingText()
                session.regionTouched = false
            } else {
                connection.setComposingText(
                    slidePreviewStyler(regionText, keptComposing.length),
                    // 有红字时光标停在预览区起点（删除点），与参考帧一致；
                    // 渲染回 0 字时光标回组词末尾
                    if (deleteText.isEmpty()) CURSOR_AT_END else 0,
                )
                session.regionTouched = true
            }
        } finally {
            connection.endBatchEdit()
        }
        session.currentCount = count
    }

    /** [text] 末尾 [count] 个字素簇的 UTF-16 长度（滑删按字素簇计字） */
    private fun graphemeTailLength(text: String, count: Int): Int {
        if (count <= 0 || text.isEmpty()) return 0
        var end = text.length
        var remaining = count
        while (remaining > 0 && end > 0) {
            end -= lastGraphemeLength(text.substring(0, end)).coerceAtLeast(1)
            remaining--
        }
        return text.length - end
    }

    /** [text] 的字素簇数（最多数到 [cap]，滑删封顶后不必数全） */
    private fun graphemeCountCapped(text: String, cap: Int): Int {
        var end = text.length
        var count = 0
        while (end > 0 && count < cap) {
            end -= lastGraphemeLength(text.substring(0, end)).coerceAtLeast(1)
            count++
        }
        return count
    }

    /**
     * 语音等**外部输入**写入前调用：丢弃当前组词（不把拼音当文本上屏）。
     *
     * 只用引擎公开的 reset + InputConnection，不触碰 Rime 内部状态、不销毁会话。
     * 目的：避免“zhongguo + 你好”这类残留。
     */
    fun discardComposition() {
        if (slideDeleteSession != null) cancelSlideDelete(notify = false)
        directDigitRun = ""
        val connection = inputConnection
        val hadComposition = segmentSelection != null || expression != null ||
            engine.composing.isNotEmpty()
        val hadExpression = expression != null
        expression = null
        segmentSelection = null
        segmentCandidates = emptyList()
        lastPickedSegment = null
        reopenedSegmentRestore = null
        // 外部上屏后旧译文失效，通知刷新让译模式按新内容重排
        liveTranslation = null
        lastCommittedTranslation = null
        invalidateSnapshot()
        clearAssociation()
        engine.reset()
        if (hadExpression) {
            mode = effectiveLetterMode
            engine.mode = effectiveLetterMode
        }
        if (hadComposition) {
            connection?.setComposingText("", CURSOR_AT_END)
            connection?.finishComposingText()
        }
        clearModifiers()
        notifyStateChanged()
    }

    fun pickCandidate(index: Int) {
        // 另一根手指点候选时滑删预览先恢复，候选上屏不与预览区打架
        if (slideDeleteSession != null) cancelSlideDelete(notify = false)
        // 按最近一次渲染的快照下标执行，不重建：用户点的是看到的第 N 个
        val actions = if (snapshotCandidates != null) snapshotActions
        else { candidates; snapshotActions }
        invalidateSnapshot()
        // 隐私门兜底：快照若是进邮箱 / 网址 / 密码等框之前渲染的，注入候选
        // 即使被点到也不上屏、不记账（正常路径下它们根本不会展示）。
        // 邮箱域名补全是邮箱框的主场，只认它自己的门；联想认联想门。
        when (val stale = actions.getOrNull(index)) {
            is DisplayAction.Custom, is DisplayAction.Smart,
            is DisplayAction.NumericCustom,
            is DisplayAction.Direct, DisplayAction.LiveTranslation ->
                if (injectedCandidatesBlocked) return

            is DisplayAction.EmailDomain -> if (emailDomainBlocked) return
            is DisplayAction.Association -> if (!associationActive()) return
            else -> Unit
        }
        when (val action = actions.getOrNull(index)) {
            is DisplayAction.Association -> {
                // 英文联想按大厂惯例带一个尾随空格；中文不加
                commitText(if (mode == InputMode.ENGLISH) action.word + " " else action.word)
                noteWordCommitted(action.word)
                clearModifiers()
                notifyStateChanged()
            }

            is DisplayAction.EmailDomain -> {
                clearAssociation()
                commitEmailDomain(action.domain, action.suffixLength)
                clearModifiers()
                notifyStateChanged()
            }

            is DisplayAction.NumericCustom -> {
                // 点选前再核对光标前确是该数字串（跳格/移光标后不误删）
                val connection = inputConnection
                val before = connection?.let {
                    runCatching {
                        it.getTextBeforeCursor(action.code.length, 0)?.toString()
                    }.getOrNull()
                }
                directDigitRun = ""
                if (connection != null && before == action.code) {
                    clearAssociation()
                    runCatching { connection.deleteSurroundingText(action.code.length, 0) }
                    commitText(action.commit)
                }
                clearModifiers()
                notifyStateChanged()
            }

            is DisplayAction.Direct -> commitDirect(action)
            is DisplayAction.Smart -> commitDirect(DisplayAction.Direct(action.commit))
            is DisplayAction.Custom -> commitDirect(DisplayAction.Direct(action.commit))
            is DisplayAction.Engine -> {
                val replaced = engine.composing.length
                applyEngineResult(engine.pickCandidate(action.index), replaced)
                clearModifiers()
                notifyStateChanged()
            }

            DisplayAction.LiveTranslation -> commitLiveTranslation()
            is DisplayAction.Segment -> pickSegmentCandidate(action.index)
            null -> Unit
        }
    }

    /**
     * 上屏译模式的实时译文（回车 / 点候选）。
     *
     * 只替换「这次翻译覆盖的那段原文」：先丢弃正在组词的拼音，
     * 再按 [LiveTranslation.committedChars] 删掉光标前的原文，最后提交译文。
     * 不动当前行以外的内容。
     */
    /**
     * 译模式原文取源（服务调度与控制器上屏共用同一口径，禁止各算一份）：
     * 当前行已上屏 + 组词预计上屏文本。首选预计文本按显示动作取**上屏文本**
     * （自定义 / 智能候选首位取完整 commit，不取截断 display；拆解取整串；
     * 邮箱域名 / 表情 / 译文本身不作原文），判定细节在
     * [com.board.ime.translation.buildLiveTranslationSource]。
     * 回看上限与服务一致（多读 1 字探截断，长行不静默截断）。
     */
    fun liveTranslationSource(): com.board.ime.translation.LiveSourceResult {
        // 译模式隐私门：邮箱 / 网址 / 密码 / 无联想 / 禁止个性化学习框
        // 不读取当前行，更不外发（服务层另有同门拦截，这里兜底取源口径）
        if (injectedCandidatesBlocked) {
            return com.board.ime.translation.LiveSourceResult.None
        }
        val connection = inputConnection
            ?: return com.board.ime.translation.LiveSourceResult.None
        val probe = com.board.ime.translation.LIVE_TRANSLATE_READ_CHARS + 1
        val beforeRaw = runCatching { connection.getTextBeforeCursor(probe, 0) }
            .getOrNull()?.toString()
            ?: return com.board.ime.translation.LiveSourceResult.None
        val truncated = beforeRaw.length > com.board.ime.translation.LIVE_TRANSLATE_READ_CHARS
        var head = beforeRaw.takeLast(com.board.ime.translation.LIVE_TRANSLATE_READ_CHARS)
        val composingText = composing.toString()
        if (composingText.isNotEmpty()) {
            if (!head.endsWith(composingText)) {
                // 组词与编辑器内容对不齐：原文对象不可信，不翻
                return com.board.ime.translation.LiveSourceResult.None
            }
            head = head.dropLast(composingText.length)
        }
        val first = if (hasComposition) candidates.firstOrNull() else null
        val firstAction = if (hasComposition) snapshotActions.firstOrNull() else null
        val (firstText, firstUsable) = when (firstAction) {
            // 自定义 / 智能：commit 是完整上屏文本（display 可能截断 / 只显示首行）
            is DisplayAction.Custom -> firstAction.commit to firstAction.commit.isNotBlank()
            is DisplayAction.Smart -> firstAction.commit to firstAction.commit.isNotBlank()
            // 邮箱域名 / 表情 / 译文本身都不是组词的预计上屏文本
            is DisplayAction.EmailDomain, is DisplayAction.Direct,
            is DisplayAction.NumericCustom,
            is DisplayAction.Association, DisplayAction.LiveTranslation,
            -> null to false
            // 引擎 / 拆解段候选：text 即上屏文本，提示 / 禁用 / 截断显示不可用
            is DisplayAction.Engine, is DisplayAction.Segment, null -> {
                val usable = first != null && first.enabled && !first.isHint &&
                    first.text.isNotBlank() && !first.text.endsWith("…")
                first?.text to usable
            }
        }
        val hasSelection = !runCatching { connection.getSelectedText(0) }
            .getOrNull().isNullOrEmpty()
        return com.board.ime.translation.buildLiveTranslationSource(
            beforeText = head,
            beforeTruncated = truncated,
            composingText = composingText,
            segmentChips = if (segmentActive) segmentChips else null,
            firstCandidateText = firstText,
            firstCandidateUsable = firstUsable,
            hasSelection = hasSelection,
        )
    }

    /** 译文新鲜度：与取源同一口径比对原文**和** committedChars，任一不一致即过期 */
    private fun liveTranslationIsFresh(translation: LiveTranslation): Boolean {
        if (translation.retryAfterDelete) return true
        val now = liveTranslationSource()
        return now is com.board.ime.translation.LiveSourceResult.Source &&
            now.matches(translation.source, translation.committedChars)
    }

    fun commitLiveTranslation(): Boolean {
        val translation = liveTranslation ?: return false
        if (injectedCandidatesBlocked) {
            liveTranslation = null
            notifyStateChanged()
            return false
        }
        val connection = inputConnection ?: return false
        if (!liveTranslationIsFresh(translation)) {
            // 过期译文：只作废，不删字、不上屏
            liveTranslation = null
            notifyStateChanged()
            return false
        }
        liveTranslation = null
        lastCommittedTranslation = translation.commit.substringAfterLast('\n').trim()
        val hadExpression = expression != null
        expression = null
        segmentSelection = null
        segmentCandidates = emptyList()
        lastPickedSegment = null
        reopenedSegmentRestore = null
        clearAssociation()
        engine.reset()
        if (hadExpression) {
            mode = effectiveLetterMode
            engine.mode = effectiveLetterMode
        }
        runCatching {
            connection.setComposingText("", CURSOR_AT_END)
            connection.finishComposingText()
            if (translation.committedChars > 0) {
                connection.deleteSurroundingText(translation.committedChars, 0)
            }
        }.onFailure { Log.w(TAG, "译模式替换原文失败：${it.javaClass.simpleName}") }
        if (!commitText(translation.commit)) {
            // 上屏失败保留译文可重试；原文已删，committedChars 归零防重试再删字
            liveTranslation = translation.copy(committedChars = 0, retryAfterDelete = true)
            notifyStateChanged()
            return false
        }
        clearModifiers()
        notifyStateChanged()
        return true
    }

    /** 直接上屏的候选（日期 / 时间 / 金额 / emoji）：丢弃组词或表达式，再提交文本 */
    private fun commitDirect(action: DisplayAction.Direct) {
        clearAssociation()
        // 快照残留的直接上屏动作可能在拆解态被点到：拆解状态必须
        // 一并退出，否则混合串会在上屏后复活
        segmentSelection = null
        segmentCandidates = emptyList()
        lastPickedSegment = null
        reopenedSegmentRestore = null
        engine.reset()
        inputConnection?.let { connection ->
            connection.setComposingText("", CURSOR_AT_END)
            connection.finishComposingText()
        }
        commitText(action.commit)
        if (!injectedCandidatesBlocked) action.emoji?.let { onEmojiCommitted?.invoke(it) }
        if (expression != null) {
            expression = null
            mode = effectiveLetterMode
            engine.mode = effectiveLetterMode
        }
        clearModifiers()
        notifyStateChanged()
    }

    // ------------------------------------------------------------ 表达式（v + 数字）

    /**
     * 中文下只输入了 `v` 时点 123：不切普通数字层，改为进入表达式模式
     * （`v1+2*3` → 7、`v12345.67` → 金额）。
     */
    private fun enterExpressionIfRequested(): Boolean {
        if (mode != InputMode.CHINESE) return false
        // 邮箱 / 网址等隐私门内智能候选（表达式结果）不展示：不进表达式模式，
        // 否则空格 / 回车会被一个永远没结果的表达式吞掉；123 照常切数字层
        if (injectedCandidatesBlocked) return false
        // 拆解态不进表达式：先按混合串上屏退出拆解，再走普通切层，避免状态叠加
        if (segmentSelection != null) {
            commitSegmentMixed()
            return false
        }
        val composing = engine.composing.toString()
        // 朙月拼音里 `v` 是 `ü` 的键位，speller / translator 的 preedit_format 可能把它
        // 显示成 `ü` 或 `u`；三种都按 v 表达式处理，避免「打了 v 却进不了表达式模式」。
        val isV = composing == "v" || composing == "ü" || composing == "u"
        Log.d(TAG, "enterExpression: mode=$mode composing='$composing' isV=$isV")
        if (!isV) return false
        engine.reset()
        expression = "v"
        mode = InputMode.NUMBER
        engine.mode = InputMode.NUMBER
        inputConnection?.setComposingText("v", CURSOR_AT_END)
        clearModifiers()
        notifyStateChanged()
        return true
    }

    /** 表达式模式下追加字符；只接受数字和四则运算符，`=` 立刻结算 */
    private fun appendExpression(text: String) {
        var current = expression ?: return
        for (char in text) {
            if (char == '=' || char == '＝') {
                // 先把 = 前累积的内容写回，结算失败也不丢刚输入的部分
                expression = current
                inputConnection?.setComposingText(current, CURSOR_AT_END)
                commitExpressionResult()
                return
            }
            val mapped = when (char) {
                '×' -> '*'
                '÷' -> '/'
                '＋' -> '+'
                '－' -> '-'
                '（' -> '('
                '）' -> ')'
                '．' -> '.'
                '％' -> '%'
                else -> char
            }
            // % 与解析器一致放行（50% = 0.5）：表达式层是英文 123 行，
            // % 在行2直达，* = 在 #+= 符号二页（数字↔符号切换不退出表达式）
            val allowed = mapped.isDigit() || mapped in "+-*/().%"
            if (!allowed || current.length >= MAX_EXPRESSION_LENGTH) continue
            current += mapped
        }
        if (current == expression) return
        expression = current
        inputConnection?.setComposingText(current, CURSOR_AT_END)
        notifyStateChanged()
    }

    /**
     * 空格 / 回车 / `=`：提交第一个计算结果。
     * @return 是否已结算；结果无效返回 false 且保留表达式，
     * 调用方（空格 / 回车）据此回落普通行为，不把按键全吞掉
     * （`=` 无效则保留表达式让用户改，不回落）。
     */
    private fun commitExpressionResult(): Boolean {
        val raw = expression ?: return false
        // 隐私门内不结算智能结果（正常路径进不了表达式，这里防状态残留抢键）
        if (injectedCandidatesBlocked) {
            cancelExpression()
            return true
        }
        val suggestion = smartSuggestions(raw).firstOrNull() ?: return false
        expression = null
        clearAssociation()
        inputConnection?.setComposingText("", CURSOR_AT_END)
        inputConnection?.finishComposingText()
        commitText(suggestion.commit)
        mode = effectiveLetterMode
        engine.mode = effectiveLetterMode
        clearModifiers()
        notifyStateChanged()
        return true
    }

    /** 放弃表达式（不把 v1+2 当文本上屏），回到字母层 */
    private fun cancelExpression() {
        if (expression == null) return
        expression = null
        inputConnection?.setComposingText("", CURSOR_AT_END)
        inputConnection?.finishComposingText()
        mode = effectiveLetterMode
        engine.mode = effectiveLetterMode
        clearModifiers()
        notifyStateChanged()
    }

    private fun expressionBackspace() {
        val current = expression ?: return
        if (current.length <= 1) {
            cancelExpression()
            return
        }
        expression = current.dropLast(1)
        inputConnection?.setComposingText(expression.orEmpty(), CURSOR_AT_END)
        notifyStateChanged()
    }

    /** 只输入一个 `v` 再按空格：打开快捷面板（回调未注入时按普通空格处理） */
    private fun openVSpaceToolboxIfRequested(): Boolean {
        val callback = onVSpaceToolbox ?: return false
        if (mode != InputMode.CHINESE || engine.composing.toString() != "v") return false
        engine.reset()
        inputConnection?.setComposingText("", CURSOR_AT_END)
        inputConnection?.finishComposingText()
        clearModifiers()
        callback()
        return true
    }

    /** 点击候选栏里的组词区域：按原样把组词内容上屏 */
    fun commitCompositionAsIs() {
        if (segmentSelection != null) {
            commitSegmentMixed()
            notifyStateChanged()
            return
        }
        if (expression != null) {
            val raw = expression.orEmpty()
            expression = null
            inputConnection?.setComposingText("", CURSOR_AT_END)
            inputConnection?.finishComposingText()
            commitText(raw)
            mode = effectiveLetterMode
            engine.mode = effectiveLetterMode
            clearModifiers()
            notifyStateChanged()
            return
        }
        commitCompositionInternal(preferCandidate = false)
        notifyStateChanged()
    }

    /**
     * 部署 / 方案切换重置 Rime 会话前提交现有组词：分段按混合串、
     * 表达式按原样、普通组词选首选（日语选首选假名），无首选按原样，
     * 不让会话重置把组词吞掉。主线程调用。
     */
    fun commitCompositionForDeploy() {
        if (!hasComposition) return
        if (segmentSelection != null || expression != null) {
            commitCompositionAsIs()
        } else {
            commitCompositionInternal(preferCandidate = true)
            clearAssociation()
            clearModifiers()
            notifyStateChanged()
        }
    }

    /** 光标左右移动（工具栏 / 空格键滑动），delta 为 -1 / +1，steps 为连续移动的字符数 */
    fun moveCursor(delta: Int, steps: Int = 1) {
        if (slideDeleteSession != null) cancelSlideDelete(notify = false)
        directDigitRun = ""
        val connection = inputConnection ?: return
        if (delta == 0 || steps <= 0) return
        // 光标移走后旧组词状态不能复活：分段按混合串上屏，表达式作废，联想断开
        if (segmentSelection != null) commitSegmentMixed()
        if (expression != null) cancelExpression()
        // 普通组词先选首选上屏，不留拼音残留/复活
        if (engine.composing.isNotEmpty()) commitCompositionInternal(preferCandidate = true)
        invalidateDoubleSpace()
        clearAssociation()
        val keyCode = if (delta < 0) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT
        repeat(steps) {
            connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        }
    }

    /**
     * 删除。优先级：
     * 1. 有选中文本 → 删除选中（并结束组词）
     * 2. 引擎组词（拼音 / 英文联想）→ 删除组词
     * 3. 前一个字符
     */
    fun onBackspace() {
        if (slideDeleteSession != null) cancelSlideDelete(notify = false)
        // 联想词正显示时退格直接删字、同时收起联想，不吃首按
        // （旧行为先只收联想，用户以为删了其实没删）。
        associationWords = emptyList()
        invalidateDoubleSpace()
        if (hasPendingAtSign()) {
            // pending @ 退格删 @ 本身：清组词区即可，不吞、不误删 @ 前面的字
            directDigitRun = ""
            engine.reset()
            inputConnection?.setComposingText("", CURSOR_AT_END)
            inputConnection?.finishComposingText()
            notifyStateChanged()
            return
        }
        val selection = segmentSelection
        if (selection != null) {
            // 键盘退格：从输入末尾删（末段已选先恢复拼音，未选删字母）；
            // 段内容已变，重开恢复点作废，不能之后把旧已选文本塞回来
            lastPickedSegment = null
            reopenedSegmentRestore = null
            if (!selection.backspaceFromEnd()) {
                segmentSelection = null
                segmentCandidates = emptyList()
                engine.reset()
                inputConnection?.setComposingText("", CURSOR_AT_END)
                inputConnection?.finishComposingText()
            } else {
                refreshSegmentCandidates()
            }
            notifyStateChanged()
            return
        }
        if (expression != null) {
            expressionBackspace()
            return
        }
        val connection = inputConnection
        val selected = connection?.getSelectedText(0)
        if (connection != null && !selected.isNullOrEmpty()) {
            directDigitRun = ""
            engine.reset()
            connection.commitText("", CURSOR_AT_END)
            clearModifiers()
            notifyStateChanged()
            return
        }

        if (!dispatch(EngineKey.Backspace)) {
            // 数字 / OTP 框光标前为空（本格已空）或分隔符（- 空格 / : 等格式化
            // 分隔）时发 KEYCODE_DEL 键事件，让宿主自己回跳上一格 / 删分隔符
            // 连带处理；deleteSurroundingText 只会删掉分隔符或无事发生，
            // 宿主的多框回跳逻辑根本收不到。普通框不变。
            val beforeChar = if (numberLikeEditor || otpEditor) {
                runCatching {
                    connection?.getTextBeforeCursor(1, 0)?.lastOrNull()
                }.getOrNull()
            } else {
                null
            }
            if ((numberLikeEditor || otpEditor) &&
                (beforeChar == null || !beforeChar.isLetterOrDigit())
            ) {
                directDigitRun = ""
                connection?.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
                connection?.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL))
            } else {
                // 直上数字退格：影子串同步删末位（宿主跳格后核对不过会自动失效）
                if (directDigitRun.isNotEmpty() && engine.composing.isEmpty()) {
                    directDigitRun = directDigitRun.dropLast(1)
                }
                deleteBackward()
            }
        }
        notifyStateChanged()
    }

    // ------------------------------------------------------------ 删除键上滑菜单

    /** 上滑菜单可用判定：敏感框（密码 / OTP / 数字）禁用，防整段误删 */
    fun canClearAroundCursor(): Boolean =
        !(passwordEditor || otpEditor || numberLikeEditor || numericPasswordEditor)

    /**
     * 上滑菜单执行：清空光标前 / 光标后 / 全部。
     * - 选区：先删选区，再按范围删两侧（全部 = 选区 + 两侧全清）；
     * - 组词（拼音 / 拆解 / 表达式 / pending @）：属光标前内容，
     *   清光标前 / 全部时连组词一起清；只清光标后不惊动组词；
     * - 敏感框直接拒绝（双保险，菜单本不应打开）。
     */
    fun clearAroundCursor(action: com.board.ime.ui.DeleteMenuAction) {
        if (!canClearAroundCursor()) return
        val connection = inputConnection ?: return
        if (slideDeleteSession != null) cancelSlideDelete(notify = false)
        associationWords = emptyList()
        invalidateDoubleSpace()
        directDigitRun = ""
        val clearBefore = action != com.board.ime.ui.DeleteMenuAction.CLEAR_AFTER
        val clearAfter = action != com.board.ime.ui.DeleteMenuAction.CLEAR_BEFORE
        connection.beginBatchEdit()
        try {
            val selected = runCatching { connection.getSelectedText(0) }.getOrNull()
            if (!selected.isNullOrEmpty()) {
                connection.commitText("", CURSOR_AT_END)
            }
            if (clearBefore) {
                // 组词区清空（拆解 / 表达式 / pending @ 一并复位）
                segmentSelection = null
                segmentCandidates = emptyList()
                lastPickedSegment = null
                reopenedSegmentRestore = null
                expression = null
                engine.reset()
                connection.setComposingText("", CURSOR_AT_END)
                connection.finishComposingText()
                clearSide(before = true)
            }
            if (clearAfter) {
                clearSide(before = false)
            }
        } finally {
            connection.endBatchEdit()
        }
        clearModifiers()
        suppressSelectionResetUntil = clock() + SLIDE_SELECTION_GRACE_MS
        notifyStateChanged()
    }

    /** 整侧清空：分块 deleteSurroundingText 直到该侧取不到字（宿主钳制也兜底） */
    private fun clearSide(before: Boolean) {
        val connection = inputConnection ?: return
        repeat(CLEAR_SIDE_MAX_ROUNDS) {
            val probe = runCatching {
                if (before) {
                    connection.getTextBeforeCursor(1, 0)
                } else {
                    connection.getTextAfterCursor(1, 0)
                }
            }.getOrNull()
            // 取不到文本（null）时盲删一大块后结束，不无限循环
            if (probe == null) {
                if (before) {
                    connection.deleteSurroundingText(CLEAR_SIDE_CHUNK, 0)
                } else {
                    connection.deleteSurroundingText(0, CLEAR_SIDE_CHUNK)
                }
                return
            }
            if (probe.isEmpty()) return
            val deleted = if (before) {
                connection.deleteSurroundingText(CLEAR_SIDE_CHUNK, 0)
            } else {
                connection.deleteSurroundingText(0, CLEAR_SIDE_CHUNK)
            }
            if (!deleted) return
        }
    }

    /**
     * 展开面板返回图标：
     * - 已选中拆解段（拆解态）：重新选该段的候选——刚选过字的段恢复为
     *   拼音并重新展示它的单个候选；
     * - 未选中拆解段：从输入字母末尾开始删除（与键盘退格一致）。
     * 长按清空整串组词（[clearExpandedComposition]）。
     */
    fun expandedBackspace() {
        associationWords = emptyList()
        val selection = segmentSelection
        if (selection == null) {
            onBackspace()
            return
        }
        val picked = lastPickedSegment
        lastPickedSegment = null
        if (picked != null && selection.segments.getOrNull(picked)?.isChosen == true) {
            // 刚选过段：重选该段；再点该段可恢复原已选文本（与点按重开一致）
            reopenedSegmentRestore = picked to selection.segments[picked].chosen.orEmpty()
            selection.reopenSegment(picked)
            refreshSegmentCandidates()
            notifyStateChanged()
        } else {
            // 没选过段：从输入末尾删（与键盘退格一致），不许原地打转
            onBackspace()
        }
    }

    /** 展开面板退格长按：清空整串组词。 */
    fun clearExpandedComposition() {
        associationWords = emptyList()
        segmentSelection = null
        segmentCandidates = emptyList()
        lastPickedSegment = null
        reopenedSegmentRestore = null
        val hadExpression = expression != null
        expression = null
        engine.reset()
        if (hadExpression) {
            mode = effectiveLetterMode
            engine.mode = effectiveLetterMode
        }
        inputConnection?.setComposingText("", CURSOR_AT_END)
        inputConnection?.finishComposingText()
        notifyStateChanged()
    }

    /** 点展开面板音节段：进入拆解选词（或在拆解态切换焦点段）。 */
    fun onSegmentTap(index: Int) {
        // 拆解是基本选词：只有密码框不展示；无联想/禁止个性化照常拆解
        // （段学习由引擎学习门拦截，见 learnCandidate/learnWholeWord）
        if (passwordEditor) return
        if (mode != InputMode.CHINESE || keyboardKind == KeyboardKind.T9 ||
            segmentSelectionSupported?.invoke() == false
        ) return
        lastPickedSegment = null
        val existing = segmentSelection
        if (existing != null) {
            val restore = reopenedSegmentRestore
            when {
                // 刚重开的段再点一次：恢复原已选文本，不必重选
                restore != null && restore.first == index &&
                    existing.segments.getOrNull(index)?.isChosen != true -> {
                    existing.applyChoice(restore.second, 1)
                    reopenedSegmentRestore = null
                    if (existing.isComplete) {
                        val text = existing.committedText()
                        segmentSelection = null
                        segmentCandidates = emptyList()
                        engine.reset()
                        inputConnection?.setComposingText("", CURSOR_AT_END)
                        inputConnection?.finishComposingText()
                        commitWithSpacing(text, 0)
                        notifyStateChanged()
                        return
                    }
                }
                existing.segments.getOrNull(index)?.isChosen == true -> {
                    reopenedSegmentRestore =
                        index to existing.segments[index].chosen.orEmpty()
                    existing.reopenSegment(index)
                }
                else -> existing.focusSegment(index)
            }
            refreshSegmentCandidates()
            notifyStateChanged()
            return
        }
        val syllables = engine.composing.toString()
            .split(' ', '\'').filter { it.isNotEmpty() }
        // 按展开后段数判定：单 token busi 展开 bu|si 也可拆解；
        // index 是展开面板 chip 下标（展开序），与 SegmentSelection 焦点同序
        if (SegmentSelection.expand(syllables).size < 2) return
        // 新拆解会话：上一会话的重开恢复点绝不带进来
        reopenedSegmentRestore = null
        segmentSelection = SegmentSelection(syllables, index)
        refreshSegmentCandidates()
        notifyStateChanged()
    }

    /** 长按音节段：与下一段合并 / 拆回单音节（切分调整）。 */
    fun onSegmentMergeToggle(index: Int) {
        lastPickedSegment = null
        // 合并 / 拆分改变段下标，旧恢复点失效
        reopenedSegmentRestore = null
        if (keyboardKind == KeyboardKind.T9) return
        val selection = segmentSelection ?: run {
            // 第一次长按就直接进入拆解并合并，不要求长按两次
            onSegmentTap(index)
            segmentSelection?.let {
                it.toggleMerge(index)
                refreshSegmentCandidates()
                notifyStateChanged()
            }
            return
        }
        selection.toggleMerge(index)
        refreshSegmentCandidates()
        notifyStateChanged()
    }

    /**
     * 收起展开格即退出拆解（状态可见性二选一：退出而非保留音节条）。
     * 无已选段时把拼音喂回引擎恢复普通组词；有已选段时按混合串上屏，
     * 避免收起后焦点不可见却仍生效。
     */
    fun exitSegmentSelectionOnCollapse() {
        val selection = segmentSelection ?: return
        if (selection.segments.any { it.isChosen }) {
            commitSegmentMixed()
        } else {
            // 按音节重喂走 SegmentSelection.refeedPinyin：ü 还原 v、
            // 音节间保留隔音符、连续残段内部不加（sb'an 会把简拼
            // 拆散，旧实现直接 join("'") 正是这个错）
            val raw = selection.refeedPinyin()
            segmentSelection = null
            segmentCandidates = emptyList()
            lastPickedSegment = null
            reopenedSegmentRestore = null
            engine.reset()
            raw.forEach { engine.handleKey(EngineKey.Letter(it)) }
            inputConnection?.setComposingText(engine.composing, CURSOR_AT_END)
        }
        invalidateSnapshot()
        notifyStateChanged()
    }

    /** 按焦点段重新查询候选，并把混合串写回组词区。 */
    private fun refreshSegmentCandidates() {
        val selection = segmentSelection ?: return
        val queried = engine.queryCandidates(selection.queryPinyin())
        segmentCandidates = selection.matchCandidates(queried)
        inputConnection?.setComposingText(selection.displayText(), CURSOR_AT_END)
    }

    /** 拆解态整串按混合串上屏（已选汉字 + 未选拼音字母），退出拆解态。 */
    private fun commitSegmentMixed() {
        val selection = segmentSelection ?: return
        val text = selection.segments.joinToString("") {
            it.chosen ?: it.pinyin
        }
        segmentSelection = null
        segmentCandidates = emptyList()
        lastPickedSegment = null
        reopenedSegmentRestore = null
        engine.reset()
        inputConnection?.setComposingText("", CURSOR_AT_END)
        inputConnection?.finishComposingText()
        if (text.isNotEmpty()) commitWithSpacing(text, 0)
    }

    private fun pickSegmentCandidate(index: Int) {
        val selection = segmentSelection ?: return
        val (candidate, consume) = segmentCandidates.getOrNull(index) ?: return
        // 已作出新选择，重开恢复点作废（整串完成退出时更不能跨会话残留）
        reopenedSegmentRestore = null
        // 学习权重：对查询候选执行 select（提交文本丢弃，随后按新焦点重查）
        val engineIndex = engine.candidates().indexOfFirst {
            it.text == candidate.text && it.code == candidate.code
        }
        if (engineIndex >= 0) engine.learnCandidate(engineIndex)
        lastPickedSegment = selection.focus
        selection.applyChoice(candidate.text, consume)
        if (selection.isComplete) {
            val text = selection.committedText()
            // 整串学习记账：下次整串输入该长词可提前（单段学习已在上面记）
            engine.learnWholeWord(text, selection.segments.joinToString("") { it.pinyin })
            segmentSelection = null
            segmentCandidates = emptyList()
            lastPickedSegment = null
            engine.reset()
            inputConnection?.setComposingText("", CURSOR_AT_END)
            inputConnection?.finishComposingText()
            commitWithSpacing(text, 0)
            // 展开格还没收起：联想不填进展开格防误触（上下文保留，收起后正常联想）
            associationWords = emptyList()
        } else {
            refreshSegmentCandidates()
        }
        clearModifiers()
        notifyStateChanged()
    }

    /** 当前显示首位的动作（按渲染快照判定，无快照时才构建） */
    private fun leadingAction(): DisplayAction? {
        val actions = if (snapshotCandidates != null) snapshotActions
        else { candidates; snapshotActions }
        return actions.firstOrNull()
    }

    /**
     * 候选栏首位是自定义词 / 邮箱域名时，空格 / 回车选它（与显示一致），
     * 而不是派发引擎空格选引擎首选。返回 true 表示已处理。
     *
     * [allowAssociation] / [allowSmart] 按入口区分：联想词不许抢占回车发送，
     * 智能候选首位只在空格（及切层提交）时可选，回车仍走编辑器动作。
     */
    private fun pickLeadingInjectedCandidate(
        allowAssociation: Boolean = true,
        allowSmart: Boolean = false,
    ): Boolean {
        val action = leadingAction() ?: return false
        // 隐私门内注入候选不抢空格 / 回车 / 切层提交（快照残留也一样）；
        // 邮箱域名补全在邮箱框仍可首位选中，只认它自己的门
        val pick = when (action) {
            is DisplayAction.Custom, DisplayAction.LiveTranslation ->
                !injectedCandidatesBlocked

            is DisplayAction.EmailDomain -> !emailDomainBlocked
            is DisplayAction.Association -> allowAssociation && associationActive()
            is DisplayAction.Smart -> allowSmart && !injectedCandidatesBlocked
            is DisplayAction.Engine, is DisplayAction.Direct,
            is DisplayAction.NumericCustom,
            is DisplayAction.Segment -> false
        }
        if (!pick) return false
        pickCandidate(0)
        return true
    }

    /**
     * 双击空格补句号（英文「. 」/ 中文「。」）：满足条件并完成时返回 true。
     * 联想词正显示时也要先问它——刚上屏词 + 空格后紧接着的空格是句号，
     * 不是选联想词。
     */
    private fun tryDoubleSpacePeriodIfEligible(): Boolean {
        if (hasComposition || passwordEditor || emailOrUrlEditor ||
            doubleSpacePeriod?.invoke() != true
        ) {
            return false
        }
        val now = clock()
        val done = when (mode) {
            InputMode.ENGLISH ->
                now - lastPlainSpaceAt <= DOUBLE_SPACE_WINDOW_MS && tryDoubleSpacePeriod()
            InputMode.CHINESE -> tryChineseDoubleSpacePeriod(now)
            else -> false
        }
        if (!done) return false
        lastPlainSpaceAt = 0L
        lastCandidatePickSpaceAt = 0L
        clearAssociation()
        notifyStateChanged()
        return true
    }

    fun onSpace() {
        // 空格断开数字串（数字自定义词不抢空格，数字已在屏上）
        directDigitRun = ""
        if (segmentSelection != null) {
            if (segmentCandidates.isNotEmpty()) {
                pickSegmentCandidate(0)
            } else {
                commitSegmentMixed()
                notifyStateChanged()
            }
            return
        }
        if (expression != null) {
            if (commitExpressionResult()) return
            // 表达式无效：作废表达式，空格回落普通行为（插入空格），不全吞
            cancelExpression()
        }
        if (hasPendingAtSign()) {
            // pending @ + 空格：优先选首选域名候选，否则 @ 原样上屏再落空格，
            // 不能走引擎空格把 Rime 里的 @ 清掉只剩空格
            if (pickLeadingInjectedCandidate(allowSmart = true)) return
            commitPendingAtSign()
            commitText(" ")
            lastPlainSpaceAt = clock()
            notifyStateChanged()
            return
        }
        if (openVSpaceToolboxIfRequested()) {
            notifyStateChanged()
            return
        }
        // 联想词首位时先判双击空格句号，不被联想抢占；智能候选首位空格可选
        if (leadingAction() is DisplayAction.Association &&
            tryDoubleSpacePeriodIfEligible()
        ) {
            return
        }
        if (pickLeadingInjectedCandidate(allowSmart = true)) return
        if (tryDoubleSpacePeriodIfEligible()) return
        val hadComposition = hasComposition
        // 无组词且无联想门（密码/邮箱/网址/OTP 等直上语境）：空格就是普通空格，
        // 不派发引擎——引擎残留状态可能把空格误作选词（邮箱框空格选出汉字候选）
        if (!hadComposition && !suggestionsEnabled) {
            commitText(" ")
        } else if (!dispatch(EngineKey.Space)) commitText(" ")
        if (!hasComposition) {
            lastPlainSpaceAt = clock()
            // 空格选词上屏：这个空格没有落在文本里，单独记时供中文双击空格补「。」
            if (hadComposition) lastCandidatePickSpaceAt = lastPlainSpaceAt
        }
        if (mode == InputMode.ENGLISH && !hasComposition) refreshEnglishAssociation()
        notifyStateChanged()
    }

    /**
     * 英文空格结尾一个词后的联想：引擎补全上屏已走 [noteWordCommitted] 时不重复处理；
     * 逐字母直接上屏（无补全）时，从光标前读回刚完成的词来学习并预测。
     */
    private fun refreshEnglishAssociation() {
        if (!associationActive() || associationWords.isNotEmpty()) return
        val store = associationStore ?: return
        val connection = inputConnection ?: return
        val before = runCatching { connection.getTextBeforeCursor(24, 0) }.getOrNull() ?: return
        val trimmed = before.toString().trimEnd()
        // 句末标点后不联想（跨句），只认「词 + 空格」结尾
        if (trimmed.isEmpty() || !trimmed.last().isLetter()) {
            clearAssociation()
            return
        }
        val word = trimmed.takeLastWhile { it.isLetter() || it == '\'' }
        if (word.length < 2 || word.length > 6) {
            associationWords = emptyList()
            return
        }
        val prev = lastAssociatedToken
        if (prev != null && prev != word) store.learn(prev, word)
        lastAssociatedToken = word
        associationWords = store.predict(word)
    }

    /** 中文双击空格补「。」：满足任一情形并完成替换 / 补写时返回 true */
    private fun tryChineseDoubleSpacePeriod(now: Long): Boolean {
        val connection = inputConnection ?: return false
        // 情形一：光标前是「汉字 / 字母 / 数字 + 一个空格」，且这个空格刚打出不久
        if (now - lastPlainSpaceAt <= DOUBLE_SPACE_WINDOW_MS) {
            val before = runCatching { connection.getTextBeforeCursor(2, 0) }.getOrNull()
            if (before != null && before.length == 2 && before[1] == ' ' && before[0].isLetterOrDigit()) {
                connection.deleteSurroundingText(1, 0)
                connection.commitText("。", CURSOR_AT_END)
                return true
            }
        }
        // 情形二：上一次空格刚选了词（末尾没有空格），紧接着再按空格
        if (lastCandidatePickSpaceAt > 0 && now - lastCandidatePickSpaceAt <= DOUBLE_SPACE_WINDOW_MS) {
            val before = runCatching { connection.getTextBeforeCursor(1, 0) }.getOrNull()
            if (before != null && before.length == 1 && before[0].isLetterOrDigit()) {
                connection.commitText("。", CURSOR_AT_END)
                return true
            }
        }
        return false
    }

    /** 光标前是「字母/数字 + 单个空格」时，把空格替换成「. 」；不满足条件返回 false */
    private fun tryDoubleSpacePeriod(): Boolean {
        val connection = inputConnection ?: return false
        val before = runCatching { connection.getTextBeforeCursor(2, 0) }.getOrNull() ?: return false
        if (before.length < 2) return false
        val last = before[before.length - 1]
        val prev = before[before.length - 2]
        if (last != ' ' || !(prev.isLetterOrDigit())) return false
        connection.deleteSurroundingText(1, 0)
        connection.commitText(". ", CURSOR_AT_END)
        return true
    }

    /**
     * 英文句首自动大写：光标前为空、或以「. / ! / ? + 空格」结尾时点亮一次性 Shift；
     * 语境不再是句首时，只熄灭由自动大写点亮的那次 Shift（用户手动点的 Shift 不动）。
     * 只在英文模式、无组词、非密码 / 邮箱 / 网址框、且输入框声明了句首大写时生效。
     */
    private fun refreshAutoCapitalization() {
        if (autoCapitalize?.invoke() != true) {
            if (shiftFromAutoCap) {
                shiftFromAutoCap = false
                if (!capsLock) shiftActive = false
            }
            return
        }
        val info = editorInfo
        val capSentences = info != null &&
            (info.inputType and InputType.TYPE_MASK_CLASS) == InputType.TYPE_CLASS_TEXT &&
            info.inputType and InputType.TYPE_TEXT_FLAG_CAP_SENTENCES != 0
        if (mode != InputMode.ENGLISH || passwordEditor || emailOrUrlEditor ||
            !capSentences || capsLock
        ) {
            if (shiftFromAutoCap) {
                shiftFromAutoCap = false
                shiftActive = false
            }
            return
        }
        val connection = inputConnection ?: return
        val before = runCatching { connection.getTextBeforeCursor(24, 0) }.getOrNull() ?: return
        val raw = before.toString()
        val core = raw.trimEnd()
        // 句首 = 字段为空 / 只有空白 / 句末标点后跟了空白（空格或换行）
        val sentenceStart = core.isEmpty() ||
            (core.last() in ".!?" && raw.length > core.length)
        // 跨句残留修复：不在句首就清禁用标记（组词中也清，下一句恢复自动大写）
        if (!sentenceStart) autoCapDismissed = false
        if (hasComposition) {
            if (shiftFromAutoCap) { shiftFromAutoCap = false; shiftActive = false }
            return
        }
        if (sentenceStart && !shiftActive && !autoCapDismissed) {
            shiftActive = true
            shiftFromAutoCap = true
        } else if (!sentenceStart && shiftFromAutoCap) {
            shiftFromAutoCap = false
            shiftActive = false
        }
    }

    fun onEnter() {
        directDigitRun = ""
        if (segmentSelection != null) {
            commitSegmentMixed()
            notifyStateChanged()
            return
        }
        if (expression != null) {
            if (commitExpressionResult()) return
            // 表达式无效：作废表达式，回车回落普通行为（动作 / 换行），不全吞
            cancelExpression()
        }
        // 联想 / 智能首位不抢占回车：发送 / 搜索等编辑器动作优先；
        // pending @ 首位是域名 / 自定义候选时按现有逻辑先选候选
        if (pickLeadingInjectedCandidate(allowAssociation = false)) return
        if (hasPendingAtSign()) {
            // pending @ 先定版上屏，再执行编辑器动作（不能走引擎回车把 @ 清掉）
            commitPendingAtSign()
        } else if (hasComposition) {
            // 有组词时回车只确认组词（原样上屏），不执行 editor action：
            // 拼音还没定版就发送 / 搜索是误触发，用户再按一次回车才执行动作
            dispatch(EngineKey.Enter)
            clearAssociation()
            notifyStateChanged()
            return
        }
        clearAssociation()
        if (!performEditorAction()) {
            // 无组词、无 editor action（或动作未被处理）：补发 KEYCODE_ENTER
            // 让宿主按自己的语义处理（多行换行 / 单行跳下一项 / 表单提交）；
            // 多行框连键事件都发不出去时再直接提交换行兜底。
            val connection = inputConnection
            val sent = connection != null &&
                connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)) &&
                connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
            if (!sent && isMultilineEditor()) commitText("\n")
        }
        notifyStateChanged()
    }

    /** 当前编辑框是否为多行文本（决定回车无动作时是否插入换行） */
    private fun isMultilineEditor(): Boolean {
        val info = editorInfo ?: return false
        return (info.inputType and InputType.TYPE_MASK_CLASS) == InputType.TYPE_CLASS_TEXT &&
            info.inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE != 0
    }

    /**
     * 只插入换行：先把未完成的组词按原样上屏，再提交一个换行。
     * 入口：长按回车键、数字 / 符号层底部的「换行」键。
     */
    fun onEnterNewline() {
        if (segmentSelection != null) {
            commitSegmentMixed()
        } else if (expression != null) {
            commitExpressionResult()
            if (expression != null) cancelExpression()
            // 表达式无效也照样换行，不吞这次回车
            clearAssociation()
            commitText("\n")
            notifyStateChanged()
            return
        } else if (pickLeadingInjectedCandidate(allowAssociation = false)) {
            // 首位自定义/邮箱/译文先上屏，再换行（联想不抢占换行）
        } else if (hasPendingAtSign()) {
            // pending @ 先定版再换行，不能走引擎回车把 @ 清掉
            commitPendingAtSign()
        } else {
            dispatch(EngineKey.Enter)
        }
        clearAssociation()
        commitText("\n")
        notifyStateChanged()
    }

    /**
     * 字母键按住下滑的快捷操作：
     * z = 全选、x = 剪切、c = 复制、v = 粘贴最新剪贴板内容。
     *
     * 剪切 / 复制交给编辑器自己的上下文菜单动作，选区语义与 App 保持一致；
     * 粘贴直接读取系统剪贴板并上屏（超长文本会分块提交）。
     */
    /** 第一行字母键上滑：直接上屏键面右上角的数字副标签（q→1 … p→0），中英文一致 */
    fun onLetterSwipeUpDigit(digit: String) {
        if (digit.isEmpty()) return
        if (segmentSelection != null) {
            // 分段态先按混合串上屏退出，不能对焦点段查询组词下手
            commitSegmentMixed()
        } else if (expression != null) {
            appendExpression(digit)
            return
        } else if (hasComposition) {
            // 有组词先选首选上屏，不原样上屏拼音
            commitCompositionInternal(preferCandidate = true)
        }
        clearAssociation()
        commitText(digit)
        notifyStateChanged()
    }

    /** 第二行字母键上滑标点：走与标点键相同的上屏路径（引擎确认组词 + 全半角处理） */
    fun onLetterSwipeUpPunctuation(punctuation: String) {
        val value = when (mode) {
            // 显示与上屏共用 KeyboardLayouts 映射（英文半角 / 日语 ，→、 、→・）
            InputMode.ENGLISH, InputMode.JAPANESE -> punctuation.map { ch ->
                com.board.ime.keyboard.KeyboardLayouts.secondRowPunctFor(
                    ch,
                    english = mode == InputMode.ENGLISH,
                    japanese = mode == InputMode.JAPANESE,
                )
            }.joinToString("")
            else -> {
                // 中文数字语境（IP / 版本号 / 金额 / 时间）：光标前是数字且
                // 无组词时上滑 。，：； 转半角 ./,:;，非数字保持全角。
                // 有组词时光标前读到的是拼音，不误转。
                val beforeDigit = !hasComposition && runCatching {
                    inputConnection?.getTextBeforeCursor(1, 0)?.lastOrNull()?.isDigit()
                }.getOrNull() == true
                if (beforeDigit) {
                    punctuation.map { ch ->
                        com.board.ime.keyboard.KeyboardLayouts.HALF_WIDTH_PUNCT[ch] ?: ch
                    }.joinToString("")
                } else {
                    punctuation
                }
            }
        }
        onLiteral(value)
    }

    fun onLetterSwipeDown(letter: String) {
        val connection = inputConnection ?: return
        val action = letter.lowercase()
        // 先结束分段 / 表达式 / 组词，避免操作到 composing 区域、状态事后复活
        if (action !in setOf("z", "x", "c", "v")) return
        if (segmentSelection != null) {
            commitSegmentMixed()
        } else if (expression != null) {
            cancelExpression()
        } else if (hasComposition) {
            // 先选首选上屏，不把原始拼音写进文档再执行快捷操作
            commitCompositionInternal(preferCandidate = true)
        }
        clearAssociation()
        when (action) {
            "z" -> connection.performContextMenuAction(android.R.id.selectAll)
            "x", "c" -> {
                val menuAction = if (action == "x") android.R.id.cut else android.R.id.copy
                if (!connection.performContextMenuAction(menuAction)) {
                    onHint?.invoke("没有选中文字")
                }
            }

            "v" -> {
                val text = clipboardText?.invoke()?.toString().orEmpty()
                if (text.isEmpty()) onHint?.invoke("剪贴板为空") else pasteText(text)
            }

            else -> return
        }
        clearModifiers()
        notifyStateChanged()
    }

    /** 「，。」键上滑 / 长按：句号（中文 / 日语「。」/ 英文「.」） */
    fun onPunctuationPeriod() {
        onLiteral(periodText)
        notifyStateChanged()
    }

    /**
     * 数字 / 符号层 @ 还在引擎组词里（custom_phrase 候选态）时，接着打
     * 数字 / 符号会走拉丁路径并把编辑区组词替换掉，@ 就丢了。
     * 先把 @ 原样上屏，再处理下一个键；中文层 @gm 可能命中自定义编码，不动。
     */
    /** 数字 / 符号层 @ 还在引擎组词里待定版（见 [commitPendingAtSign]） */
    private fun hasPendingAtSign(): Boolean {
        if (mode != InputMode.NUMBER && mode != InputMode.NUMBER_PAD &&
            mode != InputMode.SYMBOL
        ) {
            return false
        }
        val composingText = engine.composing.toString()
        return composingText == "@" || composingText == "＠"
    }

    private fun commitPendingAtSign() {
        if (hasPendingAtSign()) {
            commitCompositionInternal(preferCandidate = false)
        }
    }

    /**
     * 逐字直上屏（数字 / 无联想框英文字母共用）：只套前导自动空格
     * （汉字后首字「第 5」「你好 a」），不套尾随（逐字套会把每字都隔开）；
     * 敏感框（数字类 / 密码 / 邮箱 / OTP）连前导也不套，防污染。
     * @return 实际补的前导空格（"" = 没补），失败返回 null
     */
    private fun commitDirectChar(text: String): String? {
        val connection = inputConnection ?: return null
        clearAssociation()
        invalidateDoubleSpace()
        val config = if (autoSpaceAllowed) autoSpace?.invoke() else null
        val leading = if (config?.enabled == true &&
            config.needsSpace(charBefore(connection, 0), text[0])
        ) {
            " "
        } else {
            ""
        }
        if (!commitValue(connection, leading + text)) return null
        return leading
    }

    /**
     * 数字逐字直上屏。影子数字串只在注入门开时追踪，
     * 供数字自定义词候选；补了前导空格则不追踪（点选删除长度对不齐）。
     */
    private fun commitDirectDigit(digit: String) {
        val leading = commitDirectChar(digit)
        if (leading == null) {
            directDigitRun = ""
            return
        }
        directDigitRun = when {
            leading.isNotEmpty() || injectedCandidatesBlocked -> ""
            directDigitRun.length >= MAX_DIRECT_DIGIT_RUN -> ""
            else -> directDigitRun + digit
        }
    }

    private fun onCharacter(key: KeySpec) {
        val text = key.text ?: return
        commitPendingAtSign()
        val selection = segmentSelection
        if (selection != null) {
            lastPickedSegment = null
            reopenedSegmentRestore = null
            selection.appendLetter(text[0].lowercaseChar())
            refreshSegmentCandidates()
            notifyStateChanged()
            return
        }
        if (expression != null) {
            appendExpression(text)
            return
        }
        // 数字层逐字直上屏，不进 composing：多框验证码宿主只监听定版文本
        // 跳格时，组词会把整串堆在第一格。引擎里还有残留组词（@ 已在上面
        // 提交）时不直上，避免组词与直上文本交错。
        if ((mode == InputMode.NUMBER || mode == InputMode.NUMBER_PAD) &&
            text.length == 1 && text[0].isDigit() && engine.composing.isEmpty()
        ) {
            commitDirectDigit(text)
            notifyStateChanged()
            return
        }
        // 无联想门（密码 / 邮箱 / 网址 / NO_SUGGESTIONS / OTP / 禁止个性化学习）
        // 英文字母逐字直上屏不进 composing：混合验证码分格、密码强度、
        // 邮箱校验都只监听定版文本，组词会把整串堆住不触发。
        // 只认英文层——中文拼音 / 日语罗马字组词不受影响（NO_SUGGESTIONS
        // 搜索框照常打中文）；联想开时保持组词纠错。
        // 大小写走 Shift / CapsLock / 自动大写点亮的一次性 Shift，与组词路径一致；
        // 撇号走 onLiteral 直上（don't 逐字成形，不截断）。
        if (mode == InputMode.ENGLISH && !suggestionsEnabled &&
            text.length == 1 && text[0] in 'a'..'z' && engine.composing.isEmpty()
        ) {
            directDigitRun = ""
            val output = if (shiftActive || capsLock) text.uppercase() else text
            commitDirectChar(output)
            if (shiftActive && !capsLock) {
                shiftActive = false
                shiftFromAutoCap = false
            }
            notifyStateChanged()
            return
        }
        directDigitRun = ""
        val output = if (shiftActive || capsLock) text.uppercase() else text
        applyEngineResult(engine.handleKey(EngineKey.Letter(output[0])))
        if (shiftActive && !capsLock) {
            shiftActive = false
            shiftFromAutoCap = false
        }
        notifyStateChanged()
    }

    /** 九键数字键：2–9 走 T9 拼音引擎；「1」为分词键（对齐大厂九键） */
    private fun onT9Digit(key: KeySpec) {
        val text = key.text ?: return
        if (segmentSelection != null) commitSegmentMixed()
        if (text == "1") {
            onT9Segment()
            return
        }
        if (expression != null) {
            appendExpression(text)
            return
        }
        applyEngineResult(engine.handleKey(EngineKey.Digit(text[0])))
        notifyStateChanged()
    }

    /**
     * 「1」分词：正在组词且已有候选时，把首选词上屏、剩余音节继续组词。
     * 无组词时不再隐藏地进符号页（与底行「符」重复、标签还撒谎），
     * 只提示先输入拼音。
     */
    private fun onT9Segment() {
        val composingLen = engine.composing.length
        if (composingLen > 0 && engine.candidates().isNotEmpty()) {
            applyEngineResult(engine.pickCandidate(0), composingLen)
        } else {
            onHint?.invoke("先输入拼音再分词")
        }
        notifyStateChanged()
    }

    /** 逗号：中文「，」/ 日语「、」/ 其它「,」 */
    private val commaText: String
        get() = when (effectiveLetterMode) {
            InputMode.CHINESE -> "，"
            InputMode.JAPANESE -> "、"
            else -> ","
        }

    /** 句号：中文 / 日语「。」/ 其它「.」 */
    private val periodText: String
        get() = when (effectiveLetterMode) {
            InputMode.CHINESE, InputMode.JAPANESE -> "。"
            else -> "."
        }

    /** 符号层固定文本：先提交未完成的组词，再输出文本 */
    private fun onLiteral(text: String?) {
        val value = text ?: return
        if (value.isEmpty()) return
        directDigitRun = ""
        if (expression != null) {
            appendExpression(value)
            return
        }
        if (value != "@" && value != "＠") commitPendingAtSign()
        if (segmentSelection != null) commitSegmentMixed()
        if (!dispatch(EngineKey.Punctuation(value))) commitText(value)
        // 标点 / 符号断开联想上下文，不跨标点展示或学习
        if (value.any { !it.isLetterOrDigit() && !it.isWhitespace() }) clearAssociation()
        // 记录「最近使用符号」：只记单个可见字符（字母 / 数字键不走这里），
        // 置顶时再过滤掉第一页本就有的常用标点，避免重复
        if (value.length == 1 && !value[0].isWhitespace() && !injectedCandidatesBlocked) {
            onSymbolCommitted?.invoke(value)
        }
        // 符号层输完一个符号自动回字母层（可选，默认关）：只在「从字母层进符号层」时生效，
        // 翻页 / 连续输符号的场景用户可关掉此开关保持停留。
        // @ 后要继续打域名，不回弹切层（切层会提交组词误选域名首选）
        if (value != "@" && value != "＠" &&
            mode == InputMode.SYMBOL && symbolFromLetters && symbolAutoReturn?.invoke() == true) {
            symbolFromLetters = false
            switchMode(effectiveLetterMode)
            return
        }
        notifyStateChanged()
    }

    /** 上一次 Shift 点按是否把 Shift 从关点到开（双击判定的前提） */
    private var lastShiftTapTurnedOn = false

    /** 用户手动关掉自动大写的 Shift 后，本句内不再自动点亮 */
    private var autoCapDismissed = false

    private fun onShift() {
        val now = clock()
        val doubleTap = now - lastShiftTapAt <= DOUBLE_TAP_TIMEOUT_MS
        lastShiftTapAt = now

        when {
            capsLock -> {
                // 大写锁定中单点即退出（不必双击）
                capsLock = false
                shiftActive = false
                lastShiftTapTurnedOn = false
            }
            shiftActive && doubleTap && lastShiftTapTurnedOn -> {
                // 双击 Shift（关→开→紧接着再点）：大写锁定。
                // 快速「关→开」不算双击：上一次点按是关掉 Shift，
                // 这次只是重新打开，不能误进大写锁定。
                capsLock = true
                shiftActive = false
                shiftFromAutoCap = false
                lastShiftTapTurnedOn = false
            }
            else -> {
                shiftActive = !shiftActive
                lastShiftTapTurnedOn = shiftActive
                if (!shiftActive) {
                    capsLock = false
                    if (shiftFromAutoCap) {
                        // 手动关掉自动大写：本句内不要被 refresh 重新点亮
                        shiftFromAutoCap = false
                        autoCapDismissed = true
                    }
                } else {
                    shiftFromAutoCap = false
                    autoCapDismissed = false
                }
            }
        }
        notifyStateChanged()
    }

    private fun switchMode(requestedMode: InputMode) {
        // 强制英文框：任何路径（123→←、符号回弹、语言键…）都不能进中文 / 日语层
        val newMode = if (forceEnglishEditor &&
            (requestedMode == InputMode.CHINESE || requestedMode == InputMode.JAPANESE)
        ) {
            InputMode.ENGLISH
        } else {
            requestedMode
        }
        if (mode == newMode) return
        // 切层前滑删预览先恢复（正常手势下触摸锁定不会走到这里，防程序化切层）
        cancelSlideDelete(notify = false)
        directDigitRun = ""
        invalidateDoubleSpace()
        if (segmentSelection != null) commitSegmentMixed()
        if (expression != null) {
            // 回到字母层：表达式作废；数字 ↔ 符号之间切换则继续编辑
            if (newMode.isLetterMode) {
                cancelExpression()
                return
            }
            mode = newMode
            engine.mode = newMode
            clearModifiers()
            notifyStateChanged()
            return
        }
        commitCompositionInternal(preferCandidate = true)
        mode = newMode
        engine.mode = newMode
        clearModifiers()
        notifyStateChanged()
    }

    /**
     * 离开组词状态。
     *
     * - 中文：优先上屏第一个候选（拼音不该以字母形式留在输入框里）
     * - 英文 / 数字 / 符号：按原样上屏，**不额外补空格**
     *   （补空格是「点候选上屏」的行为，切层时补空格会让 "user" 变成 "user "）
     */
    private fun commitCompositionInternal(preferCandidate: Boolean) {
        val raw = engine.composing.toString()
        if (raw.isEmpty()) return

        // 切层提交认显示首选：首位是自定义/域名/联想/译文时选它，不选引擎首选
        if (preferCandidate &&
            pickLeadingInjectedCandidate(allowAssociation = false, allowSmart = true)
        ) return
        val useCandidate = preferCandidate &&
            (mode == InputMode.CHINESE || mode == InputMode.JAPANESE) &&
            engine.candidates().isNotEmpty()
        if (useCandidate) {
            applyEngineResult(engine.pickCandidate(0), raw.length)
            return
        }

        engine.reset()
        commitWithSpacing(raw, 0)
    }

    /** @return true 表示引擎已经处理，false 表示需要走默认行为 */
    private fun dispatch(key: EngineKey): Boolean {
        val replaced = engine.composing.length
        val result = engine.handleKey(key)
        applyEngineResult(result, replaced)
        return result !is EngineResult.Ignored
    }

    /**
     * @param replacedComposing 本次上屏会替换掉的组词长度（用于找到光标前真正的
     *   已提交字符，中英文自动空格按它判断边界）
     */
    private fun applyEngineResult(result: EngineResult, replacedComposing: Int = 0) {
        when (result) {
            is EngineResult.Composing -> inputConnection?.setComposingText(result.text, CURSOR_AT_END)
            is EngineResult.Commit -> {
                if (result.text.isNotEmpty()) {
                    commitWithSpacing(result.text, replacedComposing)
                } else if (result.clearComposition) {
                    inputConnection?.finishComposingText()
                }
                if (result.composing.isNotEmpty()) {
                    inputConnection?.setComposingText(result.composing, CURSOR_AT_END)
                    suppressSelectionResetUntil = clock() + SELECTION_RESET_GRACE_MS
                }
            }

            EngineResult.Handled, EngineResult.Ignored -> Unit
        }
    }

    // ------------------------------------------------------------ InputConnection 操作

    /**
     * 上屏。
     *
     * 短文本直接 `commitText`；**超长文本分块提交**。
     *
     * 原因：`commitText` 是进程间调用，Binder 事务缓冲是**进程级共享**的（约 1MB），
     * 一次塞进去几 MB 会抛 `TransactionTooLargeException`。分块之后每一笔事务都远小于上限，
     * Board 自己不再设置「人为的低字数上限」——真正能不能收下由目标 App 决定。
     *
     * @return 是否全部成功上屏（失败时会记日志，不抛异常）
     */
    fun commitText(text: CharSequence): Boolean {
        if (slideDeleteSession != null) cancelSlideDelete(notify = false)
        directDigitRun = ""
        val connection = inputConnection ?: return false
        val value = text.toString()
        if (value.isEmpty()) return true
        return commitValue(connection, withAutoSpace(connection, value, 0))
    }

    /**
     * 粘贴上屏（剪贴板面板 / v 下滑粘贴）：OTP / 数字类 / 密码框逐字
     * commit（按码点，不切代理对），让宿主的分格跳格 / 格式化 / 强度
     * 校验逐字触发；整串 commit 会被多框宿主整段塞进第一格或直接拒绝。
     * 普通框整串不变（保留分块与自动空格）。超长粘贴回落整串，
     * 避免几千次 IPC 把键盘卡死（验证码 / 密码不会这么长）。
     */
    fun pasteText(text: CharSequence): Boolean {
        val value = text.toString()
        if (value.isEmpty()) return true
        if (!(otpEditor || numberLikeEditor || passwordEditor) ||
            value.length > MAX_PASTE_PER_CHAR_CHARS
        ) {
            return commitText(value)
        }
        directDigitRun = ""
        clearAssociation()
        invalidateDoubleSpace()
        val connection = inputConnection ?: return false
        var index = 0
        while (index < value.length) {
            val end = index + Character.charCount(Character.codePointAt(value, index))
            if (!commitValue(connection, value.substring(index, end))) return false
            index = end
        }
        return true
    }

    /** 引擎上屏（会替换 [replacedComposing] 个字符的组词）时套用自动空格 */
    private fun commitWithSpacing(text: String, replacedComposing: Int) {
        directDigitRun = ""
        val connection = inputConnection ?: return
        // 上屏失败不记录学习/联想，避免基于没进文本的词预测
        if (!commitValue(connection, withAutoSpace(connection, text, replacedComposing))) return
        // 学习词使用时间同样受隐私门约束：密码 / 邮箱 / 网址 / 无联想 / 禁止个性化学习不记
        if (!injectedCandidatesBlocked) onWordCommitted?.invoke(text)
        noteWordCommitted(text)
    }

    /**
     * 联想词的学习与预测：把一次引擎上屏记为「词」时才参与。
     *
     * - 词的判定：去空白后 1–6 个字符、全为字母 / 数字且含字母（中文单字也算词）；
     *   英文模式只认长度 ≥ 2 的纯字母词，避免逐字母上屏污染词对。
     * - 非词上屏（标点、长句、纯数字等）会断开上下文，避免学出跨标点的假词对。
     * - 日语 / 数字 / 符号模式不参与联想。
     */
    /** 本次域名补全匹配到的 @ 后后缀长度（与 [emailDomainSuggestions] 同一次计算） */
    private var emailSuffixLength: Int = 0

    /**
     * 邮箱域名联想：光标前文本形如「本地部分@后缀」且后缀是常用域名的前缀时，
     * 返回可补全的域名。在英文 / 中文 / 数字层、非密码框、联想开关打开时工作；
     * 组词只能恰好是后缀本身（@ 会断词），否则不接管候选栏，避免误判。
     */
    private fun emailDomainSuggestions(): List<String> {
        emailSuffixLength = 0
        // 英文为主；中文（整段邮箱都在拼音组词里）、横排数字层、九宫格数字盘、
        // 符号层（刚打完 @ 切层）同样适用，域名补全不能只在英文层走通
        if (mode != InputMode.ENGLISH && mode != InputMode.CHINESE &&
            mode != InputMode.NUMBER && mode != InputMode.NUMBER_PAD &&
            mode != InputMode.SYMBOL
        ) {
            return emptyList()
        }
        if (emailDomainBlocked) return emptyList()
        // 邮箱域名补全与联想词开关解耦：关联想不连带关域名补全
        val connection = inputConnection ?: return emptyList()
        val before = runCatching {
            connection.getTextBeforeCursor(48, 0)?.toString()
        }.getOrNull() ?: return emptyList()
        val at = before.lastIndexOf('@')
        if (at <= 0) return emptyList()
        val local = before.substring(0, at).takeLastWhile {
            it.isLetterOrDigit() || it == '.' || it == '_' || it == '%' || it == '+' || it == '-'
        }
        if (local.isEmpty()) return emptyList()
        val suffix = before.substring(at + 1)
        if (suffix.any { !(it.isLetterOrDigit() || it == '.' || it == '-') }) return emptyList()
        // 组词形态：后缀本身（gm）、@+后缀（@gm，数字层 @ 组词未上屏）、
        // 整段邮箱（user@gm，中文层本地部分也还在组词里）都认；
        // 其它组词（拼音正文）不接管候选栏，避免误判
        val composingText = engine.composing.toString()
        if (hasComposition && composingText != suffix &&
            !composingText.endsWith("@$suffix") && !composingText.endsWith("＠$suffix")
        ) {
            return emptyList()
        }
        val matches = EMAIL_DOMAINS.filter {
            it.length > suffix.length && it.startsWith(suffix, ignoreCase = true)
        }.take(8)
        if (matches.isNotEmpty()) emailSuffixLength = suffix.length
        return matches
    }

    /**
     * 点选域名：组词态把组词里的后缀换成完整域名，组词前缀原样保留
     * （gm -> gmail.com、@gm -> @gmail.com、user@gm -> user@gmail.com，
     * 不能把 @ / 本地部分一起吞掉）；直输态删已上屏后缀再提交。
     */
    private fun commitEmailDomain(domain: String, suffixLength: Int) {
        val connection = inputConnection ?: return
        if (hasComposition) {
            val composingText = engine.composing.toString()
            val replacement = composingText.dropLast(suffixLength) + domain
            engine.reset()
            runCatching {
                connection.setComposingText(replacement, CURSOR_AT_END)
                connection.finishComposingText()
            }
        } else {
            if (suffixLength > 0) {
                runCatching { connection.deleteSurroundingText(suffixLength, 0) }
            }
            commitText(domain)
        }
    }

    private fun noteWordCommitted(text: String) {
        if (!associationActive()) return
        val store = associationStore ?: return
        if (mode != InputMode.CHINESE && mode != InputMode.ENGLISH) return
        val token = associationToken(text)
        if (token == null) {
            if (text.isNotBlank()) {
                lastAssociatedToken = null
                associationWords = emptyList()
            }
            return
        }
        val prev = lastAssociatedToken
        if (prev != null && prev != token) store.learn(prev, token)
        lastAssociatedToken = token
        associationWords = store.predict(token)
    }

    private fun associationToken(text: String): String? {
        val token = text.trim()
        if (token.isEmpty() || token.length > 6) return null
        if (!token.all { it.isLetterOrDigit() } || token.none { it.isLetter() }) return null
        if (mode == InputMode.ENGLISH && (token.length < 2 || !token.all { it.isLetter() })) return null
        return token
    }

    /**
     * 光标前真正的「已提交」字符：先读回组词 + 1 个字符，再把组词部分去掉。
     * 组词还没上屏时它同样占着输入框，直接读前一个字符会读到拼音。
     */
    private fun charBefore(connection: InputConnection, replacedComposing: Int): Char? {
        if (replacedComposing < 0) return null
        val before = runCatching { connection.getTextBeforeCursor(replacedComposing + 1, 0) }
            .getOrNull() ?: return null
        if (before.length <= replacedComposing) return null
        return before[before.length - replacedComposing - 1]
    }

    /** 按当前设置在中英文边界补空格；关闭时原样返回。敏感框一律不补（见 [autoSpaceAllowed]） */
    private fun withAutoSpace(
        connection: InputConnection,
        text: String,
        replacedComposing: Int,
    ): String {
        if (!autoSpaceAllowed) return text
        val config = autoSpace?.invoke() ?: return text
        if (!config.enabled || text.isEmpty()) return text
        val before = charBefore(connection, replacedComposing)
        val after = runCatching { connection.getTextAfterCursor(1, 0)?.firstOrNull() }
            .getOrNull()
        val leading = config.needsSpace(before, text.first())
        val trailing = config.needsSpace(text.last(), after)
        if (!leading && !trailing) return text
        return buildString(text.length + 2) {
            if (leading) append(' ')
            append(text)
            if (trailing) append(' ')
        }
    }

    private fun commitValue(connection: InputConnection, value: String): Boolean {
        if (value.isEmpty()) return true

        if (value.length <= COMMIT_CHUNK_CHARS) {
            return commitChunk(connection, value)
        }

        // 超长：按固定长度切块，逐块提交
        var index = 0
        var chunks = 0
        while (index < value.length) {
            var end = minOf(index + COMMIT_CHUNK_CHARS, value.length)
            // 不切断代理对：边界落在高代理后时退一格
            if (end in 1 until value.length && value[end - 1].isHighSurrogate()) end--
            if (!commitChunk(connection, value.substring(index, end))) {
                android.util.Log.w(
                    TAG,
                    "超长文本上屏中断：chars=${value.length} 已提交块=$chunks 位置=$index",
                )
                return false
            }
            chunks++
            index = end
        }
        android.util.Log.i(TAG, "超长文本已分块上屏：chars=${value.length} 块数=$chunks")
        return true
    }

    /** 提交一块；捕获 TransactionTooLargeException 等 IPC 异常并记录真实失败类型 */
    private fun commitChunk(connection: InputConnection, chunk: String): Boolean = try {
        connection.commitText(chunk, CURSOR_AT_END)
    } catch (tooLarge: android.os.TransactionTooLargeException) {
        android.util.Log.w(TAG, "上屏失败：TransactionTooLargeException（chars=${chunk.length}）")
        false
    } catch (throwable: Throwable) {
        android.util.Log.w(
            TAG,
            "上屏失败：${throwable.javaClass.simpleName}: ${throwable.message}（chars=${chunk.length}）",
        )
        false
    }

    fun deleteBackward() {
        val connection = inputConnection ?: return
        // 1) 有选中内容：删除选中
        val selected = connection.getSelectedText(0)
        if (!selected.isNullOrEmpty()) {
            connection.commitText("", CURSOR_AT_END)
            return
        }
        // 2) 删除前一个字素簇（代理对 / ZWJ 表情 / 组合字整删，不留半个字符），
        // 失败时退化成发送删除键
        val before = runCatching { connection.getTextBeforeCursor(512, 0)?.toString() }
            .getOrNull().orEmpty()
        val length = lastGraphemeLength(before).coerceAtLeast(1)
        if (!connection.deleteSurroundingText(length, 0)) {
            connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
            connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL))
        }
    }

    /**
     * 执行 EditorInfo 声明的 editor action（搜索 / 发送 / 完成…）。
     *
     * @return 是否真的执行了动作；没有声明动作时返回 false，
     * 调用方据此决定是否回退成换行（多行编辑框）或什么都不做。
     */
    private fun performEditorAction(): Boolean {
        val connection = inputConnection ?: return false
        val info = editorInfo ?: return false
        if (info.imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION != 0) return false
        // 自定义 actionId（EditorInfo.actionId）优先于 imeOptions 里的标准动作；
        // 两者都以 performEditorAction 的实际返回值判定是否已处理，
        // App 没处理时调用方才能回退换行。
        if (info.actionId != 0 && connection.performEditorAction(info.actionId)) {
            return true
        }
        val action = info.imeOptions and EditorInfo.IME_MASK_ACTION
        val hasAction = action != EditorInfo.IME_ACTION_NONE &&
            action != EditorInfo.IME_ACTION_UNSPECIFIED
        if (hasAction) {
            return connection.performEditorAction(action)
        }
        return false
    }

    private fun notifyStateChanged() {
        refreshAutoCapitalization()
        onStateChanged?.invoke()
    }

    companion object {
        /** 影子数字串上限：超过不再追踪数字自定义词（编码不会这么长） */
        private const val MAX_DIRECT_DIGIT_RUN = 64

        /** 常用邮箱域名（@ 后联想补全），按使用频率排序 */
        private val EMAIL_DOMAINS = listOf(
            "gmail.com", "qq.com", "outlook.com", "163.com", "126.com",
            "hotmail.com", "icloud.com", "foxmail.com", "yahoo.com", "sina.com",
            "yeah.net", "live.com", "proton.me", "139.com", "189.cn",
        )

        /**
         * 回车键动作标签（iOS / 大厂行为：按 EditorInfo 的 imeOptions 显示 发送 / 搜索 / 前往…）。
         * 纯函数，便于单测。customLabel（EditorInfo.actionLabel）优先；
         * 声明了 NO_ENTER_ACTION 或没有动作时返回 null（画普通回车字形）。
         */
        fun enterActionLabel(imeOptions: Int, customLabel: CharSequence?): String? {
            if (imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION != 0) return null
            customLabel?.toString()?.takeIf { it.isNotBlank() }?.let { return it }
            return when (imeOptions and EditorInfo.IME_MASK_ACTION) {
                EditorInfo.IME_ACTION_SEND -> "发送"
                EditorInfo.IME_ACTION_SEARCH -> "搜索"
                EditorInfo.IME_ACTION_GO -> "前往"
                EditorInfo.IME_ACTION_DONE -> "完成"
                EditorInfo.IME_ACTION_NEXT -> "下一项"
                EditorInfo.IME_ACTION_PREVIOUS -> "上一项"
                else -> null
            }
        }
        const val CURSOR_AT_END = 1
        const val DOUBLE_TAP_TIMEOUT_MS = 300L

        /** 双击空格判句号的两次空格最大间隔 */
        const val DOUBLE_SPACE_WINDOW_MS = 450L

        /** 逐字选词后忽略「选区取消 composing」回调的时间窗 */
        const val SELECTION_RESET_GRACE_MS = 400L

        /** 删除滑轨开启时抓取的光标前文本长度（48 字素簇的最长尾巴也够用） */
        const val SLIDE_CAPTURE_CHARS = 1024

        /** 上滑菜单整侧清空：单块删除字数与最大轮数（防宿主钳制死循环） */
        const val CLEAR_SIDE_CHUNK = 10_000
        const val CLEAR_SIDE_MAX_ROUNDS = 20

        /** 删除滑轨预览红字色（深浅宿主背景上都可辨） */
        const val SLIDE_PREVIEW_RED = 0xFFE5484D.toInt()

        /** 滑轨渲染触发的选区回调宽限：期间的 -1 回调不打断会话 */
        const val SLIDE_SELECTION_GRACE_MS = 200L
        const val TAG = "BoardIme"

        /** 常见印度系 virama / linker 码点（连字整簇删除用） */
        private val VIRAMA_CODEPOINTS = setOf(
            0x094D, 0x09CD, 0x0A4D, 0x0ACD, 0x0B4D, 0x0BCD, 0x0C4D,
            0x0CCD, 0x0D4D, 0x0DCA, 0x1039, 0x17D2, 0x1B45, 0xA98B,
            0xA9C0, 0xAAF6, 0xEB48, 0xEB49,
        )

        /**
         * 单次 `commitText` 的最大字符数。
         *
         * 50,000 个字符（中文最多约 150KB UTF-8）加上 Parcel 开销后仍明显小于
         * Binder 约 1MB 的事务上限，所以一次提交是安全的；超过这个长度才切块。
         */
        const val COMMIT_CHUNK_CHARS = 50_000

        /** 表情推荐在候选栏里的位置（第三个候选，从 0 数起 = 2） */
        const val EMOJI_CANDIDATE_SLOT = 2

        /** 表达式最大长度（与 SmartInput 的上限保持一致） */
        const val MAX_EXPRESSION_LENGTH = 48

        /** 敏感框逐字粘贴的长度上限，超过回落整串分块提交 */
        const val MAX_PASTE_PER_CHAR_CHARS = 512

        /**
         * 日期 / 时间智能候选缓存有效期。只为同一次渲染内多次取候选
         * 结果一致（显示与点选不跨分钟错位）；60s 会让 15:52 的
         * 缓存活到 15:53 还在显示旧时间，故只留数秒。
         */
        const val SMART_CACHE_TTL_MS = 5_000L

        /**
         * 文本末尾一个字素簇的 UTF-16 长度：代理对、ZWJ 连接的表情序列、
         * 肤色修饰符、变体选择符、组合记号、区域指示符旗帜都整簇计算，
         * 退格一次删干净而不是留半个字符。
         */
        fun lastGraphemeLength(text: String): Int {
            if (text.isEmpty()) return 0
            // 先按 code point 切分并记录每段的 UTF-16 长度
            val points = ArrayList<Int>()
            val lengths = ArrayList<Int>()
            var i = 0
            while (i < text.length) {
                val cp = Character.codePointAt(text, i)
                points += cp
                lengths += Character.charCount(cp)
                i += Character.charCount(cp)
            }
            var index = points.lastIndex
            var total = lengths[index]
            // 区域指示符旗帜：两个 RI 组成一面旗
            if (points[index] in 0x1F1E6..0x1F1FF && index > 0 &&
                points[index - 1] in 0x1F1E6..0x1F1FF
            ) {
                // 只在 RI 总数为偶数（成对）时才把前一个算进来
                var riCount = 0
                var j = index
                while (j >= 0 && points[j] in 0x1F1E6..0x1F1FF) {
                    riCount++
                    j--
                }
                if (riCount % 2 == 0) {
                    index--
                    total += lengths[index]
                }
                return total
            }
            while (index > 0) {
                val cp = points[index]
                val prev = points[index - 1]
                val joinsPrev = prev == 0x200D || // ZWJ 连接前一个
                    cp == 0x200D || // 本身是 ZWJ（序列未完）也连前一个
                    (prev == 0x0D && cp == 0x0A) || // CRLF 是一个字素
                    cp in 0x1F3FB..0x1F3FF || // 肤色修饰符
                    cp in 0xFE00..0xFE0F || // 变体选择符
                    cp in 0xE0020..0xE007F || // 标签表情（地区旗帜序列）
                    cp == 0x20E3 || // 键帽组合
                    prev in VIRAMA_CODEPOINTS || // 印度系连字：辅音+virama+辅音整删
                    // 谚文字母组合：初声+中声、中声/终声接前
                    (prev in 0x1100..0x115F && cp in 0x1160..0x11FF) ||
                    (prev in 0x1160..0x11FF && cp in 0x11A8..0x11FF) ||
                    (prev in 0xAC00..0xD7A3 && (prev - 0xAC00) % 28 == 0 &&
                        cp in 0x11A8..0x11FF) ||
                    Character.getType(cp) == Character.NON_SPACING_MARK.toInt() ||
                    Character.getType(cp) == Character.COMBINING_SPACING_MARK.toInt() ||
                    Character.getType(cp) == Character.ENCLOSING_MARK.toInt()
                if (!joinsPrev) break
                index--
                total += lengths[index]
            }
            return total
        }
    }
}
