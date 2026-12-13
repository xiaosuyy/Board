package com.board.ime.engine

/**
 * 候选重排：精确 / 简拼精确候选排在纠错、模糊派生候选之前。
 *
 * 判定统一走 [classify] 一份逻辑，[exactFirstOrder] /
 * [groupedExactOrder] 共用，避免两处判定漂移。
 *
 * 桶（顺序）：精确（含整词补全）→ 简拼精确 → 部分覆盖（逐字选词）→
 * 未知编码（空 comment：自定义词 / 整句 / 长编码被 spelling_hints 截断）
 * → 纠错派生（键盘相邻 / 编辑距离）→ 模糊派生（平翘舌、n/l、前后鼻音等）。
 *
 * 模糊单独成桶排最后：非模糊候选 ≥8 个时前 10 名模糊最多 2 个；
 * 非模糊不足时模糊补位不留空。模糊只降序不删除（生产路径不封顶），
 * 展开格后段仍能看到。纠错排在模糊之前：打错意图比口音意图更明确。
 *
 * 关键规则：
 * - 简拼判定按「输入字母串对候选音节序列」的对齐做 DP，不要求一 token
 *   一音节：`sb an`、`sban`、`bj`、`bjdx`、`wsm`、`ni z d` 都能把
 *   随便 / 上班 / 北京 / 北京大学 / 为什么 / 你知道归入简拼精确组。
 * - 空 comment 不算精确、不触发派生封顶：自定义词已有 initial_quality
 *   加持，不能再靠「精确」双重压制；派生封顶只在真有精确 / 简拼候选时生效，
 *   `bj` 时北京不会因同页有自定义词被封顶丢弃。
 * - 完整音节前缀分两种：以鼻音韵尾收尾的完整音节（`xian`→`xiang`、
 *   `jin`→`jing`）是前后鼻音派生；以元音收尾的开音节出现在输入末尾
 *   （`bei ji`→北京、`ji`→京、`zha`→张）是还没打完的前缀补全，
 *   归简拼组不误判派生。输入含残段（如 `sb an` 的 ban 对 bian）
 *   时同样放宽，因为残段本身已表明是简拼意图。
 * - 半截声母区分只在单字母输入时重排：输入 `s` 时 `si`（声母恰为 s）
 *   排在 `shi`（声母 sh）之前，`z` 时 `zi` 在 `zhi` 之前。多音节
 *   简拼（如 `sban` 上班 s→sh）声母吻合度不覆盖 librime 词频原序，
 *   否则三班（san ban 声母全对）会压过高频的上班。
 * - 连打未切分 token 先二次切分再判定：`xiangqu` 的想去人是整词补全、
 *   `busi hua` 的不/不思是 partial、`busi jin` 的 bu si jing 是模糊
 *   派生（残段假象不能让 jin→jing 逃进简拼桶）。
 * - partial 必须音节边界对齐：候选编码音节序列是输入音节序列的真前缀。
 * - 组词含数字 / 符号（如自定义编码 `abc123`）时仍对字母部分判定，
 *   纯数字 preedit（T9）不参与。
 */
object CandidateRanking {

    private enum class Bucket { EXACT, ABBREV, PARTIAL, UNKNOWN, DERIVED, FUZZY }

    private class Classified(
        val buckets: Map<Bucket, List<Int>>,
        val hasRealExact: Boolean,
    )

    fun exactFirstOrder(
        comments: List<String>,
        preedit: String,
        maxDerived: Int = Int.MAX_VALUE,
    ): List<Int> {
        if (comments.size < 2) return comments.indices.toList()
        val c = classify(comments, preedit) ?: return comments.indices.toList()
        if (!c.hasRealExact) {
            // 无精确 / 简拼候选（打错、纯纠错）：保持 librime 原序、不封顶。
            // 未知编码候选也不触发封顶（bj + 自定义词时北京不能被丢弃）。
            return comments.indices.toList()
        }
        return assemble(c, maxDerived)
    }

    /**
     * 长输入候选顺序：精确划分后，首个整句保留原位，其余整句
     * 不删除、移到末尾降序；其余候选保持桶内原序——词与单字
     * 不再分层，精确单字不会被
     * 全部词组整体压后。无真精确候选时不重排（纠错原序）。
     * [syllables] 是调用方数的 token 数；残段 token 不算音节，
     * 这里按 preedit 重新数有效音节，避免 `a b c d` 触发整句分组。
     */
    fun groupedExactOrder(
        texts: List<String>,
        comments: List<String>,
        preedit: String,
        syllables: Int,
        maxDerived: Int = Int.MAX_VALUE,
    ): List<Int> {
        if (texts.size < 2 || texts.size != comments.size) return texts.indices.toList()
        val effective = effectiveSyllables(preedit)
        if (effective < 3) return exactFirstOrder(comments, preedit, maxDerived)
        val c = classify(comments, preedit) ?: return texts.indices.toList()
        if (!c.hasRealExact) return texts.indices.toList()
        val ordered = assemble(c, maxDerived)
        val hasWordOrChar = ordered.any { codePointCount(texts[it]) in 1..4 }
        if (!hasWordOrChar) return ordered
        // 长词/整句不删除只降序：首个整句保留原位，其余整句移到末尾
        var sentenceKept = false
        val head = ArrayList<Int>()
        val tailSentences = ArrayList<Int>()
        for (index in ordered) {
            if (codePointCount(texts[index]) > 4) {
                if (sentenceKept) tailSentences += index
                else { sentenceKept = true; head += index }
            } else {
                head += index
            }
        }
        return head + tailSentences
    }

    /**
     * 桶序拼装。maxDerived 是纠错+模糊合计封顶（旧调用兼容）；
     * 生产路径传 Int.MAX_VALUE 只降序不删词，模糊在展开格后段可见。
     */
    private fun assemble(c: Classified, maxDerived: Int): List<Int> {
        // 负封顶（调用方算错）按 0 处理，take(负数) 会直接抛异常崩键盘
        val cap = maxDerived.coerceAtLeast(0)
        val correction = c.buckets.getValue(Bucket.DERIVED)
        val fuzzy = c.buckets.getValue(Bucket.FUZZY)
        val keptCorrection = correction.take(cap)
        val keptFuzzy = fuzzy.take((cap - keptCorrection.size).coerceAtLeast(0))
        return c.buckets.getValue(Bucket.EXACT) +
            c.buckets.getValue(Bucket.ABBREV) +
            // partial 不删除只降序：前段保留原位，超出部分移到派生之后
            c.buckets.getValue(Bucket.PARTIAL).take(MAX_PARTIAL_CANDIDATES) +
            c.buckets.getValue(Bucket.UNKNOWN) +
            keptCorrection +
            keptFuzzy +
            c.buckets.getValue(Bucket.PARTIAL).drop(MAX_PARTIAL_CANDIDATES)
    }

    /**
     * 有效音节数：完整音节才计数，残段（sb / ky / 单字母）不算。
     * 连打 token 二次切分后计数（busi = bu + si 两个音节），
     * 与空格切分的同一输入得到相同结果，整句分组不因连打失效。
     */
    fun effectiveSyllables(preedit: String): Int =
        expandedTokens(preedit).count { it in COMPLETE_SYLLABLES }

    /** preedit token 二次切分展开：busi hua → [bu, si, hua]，残段保持整段。 */
    private fun expandedTokens(preedit: String): List<String> =
        tokens(preedit).flatMap { splitCompleteSyllables(it) ?: listOf(it) }

