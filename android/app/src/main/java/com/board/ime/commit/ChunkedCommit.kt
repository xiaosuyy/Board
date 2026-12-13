package com.board.ime.commit

import android.view.inputmethod.InputConnection

/**
 * 直连 [InputConnection.commitText] 的分块提交。
 *
 * 为什么不能整段直连提交：`commitText` 走 Binder IPC，超长文本会撞
 * TransactionTooLargeException（或被目标 App 直接拒绝返回 false）。
 * InputController 内部已有分块，但语音 / 翻译替换 / 常用语等直连路径
 * 绕过了它，必须自己分块并**检查每一块的返回值**。
 *
 * 失败语义：停在第一块失败处，[ChunkedCommitResult.committedChars]
 * 是已确认上屏的前缀长度，调用方据此保留未上屏的后缀等待重试，
 * 绝不把「提交失败」当成成功把文本丢掉。
 */
data class ChunkedCommitResult(
    /** 已确认上屏的字符数（原文本的前缀长度） */
    val committedChars: Int,
    val totalChars: Int,
) {
    val success: Boolean get() = committedChars >= totalChars

    /** 未上屏的后缀（成功时为空串），调用方保留它即可重试 */
    fun remainingOf(text: String): String =
        if (success) "" else text.substring(committedChars.coerceIn(0, text.length))
}

/**
 * 把 [text] 切成不超过 [chunkChars] 的块。
 *
 * 不在代理对中间切（半个 emoji 上屏会被编辑器丢弃或显示成 �），
 * 也不把 `\r\n` 拆到两块里。
 */
fun chunkCommitText(text: String, chunkChars: Int = COMMIT_CHUNK_CHARS): List<String> {
    require(chunkChars >= 2) { "chunkChars too small" }
    if (text.length <= chunkChars) return if (text.isEmpty()) emptyList() else listOf(text)
    val chunks = ArrayList<String>((text.length + chunkChars - 1) / chunkChars)
    var index = 0
    while (index < text.length) {
        var end = minOf(index + chunkChars, text.length)
        if (end < text.length) {
            // 高代理落在块尾：整对挪到下一块
            if (text[end - 1].isHighSurrogate()) end--
            // \r\n 不拆开
            if (end > index + 1 && text[end - 1] == '\r' && text[end] == '\n') end--
        }
        chunks += text.substring(index, end)
        index = end
    }
    return chunks
}

/**
 * 逐块提交，[commit] 返回 false 或抛异常即停。
 *
 * 纯逻辑（提交动作由调用方注入），便于单测失败保留语义。
 */
fun commitInChunks(
    text: String,
    chunkChars: Int = COMMIT_CHUNK_CHARS,
    commit: (String) -> Boolean,
): ChunkedCommitResult {
    if (text.isEmpty()) return ChunkedCommitResult(0, 0)
    var committed = 0
    for (chunk in chunkCommitText(text, chunkChars)) {
        val ok = runCatching { commit(chunk) }.getOrDefault(false)
        if (!ok) return ChunkedCommitResult(committed, text.length)
        committed += chunk.length
    }
    return ChunkedCommitResult(committed, text.length)
}

/**
 * 对真实 [InputConnection] 分块提交；整段包在 batch edit 里，
 * 避免中间状态触发目标 App 的选区回调把后续块插错位置。
 * batch 本身失败不影响提交（只是失去原子性），照常逐块提交。
 */
fun InputConnection.commitTextChunked(text: String): ChunkedCommitResult {
    if (text.isEmpty()) return ChunkedCommitResult(0, 0)
    val batching = runCatching { beginBatchEdit() }.getOrDefault(false)
    try {
        return commitInChunks(text) { chunk -> commitText(chunk, CURSOR_AT_END) }
    } finally {
        if (batching) runCatching { endBatchEdit() }
    }
}

/**
 * 单块上限：16K 字符约 32KB，远低于 Binder 事务上限，
 * 又不至于把正常长句切得太碎。
 */
const val COMMIT_CHUNK_CHARS = 16_384

private const val CURSOR_AT_END = 1
