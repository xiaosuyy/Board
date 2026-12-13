package com.board.ime.engine

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * RimeEngine 隐私门分工：
 * - 密码框：候选与学习全关，门在 withSession 之前，不触碰 librime 会话。
 * - 无联想（NO_SUGGESTIONS）/ 禁止个性化：只关联想、注入候选与学习，
 *   基本拼音候选照常（单测无原生会话，candidates 本就为空，
 *   这里只验证学习路径不抛、不触原生；候选展示由控制器层单测覆盖）。
 */
class RimeEnginePrivacyTest {

    @Test
    fun `suggestions disabled only closes learning not basic candidates`() {
        val engine = RimeEngine()
        engine.suggestionsEnabled = false
        // 学习路径被学习门挡住（不抛、不触原生）
        engine.learnCandidate(0)
        engine.learnWholeWord("北京", "bei jing")
        // 基本候选/拆解查询不再被 suggestionsEnabled 拦截：
        // 无原生会话时返回空，但不是被门挡下的（密码门才挡，见下）
        assertTrue(engine.queryCandidates("bei jing").isEmpty())
        assertTrue(engine.candidates().isEmpty())
    }

    @Test
    fun `query candidates blocked in password editor`() {
        val engine = RimeEngine()
        engine.passwordEditor = true
        assertTrue(engine.queryCandidates("bei jing").isEmpty())
        assertTrue(engine.candidates().isEmpty())
        // learn 路径同样被门挡住（不抛、不触原生）
        engine.learnCandidate(0)
        engine.learnWholeWord("北京", "bei jing")
    }
}