    fun isCompleteSyllable(syllable: String): Boolean =
        normalize(syllable) in COMPLETE_SYLLABLES

    /**
     * 把一个 token 完整切成合法音节序列（拆解选词二次切分用）。
     *
     * 引擎 preedit 有时不切分连打全拼（`busi hua` 的 busi），段直接
     * 用 token 会整块一段。token 本身是合法单音节（xian）或无法完整
     * 切分（sb / ky 残段、haiy 尾残段）时返回 null，调用方保持整段。
     * 多种切法时取音节数最少、同数取首音节最长（fangan→fang|an）。
     */
    fun splitCompleteSyllables(token: String): List<String>? {
        // 含数字/符号的 token（自定义编码等）不切，避免 normalize 吞字符
        if (token.any { !it.isLetter() }) return null
        val input = normalize(token)
        if (input.length < 2 || input in COMPLETE_SYLLABLES) return null
        // best[i] = input[i..] 的最优切分；从后往前 DP
        val best = arrayOfNulls<List<String>>(input.length + 1)
        best[input.length] = emptyList()
        for (i in input.length - 1 downTo 0) {
            var chosen: List<String>? = null
            val maxLen = minOf(6, input.length - i) // 最长音节 zhuang 等 6 字母
            for (len in 1..maxLen) {
                val head = input.substring(i, i + len)
                if (head !in COMPLETE_SYLLABLES) continue
                val tail = best[i + len] ?: continue
                val candidate = listOf(head) + tail
                if (chosen == null || candidate.size < chosen.size ||
                    (candidate.size == chosen.size && len > chosen[0].length)
                ) {
                    chosen = candidate
                }
            }
            best[i] = chosen
        }
        return best[0]?.takeIf { it.size >= 2 }
    }

    /**
     * 输入串能否按简拼对齐候选编码（拆解残段匹配用）：
     * `sb` 对 `shang ban`（上班）、`ky` 对 `ke yi`（可以）为真，
     * 对单音节 `shang`（上）为假——残段候选是多字简拼词，不是单字。
     */
    fun matchesAbbreviation(input: String, code: String): Boolean {
        val normalized = normalize(input)
        if (normalized.isEmpty()) return false
        val codeSyllables = tokens(code)
        if (codeSyllables.size < 2) return false
        return abbrevScore(normalized, listOf(normalized), codeSyllables, hasResidual = true) != null
    }

    // ------------------------------------------------------------ 分类

    private fun classify(comments: List<String>, preedit: String): Classified? {
        val toks = tokens(preedit)
        if (toks.isEmpty()) return null
        val input = toks.joinToString("")
        if (input.isEmpty()) return null
        // 连打全拼 token 二次切分（busi→bu si、xiangqu→xiang qu）：
        // 补全 / partial / 模糊 / 简拼放宽判定全部按展开后的音节序列，
        // 否则想去人（xiang qu ren 对 xiangqu）看不出整词补全、
        // 不/不思（bu、bu si 对 busi hua）看不出 partial 而落纠错桶。
        val expandedToks = toks.flatMap { splitCompleteSyllables(it) ?: listOf(it) }
        // 含残段（展开后仍非完整音节）= 简拼意图，完整音节前缀放宽判定。
        // 必须按展开后判：busi 本身不是完整音节，但展开 bu si 全是完整
        // 音节，busi jin 的 bu si jing 不能借残段假象把 jin→jing
        // 放宽成简拼，必须落模糊桶。
        val hasResidual = expandedToks.any { it !in COMPLETE_SYLLABLES }
        val buckets = Bucket.entries.associateWith { ArrayList<Int>() }
        val abbrevScore = HashMap<Int, Int>()
        // 一页 100 个候选里同编码大量重复（同音字）：token 化与 DP 结果按
        // 编码缓存，每种编码只算一次，避免每键重复跑 DP。
        val syllableCache = HashMap<String, List<String>>()
        val scoreCache = HashMap<String, Int?>()
        comments.forEachIndexed { index, comment ->
            val codeSyllables = syllableCache.getOrPut(comment) { tokens(comment) }
            if (codeSyllables.isEmpty()) {
                buckets.getValue(Bucket.UNKNOWN) += index
                return@forEachIndexed
            }
            val code = codeSyllables.joinToString("")
            val bucket = when {
                // 精确：编码字母与输入一致且音节切分可对齐
                code == input && syllableAlignable(toks, codeSyllables) -> Bucket.EXACT
                // 整词补全：候选音节以输入音节序列为真前缀（xiang qu ren
                // 对 xiang qu，也对连打未切分的 xiangqu）
                codeSyllables.size > expandedToks.size &&
                    codeSyllables.subList(0, expandedToks.size) == expandedToks -> Bucket.EXACT
                else -> {
                    val score = if (scoreCache.containsKey(comment)) {
                        scoreCache[comment]
                    } else {
                        abbrevScore(input, expandedToks, codeSyllables, hasResidual)
                            .also { scoreCache[comment] = it }
                    }
                    if (score != null) {
                        abbrevScore[index] = score
                        Bucket.ABBREV
                    } else if (isPartial(expandedToks, codeSyllables)) {
                        Bucket.PARTIAL
                    } else if (isFuzzyDerived(expandedToks, codeSyllables)) {
                        Bucket.FUZZY
                    } else {
                        Bucket.DERIVED
                    }
                }
            }
            buckets.getValue(bucket) += index
        }
        // 简拼组内排序：声母吻合度只在单字母输入时重排（s 时 si 在
        // shi 前、z 时 zi 在 zhi 前，此时声母是否恰好相等是主要信号）。
        // 多音节简拼保 librime 原序（词频）：sban 的上班（s→sh 有
        // 宽松惩罚）不能被三班（san ban 声母全对）靠吻合度压过，
        // 词频差异远比单个声母是否写全重要。sortedBy 稳定，同分保原序。
        val abbrev = buckets.getValue(Bucket.ABBREV)
        val sortedAbbrev = if (input.length == 1) {
            abbrev.sortedBy { abbrevScore[it] ?: 0 }
        } else {
            abbrev.toList()
        }
        val finalBuckets = buckets.mapValues { (bucket, list) ->
            if (bucket == Bucket.ABBREV) sortedAbbrev else list.toList()
        }
        val hasRealExact = finalBuckets.getValue(Bucket.EXACT).isNotEmpty() ||
            finalBuckets.getValue(Bucket.ABBREV).isNotEmpty()
        return Classified(finalBuckets, hasRealExact)
    }

    /**
     * 输入 token 能否切分对齐候选音节（每 token = 若干完整音节拼接）。
     * 连打全拼 xiangqu 对 xiang qu 是对齐；反过来输入已用隔音符
     * 明确切开 xi'an，候选 xian（先）把两个 token 并成一个音节，
     * 不是精确——旧实现只比字母串，xi'an 时先会压过西安。
     */
    private fun syllableAlignable(toks: List<String>, codeSyllables: List<String>): Boolean {
        var codeIndex = 0
        for (token in toks) {
            var consumed = 0
            while (consumed < token.length) {
                if (codeIndex >= codeSyllables.size) return false
                val syllable = codeSyllables[codeIndex]
                if (!token.regionMatches(consumed, syllable, 0, syllable.length)) {
                    return false
                }
                consumed += syllable.length
                codeIndex++
            }
            if (consumed != token.length) return false
        }
        return codeIndex == codeSyllables.size
    }

