package com.board.ime.ime

import com.board.ime.engine.Candidate
import com.board.ime.engine.CandidateRanking

/**
 * 拆解选词状态（大厂展开面板的音节段选词）。
 *
 * 一长串拼音被切成音节段，每段要么还是拼音、要么已选成汉字。
 * 点任意段，候选只针对该段（可连带覆盖后面连续未选段的多字词）；
 * 选完焦点自动移到下一个未选段；全部选完由控制器整串上屏。
 *
 * 本类只管状态与候选匹配，不碰引擎和 InputConnection，便于单测。
 */
/**
 * @param syllables 引擎组词按空格/隔音符切出的 token（如 [busi, hua]、[sb, an]）
 * @param focus 焦点段下标，**按 [expand] 展开后的段序计**：展开面板的
 *   chip 就是展开结果（bu|si|hua、sb|an），用户点的 chip 下标直接传进来，
 *   不能再按 token 序重映射（点 si 会错位到 hua）。
 */
class SegmentSelection(syllables: List<String>, focus: Int) {

    /** 一段：[syllables] 是该段包含的音节（合并段 >1；残段 sb/ky 为单元素），
     *  [chosen] 非空表示已选。 */
    class Segment(val syllables: MutableList<String>, var chosen: String? = null) {
        val pinyin: String get() = syllables.joinToString("")
        val isChosen: Boolean get() = chosen != null
    }

    val segments: MutableList<Segment> =
        expand(syllables).map { Segment(mutableListOf(it)) }.toMutableList()

    var focus: Int = focus.coerceIn(0, (segments.size - 1).coerceAtLeast(0))
        private set

    val isComplete: Boolean get() = segments.all { it.isChosen }

    /** 组词区显示串：已选段显示汉字，未选段显示拼音（空格分隔）。 */
    fun displayText(): String = segments.joinToString("") { segment ->
        segment.chosen ?: (segment.pinyin + " ")
    }.trimEnd()

    /** 整串上屏文本（全部已选时）。 */
    fun committedText(): String = segments.joinToString("") { it.chosen.orEmpty() }

    /** 焦点段拼音（喂引擎查询用）：只查选中的这一段，不带其它段。 */
    fun queryPinyin(): String = segments.getOrNull(focus)?.pinyin.orEmpty().replace('ü', 'v')

