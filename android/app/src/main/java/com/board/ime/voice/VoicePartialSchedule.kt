package com.board.ime.voice

/**
 * 伪流式 Partial 的间隔调度（纯逻辑，便于单测）。
 *
 * Partial 是对**累积音频全量重解码**：固定每 1 秒解一次时，
 * 60 秒录音的总解码量是 1+2+…+60 ≈ 1830 秒音频（O(n²)），
 * 越录越卡、预览反而越跟不上。间隔随已录时长拉长
 * （约时长的 1/4，夹在 1~5 秒）：短录音仍是 1 秒一刷，
 * 长录音总解码量降到约 4 倍时长量级，预览节奏仍可接受。
 * 最终识别始终对完整音频解码，不受此调度影响。
 */
object VoicePartialSchedule {

    const val MIN_INTERVAL_MS = 1_000L
    const val MAX_INTERVAL_MS = 5_000L

    /**
     * 当前累积音频下，下一次 Partial 至少要隔多久。
     * @param pcmBytes 已累积的 16bit PCM 字节数
     * @param sampleRate 采样率（Hz）
     */
    fun intervalMs(pcmBytes: Int, sampleRate: Int): Long {
        if (pcmBytes <= 0 || sampleRate <= 0) return MIN_INTERVAL_MS
        val durationMs = pcmBytes.toLong() * 1000L / (sampleRate.toLong() * 2L)
        return (durationMs / 4L).coerceIn(MIN_INTERVAL_MS, MAX_INTERVAL_MS)
    }
}