    /**
     * 模糊派生判定：候选音节与输入音节逐个对齐（候选可更长=补全、
     * 可更短=逐字），每对要么相同要么是模糊音等价对，至少一对不同。
     * 纠错候选（tai 对 yao、hao 对 hai）音节不等价，不入此桶。
     */
    private fun isFuzzyDerived(toks: List<String>, codeSyllables: List<String>): Boolean {
        if (toks.isEmpty() || codeSyllables.isEmpty()) return false
        // 输入含残段（简拼）时音节不对齐，不判模糊（简拼桶已处理）
        if (toks.any { it !in COMPLETE_SYLLABLES }) return false
        val n = minOf(toks.size, codeSyllables.size)
        var differs = false
        for (i in 0 until n) {
            val a = toks[i]
            val b = codeSyllables[i]
            if (a == b) continue
            if (!fuzzySyllablePair(a, b)) return false
            differs = true
        }
        return differs
    }

    /** 拆解段模糊候选判定：段拼音与候选编码逐音节模糊等价 */
    fun isFuzzyCandidate(input: String, code: String): Boolean =
        isFuzzyDerived(expandedTokens(input), tokens(code))

    /** 两音节是否模糊音等价（对应 pinyin.yaml 模糊分组）。 */
    private fun fuzzySyllablePair(a: String, b: String): Boolean {
        if (setOf(a, b) in FUZZY_WHOLE_PAIRS) return true
        val (initialA, finalA) = splitInitial(a)
        val (initialB, finalB) = splitInitial(b)
        val initialOk = initialA == initialB ||
            setOf(initialA, initialB) in FUZZY_INITIAL_PAIRS
        if (!initialOk) return false
        if (finalA == finalB) return true
        return setOf(finalA, finalB) in FUZZY_FINAL_PAIRS
    }

    private fun splitInitial(syllable: String): Pair<String, String> {
        val initial = initialOf(syllable)
        // 零声母音节（a/an/ang…）initialOf 会误取首字母，单独处理
        return if (syllable[0] in "aeo") "" to syllable
        else initial to syllable.drop(initial.length)
    }

    private val FUZZY_INITIAL_PAIRS: Set<Set<String>> = setOf(
        setOf("z", "zh"), setOf("c", "ch"), setOf("s", "sh"),
        setOf("n", "l"), setOf("r", "l"), setOf("r", "y"),
        setOf("j", "z"), setOf("q", "c"), setOf("x", "s"),
    )

    private val FUZZY_FINAL_PAIRS: Set<Set<String>> = setOf(
        setOf("en", "eng"), setOf("in", "ing"),
        setOf("an", "ang"), setOf("ian", "iang"), setOf("uan", "uang"),
        setOf("eng", "ong"), setOf("ei", "i"), setOf("ei", "ui"),
        setOf("un", "vn"), setOf("ong", "iong"),
    )

    /** 整音节模糊对（h/f 混淆、尖团、中原官话等无法按声韵拆的）。 */
    private val FUZZY_WHOLE_PAIRS: Set<Set<String>> = setOf(
        setOf("hu", "fu"), setOf("hong", "feng"), setOf("hui", "fei"),
        setOf("hun", "fen"), setOf("hua", "fa"), setOf("huo", "fo"),
        setOf("ren", "yin"), setOf("reng", "ying"),
        setOf("ji", "zi"), setOf("qi", "ci"), setOf("xi", "si"),
        setOf("jian", "zian"), setOf("qian", "cian"), setOf("xian", "sian"),
        setOf("ju", "zv"), setOf("qu", "cv"), setOf("xu", "sv"),
        setOf("fei", "fi"), setOf("wei", "vi"),
        setOf("nei", "nui"), setOf("lei", "lui"),
        setOf("bo", "beh"), setOf("po", "peh"), setOf("mo", "meh"),
        setOf("ge", "geh"), setOf("ke", "keh"), setOf("he", "heh"),
        setOf("jie", "jiai"), setOf("qie", "qiai"), setOf("xie", "xiai"),
        setOf("jue", "juo"), setOf("que", "quo"), setOf("xue", "xuo"),
        setOf("lve", "lvo"), setOf("nve", "nvo"),
    )

    /** partial：候选音节序列是输入音节序列的真前缀（音节边界对齐）。 */
    private fun isPartial(toks: List<String>, codeSyllables: List<String>): Boolean {
        if (codeSyllables.size >= toks.size) return false
        return toks.subList(0, codeSyllables.size) == codeSyllables
    }

    /**
     * 简拼对齐 DP：把输入字母串切成 codeSyllables.size 段，
     * 每段是对应音节的前缀。返回声母不吻合惩罚分（越小越靠前），
     * 不可对齐返回 null。
     *
     * 段规则：
     * - 段 == 音节：精确段，0 分
     * - 段 == 声母（zh/ch/sh 或首字母）：标准简拼，0 分
     * - 段是单字母且音节声母为 zh/ch/sh：宽松简拼（z→zhi），1 分惩罚
     * - 段长度 > 声母长度且是音节真前缀：未打完音节；
     *   段本身是完整音节时（jin→jing、ban→bian）默认拒绝，
     *   输入含残段时放宽（sb an → sui bian 的 ban 段）
     */
    private fun abbrevScore(
        input: String,
        toks: List<String>,
        codeSyllables: List<String>,
        hasResidual: Boolean,
    ): Int? {
        val n = codeSyllables.size
        // 剪枝：每段至少 1 字母、至多音节全长，输入长度不在
        // [音节数, 编码总长] 内不可能对齐，直接拒绝不跑 DP。
        if (input.length < n) return null
        var totalLength = 0
        for (syllable in codeSyllables) totalLength += syllable.length
        if (input.length > totalLength) return null
        // 首字母不对齐必然无解（每段都是对应音节的前缀）
        if (input[0] != codeSyllables[0][0]) return null
        val inf = Int.MAX_VALUE / 2
        val dp = Array(n + 1) { IntArray(input.length + 1) { inf } }
        dp[0][0] = 0
        for (j in 1..n) {
            val syllable = codeSyllables[j - 1]
            // 段长上限 = 音节全长（最长 6，如 zhuang）：k 只回看这么多，
            // DP 从 O(音节数 × 输入长²) 降到 O(音节数 × 输入长 × 6)，
            // 且不切 substring 分配（regionMatches 原地比较）。
            val maxChunk = minOf(syllable.length, input.length)
            for (i in j..input.length) {
                val kFrom = maxOf(j - 1, i - maxChunk)
                for (k in kFrom until i) {
                    if (dp[j - 1][k] >= inf) continue
                    val chunkLength = i - k
                    if (!syllable.regionMatches(0, input, k, chunkLength)) continue
                    val cost = chunkCost(
                        input, k, chunkLength, syllable, hasResidual,
                        isLastSyllable = j == n,
                    ) ?: continue
                    dp[j][i] = minOf(dp[j][i], dp[j - 1][k] + cost)
                }
            }
        }
        val result = dp[n][input.length]
        return if (result >= inf) null else result
    }