    /**
     * 从引擎候选里挑出只属于焦点段的单个候选。
     *
     * 无论焦点段在什么位置，只显示这一段自己的候选（单音节段 = 单字），
     * 不带后面段拼成的多字词。匹配规则：候选真实编码字母序列与焦点段
     * 拼音完全相等；无编码候选（自定义词等）按汉字个数等于段音节数估算。
     * 返回 (候选, 覆盖段数=1)。
     */
    fun matchCandidates(candidates: List<Candidate>): List<Pair<Candidate, Int>> {
        val segment = segments.getOrNull(focus) ?: return emptyList()
        val target = normalize(segment.pinyin)
        // 无元音残段（sb / ky）：整段是声母简拼，候选是简拼多字词
        // （sb→上班 shang ban、ky→可以 ke yi），不是单字
        val residual = target.length > 1 && target.none { it in "aeiouv" }
        val exact = ArrayList<Pair<Candidate, Int>>()
        val seen = HashSet<String>()
        for (candidate in candidates) {
            // 提示 / 禁用 / 空文本不是可选候选，不能进段候选栏
            if (candidate.isHint || !candidate.enabled || candidate.text.isEmpty()) continue
            val codeSyllables = candidate.code.split(' ', '\'')
                .map { normalize(it) }.filter { it.isNotEmpty() }
            val matches = if (codeSyllables.isNotEmpty()) {
                // 单音节段音节数必须相等：xian 段不混入 xi an 双字词。
                // 合并段（xi|an 长按合并）是整块字母：先（xian）与
                // 西安（xi an）都覆盖整块，都要放行——旧实现要求编码
                // 音节数等于合并前段数，合并后先永远选不到。
                (codeSyllables.joinToString("") == target &&
                    (segment.syllables.size > 1 || codeSyllables.size == 1)) ||
                    (residual && CandidateRanking.matchesAbbreviation(target, candidate.code))
            } else if (residual) {
                // 无编码候选（自定义词）：字数在 2..残段字母数之间估算
                countWordChars(candidate.text) in 2..target.length
            } else if (segment.syllables.size > 1) {
                // 合并段无编码候选：单字（先）到段数个字（西安）都算覆盖整块
                countWordChars(candidate.text) in 1..segment.syllables.size
            } else {
                countWordChars(candidate.text) == segment.syllables.size
            }
            if (matches && seen.add(candidate.text)) exact += candidate to 1
        }
        // 前缀回退：未打完音节（y / k 等残段）显示以该段开头的单音节候选；
        // a / e 等单字母完整音节同样补全（与 y 一致）；
        // 元音收尾的开音节（ji / zha）是还没打完韵尾，补全出京 / 张；
        // 鼻音韵尾收尾的完整音节（an / xian / jin）不走前缀回退，
        // ang/xiang/jing 这类前后鼻音派生不与精确混排，只作为
        // 模糊候选放行并降序排在精确/前缀之后（见 fuzzyCandidates）。
        val allowFallback = segment.syllables.size == 1 &&
            (target.length == 1 || !CandidateRanking.isCompleteSyllable(target) ||
                target.last() in "aeiouv")
        if (!allowFallback) return exact + fuzzyCandidates(candidates, target, seen)
        val out = ArrayList(exact)
        for (candidate in candidates) {
            if (candidate.isHint || !candidate.enabled || candidate.text.isEmpty()) continue
            if (candidate.text in seen) continue
            val codeSyllables = candidate.code.split(' ', '\'')
                .map { normalize(it) }.filter { it.isNotEmpty() }
            if (codeSyllables.size != 1) continue
            val code = codeSyllables[0]
            // 单独 v 段：查 ü 候选（lv / nv / yu）
            val vMatch = target == "v" && code in setOf("lv", "nv", "yu", "yv")
            if (vMatch || code.startsWith(target)) {
                if (seen.add(candidate.text)) out += candidate to 1
            }
        }
        return out + fuzzyCandidates(candidates, target, seen)
    }

    /** 模糊候选放行但降序：排在精确/前缀之后，单音节段只收单字模糊 */
    private fun fuzzyCandidates(
        candidates: List<Candidate>,
        target: String,
        seen: HashSet<String>,
    ): List<Pair<Candidate, Int>> {
        val segment = segments.getOrNull(focus) ?: return emptyList()
        val out = ArrayList<Pair<Candidate, Int>>()
        for (candidate in candidates) {
            if (candidate.isHint || !candidate.enabled || candidate.text.isEmpty()) continue
            if (candidate.text in seen) continue
            val codeSyllables = candidate.code.split(' ', '\'')
                .map { normalize(it) }.filter { it.isNotEmpty() }
            // 合并段的模糊候选编码音节数可与合并前段数不同（整块对齐判定）
            if (segment.syllables.size == 1 &&
                codeSyllables.size != segment.syllables.size
            ) continue
            if (CandidateRanking.isFuzzyCandidate(target, candidate.code)) {
                if (seen.add(candidate.text)) out += candidate to 1
            }
        }
        return out
    }

    private fun normalize(code: String): String =
        code.lowercase().replace('ü', 'v').filter { it in 'a'..'z' }

