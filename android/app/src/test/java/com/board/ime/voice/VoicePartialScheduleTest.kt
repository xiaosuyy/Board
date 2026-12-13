package com.board.ime.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Partial 间隔随录音时长拉长，防长录音全量重解码 O(n²) */
class VoicePartialScheduleTest {

    private fun bytesForSeconds(seconds: Int) = 16_000 * 2 * seconds

    @Test
    fun `short recording keeps one second interval`() {
        assertEquals(1_000L, VoicePartialSchedule.intervalMs(0, 16_000))
        assertEquals(1_000L, VoicePartialSchedule.intervalMs(bytesForSeconds(2), 16_000))
        assertEquals(1_000L, VoicePartialSchedule.intervalMs(bytesForSeconds(4), 16_000))
    }

    @Test
    fun `long recording stretches interval up to cap`() {
        assertEquals(2_000L, VoicePartialSchedule.intervalMs(bytesForSeconds(8), 16_000))
        assertEquals(5_000L, VoicePartialSchedule.intervalMs(bytesForSeconds(20), 16_000))
        assertEquals(5_000L, VoicePartialSchedule.intervalMs(bytesForSeconds(60), 16_000))
    }

    @Test
    fun `interval is monotonic in duration`() {
        var previous = 0L
        for (seconds in 0..60) {
            val interval = VoicePartialSchedule.intervalMs(bytesForSeconds(seconds), 16_000)
            assertTrue(interval >= previous)
            previous = interval
        }
    }
}