    private fun chunkCost(
        input: String,
        start: Int,
        chunkLength: Int,
        syllable: String,
        hasResidual: Boolean,
        isLastSyllable: Boolean,
    ): Int? {
        if (chunkLength == syllable.length) return 0
        val initial = initialOf(syllable)
        if (chunkLength == initial.length &&
            syllable.regionMatches(0, initial, 0, chunkLength) &&
            input.regionMatches(start, initial, 0, chunkLength)
        ) return 0
        if (chunkLength == 1 && initial.length == 2) return 1 // z→zhi 宽松简拼
        if (chunkLength > initial.length) {
            // 未打完音节；完整音节前缀默认是模糊派生（jin→jing、xian→xiang），
            // 例外：
            //  - 输入含残段（sb an → sui bian），残段已表明简拼意图；
            //  - 末段是元音收尾的开音节（bei ji→北京、ji→京、zha→张）：
            //    韵尾还没打，是前缀补全不是前后鼻音混淆。
            //    以 n/ng 收尾的完整音节（jin/xian/ban）不适用此例外。
            val chunk = input.substring(start, start + chunkLength)
            if (chunk in COMPLETE_SYLLABLES && !hasResidual) {
                val openSyllableCompletion = isLastSyllable &&
                    chunk.last() in "aeiouv"
                if (!openSyllableCompletion) return null
                return 1 // 补全排在声母简拼之后、派生之前
            }
            return 0
        }
        return null
    }

    /**
     * 选了某候选后，原始输入还剩多少没被覆盖（select 兜底重喂用）。
     *
     * 把原始输入的前缀按「每段是候选对应音节的前缀」对齐，取**最长**
     * 可对齐覆盖，剩余即未选部分：`bjdx` 选北京（bei jing）覆盖 `bj`，
     * 剩 `dx`；`beijing` 选北京覆盖全串；`bei ji` 选北京覆盖全串；
     * `ni hao` 选你（ni）剩 `hao`。九键数字输入同理按音节的数字
     * 序列对齐（`2539` 选北京剩 `39`）。
     *
     * @return 剩余输入串（可能为空）；无法对齐（纠错派生 / 双拼按键 /
     *   无编码）返回 null，调用方走自己的兜底，不得据此丢弃剩余。
     */
    fun remainingAfterCandidate(rawInput: String, candidateCode: String): String? {
        val codeSyllables = tokens(candidateCode)
        if (codeSyllables.isEmpty()) return null
        val input = rawInput.lowercase().replace('ü', 'v')
            .filter { it in 'a'..'z' || it in '0'..'9' }
        if (input.isEmpty()) return null
        val digitInput = input.all { it in '0'..'9' }
        // 每音节的可对齐序列：全拼是音节本身，九键是音节的数字序列
        val sequences = codeSyllables.map { syllable ->
            if (digitInput) syllable.map { T9_DIGIT.getValue(it) }.joinToString("")
            else syllable
        }
        // reachable[j] = 用前 j 个音节能覆盖到的输入位置集合
        var reachable = setOf(0)
        for (sequence in sequences) {
            val next = HashSet<Int>()
            for (pos in reachable) {
                val maxChunk = minOf(sequence.length, input.length - pos)
                for (chunkLength in 1..maxChunk) {
                    if (sequence.regionMatches(0, input, pos, chunkLength)) {
                        next += pos + chunkLength
                    }
                }
            }
            if (next.isEmpty()) return null
            reachable = next
        }
        val covered = reachable.max()
        return input.substring(covered)
    }

    /** 手动选词时当前方案的编码形态，剩余输入必须按它对齐，不能混算。 */
    enum class RemainingScheme { FULL_PINYIN, DOUBLE_PINYIN, T9, JAPANESE }

    /**
     * 手动选词（无联想不走 native select / select 无提交兜底）后，
     * 原始输入还剩多少要重喂继续选词。按当前方案编码对齐：
     *
     * - 双拼：每音节恰 2 键，覆盖音节数（编码音节数，空编码用候选
     *   字数）×2 键即已选部分。绝不能拿双拼按键去对全拼编码做前缀
     *   对齐——`bj jy` 选北京（bei jing）会对齐出 b+j、把第二音节
     *   的按键当剩余重喂，组词里留一个 jing。覆盖音节数 ≥ 组词
     *   音节数（补全候选）时剩余为空。
     * - 九键：编码对齐优先于首选总字数——首选不覆盖整段（总字数
     *   偏小）时不能据此清空丢尾巴，首选是补全长词（总字数虚高）
     *   时不能据此切段重喂已选；总字数只作空编码切段的提示，
     *   且要与数字串的合法音节切段互相校验。编码是拼音时按音节
     *   数字序列对齐（2539 选北京剩 39）；编码是数字串时其长度
     *   就是覆盖的数字数；空编码把数字串按合法音节数字型切段，
     *   候选字数段即已选，尾巴保留不丢、已选不重喂。
     * - 日语：编码是罗马字时按罗马字对齐；空编码先用送假名对齐
     *   组词假名（食べる 的 べる 在 たべるに 第 2 拍起，覆盖
     *   3 拍剩 ni，不能按每字 2 拍估成 6 拍吞掉 ni），汉字段
     *   再用整句候选的假名锚点校准（東に 的 に 在 ひがしに
     *   第 4 拍，東 覆盖 3 拍剩 ni，不能估 2 拍剩 shini 重喂）；
     *   无锚点才按拍数估（纯汉字每字约 2 拍、送假名精确计拍），
     *   按拍切罗马字保留尾巴。
     * - 全拼：组词音节完整时按覆盖音节数切（纠错候选 tai shang
     *   对 yao shang ban 也切前两音节，剩 ban，不因对齐失败丢尾巴，
     *   也不像前缀对齐那样把 hai 切成 ha 留 i）；简拼残段走
     *   [remainingAfterCandidate] 对齐；空编码残段按简拼单位解析
     *   （bjdx 是 b|j|d|x 四个声母单位，首选即北京、总字数提示
     *   =候选字数时也不能据此清空，dx 保留），后半段不丢。
     *
     * @param rawInput 原始按键串（双拼按键 / 九键数字 / 罗马字 / 全拼），
     *   不是 preedit 显示串；为空时返回空（无按键可重喂，
     *   不能拿双拼 preedit 全拼当按键重喂）。
     * @param preedit 组词显示串（双拼为转换后的全拼，九键为数字，
     *   日语为罗马字），用于数组词音节数。
     * @param composing 当前组词（九键为首选候选文本，日语为假名），
     *   空编码时推总字数 / 总拍数。
     * @param totalCandidateChars 首选候选字数（整句总字数提示），
     *   0 表示未知。只是提示：首选可能不覆盖整段、也可能是
     *   补全长词，绝不能当硬门在编码对齐之前清空 / 切段。
     * @param totalCandidateText 整句候选文本（日语空编码校准用：
     *   候选为其前缀时，整句里的假名锚点决定汉字段拍数），
     *   空表示未知。
     */
    fun remainingAfterSelection(
        rawInput: String,
        preedit: String,
        composing: String,
        candidateCode: String,
        candidateText: String,
        scheme: RemainingScheme,
        totalCandidateChars: Int = 0,
        totalCandidateText: String = "",
    ): String {
        if (rawInput.isBlank()) return ""
        return when (scheme) {
            RemainingScheme.DOUBLE_PINYIN ->
                remainingDoublePinyin(rawInput, preedit, candidateCode, candidateText)
            RemainingScheme.T9 ->
                remainingT9(rawInput, composing, candidateCode, candidateText, totalCandidateChars)
            RemainingScheme.JAPANESE ->
                remainingJapanese(
                    rawInput, composing, candidateCode, candidateText,
                    totalCandidateChars, totalCandidateText,
                )
            RemainingScheme.FULL_PINYIN ->
                remainingFullPinyin(rawInput, preedit, candidateCode, candidateText, totalCandidateChars)
        }
    }

