package com.board.ime.voice

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 语音会话代次门：取消后旧结果不复活，新会话不被旧事件误杀。 */
class VoiceSessionGateTest {

    @Test
    fun cancelledSessionEventsAreDropped() {
        val gate = VoiceSessionGate()
        val gen = gate.begin()
        assertTrue(gate.isCurrent(gen))

        gate.invalidate()

        // 取消后迟到的 Partial / Final 全部丢弃
        assertFalse(gate.isCurrent(gen))
        assertFalse(gate.consumeTerminal(gen))
    }

    @Test
    fun oldSessionDoesNotKillNewSession() {
        val gate = VoiceSessionGate()
        val old = gate.begin()
        gate.invalidate()
        val new = gate.begin()

        // 旧会话迟到终局事件被丢弃，且不关闭新会话
        assertFalse(gate.consumeTerminal(old))
        assertTrue(gate.isCurrent(new))
        assertTrue(gate.consumeTerminal(new))
    }

    @Test
    fun terminalEventDeliveredOnlyOnce() {
        val gate = VoiceSessionGate()
        val gen = gate.begin()

        assertTrue(gate.consumeTerminal(gen))
        // 重复 Final / 终局后迟到 Partial 不再交付
        assertFalse(gate.consumeTerminal(gen))
        assertFalse(gate.isCurrent(gen))
    }

    @Test
    fun restartInvalidatesPrevious() {
        val gate = VoiceSessionGate()
        val first = gate.begin()
        val second = gate.begin()
        assertFalse(gate.isCurrent(first))
        assertTrue(gate.isCurrent(second))
    }
}
