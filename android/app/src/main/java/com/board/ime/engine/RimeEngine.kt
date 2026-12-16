package com.board.ime.engine

import com.board.ime.engine.rime.RimeKey
import com.board.ime.engine.rime.RimeNative
import com.board.ime.engine.rime.RimeRuntime
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 基于 librime 的中文输入引擎。
 *
 * 实现既有的 [InputEngine] 接口，中文全部交给 librime（朙月拼音方案），
 * 不做任何自己的拼音 / 分词逻辑；英文等拉丁输入则委托给 [latin]，
 * 这样英文联想与上一层行为完全一致，也保证 [BasicEngine] 依然可用。
 *
 * 架构位置：
 * ```
 * KeyboardView -> InputController -> InputEngine -> RimeEngine -> librime
 * ```
 */
class RimeEngine(
    private val latin: BasicEngine = BasicEngine(),
    englishPersonalFile: java.io.File? = null,
) : InputEngine {

    init {
        if (englishPersonalFile != null) {
            com.board.ime.engine.EnglishLexicon.configurePersonalFile(englishPersonalFile)
        }
    }

    /** 英文选词尾随空格判断：透传给拉丁引擎（控制器接线光标后字符）。 */
    var nextCharProvider: (() -> Char?)?
        get() = latin.nextCharProvider
        set(value) { latin.nextCharProvider = value }

    override val id: String = "rime"
    override val displayName: String = "Rime 朙月拼音"

    /**
     * 屏蔽词：librime 没有屏蔽接口，由 Board 在候选层过滤。
     * 过滤时必须同时记录原始下标，否则点击候选会选错词。
     */
    var blockedWords: Set<String> = emptySet()
        set(value) {
            field = value
            // 更新立即失效已生成候选，避免已显示的屏蔽候选仍可点选。
            // 两份缓存必须同长同序过滤：旧实现 mapNotNull 在下标缓存
            // 偏短时静默丢下标，之后点选会映射到别的候选。
            if (candidatesCache.isNotEmpty() || rimeIndexCache.isNotEmpty()) {
                val kept = candidatesCache.indices.filter {
                    !isBlocked(candidatesCache[it].text) &&
                        rimeIndexCache.getOrNull(it) != null
                }
                val oldCandidates = candidatesCache
                val oldIndices = rimeIndexCache
                candidatesCache = kept.map { oldCandidates[it] }
                rimeIndexCache = kept.map { oldIndices[it] }
            }
        }

    /** 屏蔽判定：全文相等，或整句包含屏蔽词（长句不能绕过）。 */
    private fun isBlocked(text: String): Boolean =
        blockedWords.isNotEmpty() && blockedWords.any { it.isNotEmpty() && it in text }

    /**
     * 候选调试快照（开发者模式）：refresh 后把「preedit + 前 20 个候选的
     * 文本/comment」交给回调落盘，日志详情页可看。回调为 null 时零开销。
     * 只记录当前组词的候选，不记录已上屏文本。
     */
    var onCandidateDebug: ((String) -> Unit)? = null

    /**
     * 联想/注入/学习开关：无联想（NO_SUGGESTIONS）/ 禁止个性化学习 /
     * 邮箱网址框由控制器关闭。
     * 关闭时只关：英文联想、数字自定义词等注入候选、学习权重记账。
     * **基本转换候选（拼音/双拼/九键/日语）照常展示、照常选词上屏**——
     * NO_SUGGESTIONS 的搜索框（X 搜索等）关的是联想，不是中文转换，
     * 曾把两者一并关掉导致中文模式打不出中文。选词走不 select 的
     * 手动上屏路径（见 selectAndDrain），不记学习。
     * 密码框另有 [passwordEditor] 显式门：候选与学习全关。
     */
    var suggestionsEnabled: Boolean = true
        set(value) {
            field = value
            latin.suggestionsEnabled = value
        }

    /**
     * 密码框显式门：为 true 时候选不展示、空格/标点不 select（不记
     * 学习权重、按原样上屏）、拆解查询返回空、数字自定义词不展示。
     * 设置时同步到拉丁引擎，控制器只需接线这一个开关即可，
     * 不必同时关 [suggestionsEnabled]（两门任一关闭都生效）。
     */
    var passwordEditor: Boolean = false
        set(value) {
            field = value
            latin.passwordEditor = value
        }

    /** 学习门：无联想 / 禁止个性化 / 邮箱网址 / 密码框一律不记学习权重。 */
    private val learningGateClosed: Boolean
        get() = !suggestionsEnabled || passwordEditor

    /**
     * 纯数字自定义编码（`code -> 词条列表`）。
     *
     * 由外部在**数据刷新时**（进入输入框）注入一次，按键路径只做内存查表，不访问数据库。
     * 只在 NUMBER 模式、且当前数字串与某个 code **完全相等**时追加候选（前缀不匹配）。
     */
    private var numericCustomPhrases: Map<String, List<String>> = emptyMap()

    fun setNumericCustomPhrases(phrases: Map<String, List<String>>) {
        numericCustomPhrases = phrases
    }

    /**
     * `custom_phrase` 全表识别器（词 + 编码，含简拼别名）。
     *
     * 自定义词在 librime 里靠 `custom_phrase/initial_quality` 巨额加权
     * 排首位，候选本身无来源标记（comment 为空，与整句同形）。隐私门
     * （邮箱 / 网址 / NO_SUGGESTIONS / 禁止个性化学习，与注入候选同门，
     * 即 [learningGateClosed]）内必须把它们降到普通候选之后、只剩它们
     * 时过滤，否则打自定义编码仍首位展示、空格 / 回车抢上屏，与注入门
     * 口径不一致。由外部在进入输入框 / 词库变化时注入，按键只查内存表。
     * 普通框（门开）完全不介入，自定义词照常首位。
     */
    private var customPhraseMatcher: com.board.ime.dictionary.CustomPhraseMatcher? = null

    fun setCustomPhraseWords(words: List<com.board.ime.dictionary.CustomWord>) {
        customPhraseMatcher = com.board.ime.dictionary.CustomPhraseMatcher(words)
    }

    private val lock = ReentrantLock()

    private var currentMode: InputMode = InputMode.CHINESE

    /** 是否处于由 Rime 负责的字母层（中文 / 日语） */
    private val isRimeMode: Boolean
        get() = currentMode == InputMode.CHINESE || currentMode == InputMode.JAPANESE

    private var candidatesCache: List<Candidate> = emptyList()
    private var rimeIndexCache: List<Int> = emptyList()
    private var composingCache: String = ""
    private var lastSchema: String = ""

    override var mode: InputMode
        get() = currentMode
        set(value) {
            if (currentMode == value) return
            reset()
            currentMode = value
            latin.mode = value
        }

    override val composing: CharSequence
        get() = if (isRimeMode) {
            composingCache
        } else if (composingCache.isNotEmpty() &&
            (currentMode == InputMode.NUMBER || currentMode == InputMode.NUMBER_PAD ||
                currentMode == InputMode.SYMBOL)
        ) {
            composingCache // @ 组词只在数字/符号层有效，不劫持英文拉丁路径
        } else {
            latin.composing
        }

    override fun candidates(): List<Candidate> =
        if (passwordEditor) {
            // 密码框：候选全关（无联想/禁止个性化不关基本转换候选）
            if (isRimeMode || composingCache.isNotEmpty()) emptyList() else latin.candidates()
        } else if (isRimeMode || (composingCache.isNotEmpty() &&
                currentMode != InputMode.ENGLISH)
        ) {
            candidatesCache
        } else {
            // 数字自定义码：只有「当前数字串 == 某个纯数字 code」时才追加候选；
            // 原有（BasicEngine 的）候选保持不动、仍排在最前，前缀不追加。
            val base = latin.candidates()
            val numeric = numericCustomCandidates(latin.composing.toString())
            if (numeric.isEmpty()) base else base + numeric
        }

    /**
     * 拆解选词查询：清掉当前组词，把 [raw] 拼音重新喂入并返回候选。
     * 候选带真实编码（always_show_comments），控制器按覆盖段数匹配。
     */
    override fun queryCandidates(raw: String): List<Candidate> {
        if (!isRimeMode || currentMode != InputMode.CHINESE) return emptyList()
        // 拆解是基本选词：只有密码框不查；无联想框照常查（学习另有门）
        if (passwordEditor) return emptyList()
        // ü 归一为 v、保留隔音符：lü 直接喂 librime 会被丢成 l
        val normalizedRaw = raw.lowercase().replace('ü', 'v')
            .filter { it in 'a'..'z' || it == '\'' }
        var ran = false
        val result = RimeRuntime.withSession(emptyList()) { session ->
            ran = true
            lock.withLock {
                RimeNative.nativeClearComposition(session)
                RimeNative.nativeGetCommit(session)
                normalizedRaw.forEach { RimeNative.nativeProcessKey(session, RimeKey.of(it), 0) }
                RimeNative.nativeGetCommit(session)
                // 拆解查询返回全量候选，段匹配不被截掉
                refresh(session)
                candidatesCache
            }
        }
        if (!ran) clearCaches()
        return result
    }

    /** 拆解选词学习：对当前查询候选执行 select 记学习权重，提交文本丢弃。 */
    override fun learnCandidate(index: Int) {
        if (!isRimeMode || currentMode != InputMode.CHINESE) return
        if (learningGateClosed) return // 学习门不记学习
        var ran = false
        RimeRuntime.withSession(Unit) { session ->
            ran = true
            lock.withLock {
                selectAndDrain(session, index)
                RimeNative.nativeClearComposition(session)
                RimeNative.nativeGetCommit(session)
                refresh(session)
            }
            Unit
        }
        if (!ran) clearCaches()
    }

    override fun learnWholeWord(text: String, pinyin: String) {
        if (!isRimeMode || currentMode != InputMode.CHINESE) return
        if (learningGateClosed) return
        // ü 归一为 v 再过滤：直接过滤会把 lü 削成 l，学错编码
        val raw = pinyin.lowercase().replace('ü', 'v')
            .filter { it in 'a'..'z' || it == '\'' }
        if (text.isEmpty() || raw.isEmpty()) return
        var ran = false
        RimeRuntime.withSession(Unit) { session ->
            ran = true
            lock.withLock {
                RimeNative.nativeClearComposition(session)
                RimeNative.nativeGetCommit(session)
                raw.forEach { RimeNative.nativeProcessKey(session, RimeKey.of(it), 0) }
                RimeNative.nativeGetCommit(session)
                refresh(session)
                val idx = candidatesCache.indexOfFirst { it.text == text }
                // selectAndDrain 收的是候选缓存下标（内部再映射 Rime 下标），
                // 传 rimeIdx 会二次映射：重排后学到别的词、下标越界则不学
                if (idx >= 0) selectAndDrain(session, idx)
                RimeNative.nativeClearComposition(session)
                RimeNative.nativeGetCommit(session)
                refresh(session)
            }
            Unit
        }
        if (!ran) clearCaches()
    }

    private fun clearCaches() {
        candidatesCache = emptyList()
        rimeIndexCache = emptyList()
        composingCache = ""
    }

    /** schema 切换（全键盘↔九键/日语）后外部可调用失效缓存。 */
    fun invalidateCache() = clearCaches()

    override fun reset() {
        latin.reset()
        // 无组词无候选时不进 native：withSession 要等 RimeRuntime 锁，
        // 后台部署/同步持锁期间主线程切键盘种类会在这里卡住（键盘像退出）。
        // 缓存为空即会话里没有待清组词（refresh 是缓存的唯一来源），跳过安全。
        if (composingCache.isEmpty() && candidatesCache.isEmpty()) return
        // NUMBER/SYMBOL 下 `@` 也可能在 Rime 里留下 composing，这时也要一并清掉。
        if (!isRimeMode && composingCache.isEmpty()) return

        // 与「同步线程关/开会话」互斥，避免用到已销毁的 session
        var ran = false
        RimeRuntime.withSession(Unit) { session ->
            ran = true
            lock.withLock {
                RimeNative.nativeClearComposition(session)
                // 丢弃可能残留的待上屏内容，避免切到下一个输入框时串字
                RimeNative.nativeGetCommit(session)
                refresh(session)
            }
            Unit
        }
        if (!ran) clearCaches()
    }

    override fun handleKey(key: EngineKey): EngineResult {
        // `@` 既会出现在字母层（此时 currentMode=CHINESE），也会出现在数字层 / 中文符号层
        // （Board 会把这两层切成 InputMode.NUMBER / SYMBOL）。
        //
        // 真机实测：数字层点 `@` 时 `handleKey` 收到的 mode=NUMBER，于是被提前委托给
        // BasicEngine，`@` 永远到不了 librime（独立 session 实测 process_key('@') 返回 true
        // 且有 6 个候选，含 custom_phrase 的 @qq.com / @gmail.com）。
        //
        // 因此这里**只**把 NUMBER / SYMBOL 模式下的 `Punctuation("@")` 放行到 Rime 中文路径，
        // 复用既有的 handleChineseKey / nativeProcessKey（不新增第二套 @ 处理）；
        // 其余 NUMBER / SYMBOL 输入（数字、普通标点等）与 ENGLISH 模式仍走原来的 BasicEngine。
        val specialAt = (currentMode == InputMode.NUMBER || currentMode == InputMode.NUMBER_PAD || currentMode == InputMode.SYMBOL) &&
            key is EngineKey.Punctuation && (key.text == "@" || key.text == "＠")
        if (!isRimeMode && !specialAt) {
            // 之前 `@` 可能在 Rime 里留下 composing；回到 BasicEngine 前先清掉，
            // 避免候选条/输入框显示与当前 composing 不一致。
            clearRimeComposingIfAny()
            return latin.handleKey(key)
        }

        return RimeRuntime.withSession(EngineResult.Ignored) { session ->
            lock.withLock { handleChineseKey(session, key) }
        }
    }

    /**
     * 清掉 Rime 会话里可能残留的 composing。
     *
     * 只会来自 NUMBER / SYMBOL 模式下被放行的 `@`；中文模式下由 [reset] 负责。
     */
    private fun clearRimeComposingIfAny() {
        if (composingCache.isEmpty() && candidatesCache.isEmpty()) return
        RimeRuntime.withSession(Unit) { session ->
            lock.withLock {
                RimeNative.nativeClearComposition(session)
                RimeNative.nativeGetCommit(session)
                refresh(session)
            }
        }
    }

    override fun pickCandidate(index: Int): EngineResult {
        // NUMBER/SYMBOL 下若 `@` 正在 Rime 里 composing，点候选仍要走 Rime。
        if (!isRimeMode && composingCache.isEmpty()) {
            // 候选映射必须与 [candidates] 完全一致：先 BasicEngine 候选，其后是数字自定义候选。
            val base = latin.candidates()
            val numeric = numericCustomCandidates(latin.composing.toString())
            val customIndex = index - base.size
            if (customIndex in numeric.indices) {
                // 数字自定义码：提交词条本身、清空当前数字 composing、不补空格。
                latin.reset()
                return EngineResult.Commit(numeric[customIndex].text)
            }
            return latin.pickCandidate(index)
        }

        if (passwordEditor) {
            // 密码框：不 select，按原样上屏组词
            return RimeRuntime.withSession(EngineResult.Ignored) { session ->
                lock.withLock {
                    val raw = composingCache
                    RimeNative.nativeClearComposition(session)
                    RimeNative.nativeGetCommit(session)
                    refresh(session)
                    if (raw.isEmpty()) EngineResult.Ignored else EngineResult.Commit(raw)
                }
            }
        }
        return RimeRuntime.withSession(EngineResult.Ignored) { session ->
            lock.withLock {
                val committed = selectAndDrain(session, index)
                if (committed.isEmpty()) EngineResult.Ignored else EngineResult.Commit(committed, composing = composingCache)
            }
        }
    }

    /**
     * NUMBER 模式下，当前数字串**完全等于**某个纯数字 code 时的自定义候选（前缀不匹配）。
     * 其它模式（CHINESE / ENGLISH / SYMBOL）一律返回空，避免影响既有行为。
     */
    /** 数字直上屏后影子数字串的自定义词查询（控制器核对光标前文本后调用） */
    fun numericCustomCandidatesFor(code: String): List<Candidate> =
        numericCustomCandidates(code)

    private fun numericCustomCandidates(composing: String): List<Candidate> {
        // 数字自定义词是注入候选：无联想/禁止个性化/密码框都不展示
        if (learningGateClosed) return emptyList()
        if ((currentMode != InputMode.NUMBER && currentMode != InputMode.NUMBER_PAD) || composing.isEmpty()) return emptyList()
        val words = numericCustomPhrases[composing] ?: return emptyList()
        // 空词条 / 重复词条不进候选栏（空候选点选会提交空串清组词）
        return words.filter { it.isNotBlank() && !isBlocked(it) }
            .distinct().map { Candidate(text = it) }
    }

    // ------------------------------------------------------------ 内部实现

    private fun handleChineseKey(session: Long, key: EngineKey): EngineResult = when (key) {
        is EngineKey.Letter -> {
            if (RimeNative.nativeProcessKey(session, RimeKey.of(key.char), 0)) {
                afterInput(session)
            } else {
                EngineResult.Ignored
            }
        }

        // 九键数字键（T9 拼音）：数字直接送入 Rime，由 board_t9 方案的字母表接受
        is EngineKey.Digit -> {
            if (RimeNative.nativeProcessKey(session, RimeKey.of(key.char), 0)) {
                afterInput(session)
            } else {
                EngineResult.Ignored
            }
        }

        EngineKey.Backspace -> {
            if (composingCache.isEmpty()) {
                EngineResult.Ignored
            } else {
                RimeNative.nativeProcessKey(session, RimeKey.BACKSPACE, 0)
                afterInput(session)
            }
        }

        // 空格选词；没有候选时按原样上屏。
        // 中文 / 日语都不补空格：空格选词后紧跟的往往是下一个词或标点，
        // 多一个空格是微信 / iOS 中文输入都没有的违和行为（v1.4 修正，原实现会补一个半角空格）。
        EngineKey.Space -> commitWithSuffix(
            session,
            suffix = "",
            preferCandidate = true,
        )

        // 回车确认：按原样上屏，不补空格
        EngineKey.Enter -> commitWithSuffix(session, suffix = "", preferCandidate = false)

        // 中文标点：先结束组词，再输出标点。
        //
        // 唯一例外是 `@`：它可能是「特殊自定义编码」的首字符（custom_phrase 的 code，
        // 例如 `@` -> `@qq.com`），必须像普通按键一样送进 librime 形成 composing，
        // 才能被 custom_phrase 命中。若 librime 不接受（未部署相应 speller/recognizer），
        // 则回落到原来的「结束组词 + 输出标点」行为。
        // 其余标点（, . ? ! : ; ' " 等）仍走原路径，行为不变。
        is EngineKey.Punctuation ->
            if ((key.text == "@" || key.text == "＠") &&
                RimeNative.nativeProcessKey(session, RimeKey.of('@'), 0)
            ) {
                afterInput(session)
            } else {
                commitWithSuffix(session, suffix = key.text, preferCandidate = true)
            }
    }

    private fun afterInput(session: Long): EngineResult {
        val committed = RimeNative.nativeGetCommit(session).orEmpty()
        refresh(session)
        if (committed.isNotEmpty()) {
            // 自动上屏前半段仍保留组词时，把剩余 composing 写回
            return EngineResult.Commit(committed, composing = composingCache)
        }
        // 即使为空也要返回 Composing，让控制器把 composing 区域清空
        return EngineResult.Composing(composingCache)
    }

    private fun commitWithSuffix(session: Long, suffix: String, preferCandidate: Boolean): EngineResult {
        if (composingCache.isEmpty()) return EngineResult.Ignored

        // 空格/标点选首选：密码框按原样上屏；无联想框照常选首选上屏，
        // selectAndDrain 内走不记学习的手动路径。
        val composingBeforeSelect = composingCache
        val selectedText = if (preferCandidate && !passwordEditor &&
            candidatesCache.isNotEmpty()
        ) {
            selectAndDrain(session, 0)
        } else {
            null
        }
        val text = if (!selectedText.isNullOrEmpty()) {
            selectedText
        } else if (selectedText != null && composingCache.isNotEmpty()) {
            // select 无提交且组词还在（如数字层 @ 候选）：按组词原样
            // 上屏 + 后缀，不能把这次空格 / 标点整个吞掉
            val raw = composingCache
            RimeNative.nativeClearComposition(session)
            RimeNative.nativeGetCommit(session)
            refresh(session)
            raw
        } else if (selectedText != null) {
            // select 已清组词却没给文本：至少把选词前的组词原样上屏
            composingBeforeSelect
        } else {
            // 日语回车确认：上屏当前平假名（composingCache 已是假名）；
            // 双拼：preedit 是全拼（编辑区显示的内容），回车按显示的全拼上屏，去掉音节间空格。
            val preedit = RimeNative.nativeGetPreedit(session).orEmpty()
            val raw = when {
                currentMode == InputMode.JAPANESE -> composingCache
                // 九键回车：编辑区显示的是首选候选，回车确认它，
                // 不能把数字编码（64426）当正文上屏
                preedit.isNotEmpty() && preedit.all { it.isDigit() } &&
                    candidatesCache.isNotEmpty() -> candidatesCache[0].text
                else -> (preedit.ifEmpty { RimeNative.nativeGetInput(session).orEmpty() })
                    .replace(" ", "")
            }
            RimeNative.nativeClearComposition(session)
            RimeNative.nativeGetCommit(session)
            refresh(session)
            raw
        }

        if (text.isEmpty()) return EngineResult.Ignored
        // 逐字选词：仍有未选完的拼音时，不补后缀，保留 composing 继续选下一个字
        if (composingCache.isNotEmpty()) return EngineResult.Commit(text, composing = composingCache)
        return EngineResult.Commit(text + suffix)
    }

    private fun selectAndDrain(session: Long, index: Int): String {
        // 密码门兜底：任何调用方漏查门，这里也不 select
        if (passwordEditor) return ""
        // 无效下标直接拒绝，不回退原始下标选错词
        val rimeIndex = rimeIndexCache.getOrNull(index) ?: return ""
        val candidate = candidatesCache.getOrNull(index) ?: return ""
        val candidateText = candidate.text
        // 当前方案决定剩余输入的对齐方式（双拼 2 键/音节、九键数字、
        // 日语罗马字、全拼字母），手动选词与 select 兜底共用，
        // 不能在无联想路径里用上次 refresh 的旧方案猜。
        val schema = RimeNative.nativeGetCurrentSchema(session).orEmpty()
        if (schema.isNotEmpty()) lastSchema = schema
        val input = RimeNative.nativeGetInput(session).orEmpty()
        val preedit = RimeNative.nativeGetPreedit(session).orEmpty()
        // 首选候选字数 = 组词总字数提示（九键整句 / 全拼残段空编码
        // 推剩余用，只是提示不是硬门：首选可能不覆盖整段、也可能
        // 是补全长词）；在清组词、refresh 换缓存之前先捕获。
        val totalCandidateChars = candidatesCache.firstOrNull()?.text
            ?.let { text ->
                CandidateRanking.wordCharCount(text).takeIf { it > 0 }
                    ?: text.codePointCount(0, text.length)
            } ?: 0
        // 整句候选文本（日语空编码校准用）：优先找以候选为前缀、
        // 紧跟假名的候选（東→東に、食べる→食べるに），其假名
        // 锚点能定汉字段拍数；首选本身就是这种候选时自然命中，
        // 首选只是候选本身（東）时也能从候选表里找到東に校准。
        // 找不到才退回首选文本。
        val totalCandidateText = candidatesCache.firstOrNull { entry ->
            entry.text.length > candidateText.length &&
                entry.text.startsWith(candidateText) &&
                entry.text[candidateText.length].let { ch ->
                    ch in 'ぁ'..'ん' || ch in 'ァ'..'ヶ' || ch == 'ー'
                }
        }?.text ?: candidatesCache.firstOrNull()?.text.orEmpty()
        val composingSnapshot = composingCache
        if (!suggestionsEnabled) {
            // 学习门关（无联想/禁止个性化/邮箱网址）：候选照常选词上屏，
            // 但不调用 nativeSelectCandidate（那会记 userdb 学习权重），
            // 手动提交候选文本 + 剩余输入重喂继续选词。
            val rest = remainingInput(
                input, preedit, composingSnapshot, candidate, totalCandidateChars,
                totalCandidateText,
            )
            RimeNative.nativeClearComposition(session)
            RimeNative.nativeGetCommit(session)
            if (rest.isNotEmpty()) {
                rest.forEach { RimeNative.nativeProcessKey(session, RimeKey.of(it), 0) }
                RimeNative.nativeGetCommit(session)
            }
            refresh(session)
            return candidateText
        }
        val selected = RimeNative.nativeSelectCandidate(session, rimeIndex)
        val committed = RimeNative.nativeGetCommit(session).orEmpty()
        if (selected && committed.isNotEmpty()) {
            refresh(session)
            return committed
        }
        // 兜底：librime select 无提交（拼写不完整候选）。中文与日语
        // 都手动提交候选 + 重喂剩余，旧实现只认中文，日语候选会被吞。
        if (!isRimeMode || candidateText.isEmpty() || composingSnapshot.isEmpty()) {
            refresh(session)
            return ""
        }
        val rest = remainingInput(
            input, preedit, composingSnapshot, candidate, totalCandidateChars,
            totalCandidateText,
        )
        // 记学习权重：select 已调用（即使无提交也可能记权）；
        // 学习门关时已在函数入口走手动上屏，不会到这里。
        RimeNative.nativeClearComposition(session)
        RimeNative.nativeGetCommit(session)
        if (rest.isNotEmpty()) {
            rest.forEach { RimeNative.nativeProcessKey(session, RimeKey.of(it), 0) }
            RimeNative.nativeGetCommit(session)
        }
        refresh(session)
        return candidateText
    }

    /**
     * 手动选词后未被候选覆盖的剩余原始输入（重喂继续选词）。
     *
     * 按当前方案编码对齐，细节见 [CandidateRanking.remainingAfterSelection]：
     * 双拼每音节 2 键（小鹤选北京不留 jing 组词）、九键编码对齐
     * 优先于首选总字数提示、日语空编码用送假名/整句候选假名
     * 锚点校准拍数、全拼空编码残段按简拼单位解析保留后半段。
     *
     * 原始按键以 nativeGetInput 为准；它为空时只有全拼/九键/日语
     * 的 preedit 与按键同形可作回退，双拼 preedit 是显示全拼，
     * 当按键重喂会留 jing 这类假组词，宁可不重喂。
     */
    private fun remainingInput(
        input: String,
        preedit: String,
        composing: String,
        candidate: Candidate,
        totalCandidateChars: Int,
        totalCandidateText: String,
    ): String {
        val scheme = when {
            currentMode == InputMode.JAPANESE || lastSchema == "board_jp" ->
                CandidateRanking.RemainingScheme.JAPANESE
            lastSchema == "board_t9" ||
                // 方案未知时才用纯数字 preedit 推九键，已知全拼/双拼
                // 方案下纯数字是自定义编码，不能误判成九键
                (lastSchema.isEmpty() && currentMode == InputMode.CHINESE &&
                    preedit.isNotEmpty() && preedit.all { it.isDigit() }) ->
                CandidateRanking.RemainingScheme.T9
            lastSchema.contains("double_pinyin") ->
                CandidateRanking.RemainingScheme.DOUBLE_PINYIN
            else -> CandidateRanking.RemainingScheme.FULL_PINYIN
        }
        val rawInput = input.ifEmpty {
            if (scheme == CandidateRanking.RemainingScheme.DOUBLE_PINYIN) {
                ""
            } else {
                preedit.replace(" ", "")
            }
        }
        return CandidateRanking.remainingAfterSelection(
            rawInput = rawInput,
            preedit = preedit,
            composing = composing,
            candidateCode = candidate.code,
            candidateText = candidate.text,
            scheme = scheme,
            totalCandidateChars = totalCandidateChars,
            totalCandidateText = totalCandidateText,
        )
    }

    private fun refresh(session: Long) {
        // schema 切换（全键盘↔九键/日语）后旧缓存失效
        val schema = RimeNative.nativeGetCurrentSchema(session).orEmpty()
        if (schema.isNotEmpty() && lastSchema.isNotEmpty() && schema != lastSchema) {
            candidatesCache = emptyList()
            rimeIndexCache = emptyList()
        }
        if (schema.isNotEmpty()) lastSchema = schema
        val input = RimeNative.nativeGetInput(session).orEmpty()
        val preedit = RimeNative.nativeGetPreedit(session).orEmpty()
        // 日语：编辑区把罗马字转成平假名（对齐主流日语输入法）；
        // 中文双拼方案带 preedit_format：preedit 是转换后的全拼（编辑区显示全拼，与微信一致）；
        // 全拼方案两者相同，行为不变。
        composingCache = if (currentMode == InputMode.JAPANESE) {
            JapaneseRomanizer.toKana(preedit.ifEmpty { input })
        } else {
            preedit.ifEmpty { input }
        }
        if (composingCache.isEmpty()) {
            candidatesCache = emptyList()
            rimeIndexCache = emptyList()
            return
        }
        val raw = RimeNative.nativeGetCandidates(session).orEmpty()
        val visible = ArrayList<Candidate>(raw.size)
        val indices = ArrayList<Int>(raw.size)
        val comments = ArrayList<String>(raw.size)
        raw.forEachIndexed { index, entry ->
            // JNI 返回 "text\u0001comment"：comment 是候选真实编码（拼音），只用于重排
            val sep = entry.indexOf('\u0001')
            val text = if (sep >= 0) entry.substring(0, sep) else entry
            val comment = if (sep >= 0) entry.substring(sep + 1) else ""
            if (text.isEmpty()) return@forEachIndexed
            if (isBlocked(text)) return@forEachIndexed
            visible += Candidate(text = text, code = comment)
            indices += index
            comments += comment
        }
        val syllables = preedit.split(' ', '\'').count { it.isNotEmpty() }
        // 日语候选保持 Rime 词频序；中文先做精确划分（精确候选优先于
        // 纠错/模糊派生），再在桶内做整句→词→单字分组——整句名额优先
        // 给精确整句，派生整句不能挤掉精确整句。comment 生成依赖
        // spelling_hints 配置（见 RimeDictionaryBridge）。
        var ordered = if (currentMode == InputMode.CHINESE) {
            val order = CandidateRanking.groupedExactOrder(
                // 模糊/纠错只降序不删词：展开格后段仍可见，不再封顶丢弃
                visible.map { it.text }, comments, preedit, syllables,
                Int.MAX_VALUE,
            )
            order.map { visible[it] } to order.map { indices[it] }
        } else {
            visible to indices
        }
        // 隐私门内 custom_phrase 自定义词降序 / 过滤（与注入候选同门：
        // 邮箱 / 网址 / NO_SUGGESTIONS / 禁止个性化学习；密码框候选已全关）。
        // 只认中文组词与数字 / 符号层 `@` 组词（custom_phrase 所在方案）；
        // 日语方案无 custom_phrase，不介入以免误降同名日语候选。
        // 输入串同时给原始按键与 preedit：全拼两者同形、双拼 preedit 是
        // 全拼（命中全拼编码）、九键两者同为数字（命中数字编码）。
        // 降序后 candidatesCache 与 rimeIndexCache 同步重排，点选 / 空格
        // 选首选 / 拆解查询的下标映射不变；邮箱域名补全是控制器注入的
        // 独立候选，不经这里，照常首位。
        val matcher = customPhraseMatcher
        if (learningGateClosed && matcher != null && !matcher.isEmpty &&
            (currentMode == InputMode.CHINESE || composingCache.startsWith("@") ||
                composingCache.startsWith("＠"))
        ) {
            val gateOrder = matcher.gatedOrder(
                texts = ordered.first.map { it.text },
                candidateCodes = ordered.first.map { it.code },
                inputs = listOf(input, preedit),
            )
            if (gateOrder.size != ordered.first.size ||
                gateOrder.indices.any { gateOrder[it] != it }
            ) {
                ordered = gateOrder.map { ordered.first[it] } to
                    gateOrder.map { ordered.second[it] }
            }
        }
        candidatesCache = ordered.first
        rimeIndexCache = ordered.second

        // 开发者模式候选调试：comment 是否真正带上编码，一看便知
        onCandidateDebug?.let { emit ->
            val positionByRimeIndex = indices.withIndex().associate { (pos, rimeIndex) -> rimeIndex to pos }
            val lines = ordered.first.take(20).mapIndexed { i, cand ->
                val comment = positionByRimeIndex[ordered.second[i]]?.let { comments[it] } ?: ""
                "${i + 1}. ${cand.text}  comment=[$comment]"
            }
            emit("preedit=[$preedit] mode=$currentMode\n" + lines.joinToString("\n"))
        }

        // 九键 T9：composing 不显示数字编码（64426），改显示首选候选（对齐大厂九键）。
        // 全拼 / 双拼的 preedit 是拼音字母、日语是罗马字，只有 T9 的 preedit 是纯数字，
        // 用「不含字母」区分即可。
        if (currentMode == InputMode.CHINESE && preedit.isNotEmpty() &&
            preedit.all { it.isDigit() }
        ) {
            composingCache = candidatesCache.firstOrNull()?.text ?: composingCache
        }
    }

}