    private fun remainingDoublePinyin(
        rawInput: String,
        preedit: String,
        candidateCode: String,
        candidateText: String,
    ): String {
        // 按键串只留双拼键位字符（含微软/搜狗/紫光的 ; 与自定义编码字符）
        val raw = rawInput.lowercase().filter {
            it in 'a'..'z' || it in '0'..'9' || it in ";@._-'"
        }
        if (raw.isEmpty()) return ""
        // 自定义编码候选（@qq → @qq.com）：候选文本以输入为前缀即全覆盖
        if (candidateText.startsWith(raw)) return ""
        val expanded = expandedTokens(preedit)
        val keyCount = raw.count { it != '\'' }
        val totalSyllables = if (expanded.isNotEmpty()) expanded.size
            else (keyCount + 1) / 2
        val codeSyllables = tokens(candidateCode)
        val coveredSyllables = if (codeSyllables.isNotEmpty()) codeSyllables.size
            else candidateUnits(candidateText)
        if (coveredSyllables >= totalSyllables) return ""
        return dropCounted(raw, coveredSyllables * 2) { it != '\'' }
    }

    private fun remainingT9(
        rawInput: String,
        composing: String,
        candidateCode: String,
        candidateText: String,
        totalCandidateChars: Int,
    ): String {
        val raw = rawInput.filter { it in '0'..'9' }
        if (raw.isEmpty()) {
            // 非数字自定义编码：候选以输入为前缀即全覆盖，其余不重喂
            return ""
        }
        val coveredChars = candidateUnits(candidateText)
        // 首选总字数只是提示，不能当硬门：首选不覆盖整段时它偏小
        // （北京大学数字串首选只有北京，covered>=total 就清空会丢
        // 大学尾巴），首选是补全长词时它虚高（北京数字串首选
        // 北京大学，按 total 切 4 段会把已选切出尾巴重喂）。
        // 编码对齐与数字串本身的切段证据都排在它前面。
        val totalChars = when {
            totalCandidateChars > 0 -> totalCandidateChars
            else -> wordCharCount(composing)
        }
        val codeSyllables = tokens(candidateCode)
        if (codeSyllables.isNotEmpty()) {
            // 拼音编码对齐优先（简拼 2539 / 全码都成立）：对齐出的
            // 尾巴与 total 提示矛盾时以对齐为准，尾巴不丢。
            remainingAfterCandidate(raw, candidateCode)?.let { return it }
            // 编码音节的前缀已吃完整个输入、后面还有未打的音节：
            // 补全候选（北京数字串选北京大学），剩余为空，
            // 不能再按虚高的 total 切段重喂。
            if (t9CodeConsumesAll(raw, codeSyllables)) return ""
        }
        val codeDigits = candidateCode.filter { it in '0'..'9' }
        if (codeDigits.isNotEmpty()) {
            // 数字编码长度 = 覆盖数字数（纠错编码数字不同也按长度切，
            // 尾巴不丢）；编码不短于输入是补全/简拼输入全覆盖。
            return if (codeDigits.length < raw.length) {
                raw.drop(codeDigits.length)
            } else {
                ""
            }
        }
        // 空编码：先看数字串能否干净地切成全长合法音节段
        // （每段 ≥2 位且是合法音节数字型）。能干净切分是全码输入
        // 的强证据，段数即实际音节数，total 偏小（首选不覆盖
        // 整段）或虚高（首选补全长词）都不推翻它；只有 total
        // ≥ 数字位数时纯简拼解释（每字 1 位）同样成立，才让
        // total 参与切段（2539 首选北京大学按 4 段切剩 39）。
        val unconstrained = segmentT9Digits(raw, 0)
        if (unconstrained != null &&
            unconstrained.all { it.length >= 2 && it in T9_SYLLABLE_PATTERNS } &&
            totalChars < raw.length
        ) {
            if (unconstrained.size <= coveredChars) return ""
            return raw.drop(unconstrained.take(coveredChars).sumOf { it.length })
        }
        // 简拼/混合输入：total 提示参与切段，但先封顶到数字位数
        // （每字至少 1 位，超出部分必是补全虚高，如 25 首选
        // 北京大学 total=4，实际至多 2 字，选北京剩余为空）。
        val effectiveTotal = if (totalChars > 0) minOf(totalChars, raw.length) else 0
        val segments = segmentT9Digits(raw, effectiveTotal)
        if (segments != null) {
            if (segments.size <= coveredChars) return ""
            return raw.drop(segments.take(coveredChars).sumOf { it.length })
        }
        if (effectiveTotal in 1..coveredChars && raw.length > coveredChars &&
            raw.length <= coveredChars * 2
        ) {
            // 按 total 段数根本切不开（2539 total=2 切不出 2 段）：
            // total 解释不了整个输入，首选没覆盖整段、尾巴真实
            // 存在。简拼形态下每字约 1 位，按候选字数切，dx 不丢。
            return raw.drop(coveredChars)
        }
        // 切段失败（纠错数字串）：按字数比例推，不整段丢弃尾巴
        if (effectiveTotal > coveredChars && coveredChars > 0) {
            val coveredDigits = (raw.length * coveredChars + effectiveTotal / 2) / effectiveTotal
            return raw.drop(coveredDigits.coerceIn(1, raw.length - 1))
        }
        return ""
    }

    /**
     * 候选拼音编码的前缀能否吃完整个九键输入（补全候选判定）：
     * 用编码前若干音节（每音节取数字序列的非空前缀，简拼也算）
     * 恰好覆盖全部数字，后面还有未打音节也算全覆盖。
     * 纠错编码首音节就对不上时为假，调用方走切段兜底保留尾巴。
     */
    private fun t9CodeConsumesAll(raw: String, codeSyllables: List<String>): Boolean {
        var reachable = setOf(0)
        for (syllable in codeSyllables) {
            if (raw.length in reachable) return true
            val sequence = syllable.map { T9_DIGIT.getValue(it) }.joinToString("")
            val next = HashSet<Int>()
            for (pos in reachable) {
                val maxChunk = minOf(sequence.length, raw.length - pos)
                for (chunkLength in 1..maxChunk) {
                    if (sequence.regionMatches(0, raw, pos, chunkLength)) {
                        next += pos + chunkLength
                    }
                }
            }
            if (next.isEmpty()) return false
            reachable = next
        }
        return raw.length in reachable
    }