    /** 无编码候选字数：汉字（含扩展区）/ 假名 / 谚文按码点计。 */
    private fun countWordChars(text: String): Int {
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

    /** 点选段：焦点移到该段（已选段也可点，重新选）。 */
    fun focusSegment(index: Int) {
        if (index in segments.indices) focus = index
    }

    /**
     * 应用一次选词：焦点段起 [consume] 段被 [text] 覆盖，
     * 焦点移到下一个未选段（没有则停在末段，[isComplete] 为真）。
     */
    fun applyChoice(text: String, consume: Int) {
        if (focus !in segments.indices) return
        // consume 至少覆盖焦点段本身：0 / 负数会让焦点倒退回未选段打转
        val covered = consume.coerceAtLeast(1)
        segments[focus].chosen = text
        for (i in focus + 1 until minOf(focus + covered, segments.size)) {
            segments[i].chosen = ""
        }
        val next = (focus + covered until segments.size).firstOrNull { !segments[it].isChosen }
            ?: segments.indices.firstOrNull { !segments[it].isChosen }
        if (next != null) focus = next
    }

    /** 重新选已选段：清除该段已选状态并聚焦。 */
    fun reopenSegment(index: Int) {
        if (index !in segments.indices) return
        // 点 / 删到多段词覆盖出的空段：真正要重开的是持有文本的段，
        // 只清空段会让词文本段仍已选、尾段却变回拼音，状态撕裂
        var owner = index
        if (segments[owner].chosen == "") {
            while (owner > 0 && segments[owner - 1].chosen == "") owner--
            if (owner > 0 && segments[owner - 1].chosen != null) owner--
        }
        segments[owner].chosen = null
        // 多段词覆盖出的空已选段一并恢复，否则它们永远「已选」，
        // 整串完成判定 / 上屏文本都会缺字
        var i = owner + 1
        while (i < segments.size && segments[i].chosen == "") {
            segments[i].chosen = null
            i++
        }
        focus = owner
    }

    /**
     * 退格：删焦点段拼音的最后一个字母。
     * 段拼音删空则移除该段，焦点退到前一段；段已选时先恢复为拼音。
     * @return 是否还有段剩下（false = 拆解结束，组词清空）
     */
    fun backspace(): Boolean {
        if (focus !in segments.indices) return segments.isNotEmpty()
        val segment = segments[focus]
        if (segment.isChosen) {
            reopenSegment(focus)
            return true
        }
        if (segment.syllables.isEmpty()) {
            segments.removeAt(focus)
            if (segments.isEmpty()) return false
            focus = minOf(focus, segments.lastIndex)
            return true
        }
        val last = segment.syllables.last()
        if (last.length > 1) {
            segment.syllables[segment.syllables.lastIndex] = last.dropLast(1)
        } else {
            segment.syllables.removeAt(segment.syllables.lastIndex)
            if (segment.syllables.isEmpty()) {
                segments.removeAt(focus)
                if (segments.isEmpty()) return false
                focus = minOf(focus, segments.lastIndex)
            }
        }
        return true
    }

    /**
     * 从输入末尾删：最后一段已选则恢复为拼音，未选则删最后一个字母，
     * 段删空移除。焦点跟随末尾。@return 是否还有段剩下
     */
    fun backspaceFromEnd(): Boolean {
        if (segments.isEmpty()) return false
        focus = segments.lastIndex
        return backspace()
    }

    /** 长按段：与下一段合并（切分调整）；已合并段长按则拆回单音节段；
     *  残段（sb / ky）长按拆成单字母段（s|b、k|y），单字母残段长按
     *  与下一残段合并回整段。合并/拆分不抢焦点（焦点段被合并掉时
     *  落到合并段）。残段与完整音节段不许合并（sb+an 查询无候选，死路）。 */
    fun toggleMerge(index: Int) {
        if (index !in segments.indices) return
        val segment = segments[index]
        if (segment.isChosen) return
        val splitParts = when {
            segment.syllables.size > 1 -> segment.syllables.toList()
            isResidual(segment) && segment.pinyin.length > 1 ->
                // zh/ch/sh/ng 本身就是一个声母整体，拆不出更多段：
                // 返回单元素会让长按原地打转、永远合并不了下一段
                residualLetterParts(segment.pinyin.lowercase())
                    .takeIf { it.size > 1 }
            else -> null
        }
        if (splitParts != null) {
            val parts = splitParts.map { Segment(mutableListOf(it)) }
            segments.removeAt(index)
            segments.addAll(index, parts)
            if (focus > index) focus += parts.size - 1
        } else if (index + 1 < segments.size && !segments[index + 1].isChosen) {
            val next = segments[index + 1]
            when {
                // 单字母残段 + 残段：并回整段简拼（s+b→sb，可再长按拆开）
                isResidual(segment) && isResidual(next) -> {
                    segment.syllables[0] = segment.pinyin + next.pinyin
                    segments.removeAt(index + 1)
                }
                isResidual(segment) || isResidual(next) -> return
                else -> {
                    segment.syllables += next.syllables
                    segments.removeAt(index + 1)
                }
            }
            if (focus > index + 1) focus -= 1 else if (focus == index + 1) focus = index
        }
    }

    private fun isResidual(segment: Segment): Boolean =
        segment.syllables.any { syl -> syl.none { it in "aeiouvü" } }

    /**
     * 键盘继续打字：字母追加到焦点段。
     *
     * 焦点段已选时**不许**把字母塞进下一个未选段（旧实现会把 hao
     * 污染成 haom）：在焦点段之后新开一段承接新字母，焦点移到新段；
     * 焦点后连着已选段（合并选词的空段）时新段开在已选块之后，
     * 保证上屏顺序不乱。
     */
    fun appendLetter(letter: Char) {
        val current = segments.getOrNull(focus)
        when {
            current == null -> {
                segments += Segment(mutableListOf(letter.toString()))
                focus = segments.lastIndex
            }
            current.isChosen -> {
                var insertAt = focus + 1
                while (insertAt < segments.size && segments[insertAt].isChosen) {
                    insertAt++
                }
                segments.add(insertAt, Segment(mutableListOf(letter.toString())))
                focus = insertAt
            }
            else -> {
                current.syllables[current.syllables.lastIndex] =
                    current.syllables.last() + letter
            }
        }
    }

    /**
     * 收起拆解时喂回引擎的拼音串（无已选段时用）。
     *
     * - ü 归一为 v：引擎字母表没有 ü，原样喂 `lü` 会被 librime 丢掉
     *   只剩 `l`；
     * - 音节间保留隔音符 `'`：`xi an` 喂回 `xi'an` 仍是西安，
     *   拼成 `xian` 会被重新切成先；
     * - 连续残段（ky 这类无元音段）内部不加隔音符，保持简拼原样，
     *   只在残段组与前一音节之间加。
     *
     * 控制器收起时应喂这个串，而不是把各段 pinyin 直接拼接。
     */
    fun refeedPinyin(): String {
        val syllables = segments.flatMap { it.syllables }
            .map { it.lowercase().replace('ü', 'v') }
        val sb = StringBuilder()
        var previousWasResidual = false
        syllables.forEachIndexed { index, syllable ->
            val residual = syllable.none { it in "aeiouv" }
            if (index > 0 && !previousWasResidual) sb.append('\'')
            sb.append(syllable)
            previousWasResidual = residual
        }
        return sb.toString()
    }

    companion object {
        /**
         * token → 段标签（展开面板 chip 与拆解段共用同一份，保证下标一致）。
         *
         * - token 不是合法单音节、但能完整切成 ≥2 合法音节时二次切分：
         *   引擎 preedit 不切的连打全拼 busi→bu|si、xiangqu→xiang|qu；
         * - 合法单音节不动：xian 不拆 xi|an；
         * - 无元音残段保持整段：sb（上班简拼）、ky 不拆单字母，
         *   拆开简拼候选就没了；想拆字母长按段（toggleMerge）。
         */
        fun expand(syllables: List<String>): List<String> = syllables.flatMap { syllable ->
            CandidateRanking.splitCompleteSyllables(syllable) ?: listOf(syllable)
        }

        /** 残段拆单字母：zh/ch/sh/ng 是声母/韵母整体，不拆。 */
        internal fun residualLetterParts(residual: String): List<String> {
            val parts = ArrayList<String>()
            var i = 0
            while (i < residual.length) {
                val digraph = if (i + 1 < residual.length) residual.substring(i, i + 2) else ""
                if (digraph in setOf("zh", "ch", "sh", "ng")) {
                    parts += digraph
                    i += 2
                } else {
                    parts += residual[i].toString()
                    i += 1
                }
            }
            return parts
        }
    }
}
