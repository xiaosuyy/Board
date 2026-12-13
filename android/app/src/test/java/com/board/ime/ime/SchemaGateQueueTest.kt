package com.board.ime.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SchemaGateQueueTest {

    private fun entry(
        generation: Long = 1L,
        priority: SchemaGateQueue.Priority = SchemaGateQueue.Priority.NORMAL,
        mergeKey: String? = null,
        action: (Int) -> Unit = {},
    ) = SchemaGateQueue.Entry(generation, priority, mergeKey, action)

    @Test
    fun `repeat events merge into capped entries`() {
        val queue = SchemaGateQueue(capacity = 20)
        repeat(200) {
            assertFalse(queue.offer(entry(mergeKey = "repeat:BACKSPACE:")))
        }
        // 长按总量上限 200：超出丢弃并报告，不积压几百次删除
        repeat(100) {
            assertTrue(queue.offer(entry(mergeKey = "repeat:BACKSPACE:")))
        }
        assertEquals(4, queue.size)
        var total = 0
        while (true) {
            val e = queue.poll() ?: break
            assertTrue(e.repeatCount <= SchemaGateQueue.MAX_MERGED_REPEAT)
            total += e.repeatCount
        }
        assertEquals(200, total)
    }

    @Test
    fun `full queue drops tail and preserves order`() {
        // capacity=4，预留 min(60, 2)=2，普通上限 2
        val queue = SchemaGateQueue(capacity = 4)
        val order = mutableListOf<String>()
        queue.offer(entry(priority = SchemaGateQueue.Priority.NORMAL) { order += "a" })
        queue.offer(entry(priority = SchemaGateQueue.Priority.NORMAL) { order += "b" })
        // 普通满了（预留区不给普通）：新普通动作丢队尾并报告
        assertTrue(queue.offer(entry(priority = SchemaGateQueue.Priority.NORMAL) { order += "c" }))
        queue.offer(entry(priority = SchemaGateQueue.Priority.HIGH) { order += "del" })
        assertEquals(3, queue.size)
        while (true) {
            val e = queue.poll() ?: break
            e.action(e.repeatCount)
        }
        assertEquals(listOf("a", "b", "del"), order)
    }

    @Test
    fun `high priority reserve is truly reserved`() {
        val queue = SchemaGateQueue(capacity = 200)
        // HIGH 提前入队不吃预留：普通仍可入队到 140
        repeat(10) {
            assertFalse(queue.offer(entry(priority = SchemaGateQueue.Priority.HIGH)))
        }
        repeat(130) { assertFalse(queue.offer(entry())) }
        // 普通到上限 140 后丢弃，预留 60 只给 HIGH
        assertTrue(queue.offer(entry()))
        repeat(60) {
            assertFalse(queue.offer(entry(priority = SchemaGateQueue.Priority.HIGH)))
        }
        // 预留也满才丢并报告
        assertTrue(queue.offer(entry(priority = SchemaGateQueue.Priority.HIGH)))
        assertEquals(200, queue.size)
    }

    @Test
    fun `stale editor generation entries are discarded`() {
        val queue = SchemaGateQueue(capacity = 10)
        queue.offer(entry(generation = 1L))
        queue.offer(entry(generation = 2L))
        assertEquals(1, queue.discardStale(currentGeneration = 2L))
        assertEquals(2L, queue.poll()?.editorGeneration)
    }

    @Test
    fun `backoff cools down exponentially and success resets`() {
        val backoff = SchemaRetryBackoff(baseCooldownMs = 5_000L, maxCooldownMs = 60_000L)
        assertTrue(backoff.canRetry(0L))
        backoff.recordFailure(0L)
        assertFalse(backoff.canRetry(4_999L))
        assertTrue(backoff.canRetry(5_000L))
        backoff.recordFailure(5_000L)
        assertFalse(backoff.canRetry(14_999L))
        assertTrue(backoff.canRetry(15_000L))
        backoff.recordSuccess()
        assertEquals(0, backoff.failureCount)
        assertTrue(backoff.canRetry(15_000L))
    }

    @Test
    fun `same incident and burst failures count once`() {
        val backoff = SchemaRetryBackoff()
        // 门控超时与任务完成失败同 incident：只记一次
        backoff.recordFailure(10_000L, incidentId = 7L)
        backoff.recordFailure(40_000L, incidentId = 7L)
        assertEquals(1, backoff.failureCount)
        // 不同事故即使紧挨着也分别记账，不被时间窗吞掉
        backoff.recordFailure(11_000L, incidentId = 8L)
        assertEquals(2, backoff.failureCount)
        backoff.recordFailure(50_000L, incidentId = 9L)
        assertEquals(3, backoff.failureCount)
        // 成功清零后同 incident 可再记
        backoff.recordSuccess()
        backoff.recordFailure(60_000L, incidentId = 7L)
        assertEquals(1, backoff.failureCount)
    }

    @Test
    fun `external success does not clear schema cooldown`() {
        val backoff = SchemaRetryBackoff()
        backoff.recordFailure(0L, incidentId = 1L)
        // 导出等外部部署成功只清外部账，方案切换冷却保留
        backoff.recordSuccess(SchemaRetryBackoff.Source.EXTERNAL)
        assertFalse(backoff.canRetry(1_000L))
        assertEquals(1, backoff.failureCount)
        // 外部失败单独记账，成功清自己
        backoff.recordFailure(0L, incidentId = 2L, source = SchemaRetryBackoff.Source.EXTERNAL)
        assertFalse(backoff.canRetry(1_000L, SchemaRetryBackoff.Source.EXTERNAL))
        backoff.recordSuccess(SchemaRetryBackoff.Source.EXTERNAL)
        assertTrue(backoff.canRetry(1_000L, SchemaRetryBackoff.Source.EXTERNAL))
        assertFalse(backoff.canRetry(1_000L))
    }

    @Test
    fun `failure hint is rate limited`() {
        val backoff = SchemaRetryBackoff()
        assertTrue(backoff.shouldHint(0L))
        assertFalse(backoff.shouldHint(1_000L))
        assertTrue(backoff.shouldHint(61_000L))
    }

    @Test
    fun `success clears hint rate limit for next failure`() {
        val backoff = SchemaRetryBackoff()
        backoff.recordFailure(0L, incidentId = 1L)
        assertTrue(backoff.shouldHint(0L))
        backoff.recordSuccess()
        // 成功后很快又失败：提示不能被上次限频窗吞掉
        backoff.recordFailure(2_000L, incidentId = 2L)
        assertTrue(backoff.shouldHint(2_000L))
    }
}