    private fun remainingJapanese(
        rawInput: String,
        composing: String,
        candidateCode: String,
        candidateText: String,
        totalCandidateChars: Int,
        totalCandidateText: String,
    ): String {
        val raw = rawInput.lowercase().filter { it in 'a'..'z' || it == '\'' }
        if (raw.isEmpty()) return ""
        val codeRomaji = normalize(candidateCode)
        if (codeRomaji.isNotEmpty()) {
            if (raw.startsWith(codeRomaji)) return raw.drop(codeRomaji.length)
            if (codeRomaji.startsWith(raw)) return ""
            // 纠错罗马字：按编码拍数切原始输入的拍，尾巴保留
            val coveredMorae = romajiMorae(codeRomaji).size
            val rawMorae = romajiMorae(raw)
            if (coveredMorae >= rawMorae.size) return ""
            return rawMorae.drop(coveredMorae).joinToString("")
        }
        // 空编码：组词假名拍数是总拍数。覆盖拍数先靠假名锚点
        // 对齐（送假名/整句候选里的假名在组词假名中的位置是
        // 精确的），锚点定不了才估算——旧估算把假名字也按每字
        // 2 拍算，食べる 估 6 拍吞掉 ni；纯汉字每字 2 拍又把
        // 東（ひがし 3 拍）估成 2 拍剩 shini 重喂，两头都错。
        val rawMorae = romajiMorae(raw)
        val composingMorae = kanaMoraeList(composing)
        val totalMorae = composingMorae.size.takeIf { it > 0 } ?: rawMorae.size
        val anchored = japaneseAnchoredCoveredMorae(
            candidateText, totalCandidateText, composingMorae,
        )
        val candidateKanaMorae = kanaMoraCount(candidateText)
        // 只数汉字 / 谚文：标点、拉丁字母不是汉字词干，不能按拍估
        // （東京。/ CDプレーヤー 的 。/CD 旧实现各算一个汉字拍数）
        val candidateKanjiChars =
            wordCharCount(candidateText.filterNot { isKana(it) })
        val estimated = when {
            candidateKanjiChars == 0 -> candidateKanaMorae // 纯假名：拍数精确
            candidateKanaMorae > 0 ->
                // 汉字+送假名：假名精确计拍，汉字词干约 1 拍
                // （食べる=食1+べる2、読む=読1+む1；锚点通常已定案，
                // 这里只是锚点对不上时的兜底）
                candidateKanaMorae + candidateKanjiChars
            else ->
                // 纯汉字：读音拍数无法从字形推出，按每字约 2 拍估
                // （東京 to-u-kyo-u、学校 ga-k-ko-u、先生 se-n-se-i 皆然）
                candidateUnits(candidateText) * 2
        }
        var coveredMorae = anchored ?: estimated
        // 整句提示表明候选之后还有字（首选字数更多、或整句候选
        // 以候选为前缀且更长）时，覆盖拍数至多总拍数-1，
        // 估算再大也不能把尾巴整段吞掉。
        val hasTailHint = totalCandidateChars > candidateUnits(candidateText) ||
            (totalCandidateText.length > candidateText.length &&
                totalCandidateText.startsWith(candidateText))
        if (hasTailHint && totalMorae > 1) {
            coveredMorae = minOf(coveredMorae, totalMorae - 1)
        }
        if (coveredMorae >= totalMorae) return ""
        // 按拍切原始罗马字：已选拍不重喂，未选尾巴不丢
        val dropMorae = minOf(coveredMorae, rawMorae.size - 1).coerceAtLeast(0)
        return rawMorae.drop(dropMorae).joinToString("")
    }

    private fun isKana(ch: Char): Boolean =
        ch in 'ぁ'..'ん' || ch in 'ァ'..'ヶ' || ch == 'ー'

    /** 假名串按拍切分并归一为平假名（片假名候选也能锚定组词假名）。 */
    private fun kanaMoraeList(text: String): List<String> {
        val morae = ArrayList<String>()
        for (ch in text) {
            if (!isKana(ch)) continue
            val hira = if (ch in 'ァ'..'ヶ') (ch.code - 0x60).toChar() else ch
            if (hira in "ぁぃぅぇぉゃゅょゎ" && morae.isNotEmpty()) {
                morae[morae.lastIndex] = morae.last() + hira
            } else {
                morae += hira.toString()
            }
        }
        return morae
    }

    /**
     * 空编码日语覆盖拍数的假名锚点对齐，定不了返回 null 走估算。
     *
     * 把候选（或以候选为前缀的整句候选）切成汉字段/假名段，
     * 假名段在组词假名拍序列里找锚点位置，汉字段填锚点之间的
     * 空隙：食べる 的送假名 べる 锚在 たべるに 第 2 拍起，
     * 覆盖 = 1+2 = 3 拍；東 本身无假名，但整句候选 東に 的
     * に 锚在 ひがしに 第 4 拍，東 覆盖其前 3 拍。候选边界
     * 落在汉字段中间时按字数比例分空隙（東京に 选東：空隙
     * 4 拍两字，東占 2 拍）。每汉字至少 1 拍、至多 6 拍，
     * 锚点不满足约束（纠错候选假名对不上）则放弃锚点。
     */
    private fun japaneseAnchoredCoveredMorae(
        candidateText: String,
        totalCandidateText: String,
        composingMorae: List<String>,
    ): Int? {
        if (candidateText.isEmpty() || composingMorae.isEmpty()) return null
        val context = if (totalCandidateText.length > candidateText.length &&
            totalCandidateText.startsWith(candidateText)
        ) {
            totalCandidateText
        } else {
            candidateText
        }
        val boundary = candidateText.length
        // 切段：(起始下标, 是否假名, 文本)
        val runs = ArrayList<Triple<Int, Boolean, String>>()
        var i = 0
        while (i < context.length) {
            val kana = isKana(context[i])
            var j = i + 1
            while (j < context.length && isKana(context[j]) == kana) j++
            runs += Triple(i, kana, context.substring(i, j))
            i = j
        }
        if (runs.none { it.second }) return null // 无假名锚点
        // 回溯给每个假名段定锚点拍位置（取最早可行解）：
        // lastKnownPos 是上一锚点结束拍位，pendingKanji 是其后
        // 待填空隙的汉字数，锚点必须落在 [pending, pending*6] 空隙后。
        val anchors = arrayOfNulls<Int>(runs.size)
        fun assign(runIndex: Int, lastKnownPos: Int, pendingKanji: Int): Boolean {
            if (runIndex == runs.size) {
                return lastKnownPos + pendingKanji <= composingMorae.size
            }
            val (_, kana, text) = runs[runIndex]
            if (!kana) return assign(runIndex + 1, lastKnownPos, pendingKanji + text.length)
            val morae = kanaMoraeList(text)
            if (morae.isEmpty()) return false
            // 其后各段至少占的拍数（假名精确、汉字每字 1 拍）
            var remainingMin = 0
            for (k in runIndex + 1 until runs.size) {
                remainingMin += if (runs[k].second) {
                    kanaMoraeList(runs[k].third).size
                } else {
                    runs[k].third.length
                }
            }
            val earliest = lastKnownPos + pendingKanji
            val latest = minOf(
                lastKnownPos + pendingKanji * 6,
                composingMorae.size - morae.size - remainingMin,
            )
            for (pos in earliest..latest) {
                if (composingMorae.subList(pos, pos + morae.size) != morae) continue
                anchors[runIndex] = pos
                if (assign(runIndex + 1, pos + morae.size, 0)) return true
                anchors[runIndex] = null
            }
            return false
        }
        if (!assign(0, 0, 0)) return null
        // 由锚点推候选边界的拍位置
        for (index in runs.indices) {
            val (start, kana, text) = runs[index]
            val end = start + text.length
            if (boundary < start) break
            if (kana) {
                val anchor = anchors[index] ?: return null
                if (boundary <= end) {
                    return anchor + kanaMoraeList(
                        context.substring(start, boundary),
                    ).size
                }
            } else {
                val runStartPos = if (index == 0) {
                    0
                } else {
                    val prevAnchor = anchors[index - 1] ?: return null
                    prevAnchor + kanaMoraeList(runs[index - 1].third).size
                }
                if (boundary == start) return runStartPos
                if (boundary <= end) {
                    // 汉字段结束拍位由下一假名锚点定；无下一锚点
                    // （候选以汉字结尾且整句没给后续假名）定不了
                    if (index + 1 >= anchors.size) return null
                    val nextAnchor = anchors[index + 1] ?: return null
                    val gap = nextAnchor - runStartPos
                    val charsBefore = boundary - start
                    val share = (gap * charsBefore + text.length / 2) / text.length
                    return runStartPos + share.coerceIn(
                        charsBefore, gap - (text.length - charsBefore),
                    )
                }
            }
        }
        return null
    }

