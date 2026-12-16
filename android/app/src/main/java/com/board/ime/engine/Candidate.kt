package com.board.ime.engine

/**
 * 候选条目。
 *
 * [isHint] 为 true 时表示这不是真正的候选词，只是候选栏里的说明文字
 * （例如“中文引擎未接入”），UI 不应允许点击上屏。
 *
 * [englishGloss] 是 Board 本地词表给出的英文释义（P3），**只用于显示**：
 * - null 表示没有释义，UI 不显示第二行；
 * - 不参与候选下标 / 排序 / 上屏，[text] 仍是唯一上屏内容。
 *
 * [code] 是候选的真实编码（中文为拼音音节串，如 `xiang qu`），供展开
 * 面板按音节拆解选词时判断候选覆盖几个音节；无编码时为空串。
 *
 * [isRawInput] 表示这条候选就是用户原样输入本身（目前只有
 * [BasicEngine] 英文 / 数字 / 符号层的首项），不是词库给出的词。
 * 悬浮皮肤「候选只出词」靠这个**来源标记**决定藏不藏，绝不能拿
 * [text] 与 composing 比对代替：九键 composing 本身就是首选词、
 * 日语 composing 是假名串、自定义词也可能恰好等于组词串，
 * 按文字相等判断会把这些真候选误藏。Rime / 自定义 / 注入候选
 * 一律不标（默认 false），即使文字与 composing 相同也照常显示。
 */
data class Candidate(
    val text: String,
    val label: String = text,
    val enabled: Boolean = true,
    val isHint: Boolean = false,
    val englishGloss: String? = null,
    val code: String = "",
    val isRawInput: Boolean = false,
) {
    companion object {
        fun hint(label: String): Candidate = Candidate(
            text = "",
            label = label,
            enabled = false,
            isHint = true,
        )
    }
}

/**
 * 候选可见性 / 首选高亮判定，候选栏与展开网格共用同一份规则，
 * 保证两处藏谁、高亮谁完全一致（下标始终是原列表下标，点击映射不变）。
 *
 * 规则（仅悬浮皮肤 [floatingModule] 生效，其它皮肤全部原样显示）：
 * - 只藏 [Candidate.isRawInput] 的原样输入候选，真候选（九键首选、
 *   日语假名、自定义词等）哪怕文字等于 composing 也不藏；
 * - 原样输入是唯一可选候选时**不藏**（生词 / 无补全）：候选栏不能
 *   整条空白，且它正是空格要上屏的内容，留着显示 + 高亮都属实；
 * - 高亮 = 空格实际会选的那一条。主流输入法高亮即空格目标
 *   （Gboard 高亮纠错且空格自动纠错）；Board 英文空格**不**自动
 *   纠错、按原样上屏（见 BasicEngine，避免专有名词被擅自改掉），
 *   所以原样首项被藏后高亮**不顺延**给第一个可见的纠错 / 补全，
 *   否则等于谎称空格会选它。原样不在首位时（自定义词 / 邮箱域名
 *   等注入候选排第一、空格选它）首位高亮照常。
 */
object CandidateDisplay {

    /** 应隐藏的原列表下标集合；非悬浮皮肤恒为空集 */
    fun hiddenIndices(candidates: List<Candidate>, floatingModule: Boolean): Set<Int> {
        if (!floatingModule) return emptySet()
        val rawIndices = candidates.indices.filter { candidates[it].isRawInput }
        if (rawIndices.isEmpty()) return emptySet()
        // 藏掉原样后至少要剩一条能点的真候选，否则保留原样显示
        val hasOtherPickable = candidates.any {
            !it.isRawInput && it.enabled && !it.isHint
        }
        return if (hasOtherPickable) rawIndices.toSet() else emptySet()
    }

    /**
     * 应高亮的原列表下标，-1 = 不高亮任何一条。
     *
     * 只有首位候选可见且可点时才高亮它（空格选首位 / 原样）；
     * 首位是被藏的原样输入时空格上屏的是那个看不见的原样，
     * 可见的纠错 / 补全一律不高亮，避免误导。
     */
    fun highlightIndex(candidates: List<Candidate>, floatingModule: Boolean): Int {
        val first = candidates.firstOrNull() ?: return -1
        if (!first.enabled || first.isHint) return -1
        if (0 in hiddenIndices(candidates, floatingModule)) return -1
        return 0
    }
}
