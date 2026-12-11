package com.board.ime.ime

import com.board.ime.engine.Candidate

/**
 * 拆解选词状态（大厂展开面板的音节段选词）。
 *
 * 一长串拼音被切成音节段，每段要么还是拼音、要么已选成汉字。
 * 点任意段，候选只针对该段（可连带覆盖后面连续未选段的多字词）；
 * 选完焦点自动移到下一个未选段；全部选完由控制器整串上屏。
 *
 * 本类只管状态与候选匹配，不碰引擎和 InputConnection，便于单测。
 */
class SegmentSelection(syllables: List<String>, focus: Int) {

    /** 一段：[syllables] 是该段包含的音节（合并段 >1），[chosen] 非空表示已选。 */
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
        val out = ArrayList<Pair<Candidate, Int>>()
        for (candidate in candidates) {
            val codeLetters = candidate.code.filter { it.isLetter() }.replace('ü', 'v')
            val matches = if (codeLetters.isNotEmpty()) {
                codeLetters == segment.pinyin.replace('ü', 'v')
            } else {
                candidate.text.count { it in '\u4e00'..'\u9fff' } == segment.syllables.size
            }
            if (matches) out += candidate to 1
        }
        if (out.isNotEmpty()) return out
        // 末段是未打完的音节（如 haiy 的 y）：没有精确候选，
        // 显示以该字母开头的单音节候选（yi/ya/ye… 的单字），不至于空白。
        for (candidate in candidates) {
            val codeLetters = candidate.code.filter { it.isLetter() }.replace('ü', 'v')
            val singleSyllable = candidate.code.isNotEmpty() && ' ' !in candidate.code.trim()
            if (singleSyllable && codeLetters.startsWith(segment.pinyin.replace('ü', 'v'))) {
                out += candidate to 1
            }
        }
        return out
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
        segments[focus].chosen = text
        for (i in focus + 1 until minOf(focus + consume, segments.size)) {
            segments[i].chosen = ""
        }
        val next = (focus + consume until segments.size).firstOrNull { !segments[it].isChosen }
            ?: segments.indices.firstOrNull { !segments[it].isChosen }
        if (next != null) focus = next
    }

    /** 重新选已选段：清除该段已选状态并聚焦。 */
    fun reopenSegment(index: Int) {
        if (index !in segments.indices) return
        segments[index].chosen = null
        focus = index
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
            segment.chosen = null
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

    /** 长按段：与下一段合并（切分调整）；已合并段长按则拆回单音节段。 */
    fun toggleMerge(index: Int) {
        if (index !in segments.indices) return
        val segment = segments[index]
        if (segment.isChosen) return
        if (segment.syllables.size > 1) {
            val parts = segment.syllables.map { Segment(mutableListOf(it)) }
            segments.removeAt(index)
            segments.addAll(index, parts)
            focus = index
        } else if (index + 1 < segments.size && !segments[index + 1].isChosen) {
            segment.syllables += segments[index + 1].syllables
            segments.removeAt(index + 1)
            focus = index
        }
    }

    /** 键盘继续打字：字母追加到最后一段（已选则新开一段），焦点跟随。 */
    fun appendLetter(letter: Char) {
        val last = segments.lastOrNull()
        if (last == null || last.isChosen) {
            segments += Segment(mutableListOf(letter.toString()))
        } else {
            last.syllables[last.syllables.lastIndex] =
                last.syllables.last() + letter
        }
        focus = segments.lastIndex
    }

    companion object {
        /**
         * 无元音的残段（如 jiuky 的 ky）不是音节，拆成单字母段，
         * 这样 k、y 能各自点选（各自出以该字母开头的候选）。
         */
        fun expand(syllables: List<String>): List<String> = syllables.flatMap { syllable ->
            if (syllable.length > 1 && syllable.none { it in "aeiouvü" }) {
                syllable.map { it.toString() }
            } else {
                listOf(syllable)
            }
        }
    }
}
