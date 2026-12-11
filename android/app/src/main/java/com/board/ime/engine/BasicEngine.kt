package com.board.ime.engine

/**
 * 英文 / 拉丁引擎：维护组词字母序列，给出前缀补全 + 拼写纠错候选，
 * 空格 / 回车 / 标点到达时提交上屏。中文 / 日语由 RimeEngine 负责，
 * 本引擎在 RimeEngine 内作为英文 / 数字 / 符号层的委托实现。
 */
class BasicEngine(initialMode: InputMode = InputMode.ENGLISH) : InputEngine {

    override val id: String = "basic"
    override val displayName: String = "Basic Engine"

    private val buffer = StringBuilder()

    /**
     * 联想候选开关。密码 / 邮箱 / 网址 / 声明了 NO_SUGGESTIONS 的输入框里关闭
     * （大厂共识：这些场景不联想、不学习），只保留组词本身，空格 / 回车照常上屏原样输入。
     */
    var suggestionsEnabled: Boolean = true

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
        if (buffer.isEmpty() || !suggestionsEnabled) return emptyList()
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
            if (key.text == "'" && currentMode == InputMode.ENGLISH &&
                buffer.isNotEmpty() && buffer.last().isLetter()
            ) {
                buffer.append(key.text)
                EngineResult.Composing(buffer.toString())
            } else if (buffer.isEmpty()) {
                EngineResult.Ignored
            } else {
                commitWith(suffix = key.text)
            }
        }
    }

    override fun pickCandidate(index: Int): EngineResult {
        if (currentMode == InputMode.CHINESE) return EngineResult.Ignored
        val candidate = candidates().getOrNull(index) ?: return EngineResult.Ignored
        if (!candidate.enabled) return EngineResult.Ignored
        reset()
        // 英文选词后补一个空格，符合 Gboard 的输入习惯；
        // 数字 / 纯符号候选不补，否则「123」会变成「123 」，和后面的标点或单位隔开。
        val suffix = if (currentMode == InputMode.ENGLISH && candidate.text.any { it.isLetter() }) " " else ""
        return EngineResult.Commit(candidate.text + suffix)
    }

    private fun commitWith(suffix: String): EngineResult {
        val text = buffer.toString() + suffix
        reset()
        return EngineResult.Commit(text)
    }

    private fun englishCandidates(input: String): List<Candidate> {
        val lower = input.lowercase()
        val leadingUpper = input.firstOrNull()?.isUpperCase() == true

        val result = ArrayList<Candidate>(MAX_CANDIDATES)
        // 第一个候选永远保留“原样输入”，保证直接回车 / 空格不会丢字
        result += Candidate(text = input)
        val seen = HashSet<String>()
        seen += lower

        fun add(word: String) {
            if (!seen.add(word)) return
            val display = if (leadingUpper) word.replaceFirstChar { it.uppercaseChar() } else word
            result += Candidate(text = display)
        }

        // 拼写纠错紧跟原样输入（teh→the），再是前缀补全；不做空格自动替换，
        // 选不选由用户决定，避免把专有名词擅自改掉。
        if (currentMode == InputMode.ENGLISH && !lower.contains("'")) {
            EnglishLexicon.correct(lower, MAX_CORRECTIONS).forEach(::add)
        }
        EnglishLexicon.suggest(prefix = lower, limit = MAX_CANDIDATES).forEach(::add)
        return result.take(MAX_CANDIDATES)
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
    }
}
