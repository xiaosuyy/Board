package com.board.ime.translation

/**
 * 翻译面板打开时捕获的原文锚点。
 *
 * 替换前必须用它校验输入框现状：原文 / 选区 / 上下文任何变化都
 * 拒绝替换，绝不按旧长度盲删把无关内容删掉；读取被截断
 * （[incomplete]）时同样拒绝，避免超长文本替换后残留头尾。
 *
 * @param sourceText 要翻译 / 被替换的原文（选区或整框已上屏文本）
 * @param selected 原文来自选区（true）还是整框（false）
 * @param beforeText 光标 / 选区之前的已上屏文本（整框时是原文前半段）
 * @param afterText 光标 / 选区之后的已上屏文本（整框时是原文后半段）
 * @param incomplete 读取不完整（超长截断 / 编辑器不支持读取 / 组词对不齐）：
 *   此时原文可能只是全文的一部分，不允许翻译后整段替换
 */
data class TranslationAnchor(
    val sourceText: String,
    val selected: Boolean,
    val beforeText: String,
    val afterText: String,
    val incomplete: Boolean = false,
)

/** 替换执行方式（由 [decideTranslationReplace] 校验后给出） */
sealed interface TranslationReplaceDecision {
    /** 直接 commitText 覆盖当前选区（选区已校验与原文一致） */
    data object ReplaceSelection : TranslationReplaceDecision

    /** 先删光标前后指定字符数，再 commitText 译文 */
    data class DeleteAndCommit(
        val deleteBefore: Int,
        val deleteAfter: Int,
    ) : TranslationReplaceDecision
}

/** 宿主执行替换的结果 */
sealed interface TranslationReplaceOutcome {
    data object Success : TranslationReplaceOutcome

    /** 原文 / 选区已变化（或读取不完整）：什么都没删，译文保留可复制 */
    data object AnchorChanged : TranslationReplaceOutcome

    /**
     * 原文已删除、译文只上屏了前 [committedChars] 字（可为 0）。
     * 会话保留完整译文，并以已上屏前缀为新锚点允许重试替换。
     */
    data class CommitFailed(val committedChars: Int) : TranslationReplaceOutcome
}

/**
 * 校验当前输入框状态是否仍与打开面板时的锚点一致。
 *
 * @param anchor 打开面板时捕获的锚点
 * @param current 替换前重新捕获的现状（捕获方式与锚点相同）
 * @param partialPrefix 上次替换失败时已上屏的译文前缀；
 *   非 null（包括空串 = 原文已删、译文一字未上）时也接受
 *   「现状恰好是该前缀」的重试形态。null 表示还没删过原文。
 * @return 允许的执行方式；null 表示拒绝替换（不删任何内容）
 */
fun decideTranslationReplace(
    anchor: TranslationAnchor,
    current: TranslationAnchor,
    partialPrefix: String?,
): TranslationReplaceDecision? {
    if (anchor.incomplete || current.incomplete) return null
    if (anchor.sourceText.isEmpty()) return null

    if (anchor.selected) {
        // 选区原文：选区内容与两侧上下文必须与捕获时逐字一致，
        // 选区挪到别处（哪怕文字相同）也拒绝，避免删错位置。
        if (current.selected &&
            current.sourceText == anchor.sourceText &&
            current.beforeText == anchor.beforeText &&
            current.afterText == anchor.afterText
        ) {
            return TranslationReplaceDecision.ReplaceSelection
        }
        // 上次替换失败的重试形态：原文已删，上下文之间只剩已上屏的译文前缀
        if (partialPrefix != null) {
            if (!current.selected &&
                current.beforeText == anchor.beforeText + partialPrefix &&
                current.afterText == anchor.afterText
            ) {
                return TranslationReplaceDecision.DeleteAndCommit(
                    deleteBefore = partialPrefix.length,
                    deleteAfter = 0,
                )
            }
            // 用户把已上屏前缀整段选中了：覆盖选区同样安全
            if (current.selected &&
                partialPrefix.isNotEmpty() &&
                current.sourceText == partialPrefix &&
                current.beforeText == anchor.beforeText &&
                current.afterText == anchor.afterText
            ) {
                return TranslationReplaceDecision.ReplaceSelection
            }
        }
        return null
    }

    // 整框原文：现状全文必须与原文逐字一致。
    // 光标在框内挪动不影响安全：按现状的实际前后长度删除即可。
    if (!current.selected &&
        current.beforeText + current.afterText == anchor.sourceText
    ) {
        return TranslationReplaceDecision.DeleteAndCommit(
            deleteBefore = current.beforeText.length,
            deleteAfter = current.afterText.length,
        )
    }
    // 用户把整框原文全选了：覆盖选区与整框替换等价
    if (current.selected &&
        current.sourceText == anchor.sourceText &&
        current.beforeText.isEmpty() &&
        current.afterText.isEmpty()
    ) {
        return TranslationReplaceDecision.ReplaceSelection
    }
    // 上次替换失败的重试形态：框里只剩已上屏的译文前缀
    if (partialPrefix != null) {
        if (!current.selected &&
            current.beforeText + current.afterText == partialPrefix
        ) {
            return TranslationReplaceDecision.DeleteAndCommit(
                deleteBefore = current.beforeText.length,
                deleteAfter = current.afterText.length,
            )
        }
        if (current.selected &&
            partialPrefix.isNotEmpty() &&
            current.sourceText == partialPrefix &&
            current.beforeText.isEmpty() &&
            current.afterText.isEmpty()
        ) {
            return TranslationReplaceDecision.ReplaceSelection
        }
    }
    return null
}