    private fun remainingFullPinyin(
        rawInput: String,
        preedit: String,
        candidateCode: String,
        candidateText: String,
        totalCandidateChars: Int,
    ): String {
        val raw = rawInput.lowercase().replace('ü', 'v').filter {
            it in 'a'..'z' || it in '0'..'9' || it in "@._-'"
        }
        if (raw.isEmpty()) return ""
        if (candidateText.startsWith(raw) && raw.any { it !in 'a'..'z' }) return ""
        val expanded = expandedTokens(preedit.ifEmpty { raw })
        val codeSyllables = tokens(candidateCode)
        val coveredSyllables = if (codeSyllables.isNotEmpty()) codeSyllables.size
            else candidateUnits(candidateText)
        if (expanded.isNotEmpty() && expanded.all { it in COMPLETE_SYLLABLES }) {
            // 组词音节完整：覆盖音节数决定切点。纠错/模糊候选编码与
            // 组词音节不同也按音节数切（tai shang 对 yao shang ban
            // 剩 ban），不走前缀对齐（会把 hai 切成 ha 留下 i），
            // 对齐失败也不丢后半段。空编码自定义词同理按字数切。
            if (coveredSyllables >= expanded.size) return ""
            val dropLetters = expanded.take(coveredSyllables).sumOf { it.length }
            return dropCounted(raw, dropLetters) { it in 'a'..'z' }
        }
        // 简拼残段：按编码前缀对齐（bjdx 选北京剩 dx、sban 选上班剩空）
        if (codeSyllables.isNotEmpty()) {
            remainingAfterCandidate(raw, candidateCode)?.let { return it }
        }
        if (codeSyllables.isEmpty() && coveredSyllables > 0 &&
            raw.all { it in 'a'..'z' || it == '\'' } &&
            (expanded.size == 1 ||
                expanded.any { token -> token.length > 1 && token.none { it in "aeiou" } })
        ) {
            // 空编码残段：首选总字数只是提示，首选即候选本身
            // （bjdx 首选北京、total=2=候选字数）时旧逻辑据此
            // 清空、dx 整段丢失。残段本身能解析成简拼单位就是
            // 更强的证据：bjdx=b|j|d|x 四个声母单位，候选覆盖
            // 2 个单位剩 dx；beij=bei|j 两单位选北京剩余为空，
            // 不把 ij 当尾巴重喂。只在单 token 残段、或组词含
            // 无元音简拼 token（bj dx）时解析，多 token 纠错
            // 组词（yao shanh ban）仍走下面的 token 数切分。
            val units = parseAbbreviationUnits(raw.filter { it in 'a'..'z' })
            if (units != null) {
                if (units.size <= coveredSyllables) return ""
                val dropLetters = units.take(coveredSyllables).sum()
                return dropCounted(raw, dropLetters) { it in 'a'..'z' }
            }
        }
        if (expanded.size > coveredSyllables) {
            // 纠错残段 token：按 token 数切（yao shanh ban 选台上剩 ban）
            val dropLetters = expanded.take(coveredSyllables).sumOf { it.length }
            return dropCounted(raw, dropLetters) { it in 'a'..'z' }
        }
        // 残段解析不了（如含数字/符号的自定义编码）：首选总字数
        // 表明还有未选字时按覆盖字数切字母，尾巴保留；无提示时
        // 无法区分全覆盖与部分覆盖，宁可清空不重喂已选。
        val rawLetters = raw.count { it in 'a'..'z' }
        if (totalCandidateChars > coveredSyllables && rawLetters > coveredSyllables) {
            return dropCounted(raw, coveredSyllables) { it in 'a'..'z' }
        }
        return ""
    }

    /**
     * 把残段字母串解析成简拼单位序列，返回每单位字母数，解析
     * 不了返回 null。单位是完整音节（bei/ban）、双字母声母
     * （zh/ch/sh）或单字母声母（b/j/d/x，y/w 也算声母简拼）；
     * 优先完整音节、其次少单位：sban=s|ban、beij=bei|j、
     * bjdx=b|j|d|x、zhsh=zh|sh。单字母元音 i/u/v 不是单位，
     * 残段含这类孤字母时解析失败走兜底，不硬切。
     */
    private fun parseAbbreviationUnits(letters: String): List<Int>? {
        if (letters.isEmpty()) return null
        // best[i] = letters[i..] 的最优解析（简拼单位数, 单位长度表）
        val best = arrayOfNulls<Pair<Int, List<Int>>>(letters.length + 1)
        best[letters.length] = 0 to emptyList()
        for (i in letters.length - 1 downTo 0) {
            var chosen: Pair<Int, List<Int>>? = null
            fun consider(length: Int, abbrevCost: Int) {
                val tail = best[i + length] ?: return
                val candidate = (abbrevCost + tail.first) to (listOf(length) + tail.second)
                if (chosen == null ||
                    candidate.first < chosen!!.first ||
                    (candidate.first == chosen!!.first &&
                        candidate.second.size < chosen!!.second.size)
                ) {
                    chosen = candidate
                }
            }
            val maxLen = minOf(6, letters.length - i)
            for (len in 1..maxLen) {
                if (letters.substring(i, i + len) in COMPLETE_SYLLABLES) {
                    consider(len, 0)
                }
            }
            if (i + 2 <= letters.length &&
                letters.substring(i, i + 2) in setOf("zh", "ch", "sh")
            ) {
                consider(2, 1)
            }
            if (letters[i] !in "aeiouv") consider(1, 1)
            best[i] = chosen
        }
        return best[0]?.second
    }

    /** 候选覆盖单位数：汉字/假名/谚文字数，无则码点数（自定义词文本）。 */
    private fun candidateUnits(text: String): Int {
        val wordChars = wordCharCount(text)
        return if (wordChars > 0) wordChars else codePointCount(text)
    }

