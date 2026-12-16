package com.board.ime.engine

import java.io.File

/**
 * 英文 / 拉丁引擎：维护组词字母序列，给出前缀补全 + 拼写纠错候选，
 * 空格 / 回车 / 标点到达时提交上屏。中文 / 日语由 RimeEngine 负责，
 * 本引擎在 RimeEngine 内作为英文 / 数字 / 符号层的委托实现。
 *
 * 英文个人学习：选词 / 空格上屏的英文词记入 [EnglishLexicon.learn]
 * （[suggestionsEnabled] 关闭时不学）；[englishPersonalFile] 非空时
 * 个人计数落盘持久化，未传则纯内存。生产接线需由服务层 / RimeEngine
 * 传入 filesDir 下的文件，本引擎拿不到 Context。
 */
class BasicEngine(
    initialMode: InputMode = InputMode.ENGLISH,
    englishPersonalFile: File? = null,
) : InputEngine {

    init {
        if (englishPersonalFile != null) {
            EnglishLexicon.configurePersonalFile(englishPersonalFile)
        }
    }

    override val id: String = "basic"
    override val displayName: String = "Basic Engine"

    private val buffer = StringBuilder()

    /**
     * 联想候选开关。密码 / 邮箱 / 网址 / 声明了 NO_SUGGESTIONS 的输入框里关闭
     * （大厂共识：这些场景不联想、不学习），只保留组词本身，空格 / 回车照常上屏原样输入。
     */
    var suggestionsEnabled: Boolean = true

    /**
     * 密码框显式门：为 true 时不给候选、不学个人词（与 [suggestionsEnabled]
     * 任一关闭即生效）。控制器可单独接线此门，不必借道联想开关；
     * RimeEngine.passwordEditor 会同步到这里。
     */
    var passwordEditor: Boolean = false

    /**
     * 光标后一个字符的提供者（中段编辑时用）。选词尾随空格前先问它：
     * 后面已经是空格 / 闭合标点就不补，避免「word  next」「word .」双空格。
     * 引擎自己看不到输入框文本，需控制器接线
     * （如 `basicEngine.nextCharProvider = { connection.getTextAfterCursor(1, 0)?.firstOrNull() }`，
     * 经 RimeEngine 使用时还需 RimeEngine 透传）；未接线时保持旧行为（照常补空格）。
     */
    var nextCharProvider: (() -> Char?)? = null

    private var currentMode: InputMode = initialMode

    override var mode: InputMode
        get() = currentMode
        set(value) {
            if (currentMode == value) return
            currentMode = value
            reset()
        }

    override val composing: CharSequence
        get() = buffer.toString()

    override fun reset() {
        buffer.setLength(0)
    }

    override fun candidates(): List<Candidate> {
        if (buffer.isEmpty() || !suggestionsEnabled || passwordEditor) return emptyList()
        return when (currentMode) {
            // 中文 / 日语由 Rime 引擎负责；BasicEngine 下这两层不产出候选
            InputMode.CHINESE, InputMode.JAPANESE -> emptyList()
            InputMode.ENGLISH, InputMode.NUMBER, InputMode.NUMBER_PAD, InputMode.SYMBOL ->
                englishCandidates(buffer.toString())
        }
    }

    override fun handleKey(key: EngineKey): EngineResult = when (key) {
        is EngineKey.Letter -> {
            buffer.append(key.char)
            EngineResult.Composing(buffer.toString())
        }

        // 九键数字键：英文 / 数字层下按原样组进 buffer（T9 中文由 RimeEngine 负责）
        is EngineKey.Digit -> {
            buffer.append(key.char)
            EngineResult.Composing(buffer.toString())
        }

        EngineKey.Backspace -> {
            if (buffer.isEmpty()) {
                EngineResult.Ignored
            } else {
                buffer.setLength(Character.offsetByCodePoints(buffer, buffer.length, -1))
                EngineResult.Composing(buffer.toString())
            }
        }

        EngineKey.Space -> {
            if (buffer.isEmpty()) EngineResult.Ignored else commitWith(suffix = " ")
        }

        EngineKey.Enter -> {
            if (buffer.isEmpty()) EngineResult.Ignored else commitWith(suffix = "")
        }

        is EngineKey.Punctuation -> {
            // 英文词内撇号（don't / it's）继续组词，不截断（大厂通则）
            if ((key.text == "'" || key.text == "’") && currentMode == InputMode.ENGLISH &&
                buffer.isNotEmpty() && buffer.last().isLetter()
            ) {
                buffer.append('\'')
                EngineResult.Composing(buffer.toString())
            } else if (buffer.isEmpty()) {
                EngineResult.Ignored
            } else {
                commitWith(suffix = key.text)
            }
        }
    }

    override fun pickCandidate(index: Int): EngineResult {
        // 中文 / 日语候选不归本引擎，误调不能拿英文候选顶替上屏
        if (currentMode == InputMode.CHINESE || currentMode == InputMode.JAPANESE) {
            return EngineResult.Ignored
        }
        val candidate = candidates().getOrNull(index) ?: return EngineResult.Ignored
        if (!candidate.enabled) return EngineResult.Ignored
        reset()
        learnEnglish(candidate.text)
        // 英文选词后补一个空格，符合 Gboard 的输入习惯；
        // 数字 / 纯符号候选不补，否则「123」会变成「123 」，和后面的标点或单位隔开。
        // 中段编辑：光标后已有空格 / 闭合标点时不重复补（见 nextCharProvider）。
        val suffix = if (
            currentMode == InputMode.ENGLISH &&
            candidate.text.any { it.isLetter() } &&
            !nextCharAlreadySeparates()
        ) {
            " "
        } else {
            ""
        }
        return EngineResult.Commit(candidate.text + suffix)
    }

    private fun commitWith(suffix: String): EngineResult {
        val word = buffer.toString()
        val text = word + suffix
        reset()
        learnEnglish(word)
        return EngineResult.Commit(text)
    }

    /** 英文个人学习：只在英文层且联想开启时学（密码 / 无联想框不学） */
    private fun learnEnglish(word: String) {
        if (currentMode != InputMode.ENGLISH || !suggestionsEnabled || passwordEditor) return
        EnglishLexicon.learn(word)
    }

    /** 光标后是否已有分隔符（空格 / 闭合标点），有则选词不再补尾随空格 */
    private fun nextCharAlreadySeparates(): Boolean {
        val next = runCatching { nextCharProvider?.invoke() }.getOrNull() ?: return false
        return next.isWhitespace() || next in NO_SPACE_BEFORE
    }

    private fun englishCandidates(input: String): List<Candidate> {
        val lower = input.lowercase()

        val result = ArrayList<Candidate>(MAX_CANDIDATES)
        // 第一个候选永远保留“原样输入”，保证直接回车 / 空格不会丢字；
        // 打 isRawInput 来源标记，悬浮皮肤只凭它藏原样（见 CandidateDisplay），
        // 纠错 / 补全候选不标，哪怕文字与输入相同也是真候选
        result += Candidate(text = input, isRawInput = true)
        val seen = HashSet<String>()
        seen += lower

        fun add(word: String) {
            if (!seen.add(word.lowercase())) return
            result += Candidate(text = applyCase(word, input))
        }

        // 拼写纠错紧跟原样输入（teh→the、dont→don't），再是前缀补全
        // （don→don't、don'→don't）；不做空格自动替换，选不选由用户决定，
        // 避免把专有名词擅自改掉。含撇号也纠错 / 补全（旧实现含 ' 就跳过纠错）。
        val words = LinkedHashSet<String>()
        if (currentMode == InputMode.ENGLISH) {
            words += EnglishLexicon.correct(lower, MAX_CORRECTIONS)
        }
        words += EnglishLexicon.suggest(prefix = lower, limit = MAX_CANDIDATES)
        // 个人强词（学过 ≥2 次）置顶：反复选 hello 后，hel 的第一补全应是 hello，
        // 不应仍被拼写纠错 help / held 压住。稳定排序保持其余相对顺序。
        words
            .sortedBy { if (EnglishLexicon.personalUseCount(it) >= 2) 0 else 1 }
            .forEach(::add)
        return result.take(MAX_CANDIDATES)
    }

    /**
     * 候选大小写跟随输入：
     * - 全大写输入（HEL，至少 2 个字母）→ 全大写候选（HELLO / DON'T）；
     *   旧实现只大写首字母，HEL 补出 Hello。
     * - 首字母大写（Hel）→ 首字母大写（Hello）；
     * - 其余（hel / hEL）→ 小写原形。
     */
    private fun applyCase(word: String, input: String): String {
        val letters = input.filter { it.isLetter() }
        return when {
            letters.length >= 2 && letters.all { it.isUpperCase() } -> word.uppercase()
            input.firstOrNull()?.isUpperCase() == true ->
                word.replaceFirstChar { it.uppercaseChar() }

            else -> word
        }
    }

    private companion object {
        /**
         * 英文候选上限（含"原样输入"那一项）。
         *
         * 对齐微信英文：微信是「一页候选 + `∨` 展开更多」；Board 用**同一个可横向滑动的候选栏**，
         * 因此这里给足一整页（与 [com.board.ime.ui.panel.CandidateBar] 的上限一致），
         * 不再像早期那样只给 8 个。多出来的候选横向滑动即可看全。
         */
        const val MAX_CANDIDATES = 50

        /** 拼写纠错候选上限（排在原样输入之后、前缀补全之前） */
        const val MAX_CORRECTIONS = 5

        /** 这些字符前不补尾随空格（中段编辑时光标后已有标点） */
        val NO_SPACE_BEFORE = setOf(
            '.', ',', '!', '?', ';', ':', '%', ')', ']', '}', '>',
            '。', '，', '！', '？', '；', '：', '）', '】', '」', '』',
        )
    }
}
