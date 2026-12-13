package com.board.ime.dictionary

/** 自定义词条：用户给定的词 + 输入编码 */
data class CustomWord(val word: String, val code: String)

/**
 * 自定义词的编码规则（纯本地计算，不在按键路径查库）。
 *
 * 编码归一化与写入 Rime `custom_phrase` 的规则保持一致（去掉空格、转小写），
 * 这样「Rime 里怎么匹配」和「Board 侧怎么匹配」不会出现两套标准。
 */
object CustomWordCodes {

    fun normalize(code: String): String = code.replace(" ", "").trim().lowercase()

    /**
     * 简拼：按音节取首字母（`beijingdaxue` → `bjdx`）。
     *
     * 切不出两个及以上音节（例如字母编码 `mail`）时返回空串——这种编码只按原样匹配。
     */
    fun initials(code: String): String {
        val normalized = normalize(code)
        if (normalized.isEmpty()) return ""
        val tokens = PinyinSyllables.segment(normalized).split(' ').filter { it.isNotEmpty() }
        if (tokens.size < 2) return ""
        if (tokens.any { token -> token.any { it < 'a' || it > 'z' } }) return ""
        return tokens.joinToString("") { it.first().toString() }
    }
}

/**
 * `custom_phrase` 候选识别表：判断某个 Rime 候选是不是用户自定义词。
 *
 * librime 的候选没有来源标记：`custom_phrase`（table_translator）候选的
 * comment 为空，与整句候选同形，靠 comment 分不出来；只能拿「词 + 编码」
 * 表与候选文本 / 当前输入串匹配。表由
 * [DictionaryRepository.customPhraseWords] 按实际写入 custom_phrase 的行
 * 构建（含简拼别名行），与 Rime 看到的一致。
 *
 * 判定只看输入与编码的关系：当前输入串（原始按键 / preedit 归一化）
 * 等于表中该词的某个编码，或以该编码为前缀（自定义词只覆盖输入
 * 前段、后段继续组词的情形，如 `bjdx` 里的 `bj`、
 * `beijingdaxue` 里的 `beijing`）。custom_phrase 只在输入精确命中
 * 编码（或覆盖前段）时才出现，输入判据足够。
 *
 * 不看候选自带编码（comment）：同名普通候选的词库编码可能恰好等于
 * 自定义编码——输入 `shoudu` 时「北京」编码 `bei jing` 在表内、
 * 输入 `beijing` 时「北京大学」整词补全编码 `beijingdaxue` 在表内，
 * 按候选编码判定会把这类普通候选误降序。
 *
 * 不做反向前缀（编码以输入为前缀）：`enable_completion=false` 的
 * custom_phrase 不会因打了编码前半截就出现，那时同名候选是词库的
 * 整词补全，不能误伤。双拼下原始按键是键位编码、preedit 是全拼，
 * 调用方把两者都传进来即可命中全拼编码。
 */
class CustomPhraseMatcher(words: List<CustomWord>) {

    /** 词 → 编码集合（编码已归一化） */
    private val codesByWord: Map<String, Set<String>> = buildMap {
        words.forEach { word ->
            val code = CustomWordCodes.normalize(word.code)
            if (word.word.isEmpty() || code.isEmpty()) return@forEach
            val existing = get(word.word)
            put(word.word, if (existing == null) setOf(code) else existing + code)
        }
    }

    val isEmpty: Boolean get() = codesByWord.isEmpty()

    /**
     * [text] 是否为自定义词候选。
     *
     * @param candidateCode 候选 comment（真实编码，可能为空 / 带音节空格）。
     * 保留参数供调用方传全信息，但判定不用它：候选编码与自定义编码相等
     * 区分不了词库整词补全 / 无关输入的同名普通候选（见类注释）。
     * @param inputs 当前输入串的各种形态（原始按键、preedit），内部归一化
     */
    fun isCustomCandidate(
        text: String,
        @Suppress("UNUSED_PARAMETER") candidateCode: String,
        inputs: Collection<String>,
    ): Boolean {
        val codes = codesByWord[text] ?: return false
        return inputs.any { raw ->
            val input = CustomWordCodes.normalize(raw).replace("'", "")
            input.isNotEmpty() && codes.any { code -> input == code || input.startsWith(code) }
        }
    }

    /**
     * 隐私门内的候选顺序：自定义词降到全部普通候选之后（仍可点选，
     * 但不占首位、不抢空格 / 回车）；若只剩自定义词则全部过滤，
     * 否则它仍是首位、空格照样选它。普通候选与自定义词各自保持原序。
     *
     * @return 保留的候选下标（按新顺序）
     */
    fun gatedOrder(
        texts: List<String>,
        candidateCodes: List<String>,
        inputs: Collection<String>,
    ): List<Int> {
        if (isEmpty || texts.isEmpty()) return texts.indices.toList()
        val normal = ArrayList<Int>(texts.size)
        val custom = ArrayList<Int>()
        texts.forEachIndexed { index, text ->
            if (isCustomCandidate(text, candidateCodes.getOrElse(index) { "" }, inputs)) {
                custom += index
            } else {
                normal += index
            }
        }
        if (custom.isEmpty()) return texts.indices.toList()
        return if (normal.isEmpty()) emptyList() else normal + custom
    }
}

/**
 * 换行词条的匹配表。
 *
 * Rime 的 `custom_phrase` 是逐行文本，词条里的换行放不进去，
 * 所以这类词条（长句 / 多行地址）由 Board 直接上屏；这里只做「编码 → 词条」的内存查表。
 * 在进入输入框时一次性构建，按键时只做 HashMap 查询。
 */
class CustomWordIndex(words: List<CustomWord>) {

    private val byCode = HashMap<String, MutableList<CustomWord>>()

    init {
        words.forEach { word ->
            val code = CustomWordCodes.normalize(word.code)
            if (code.isEmpty()) return@forEach
            byCode.getOrPut(code) { ArrayList() } += word
            val initials = CustomWordCodes.initials(code)
            if (initials.isNotEmpty() && initials != code) {
                byCode.getOrPut(initials) { ArrayList() } += word
            }
        }
    }

    /** 当前拼音 / 编码命中的词条（按添加顺序，稳定不抖动） */
    fun match(composing: CharSequence): List<CustomWord> {
        if (composing.isEmpty()) return emptyList()
        // preedit 带音节分隔空格（zi jie），与写入 custom_phrase 的归一化保持一致
        return byCode[CustomWordCodes.normalize(composing.toString())].orEmpty()
    }
}
