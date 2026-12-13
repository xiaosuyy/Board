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
    fun `empty comment does not outrank exact candidates`() {
        // 空编码（自定义词/整句）不算精确，不双重压制；排在精确之后、派生之前
        val comments = listOf("", "tai shang", "yao shang")
        val order = CandidateRanking.exactFirstOrder(comments, "yao shang")
        assertEquals(listOf(2, 0, 1), order)
    }

    @Test
    fun `sban residual token abbreviation beats an-an derived`() {
        // sb an：上班 shang ban 简拼精确（s + ban），暗暗 an an 是派生
        val comments = listOf("an an", "an an", "shang ban", "sui bian")
        val order = CandidateRanking.exactFirstOrder(comments, "sb an", maxDerived = 8)
        assertEquals(listOf(2, 0, 1, 3), order)
        // 连打 sban 同样归类
        val order2 = CandidateRanking.exactFirstOrder(comments, "sban", maxDerived = 8)
        assertEquals(listOf(2, 0, 1, 3), order2)
    }

    @Test
    fun `bj abbreviation not dropped by derived cap when custom word present`() {
        // bj：北京 bei jing 简拼精确；同页空编码自定义词不触发封顶丢弃
        val comments = listOf("") + List(20) { "bei jing" }
        val order = CandidateRanking.exactFirstOrder(comments, "bj", maxDerived = 8)
        assertEquals(21, order.size)
        assertEquals(1, order.first())
    }

    @Test
    fun `connected abbreviation bjdx and wsm classified consistently`() {
        val order = CandidateRanking.exactFirstOrder(
            listOf("bu xiang da xue", "bei jing da xue"), "bjdx",
        )
        assertEquals(listOf(1, 0), order)
        val order2 = CandidateRanking.exactFirstOrder(
            listOf("wo xiang ma", "wei shen me"), "wsm",
        )
        assertEquals(listOf(1, 0), order2)
    }

    @Test
    fun `half initial s ranks si before shi`() {
        val order = CandidateRanking.exactFirstOrder(listOf("shi", "si"), "s")
        assertEquals(listOf(1, 0), order)
    }

    @Test
    fun `complete syllable prefix completion is derived`() {
        // xian 输入时 xiang 是派生，先 xi an 精确
        val order = CandidateRanking.exactFirstOrder(
            listOf("xiang", "xi an"), "xian", maxDerived = 0,
        )
        assertEquals(listOf(1), order)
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
        // 长词/整句不删除只降序：派生整句移到末尾
        assertEquals(listOf(1, 2, 3, 0), order)
    }

    @Test
    fun `grouped order short input falls back to exact first`() {
        val texts = listOf("台上", "要上")
        val comments = listOf("tai shang", "yao shang")
        val order = CandidateRanking.groupedExactOrder(texts, comments, "yao shang", syllables = 2)
        assertEquals(listOf(1, 0), order)
    }

    @Test
    fun `open syllable prefix completion is not derived`() {
        // bei ji → 北京（ji 是没打完的开音节补全），派生封顶不许丢它
        val order = CandidateRanking.exactFirstOrder(
            listOf("bei xi", "bei jing", "bei ji"), "bei ji", maxDerived = 0,
        )
        assertEquals(listOf(2, 1), order)
        // ji → 京、zha → 张同理
        assertEquals(
            listOf(1, 0),
            CandidateRanking.exactFirstOrder(listOf("jing", "ji"), "ji", maxDerived = 0),
        )
        assertEquals(
            listOf(1, 0),
            CandidateRanking.exactFirstOrder(listOf("zhang", "zha"), "zha", maxDerived = 0),
        )
        // jin → jing 仍是前后鼻音派生（鼻音韵尾收尾，不适用补全例外）
        assertEquals(
            listOf(1),
            CandidateRanking.exactFirstOrder(listOf("jing", "jin"), "jin", maxDerived = 0),
        )
    }

    @Test
    fun `remaining after candidate keeps unselected tail`() {
        // bjdx 选北京保留 dx（旧实现按编码字母数截取会丢光）
        assertEquals("dx", CandidateRanking.remainingAfterCandidate("bjdx", "bei jing"))
        assertEquals("", CandidateRanking.remainingAfterCandidate("beijing", "bei jing"))
        assertEquals("", CandidateRanking.remainingAfterCandidate("beiji", "bei jing"))
        assertEquals("hao", CandidateRanking.remainingAfterCandidate("nihao", "ni"))
        assertEquals("daxue", CandidateRanking.remainingAfterCandidate("beijidaxue", "bei jing"))
        // 九键数字同样对齐：2539 选北京剩 39
        assertEquals("39", CandidateRanking.remainingAfterCandidate("2539", "bei jing"))
        assertEquals("", CandidateRanking.remainingAfterCandidate("2345464", "bei jing"))
        // 无法对齐（纠错派生/无编码）返回 null，调用方兜底不丢剩余
        assertEquals(null, CandidateRanking.remainingAfterCandidate("yaoshang", "tai shang"))
        assertEquals(null, CandidateRanking.remainingAfterCandidate("bjdx", ""))
    }

    @Test
    fun `fuzzy candidates at most two in top ten when enough exact exist`() {
        // yaoshang：引擎原序模糊高频词靠前（yao sang / yao shan 等），
        // 精确 3 + 逐字 3 + 纠错 2 = 非模糊 8，前 10 模糊最多 2
        val fuzzy = listOf(
            "yao sang", "yao shan", "yao san", "yao sang",
            "yao shan", "yao san", "yao sang", "yao shan",
        )
        val comments = fuzzy +
            listOf("tai shang", "yao shang", "yao", "yao shang", "tao shang",
                "yao", "yao shang", "yao")
        val order = CandidateRanking.exactFirstOrder(comments, "yao shang")
        // 模糊不删除：展开格后段仍全部可见
        assertEquals(comments.size, order.size)
        val top10 = order.take(10).map { comments[it] }
        val fuzzyInTop10 = top10.count { it in fuzzy }
        assertEquals(true, fuzzyInTop10 <= 2)
        // 精确首选不变，纠错在模糊之前
        assertEquals("yao shang", comments[order.first()])
        assertEquals(true, order.indexOf(8) < order.indexOf(0))
    }

    @Test
    fun `fuzzy fills top ten when exact candidates are scarce`() {
        // 精确只有 1 个：模糊补位不留空，且不删除
        val comments = listOf("jin tian") + List(12) { "jing tian" }
        val order = CandidateRanking.exactFirstOrder(comments, "jin tian")
        assertEquals(13, order.size)
        assertEquals(0, order.first())
    }

    @Test
    fun `fuzzy demoted below exact abbrev and completion first choices unchanged`() {
        // sban 上班简拼首选、bj 北京、tubiao 图标精确首选不被模糊压
        // sban 简拼上班仍首选（简拼输入下 san ban 同属简拼，不判模糊）
        assertEquals(
            0,
            CandidateRanking.exactFirstOrder(
                listOf("shang ban", "an an"), "sb an",
            ).first(),
        )
        // 全拼 shang ban：shan ban 是前后鼻音模糊，精确上班首选
        assertEquals(
            1,
            CandidateRanking.exactFirstOrder(
                listOf("shan ban", "shang ban"), "shang ban",
            ).first(),
        )
        // bj 北京简拼首选不变
        assertEquals(
            0,
            CandidateRanking.exactFirstOrder(
                listOf("bei jing", "bin jing"), "bj",
            ).first(),
        )
        assertEquals(
            1,
            CandidateRanking.exactFirstOrder(
                listOf("tu biao", "tu biao", "du biao"), "tu biao",
            ).let { if (it.first() == 2) -1 else 1 },
        )
        // busihua：bu si hua 精确在 bu shi hua 模糊之前（连打 token 二次切分判定）
        val busi = CandidateRanking.exactFirstOrder(
            listOf("bu shi hua", "bu si hua"), "busi hua",
        )
        assertEquals(listOf(1, 0), busi)
        // nizd：你知道简拼在你觉得模糊/纠错之前
        assertEquals(
            1,
            CandidateRanking.exactFirstOrder(
                listOf("ni jue de", "ni zhi dao"), "ni z d",
            ).first(),
        )
    }

    @Test
    fun `single exact char not pressed by multi syllable fuzzy and completion kept`() {
        // jin：单字精确在多字模糊（jing tian）之前
        val order = CandidateRanking.exactFirstOrder(
            listOf("jing tian", "jing", "jin"), "jin",
        )
        assertEquals(2, order.first())
        // 完整音节补全 bei ji→北京不误杀，排在模糊之前
        val completion = CandidateRanking.exactFirstOrder(
            listOf("bei jing", "bei ji"), "bei ji",
        )
        assertEquals(listOf(1, 0), completion)
        // 整词补全 jin tian ren（精确前缀）在 jing tian 模糊之前
        val wordCompletion = CandidateRanking.exactFirstOrder(
            listOf("jing tian", "jin tian ren", "jin tian"), "jin tian",
        )
        assertEquals(true, wordCompletion.indexOf(1) < wordCompletion.indexOf(0))
    }

    @Test
    fun `correction candidates rank before fuzzy candidates`() {
        // wo hai：wo hao 是纠错、wo hai 精确；jin tian 的 jing tian 是模糊，
        // 纠错 jin tan 应在模糊之前
        val order = CandidateRanking.exactFirstOrder(
            listOf("jing tian", "jin tan", "jin tian"), "jin tian",
        )
        assertEquals(listOf(2, 1, 0), order)
    }

    @Test
    fun `connected token completion partial and fuzzy use secondary split`() {
        // xiangqu 连打未切分：想去人 xiang qu ren 是整词补全（精确桶），
        // 不能落纠错桶被派生封顶丢弃
        assertEquals(
            listOf(1, 2),
            CandidateRanking.exactFirstOrder(
                listOf("shang qu", "xiang qu ren", "xiang qu"), "xiangqu", maxDerived = 0,
            ),
        )
        // busi hua：不 bu、不思 bu si 是 partial，排在纠错/模糊之前，
        // 不因 busi 未切分落纠错桶
        assertEquals(
            listOf(4, 2, 3, 1, 0),
            CandidateRanking.exactFirstOrder(
                listOf("bu shi hua", "bu tan hua", "bu", "bu si", "bu si hua"),
                "busi hua",
            ),
        )
        // busi jin：bu si jing 是前后鼻音模糊，busi 的残段假象不能
        // 让 jin→jing 放宽成简拼逃出模糊桶（纠错仍在模糊之前）
        assertEquals(
            listOf(2, 1, 0),
            CandidateRanking.exactFirstOrder(
                listOf("bu si jing", "bu si tan", "bu si jin"), "busi jin",
            ),
        )
        // 有效音节数同样二次切分，整句分组不因连打失效
        assertEquals(3, CandidateRanking.effectiveSyllables("busi hua"))
        assertEquals(2, CandidateRanking.effectiveSyllables("xiangqu"))
        assertEquals(1, CandidateRanking.effectiveSyllables("sb an"))
        val texts = listOf("派生整句变体啊", "精确整句变体啊", "精确词", "精")
        val comments = listOf("pai sheng ju", "jing que ju", "jing que", "jing")
        // 长词/整句不删除只降序：派生整句移到末尾（连打与空格切分一致）
        assertEquals(
            listOf(1, 2, 3, 0),
            CandidateRanking.groupedExactOrder(texts, comments, "jingqueju", syllables = 3),
        )
    }

    @Test
    fun `abbreviation initial match does not override word frequency`() {
        // sban：上班 shang ban 的 s→sh 是宽松简拼，三班 san ban 声母
        // 全对，但声母吻合重排不能覆盖词频原序把三班压到上班之前
        assertEquals(
            listOf(0, 1, 2),
            CandidateRanking.exactFirstOrder(
                listOf("shang ban", "san ban", "an an"), "sban",
            ),
        )
        assertEquals(
            listOf(0, 1, 2),
            CandidateRanking.exactFirstOrder(
                listOf("shang ban", "san ban", "an an"), "sb an",
            ),
        )
        assertEquals(
            listOf(0, 1),
            CandidateRanking.exactFirstOrder(listOf("shang ban", "san ban"), "sb"),
        )
        // 单字母输入仍按声母吻合重排：s 时 si 在 shi 前
        assertEquals(
            listOf(1, 0),
            CandidateRanking.exactFirstOrder(listOf("shi", "si"), "s"),
        )
    }

    @Test
    fun `remaining double pinyin aligns by two keys per syllable`() {
        val scheme = CandidateRanking.RemainingScheme.DOUBLE_PINYIN
        // 小鹤 bw jk = bei jing，选北京剩余为空，不留 jing 组词；
        // 抽象双键串 bj jy 同理（旧对齐会把第二音节按键当剩余重喂）
        assertEquals(
            "",
            CandidateRanking.remainingAfterSelection(
                "bwjk", "bei jing", "bei jing", "bei jing", "北京", scheme,
            ),
        )
        assertEquals(
            "",
            CandidateRanking.remainingAfterSelection(
                "bjjy", "bei jing", "bei jing", "bei jing", "北京", scheme,
            ),
        )
        // 有尾巴保留尾巴，空编码按候选字数推覆盖音节
        assertEquals(
            "dx",
            CandidateRanking.remainingAfterSelection(
                "bwjkdx", "bei jing dai", "bei jing dai", "bei jing", "北京", scheme,
            ),
        )
        assertEquals(
            "dx",
            CandidateRanking.remainingAfterSelection(
                "bwjkdx", "bei jing dai", "bei jing dai", "", "北京", scheme,
            ),
        )
        assertEquals(
            "",
            CandidateRanking.remainingAfterSelection(
                "bwjk", "bei jing", "bei jing", "", "北京", scheme,
            ),
        )
        // 补全候选覆盖超过已打音节：剩余为空；尾巴未打完保留残键
        assertEquals(
            "",
            CandidateRanking.remainingAfterSelection(
                "bw", "bei", "bei", "bei jing", "北京", scheme,
            ),
        )
        assertEquals(
            "d",
            CandidateRanking.remainingAfterSelection(
                "bwjkd", "bei jing d", "bei jing d", "bei jing", "北京", scheme,
            ),
        )
        // 微软双拼 ing 在 ; 键：分号也是一个键位
        assertEquals(
            "dx",
            CandidateRanking.remainingAfterSelection(
                "bzj;dx", "bei jing dai", "bei jing dai", "bei jing", "北京", scheme,
            ),
        )
    }

    @Test
    fun `remaining t9 empty code keeps tail by syllable segmentation`() {
        val scheme = CandidateRanking.RemainingScheme.T9
        // 空编码：北京大学数字串选北京，按音节数字型切段保留大学尾巴
        assertEquals(
            "32983",
            CandidateRanking.remainingAfterSelection(
                "234546432983", "234546432983", "北京大学", "", "北京", scheme,
                totalCandidateChars = 4,
            ),
        )
        assertEquals(
            "",
            CandidateRanking.remainingAfterSelection(
                "2345464", "2345464", "北京", "", "北京", scheme,
                totalCandidateChars = 2,
            ),
        )
        assertEquals(
            "546432983",
            CandidateRanking.remainingAfterSelection(
                "234546432983", "234546432983", "北京大学", "", "北", scheme,
                totalCandidateChars = 4,
            ),
        )
        // 数字编码：编码长度即覆盖数字数；纠错编码数字不同也按长度切
        assertEquals(
            "32983",
            CandidateRanking.remainingAfterSelection(
                "234546432983", "234546432983", "北京大学", "2345464", "北京", scheme,
                totalCandidateChars = 4,
            ),
        )
        assertEquals(
            "32",
            CandidateRanking.remainingAfterSelection(
                "234546432", "234546432", "北京大", "2345465", "北京", scheme,
                totalCandidateChars = 3,
            ),
        )
        // 简拼数字 2539：拼音编码对齐与空编码切段都保留 39
        assertEquals(
            "39",
            CandidateRanking.remainingAfterSelection(
                "2539", "2539", "北京大学", "bei jing", "北京", scheme,
                totalCandidateChars = 4,
            ),
        )
        assertEquals(
            "39",
            CandidateRanking.remainingAfterSelection(
                "2539", "2539", "北京大学", "", "北京", scheme,
                totalCandidateChars = 4,
            ),
        )
    }

    @Test
    fun `remaining japanese empty code keeps tail by morae`() {
        val scheme = CandidateRanking.RemainingScheme.JAPANESE
        // 空编码汉字候选：とうきょうに 选東京，尾巴 ni 保留不丢
        assertEquals(
            "ni",
            CandidateRanking.remainingAfterSelection(
                "toukyouni", "toukyouni", "とうきょうに", "", "東京", scheme,
            ),
        )
        assertEquals(
            "",
            CandidateRanking.remainingAfterSelection(
                "toukyou", "toukyou", "とうきょう", "", "東京", scheme,
            ),
        )
        // 假名候选按拍数精确切
        assertEquals(
            "ni",
            CandidateRanking.remainingAfterSelection(
                "toukyouni", "toukyouni", "とうきょうに", "", "とうきょう", scheme,
            ),
        )
        // 罗马字编码对齐；促音拍 gakkouhe 选学校剩 he
        assertEquals(
            "ni",
            CandidateRanking.remainingAfterSelection(
                "toukyouni", "toukyouni", "とうきょうに", "toukyou", "東京", scheme,
            ),
        )
        assertEquals(
            "he",
            CandidateRanking.remainingAfterSelection(
                "gakkouhe", "gakkouhe", "がっこうへ", "", "学校", scheme,
            ),
        )
    }

    @Test
    fun `remaining full pinyin correction and empty custom keep second half`() {
        val scheme = CandidateRanking.RemainingScheme.FULL_PINYIN
        // 纠错对齐失败：yao shang ban 选台上 tai shang，剩 ban 不丢
        assertEquals(
            "ban",
            CandidateRanking.remainingAfterSelection(
                "yaoshangban", "yao shang ban", "yao shang ban", "tai shang", "台上", scheme,
            ),
        )
        // 前缀对齐陷阱：wo hai ban 选我好 wo hao 不能把 hai 切成 ha 留 i
        assertEquals(
            "ban",
            CandidateRanking.remainingAfterSelection(
                "wohaiban", "wo hai ban", "wo hai ban", "wo hao", "我好", scheme,
            ),
        )
        // 模糊候选同样按音节数切
        assertEquals(
            "ban",
            CandidateRanking.remainingAfterSelection(
                "jintianban", "jin tian ban", "jin tian ban", "jing tian", "经天", scheme,
            ),
        )
        // 纠错残段 token：yao shanh ban 选台上剩 ban
        assertEquals(
            "ban",
            CandidateRanking.remainingAfterSelection(
                "yaoshanhban", "yao shanh ban", "yao shanh ban", "tai shang", "台上", scheme,
            ),
        )
        // 空编码自定义词：按字数切组词音节，后半段保留（切分/连打都成立）
        assertEquals(
            "shijie",
            CandidateRanking.remainingAfterSelection(
                "nihaoshijie", "ni hao shi jie", "ni hao shi jie", "", "你好", scheme,
                totalCandidateChars = 4,
            ),
        )
        assertEquals(
            "shijie",
            CandidateRanking.remainingAfterSelection(
                "nihaoshijie", "nihaoshijie", "nihaoshijie", "", "你好", scheme,
                totalCandidateChars = 4,
            ),
        )
        // 空编码简拼残段整块：bjdx 自定义北京保留 dx，不重喂已选
        assertEquals(
            "dx",
            CandidateRanking.remainingAfterSelection(
                "bjdx", "bjdx", "bjdx", "", "北京", scheme,
                totalCandidateChars = 4,
            ),
        )
        // 简拼编码对齐与补全不变
        assertEquals(
            "dx",
            CandidateRanking.remainingAfterSelection(
                "bjdx", "bjdx", "bjdx", "bei jing", "北京", scheme,
                totalCandidateChars = 4,
            ),
        )
        assertEquals(
            "",
            CandidateRanking.remainingAfterSelection(
                "beiji", "bei ji", "bei ji", "bei jing", "北京", scheme,
            ),
        )
    }

    @Test
    fun `remaining japanese okurigana anchor and sentence candidate calibration`() {
        val scheme = CandidateRanking.RemainingScheme.JAPANESE
        // 送假名锚点：taberuni 选食べる，べる 在 たべるに 第 2 拍起，
        // 覆盖 3 拍剩 ni；旧每字 2 拍估 6 拍会把 ni 整段吞掉
        assertEquals(
            "ni",
            CandidateRanking.remainingAfterSelection(
                "taberuni", "taberuni", "たべるに", "", "食べる", scheme,
                totalCandidateChars = 4, totalCandidateText = "食べるに",
            ),
        )
        // 无整句候选时送假名锚点本身也定案
        assertEquals(
            "ni",
            CandidateRanking.remainingAfterSelection(
                "taberuni", "taberuni", "たべるに", "", "食べる", scheme,
            ),
        )
        // 整句校准：higashini 选東，整句候选東に 的に 锚在
        // ひがしに 第 4 拍，東 覆盖 3 拍剩 ni；旧估 2 拍剩 shini 重喂
        assertEquals(
            "ni",
            CandidateRanking.remainingAfterSelection(
                "higashini", "higashini", "ひがしに", "", "東", scheme,
                totalCandidateChars = 2, totalCandidateText = "東に",
            ),
        )
        // 形容词送假名：takaini 选高い，い 锚在 たかいに 第 3 拍，
        // 高 覆盖 たか 2 拍、共 3 拍剩 ni（词干估 1 拍会剩 ini）
        assertEquals(
            "ni",
            CandidateRanking.remainingAfterSelection(
                "takaini", "takaini", "たかいに", "", "高い", scheme,
                totalCandidateChars = 3, totalCandidateText = "高いに",
            ),
        )
    }

    @Test
    fun `remaining t9 total chars is hint not hard gate`() {
        val scheme = CandidateRanking.RemainingScheme.T9
        // 首选不覆盖整段（total=2 偏小）：编码对齐优先，
        // 北京大学数字串选北京剩大学尾巴，不能因 covered>=total 清空
        assertEquals(
            "32983",
            CandidateRanking.remainingAfterSelection(
                "234546432983", "234546432983", "北京", "bei jing", "北京", scheme,
                totalCandidateChars = 2,
            ),
        )
        // 空编码同理：数字串干净切成 4 个全长音节段是强证据，
        // total 偏小不推翻，尾巴保留
        assertEquals(
            "32983",
            CandidateRanking.remainingAfterSelection(
                "234546432983", "234546432983", "北京", "", "北京", scheme,
                totalCandidateChars = 2,
            ),
        )
        // 首选补全长词 total 虚高：北京数字串选北京剩余为空，
        // 不能按 total=4 切段把已选切出尾巴重喂
        assertEquals(
            "",
            CandidateRanking.remainingAfterSelection(
                "2345464", "2345464", "北京大学", "", "北京", scheme,
                totalCandidateChars = 4,
            ),
        )
        // 补全候选本身：编码前缀已吃完输入，剩余为空
        assertEquals(
            "",
            CandidateRanking.remainingAfterSelection(
                "2345464", "2345464", "北京大学", "bei jing da xue", "北京大学", scheme,
                totalCandidateChars = 4,
            ),
        )
        // 简拼首选不覆盖整段：2539 首选北京 total=2 切不出 2 段，
        // total 解释不了输入，dx 尾巴 39 保留
        assertEquals(
            "39",
            CandidateRanking.remainingAfterSelection(
                "2539", "2539", "北京", "", "北京", scheme,
                totalCandidateChars = 2,
            ),
        )
    }

    @Test
    fun `remaining full pinyin residual empty code first candidate is candidate`() {
        val scheme = CandidateRanking.RemainingScheme.FULL_PINYIN
        // bjdx 空编码、首选即北京（total=2=候选字数）：残段解析
        // b|j|d|x 四个简拼单位，选北京覆盖 2 单位剩 dx，不丢失
        assertEquals(
            "dx",
            CandidateRanking.remainingAfterSelection(
                "bjdx", "bjdx", "bjdx", "", "北京", scheme,
                totalCandidateChars = 2,
            ),
        )
        // 组词带空格切分 bj dx 同理
        assertEquals(
            "dx",
            CandidateRanking.remainingAfterSelection(
                "bjdx", "bj dx", "bj dx", "", "北京", scheme,
                totalCandidateChars = 2,
            ),
        )
        // 补全候选覆盖全部简拼单位：剩余为空
        assertEquals(
            "",
            CandidateRanking.remainingAfterSelection(
                "bjdx", "bjdx", "bjdx", "", "北京大学", scheme,
                totalCandidateChars = 2,
            ),
        )
        // 全拼+简拼混合残段 beij=bei|j 选北京全覆盖，
        // 不能按字母数切把 ij 当尾巴重喂
        assertEquals(
            "",
            CandidateRanking.remainingAfterSelection(
                "beij", "beij", "beij", "", "北京", scheme,
                totalCandidateChars = 2,
            ),
        )
    }
}
