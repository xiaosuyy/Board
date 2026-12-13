package com.board.ime.voice

/**
 * 语音会话代次门：取消 / 重开之后，旧会话的迟到事件一律丢弃。
 *
 * 背景：引擎回调在工作线程上产生、再 post 回主线程。用户取消后，
 * 已排队的 Final 仍会在主线程执行——没有代次校验就会「取消后旧结果
 * 复活」甚至自动上屏；取消后立刻重开，旧事件还会串进新会话。
 *
 * 用法：[begin] 开新会话并拿到代次号，事件回调捕获该代次号；
 * [invalidate]（取消 / 释放 / 终局事件已交付）后旧代次全部失效。
 * 纯逻辑，便于单测；只在主线程使用，不需要同步。
 */
class VoiceSessionGate {

    private var generation = 0L
    private var active = false

    /** 开启新会话，返回其代次号；上一会话的事件随即失效 */
    fun begin(): Long {
        generation++
        active = true
        return generation
    }

    /** 取消 / 释放：当前会话作废，迟到事件全部丢弃 */
    fun invalidate() {
        generation++
        active = false
    }

    /** [gen] 是否仍是当前活着的会话 */
    fun isCurrent(gen: Long): Boolean = active && gen == generation

    /**
     * 交付终局事件（Final / Failed）：只有当前会话的第一个终局事件
     * 能通过，交付后会话关闭，后续同代次事件（重复 Final、迟到
     * Partial）全部丢弃。
     *
     * @return true 表示可以交付给上层
     */
    fun consumeTerminal(gen: Long): Boolean {
        if (!isCurrent(gen)) return false
        active = false
        generation++
        return true
    }
}
