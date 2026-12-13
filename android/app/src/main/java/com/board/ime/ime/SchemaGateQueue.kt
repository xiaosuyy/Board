package com.board.ime.ime

/**
 * 方案门控期间的按键队列（纯逻辑，可单测）。
 *
 * - repeat 事件按 [Entry.mergeKey] 合并计数（单条封顶，超了拆新条），
 *   长按退格不把队列填满；
 * - 严格保序：绝不挤掉中间条目——挤出会让空格 / 插入内容跑到
 *   被挤字母之前，文本错位比丢键更糟；
 * - 关键动作（HIGH：回车 / 空格选词 / 剪贴板插入）有真预留区：
 *   普通动作最多占 capacity-reserve，尾部 reserve 个槽位只给
 *   HIGH，HIGH 提前入队也不会吃掉预留；连预留都满才丢队尾
 *   新动作并报告，调用方明确提示丢弃数量，不静默；
 * - 条目绑定编辑器代际，切输入框后旧条目整批作废，不跨框重放。
 */
class SchemaGateQueue(capacity: Int = 200) {

    /** 容量至少 1：0 / 负容量会让 limit 为负、所有动作无条件丢弃 */
    private val capacity: Int = capacity.coerceAtLeast(1)

    enum class Priority(val rank: Int) {
        LOW(0), NORMAL(1), HIGH(2)
    }

    class Entry(
        val editorGeneration: Long,
        val priority: Priority,
        val mergeKey: String?,
        val action: (Int) -> Unit,
    ) {
        var repeatCount: Int = 1
            internal set
    }

    private val entries = ArrayDeque<Entry>()

    val size: Int get() = entries.size
    fun isEmpty(): Boolean = entries.isEmpty()

    /**
     * 入队。返回 true 表示新动作被丢弃（队列及关键动作保留区已满），
     * 调用方应提示用户丢弃数量，避免静默丢键。已入队条目永不被挤出。
     */
    fun offer(entry: Entry): Boolean {
        // 长按退格总量上限：合并计数总和封顶，门控期长按不积压几百次删除重放
        if (entry.mergeKey != null && totalRepeatCount() >= MAX_TOTAL_REPEAT) return true
        if (entry.mergeKey != null) {
            val last = entries.lastOrNull()
            if (last != null && last.mergeKey == entry.mergeKey &&
                last.editorGeneration == entry.editorGeneration &&
                last.repeatCount < MAX_MERGED_REPEAT
            ) {
                last.repeatCount++
                return false
            }
        }
        // 真预留：普通上限 capacity-reserve，HIGH 可用满 capacity
        val reserve = minOf(HIGH_RESERVE, capacity / 2)
        val limit = if (entry.priority == Priority.HIGH) {
            capacity
        } else {
            capacity - reserve
        }
        if (entries.size >= limit) return true
        entries.addLast(entry)
        return false
    }

    /** 只数 repeat 合并条目的次数：普通条目各占 1 不该挤掉长按退格额度 */
    fun totalRepeatCount(): Int =
        entries.filter { it.mergeKey != null }.sumOf { it.repeatCount }

    /** 取出队首（不校验代际，调用方重放前校验） */
    fun poll(): Entry? = if (entries.isEmpty()) null else entries.removeFirst()

    /** repeat 条目分帧重放未执行完时放回队首 */
    fun addFirst(entry: Entry) = entries.addFirst(entry)

    /** 切编辑器：旧代际条目全部作废，返回作废数 */
    fun discardStale(currentGeneration: Long): Int {
        val before = entries.size
        entries.removeAll { it.editorGeneration != currentGeneration }
        return before - entries.size
    }

    fun clear() = entries.clear()

    companion object {
        /** 单条合并 repeat 上限：超了拆新条，单条不承载几百次删除 */
        const val MAX_MERGED_REPEAT = 50

        /** 队列内 repeat 总量上限（长按退格/光标）：超了丢弃并由调用方提示 */
        const val MAX_TOTAL_REPEAT = 200

        /** 关键动作预留槽位：普通最多占 140，尾部 60 只给回车/空格等 */
        const val HIGH_RESERVE = 60
    }
}

