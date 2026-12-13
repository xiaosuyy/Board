package com.board.ime.translation

/**
 * 译模式原文取对象（纯逻辑，服务层负责把控制器 / 输入框状态喂进来）。
 *
 * 取错对象的典型事故：
 * - 拆解选词时只取焦点段候选，译文替换整串把已选段丢掉；
 * - 正在打邮箱时把域名补全候选当原文，译文把邮箱替换掉；
 * - 当前行超过回看上限时只翻尾巴，替换后残留行首；
 * - 表达式 / 提示候选被当成原文。
 * 这里统一判定：对象不完整或不该翻时返回 [LiveSourceResult.None]，
 * 行太长返回 [LiveSourceResult.LineTooLong] 让上层提示用户，
 * 绝不静默截断后翻译。
 */
/** 译模式回看上限（服务调度与控制器上屏共用，禁止各定一份）：当前行超过即不翻 */
const val LIVE_TRANSLATE_READ_CHARS = 4000

sealed interface LiveSourceResult {
    /** 可翻译的原文；[committedChars] 是它覆盖的光标前已上屏字符数 */
    data class Source(val text: String, val committedChars: Int) : LiveSourceResult {
        /**
         * 新鲜度比对：原文与 committedChars 必须同时一致。
         * 只比原文时，组词刚上屏（原文不变、已上屏字符变多）会拿旧
         * committedChars 删字，少删残留原文尾巴。
         */
        fun matches(source: String, committedChars: Int): Boolean =
            text == source && this.committedChars == committedChars
    }

    /** 当前没有合适的翻译对象（空行 / 拆解未完成 / 邮箱 / 表达式等） */
    data object None : LiveSourceResult

    /** 当前行超过回看上限，原文不完整：不翻，并提示用户 */
    data object LineTooLong : LiveSourceResult
}

/** 拆解段的渲染数据：(标签, 是否焦点, 是否已选)，与控制器 segmentChips 一致 */
typealias SegmentChip = Triple<String, Boolean, Boolean>

/**
 * @param beforeText 光标前已上屏文本（已剥掉组词 preedit）
 * @param beforeTruncated [beforeText] 是否因回看上限被截断（前面还有内容）
 * @param composingText 当前组词原文（拼音 / 拆解显示串 / 表达式），无组词为空串
 * @param segmentChips 拆解选词的段列表；非拆解态为 null
 * @param firstCandidateText 首选候选文本（组词的预计上屏文本），无候选为 null
 * @param firstCandidateUsable 首选是否可作原文（提示候选 / 禁用候选 / 截断显示为 false）
 * @param hasSelection 当前是否有选区（有选区时不做行翻译，避免误删选区）
 */
fun buildLiveTranslationSource(
    beforeText: String,
    beforeTruncated: Boolean,
    composingText: String,
    segmentChips: List<SegmentChip>?,
    firstCandidateText: String?,
    firstCandidateUsable: Boolean,
    hasSelection: Boolean,
): LiveSourceResult {
    if (hasSelection) return LiveSourceResult.None

    // 当前行 = 光标前文本在最近一个换行之后的部分。
    // 回看被截断且截断范围内没有换行 → 行首在视野外，原文不完整。
    val lineStart = beforeText.lastIndexOf('\n') + 1
    if (beforeTruncated && lineStart == 0) return LiveSourceResult.LineTooLong
    val committedLine = beforeText.substring(lineStart)

    // 组词部分的预计上屏文本
    val composingPart: String = when {
        segmentChips != null -> segmentWholeText(segmentChips, firstCandidateText, firstCandidateUsable)
            ?: return LiveSourceResult.None

        composingText.isEmpty() -> ""

        // 表达式（v1+2*3）：首选是计算结果，不是原文，不翻译
        isExpressionComposing(composingText) -> return LiveSourceResult.None

        // 有组词但首选不可用（提示 / 无候选 / 截断显示的自定义词）：
        // 原文不完整，硬翻会把组词部分丢掉
        !firstCandidateUsable || firstCandidateText.isNullOrBlank() -> return LiveSourceResult.None

        // 多行候选不属于「当前行」对象
        '\n' in firstCandidateText -> return LiveSourceResult.None

        else -> firstCandidateText
    }

    // 邮箱输入中：行尾是「本地部分@域名后缀」，首选还可能是域名补全。
    // 邮箱不是翻译对象，整行不翻，避免译文把邮箱替换掉。
    if (endsWithEmailInProgress(committedLine, composingText, segmentChips != null)) {
        return LiveSourceResult.None
    }

    val text = (committedLine + composingPart).trim()
    if (text.isEmpty()) return LiveSourceResult.None
    return LiveSourceResult.Source(text = text, committedChars = committedLine.length)
}

/**
 * 拆解选词的整串文本：已选段用已选汉字，焦点段用其首选候选。
 *
 * 只有「至多焦点一段未选」时整串才完整；还有其它未选段时返回 null
 * （等拆解完成再翻），绝不只拿焦点段候选当整串原文。
 */
private fun segmentWholeText(
    chips: List<SegmentChip>,
    firstCandidateText: String?,
    firstCandidateUsable: Boolean,
): String? {
    if (chips.isEmpty()) return null
    val unchosen = chips.filter { !it.third }
    if (unchosen.isEmpty()) {
        // 全部已选：整串就是各段已选汉字
        return chips.joinToString("") { it.first }
    }
    if (unchosen.size > 1) return null
    val focus = unchosen.single()
    // 唯一未选段必须是焦点段，且有可用首选补齐整串
    if (!focus.second) return null
    if (!firstCandidateUsable || firstCandidateText.isNullOrBlank()) return null
    if ('\n' in firstCandidateText) return null
    return chips.joinToString("") { chip ->
        if (chip.third) chip.first else firstCandidateText
    }
}

/** 表达式组词形如 v1、v1+2*3（v 后紧跟数字）；纯拼音组词不会长这样 */
private fun isExpressionComposing(composing: String): Boolean {
    if (composing.length < 2) return false
    val first = composing[0]
    return (first == 'v' || first == 'ü' || first == 'u') && composing[1].isDigit()
}

/**
 * 行尾是否正在输入邮箱：已上屏部分以「本地部分@」或「本地部分@后缀」结尾，
 * 或组词本身就是 @ 后的域名后缀。
 */
private fun endsWithEmailInProgress(
    committedLine: String,
    composingText: String,
    segmentActive: Boolean,
): Boolean {
    if (segmentActive) return false
    // 组词是域名后缀时，已上屏部分以 @ 结尾；直输时后缀也在已上屏部分里
    val tail = if (composingText.isEmpty()) {
        committedLine
    } else {
        committedLine + composingText
    }
    val at = tail.lastIndexOf('@')
    if (at <= 0) return false
    // 本地部分只认 ASCII 邮箱字符，避免把中文 @提及 误判成邮箱
    val local = tail.substring(0, at).takeLastWhile {
        it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' ||
            it == '.' || it == '_' || it == '%' || it == '+' || it == '-'
    }
    if (local.isEmpty()) return false
    val suffix = tail.substring(at + 1)
    // @ 后只能是域名后缀字符；出现空格 / 中文说明邮箱已结束、后面是正文
    return suffix.all {
        it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '.' || it == '-'
    }
}
