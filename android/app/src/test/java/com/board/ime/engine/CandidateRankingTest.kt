package com.board.ime.engine

import org.junit.Assert.assertEquals
import org.junit.Test

class CandidateRankingTest {

    @Test
    fun `exact candidates come before correction-derived ones`() {
        // yaoshang：台上/台商/套上是纠错派生（tai/tao shang），要上/咬伤才是精确匹配
        val comments = listOf("tai shang", "tai shang", "tao shang", "yao shang", "yao shang")
        val order = CandidateRanking.exactFirstOrder(comments, "yao shang")
        assertEquals(listOf(3, 4, 0, 1, 2), order)
    }

    @Test
    fun `wo hai exact beats wo hao and wo gai`() {
        val comments = listOf("wo hao", "wo gai", "wo hai")
        val order = CandidateRanking.exactFirstOrder(comments, "wo hai")
        assertEquals(listOf(2, 0, 1), order)
    }

    @Test
    fun `empty comment is treated as exact so sentences are not demoted`() {
        val comments = listOf("", "tai shang", "yao shang")
        val order = CandidateRanking.exactFirstOrder(comments, "yao shang")
        assertEquals(listOf(0, 2, 1), order)
    }

    @Test
    fun `no exact candidate keeps librime order for typo input`() {
        val comments = listOf("yao shang", "yao shan")
        val order = CandidateRanking.exactFirstOrder(comments, "yao shanh")
        assertEquals(listOf(0, 1), order)
    }

    @Test
    fun `single syllable exact candidates come first`() {
        // 打 yao：派生候选（tai）排到精确候选（yao）之后
        val comments = listOf("tai", "yao")
        val order = CandidateRanking.exactFirstOrder(comments, "yao")
        assertEquals(listOf(1, 0), order)
    }

    @Test
    fun `single syllable typo without exact candidate keeps librime order`() {
        // 打错 yap：没有任何精确候选，纠错候选（yao）照常靠前
        val comments = listOf("yao", "ya")
        val order = CandidateRanking.exactFirstOrder(comments, "yap")
        assertEquals(listOf(0, 1), order)
    }

    @Test
    fun `abbreviation input without exact candidate keeps librime order`() {
        // 简拼 bj→北京：精确集为空，顺序不变
        val comments = listOf("bei jing", "bu jian")
        val order = CandidateRanking.exactFirstOrder(comments, "bj")
        assertEquals(listOf(0, 1), order)
    }

    @Test
    fun `abbreviation exact initials beat fuzzy derived`() {
        // ni z d：你知道 ni zhi dao 是简拼精确，你觉得 ni jue de 是模糊派生
        val comments = listOf("ni jue de", "ni zhi dao", "bu zhi dao")
        val order = CandidateRanking.exactFirstOrder(comments, "ni z d")
        assertEquals(listOf(1, 0, 2), order)
    }

    @Test
    fun `complete syllable prefix is fuzzy derived not abbreviation exact`() {
        // jin tian：今天 jin tian 精确；经天 jing tian 是前后鼻音派生，
        // jin 已是完整音节，不能按简拼算精确（否则绕过派生封顶）
        val comments = listOf("jing tian", "jin tian")
        val order = CandidateRanking.exactFirstOrder(comments, "jin tian", maxDerived = 0)
        assertEquals(listOf(1), order)
    }

    @Test
    fun `u-umlaut preedit matches v code`() {
        // preedit 显示 nü，词库编码 nv：归一化后精确候选不被降级
        val comments = listOf("nu hai zi", "nv hai zi")
        val order = CandidateRanking.exactFirstOrder(comments, "nü hai zi")
        assertEquals(listOf(1, 0), order)
        // 打 nv 时也不能把 n 开头派生算精确
        val order2 = CandidateRanking.exactFirstOrder(listOf("nan", "nv"), "nv")
        assertEquals(listOf(1, 0), order2)
    }

    @Test
    fun `t9 digit preedit is not reordered`() {
        val comments = listOf("tai shang", "yao shang")
        val order = CandidateRanking.exactFirstOrder(comments, "64426")
        assertEquals(listOf(0, 1), order)
    }

    @Test
    fun `all exact keeps order`() {
        val comments = listOf("yao shang", "yao shang")
        val order = CandidateRanking.exactFirstOrder(comments, "yao shang")
        assertEquals(listOf(0, 1), order)
    }

    @Test
    fun `completion longer word stays in exact bucket`() {
        // 补全/整句的编码以输入为前缀，不降级；纠错派生仍靠后
        val comments = listOf("yao shang ban", "tai shang", "yao shang")
        val order = CandidateRanking.exactFirstOrder(comments, "yao shang")
        assertEquals(listOf(0, 2, 1), order)
    }

    @Test
    fun `derived candidates are capped when exact candidates exist`() {
        val comments = listOf("yao shang") + List(20) { "tai shang" }
        val order = CandidateRanking.exactFirstOrder(comments, "yao shang", maxDerived = 8)
        assertEquals(9, order.size)
        assertEquals(0, order.first())
    }

    @Test
    fun `derived candidates are not capped without exact candidates`() {
        // 简拼/打错：派生候选就是目标，不封顶
        val comments = List(20) { "bei jing" }
        val order = CandidateRanking.exactFirstOrder(comments, "bj", maxDerived = 8)
        assertEquals(20, order.size)
    }

    @Test
    fun `partial candidates rank between exact and derived and survive derived cap`() {
        // 长输入逐字选词：单字（xiang）是 partial，不被派生封顶误伤
        val comments = listOf("xiang qu zi jie") + List(20) { "xiang" } +
            List(20) { "shang qu zi jie" }
        val order = CandidateRanking.exactFirstOrder(comments, "xiang qu zi jie", maxDerived = 8)
        assertEquals(0, order.first())
        assertEquals(1 + 20 + 8, order.size)
        assertEquals((1..20).toList(), order.subList(1, 21))
    }

    @Test
    fun `grouped order keeps exact sentence over derived sentence`() {
        // 长输入：派生整句排在 librime 首位，精确整句不能被整句名额挤掉
        val texts = listOf("派生整句变体啊", "精确整句变体啊", "精确词", "精")
        val comments = listOf("pai sheng ju", "jing que ju", "jing que", "jing")
        val order = CandidateRanking.groupedExactOrder(texts, comments, "jing que ju", syllables = 3)
        assertEquals(listOf(1, 2, 3), order)
    }

    @Test
    fun `grouped order short input falls back to exact first`() {
        val texts = listOf("台上", "要上")
        val comments = listOf("tai shang", "yao shang")
        val order = CandidateRanking.groupedExactOrder(texts, comments, "yao shang", syllables = 2)
        assertEquals(listOf(1, 0), order)
    }
}