    /** 汉字（含扩展区）/ 假名 / 谚文按码点计（标点拉丁不计入字数提示）。 */
    fun wordCharCount(text: String): Int {
        var count = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (cp in 0x4E00..0x9FFF || cp in 0x3400..0x4DBF ||
                cp in 0x20000..0x2FA1F || cp in 0x3040..0x30FF ||
                cp in 0xAC00..0xD7AF
            ) count++
            i += Character.charCount(cp)
        }
        return count
    }

    /** 假名拍数：小假名（ゃゅょぁぃぅぇぉ）不单独成拍，っ/ん/ー 成拍。 */
    private fun kanaMoraCount(text: String): Int {
        var count = 0
        for (ch in text) {
            if (ch in 'ぁ'..'ん' || ch in 'ァ'..'ヶ' || ch == 'ー') {
                if (ch !in "ぁぃぅぇぉゃゅょゎァィゥェォャュョヮ") count++
            }
        }
        return count
    }

    /** 罗马字按拍切分：toukyouni → [to, u, kyo, u, ni]，gakkou → [ga, k, ko, u]。 */
    private fun romajiMorae(romaji: String): List<String> {
        val s = romaji.filter { it in 'a'..'z' }
        val morae = ArrayList<String>()
        var i = 0
        while (i < s.length) {
            when {
                // ん：n 后不是元音/y 时单独成拍
                s[i] == 'n' && (i + 1 >= s.length || s[i + 1] !in "aeiouy") -> {
                    morae += "n"
                    i++
                }
                // tch 促音（matcha → ma / t / cha），t 不是双写辅音
                s[i] == 't' && i + 2 < s.length && s[i + 1] == 'c' && s[i + 2] == 'h' -> {
                    morae += "t"
                    i++
                }
                // 促音：双写辅音的第一个单独成拍
                i + 1 < s.length && s[i] == s[i + 1] && s[i] !in "aeioun" -> {
                    morae += s[i].toString()
                    i++
                }
                else -> {
                    val start = i
                    while (i < s.length && s[i] !in "aeiou") i++
                    if (i < s.length) i++ // 含元音
                    morae += s.substring(start, i)
                }
            }
        }
        return morae
    }

    /**
     * 九键数字串按合法音节数字型切段（空编码推剩余用）。
     * [expectedParts] > 0 时切成恰好这么多段（组词总字数），
     * 每段要么是合法音节的数字型、要么是 1 位简拼声母数字；
     * 优先全长音节段、段长接近 3。切不出返回 null。
     */
    private fun segmentT9Digits(digits: String, expectedParts: Int): List<String>? {
        if (digits.isEmpty()) return null
        if (expectedParts > 0 && digits.length < expectedParts) return null
        val memo = HashMap<Int, Pair<Int, List<String>>?>()
        fun best(pos: Int, parts: Int): Pair<Int, List<String>>? {
            if (pos == digits.length) {
                return if (expectedParts <= 0 || parts == expectedParts) {
                    0 to emptyList()
                } else null
            }
            if (expectedParts > 0 && parts >= expectedParts) return null
            // parts 可超过 64（长数字串），固定乘数会与其它 pos 撞键串结果
            val key = pos * (digits.length + 1) + parts
            if (memo.containsKey(key)) return memo[key]
            var chosen: Pair<Int, List<String>>? = null
            val maxLen = minOf(6, digits.length - pos)
            for (len in 1..maxLen) {
                val part = digits.substring(pos, pos + len)
                val validSyllable = part in T9_SYLLABLE_PATTERNS
                if (len > 1 && !validSyllable) continue
                val cost = when {
                    validSyllable && len > 1 -> kotlin.math.abs(len - 3)
                    validSyllable -> 2 // a/o/e 单字母音节
                    else -> 4 // 1 位简拼声母
                } + 1 // 每段固定成本，无段数提示时偏好少段
                val tail = best(pos + len, parts + 1) ?: continue
                val candidate = (cost + tail.first) to (listOf(part) + tail.second)
                if (chosen == null || candidate.first < chosen.first) chosen = candidate
            }
            memo[key] = chosen
            return chosen
        }
        return best(0, 0)?.second
    }

    /** 合法拼音音节的九键数字型集合（bei→234、jing→5464）。 */
    private val T9_SYLLABLE_PATTERNS: Set<String> by lazy {
        COMPLETE_SYLLABLES.map { syllable ->
            syllable.map { T9_DIGIT.getValue(it) }.joinToString("")
        }.toSet()
    }

    /** 从 [input] 头部切掉 [count] 个满足 [counted] 的字符，返回剩余。 */
    private fun dropCounted(input: String, count: Int, counted: (Char) -> Boolean): String {
        if (count <= 0) return input.trimStart('\'')
        var remaining = count
        var i = 0
        while (i < input.length && remaining > 0) {
            if (counted(input[i])) remaining--
            i++
        }
        return input.substring(i).trimStart('\'')
    }

    /** 九键字母→数字键（与 board_t9 方案字母表一致） */
    private val T9_DIGIT: Map<Char, Char> = buildMap {
        for ((digit, letters) in listOf(
            '2' to "abc", '3' to "def", '4' to "ghi", '5' to "jkl",
            '6' to "mno", '7' to "pqrs", '8' to "tuv", '9' to "wxyz",
        )) {
            for (letter in letters) put(letter, digit)
        }
        put('v', '8') // ü 打在 v 键（九键 8）
    }

    private fun initialOf(syllable: String): String =
        if (syllable.length >= 2 && syllable.substring(0, 2) in setOf("zh", "ch", "sh")) {
            syllable.substring(0, 2)
        } else {
            syllable.substring(0, 1)
        }

    /** token 化：按空格/隔音符切分，只留字母（数字/符号不参与拼音判定）。 */
    private fun tokens(text: String): List<String> =
        text.split(' ', '\'')
            .map { normalize(it) }
            .filter { it.isNotEmpty() }

    private fun codePointCount(text: String): Int =
        text.codePointCount(0, text.length)

    private const val MAX_PARTIAL_CANDIDATES = 40

    private fun normalize(code: String): String =
        code.lowercase().replace('ü', 'v').filter { it in 'a'..'z' }

    /** 完整拼音音节表（补 ng / m：嗯 / 呣） */
    private val COMPLETE_SYLLABLES: Set<String> =
        ("""a ai an ang ao ba bai ban bang bao bei ben beng bi bian biang biao bie bin bing bo bu ca cai can cang cao ce cei cen ceng cha chai chan chang chao che chen cheng chi chong chou chu chua chuai chuan chuang chui chun chuo ci cong cou cu cuan cui cun cuo da dai dan dang dao de dei den deng di dia dian diao die din ding diu dong dou du duan dui dun duo e eh ei en eng er fa fan fang fei fen feng fiao fo fong fou fu ga gai gan gang gao ge gei gen geng gong gou gu gua guai guan guang gui gun guo ha hai han hang hao he hei hen heng hong hou hu hua huai huan huang hui hun huo ji jia jian jiang jiao jie jin jing jiong jiu ju juan jue jun ka kai kan kang kao ke kei ken keng kong kou ku kua kuai kuan kuang kui kun kuo la lai lan lang lao le lei leng li lia lian liang liao lie lin ling liu lo long lou lu luan lun luo lv lvan lve ma mai man mang mao me mei men meng mi mian miao mie min ming miu mo mou mu na nai nan nang nao ne nei nen neng ni nia nian niang niao nie nin ning niu nong nou nu nuan nun nuo nv nve o ou pa pai pan pang pao pei pen peng pi pia pian piao pie pin ping po pou pu qi qia qian qiang qiao qie qin qing qiong qiu qu quan que qun ran rang rao re ren reng ri rong rou ru rua ruan rui run ruo sa sai san sang sao se sei sen seng sha shai shan shang shao she shei shen sheng shi shou shu shua shuai shuan shuang shui shun shuo si song sou su suan sui sun suo ta tai tan tang tao te tei teng ti tian tiao tie ting tong tou tu tuan tui tun tuo wa wai wan wang wei wen weng wo wong wu xi xia xian xiang xiao xie xin xing xiong xiu xu xuan xue xun ya yai yan yang yao ye yi yin ying yo yong you yu yuan yue yun za zai zan zang zao ze zei zen zeng zha zhai zhan zhang zhao zhe zhei zhen zheng zhi zhong zhou zhu zhua zhuai zhuan zhuang zhui zhun zhuo zi zong zou zu zuan zui zun zuo ng m""").split(' ').toSet()
}
