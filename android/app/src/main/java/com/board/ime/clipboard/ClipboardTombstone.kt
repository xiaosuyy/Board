package com.board.ime.clipboard

/**
 * 剪贴板软删除「墓碑」判定（**纯逻辑，可 JVM 单测**）。
 *
 * 背景（删除复活 bug）：删除只是软删落盘（`isDeleted=1 + deletedAt`），
 * 而重开面板会无条件补抓一次**当前系统剪贴板**——那不是用户重新复制，
 * 命中已删行时绝不能 `touchAndRestore`，否则刚删的（或刚清空的当前条）立刻回来。
 *
 * 两条复活通道，语义严格分开：
 * - **本机抓取** [blocksCapture]：只有「真实重新复制」（系统监听回调 / 分享 / 导入，
 *   `allowRestoreDeleted=true`）才允许复活；面板补抓传 `false`，命中已删直接返回。
 * - **远端应用** [blocksRemote]：按**事件发生时间**与 [deletedAt] 比大小——
 *   事件不晚于删除（早于或恰好等于）说明是删除之前产生的旧内容，墓碑胜，不复活；
 *   事件严格晚于删除说明对端在删除之后又复制了同一内容，才复活。
 *   事件时间未知（null / 0，旧客户端没带 timestamp）无法证明晚于删除，同样不复活。
 */
object ClipboardTombstone {

    /**
     * 本机抓取是否被墓碑挡住。
     *
     * @param allowRestoreDeleted true=真实重新复制（允许复活）；
     *        false=面板补抓等「顺手读一次系统剪贴板」（不允许复活）
     */
    fun blocksCapture(isDeleted: Boolean, allowRestoreDeleted: Boolean): Boolean =
        isDeleted && !allowRestoreDeleted

    /**
     * 远端事件是否被墓碑挡住。
     *
     * @param deletedAt 软删除时间；老数据可能为 null，此时退化用 [updatedAt]
     *        （`markDeleted` 同时把两者写成同一时刻，语义等价）
     * @param eventAt 远端事件发生时间（payload timestamp / 增量日志 createdAt）；
     *        null 或 ≤0 表示未知
     */
    fun blocksRemote(
        isDeleted: Boolean,
        deletedAt: Long?,
        updatedAt: Long,
        eventAt: Long?,
    ): Boolean {
        if (!isDeleted) return false
        if (eventAt == null || eventAt <= 0L) return true
        val tombstoneAt = deletedAt ?: updatedAt
        return eventAt <= tombstoneAt
    }
}
