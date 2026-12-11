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
) : InputEngine {

    override val id: String = "rime"
    override val displayName: String = "Rime 朙月拼音"

    /**
     * 屏蔽词：librime 没有屏蔽接口，由 Board 在候选层过滤。
     * 过滤时必须同时记录原始下标，否则点击候选会选错词。
     */
    var blockedWords: Set<String> = emptySet()

    /**
     * 候选调试快照（开发者模式）：refresh 后把「preedit + 前 20 个候选的
     * 文本/comment」交给回调落盘，日志详情页可看。回调为 null 时零开销。
     * 只记录当前组词的候选，不记录已上屏文本。
     */
    var onCandidateDebug: ((String) -> Unit)? = null

    /** 英文联想开关（透传给拉丁引擎）：密码 / 邮箱 / 网址框关闭，中文路径不受影响 */
    var suggestionsEnabled: Boolean
        get() = latin.suggestionsEnabled
        set(value) {
            latin.suggestionsEnabled = value
        }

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

    private val lock = ReentrantLock()

    private var currentMode: InputMode = InputMode.CHINESE

    /** 是否处于由 Rime 负责的字母层（中文 / 日语） */
    private val isRimeMode: Boolean
        get() = currentMode == InputMode.CHINESE || currentMode == InputMode.JAPANESE

    private var candidatesCache: List<Candidate> = emptyList()
    private var rimeIndexCache: List<Int> = emptyList()
    private var composingCache: String = ""

    override var mode: InputMode
        get() = currentMode
        set(value) {
            if (currentMode == value) return
            reset()
            currentMode = value
            latin.mode = value
        }

    override val composing: CharSequence
        get() = if (isRimeMode || composingCache.isNotEmpty()) {
            composingCache
        } else {
            latin.composing
        }

    override fun candidates(): List<Candidate> =
        if (isRimeMode || composingCache.isNotEmpty()) {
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
        return RimeRuntime.withSession(emptyList()) { session ->
            lock.withLock {
                RimeNative.nativeClearComposition(session)
                RimeNative.nativeGetCommit(session)
                raw.forEach { RimeNative.nativeProcessKey(session, RimeKey.of(it), 0) }
                RimeNative.nativeGetCommit(session)
                refresh(session)
                candidatesCache
            }
        }
    }

    /** 拆解选词学习：对当前查询候选执行 select 记学习权重，提交文本丢弃。 */
    override fun learnCandidate(index: Int) {
        if (!isRimeMode || currentMode != InputMode.CHINESE) return
        RimeRuntime.withSession(Unit) { session ->
            lock.withLock {
                selectAndDrain(session, index)
                RimeNative.nativeClearComposition(session)
                RimeNative.nativeGetCommit(session)
                refresh(session)
            }
            Unit
        }
    }

    override fun reset() {
        latin.reset()
        // NUMBER/SYMBOL 下 `@` 也可能在 Rime 里留下 composing，这时也要一并清掉。
        if (!isRimeMode && composingCache.isEmpty()) return

        // 与「同步线程关/开会话」互斥，避免用到已销毁的 session
        RimeRuntime.withSession(Unit) { session ->
            lock.withLock {
                RimeNative.nativeClearComposition(session)
                // 丢弃可能残留的待上屏内容，避免切到下一个输入框时串字
                RimeNative.nativeGetCommit(session)
                refresh(session)
            }
            Unit
        }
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
            key is EngineKey.Punctuation && key.text == "@"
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
    private fun numericCustomCandidates(composing: String): List<Candidate> {
        if ((currentMode != InputMode.NUMBER && currentMode != InputMode.NUMBER_PAD) || composing.isEmpty()) return emptyList()
        val words = numericCustomPhrases[composing] ?: return emptyList()
        return words.map { Candidate(text = it) }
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
            if (key.text == "@" && RimeNative.nativeProcessKey(session, RimeKey.of('@'), 0)) {
                afterInput(session)
            } else {
                commitWithSuffix(session, suffix = key.text, preferCandidate = true)
            }
    }

    private fun afterInput(session: Long): EngineResult {
        val committed = RimeNative.nativeGetCommit(session).orEmpty()
        refresh(session)
        if (committed.isNotEmpty()) {
            return EngineResult.Commit(committed)
        }
        // 即使为空也要返回 Composing，让控制器把 composing 区域清空
        return EngineResult.Composing(composingCache)
    }

    private fun commitWithSuffix(session: Long, suffix: String, preferCandidate: Boolean): EngineResult {
        if (composingCache.isEmpty()) return EngineResult.Ignored

        val text = if (preferCandidate && candidatesCache.isNotEmpty()) {
            selectAndDrain(session, 0)
        } else {
            // 日语回车确认：上屏当前平假名（composingCache 已是假名）；
            // 双拼：preedit 是全拼（编辑区显示的内容），回车按显示的全拼上屏，去掉音节间空格。
            val raw = if (currentMode == InputMode.JAPANESE) {
                composingCache
            } else {
                val preedit = RimeNative.nativeGetPreedit(session).orEmpty()
                (preedit.ifEmpty { RimeNative.nativeGetInput(session).orEmpty() })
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
        // index 是「可见候选」的下标，需要映射回 librime 的真实下标（屏蔽词会改变位置）
        val rimeIndex = rimeIndexCache.getOrNull(index) ?: index
        val candidateText = candidatesCache.getOrNull(index)?.text
        val syllables = RimeNative.nativeGetPreedit(session).orEmpty()
            .split(' ', '\'').filter { it.isNotEmpty() }
        val selected = RimeNative.nativeSelectCandidate(session, rimeIndex)
        val committed = RimeNative.nativeGetCommit(session).orEmpty()
        if (!selected || committed.isEmpty()) {
            // 真机/模拟器实测：对「拼写不完整」的候选，librime 的 select_candidate* 会返回 true
            // 但**什么都不做**（commit 为空、composition 未清空），表现为「点后面的候选没反应」。
            // 兜底：提交该候选文本。若候选只覆盖前几个音节（如 xu 对应「许」），
            // 把剩余音节（pengcheng）重新送入 librime，继续逐字选词（对齐微信）。
            // 日语罗马字没有「音节空格」可拆，这条逐字兜底只在中文模式生效。
            if (currentMode == InputMode.CHINESE && !candidateText.isNullOrEmpty() && composingCache.isNotEmpty()) {
                val rest = syllables.drop(candidateText.length).joinToString("")
                RimeNative.nativeClearComposition(session)
                RimeNative.nativeGetCommit(session)
                if (rest.isNotEmpty()) {
                    rest.forEach { RimeNative.nativeProcessKey(session, RimeKey.of(it), 0) }
                    RimeNative.nativeGetCommit(session)
                }
                refresh(session)
                return candidateText
            }
            refresh(session)
            return ""
        }
        refresh(session)
        return committed
    }

    private fun refresh(session: Long) {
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
            if (text in blockedWords) return@forEachIndexed
            visible += Candidate(text = text, code = comment)
            indices += index
            comments += comment
        }
        val syllables = preedit.split(' ', '\'').count { it.isNotEmpty() }
        // 日语候选保持 Rime 词频序；中文先做精确划分（精确候选优先于
        // 纠错/模糊派生），再在桶内做整句→词→单字分组——整句名额优先
        // 给精确整句，派生整句不能挤掉精确整句。comment 生成依赖
        // spelling_hints 配置（见 RimeDictionaryBridge）。
        val ordered = if (currentMode == InputMode.CHINESE) {
            val order = CandidateRanking.groupedExactOrder(
                visible.map { it.text }, comments, preedit, syllables, MAX_DERIVED_CANDIDATES,
            )
            order.map { visible[it] } to order.map { indices[it] }
        } else {
            visible to indices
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
        if (currentMode == InputMode.CHINESE && preedit.isNotEmpty() && preedit.none { it.isLetter() }) {
            composingCache = candidatesCache.firstOrNull()?.text ?: composingCache
        }
    }

    private companion object {
        /** 精确候选之后最多保留的派生候选（纠错/模糊/单字）数量，防凑数 */
        const val MAX_DERIVED_CANDIDATES = 8
    }
}