/**
 * 方案切换失败的退避（纯逻辑，可单测）：连续失败冷却递增，
 * 冷却期内不逐键重试部署、不反复弹提示；成功清零。
 *
 * - 按来源分账：方案切换（[Source.SCHEMA]）与外部部署
 *   （[Source.EXTERNAL]，词库导入 / 导出等）互不清零——
 *   导出成功不能清掉方案切换失败的冷却，否则下一键立即重试逐键卡顿；
 * - 去重只认同一次事故（同一 incidentId，如门控超时与任务完成
 *   失败同 token），不同事故即使紧挨着也分别记账；
 * - 时间一律传单调时钟（SystemClock.elapsedRealtime），
 *   系统时间回拨不会把冷却拉长；
 * - 全部方法同步：记账在任意线程、查询在主线程，不丢更新。
 */
class SchemaRetryBackoff(
    private val baseCooldownMs: Long = 5_000L,
    private val maxCooldownMs: Long = 60_000L,
) {
    enum class Source { SCHEMA, EXTERNAL }

    private class State {
        var failureCount: Int = 0
        var cooldownUntilMs: Long = 0L
        var lastHintMs: Long? = null
        val recordedIncidents = LinkedHashSet<Long>()
    }

    private val states = Source.entries.associateWith { State() }

    /** 方案切换来源的连续失败数（兼容旧读法 / 单测） */
    val failureCount: Int
        @Synchronized get() = states.getValue(Source.SCHEMA).failureCount

    /**
     * 记一次失败。同一 [incidentId]（门控超时与任务完成失败是同一次）
     * 只记一次；不同事故不因时间接近被吞。
     */
    @Synchronized
    fun recordFailure(nowMs: Long, incidentId: Long = 0L, source: Source = Source.SCHEMA) {
        val state = states.getValue(source)
        if (incidentId != 0L && !state.recordedIncidents.add(incidentId)) return
        // 计数封顶防溢出翻负后 shift 变负、冷却算出怪值
        if (state.failureCount < MAX_FAILURE_COUNT) state.failureCount++
        val shift = (state.failureCount - 1).coerceIn(0, 4)
        val cooldown = (baseCooldownMs.coerceAtLeast(0) shl shift)
            .coerceIn(0, maxCooldownMs.coerceAtLeast(0))
        state.cooldownUntilMs = nowMs + cooldown
        // 事故表只淘汰最旧的，不整表清空（含刚记的这起）
        while (state.recordedIncidents.size > MAX_RECORDED_INCIDENTS) {
            state.recordedIncidents.remove(state.recordedIncidents.first())
        }
    }

    /** 只清对应来源的冷却，其他来源的失败账保留 */
    @Synchronized
    fun recordSuccess(source: Source = Source.SCHEMA) {
        val state = states.getValue(source)
        state.failureCount = 0
        state.cooldownUntilMs = 0L
        state.recordedIncidents.clear()
        // 成功后下一次失败要能再提示，不被上次提示的限频窗吞掉
        state.lastHintMs = null
    }

    /** 现在是否允许发起该来源的自愈重试 */
    @Synchronized
    fun canRetry(nowMs: Long, source: Source = Source.SCHEMA): Boolean =
        nowMs >= states.getValue(source).cooldownUntilMs

    /** 距可重试还剩毫秒（0 = 现在可重试），调度延迟重试用 */
    @Synchronized
    fun cooldownRemainingMs(nowMs: Long, source: Source = Source.SCHEMA): Long =
        (states.getValue(source).cooldownUntilMs - nowMs).coerceAtLeast(0L)

    /** 失败提示限频：同一来源冷却窗内最多弹一次 */
    @Synchronized
    fun shouldHint(nowMs: Long, source: Source = Source.SCHEMA): Boolean {
        val state = states.getValue(source)
        val last = state.lastHintMs
        if (last != null && nowMs - last < maxCooldownMs) return false
        state.lastHintMs = nowMs
        return true
    }

    companion object {
        const val MAX_RECORDED_INCIDENTS = 64
        private const val MAX_FAILURE_COUNT = 1_000_000
    }
}
