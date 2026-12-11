package com.board.ime.engine

/**
 * 候选重排：与输入拼音完全一致的候选排在纠错 / 模糊音派生候选之前。
 *
 * 背景：librime 对纠错候选有 ×0.01 权重惩罚，但模糊音派生、用户词与
 * 自定义词仍可能压过精确匹配——例如打 `yaoshang` 首选出现「台上」
 * （tai shang），打 `wo hai` 先出现「我好 / 我该」。大厂输入法的通则
 * 是精确匹配永远在派生候选之前，Board 在候选层做这道确定性划分兜底：
 *
 * - 候选的 comment 是它的真实编码（如「台上」的 comment 是 `tai shang`）；
 * - comment 与当前输入（preedit 去掉空格/分隔符）一致、或以输入为前缀
 *   （整句 / 补全的更长词）→ 精确候选；
 * - comment 为空（无法判定来源的）按精确处理，不降级；
 * - 其余（纠错、模糊音派生）排在精确候选之后；
 * - 两组内部都保持 librime 原有顺序（稳定划分），词频序不被打乱。
 *
 * 单音节同样生效（打 yao 时「套/台」等派生候选排到精确候选之后）；
 * 输入打错导致没有任何精确候选时（如 yap→药），顺序原样保留，
 * 纠错候选照常靠前。简拼（bj→北京）时精确集为空，顺序不变。
 */
object CandidateRanking {

    /**
     * 返回重排后的下标顺序（对 [comments] 下标的置换）。
     *
     * @param comments 每个候选的真实编码（可能为空串）
     * @param preedit 当前输入的预编辑串（如 `yao shang`；双拼时为转换后的全拼）
     */
    fun exactFirstOrder(
        comments: List<String>,
        preedit: String,
        maxDerived: Int = Int.MAX_VALUE,
    ): List<Int> {
        val identity = comments.indices.toList()
        if (comments.size < 2) return identity
        val syllables = preedit.split(' ', '\'').filter { it.isNotEmpty() }.map { normalize(it) }
        if (syllables.isEmpty()) return identity
        // T9 九键的 preedit 是数字串、日语是罗马字，都不参与拼音精确判定
        if (preedit.any { !it.isLetter() && it != ' ' && it != '\'' }) return identity
        val input = normalize(preedit)
        if (input.isEmpty()) return identity

        val exact = ArrayList<Int>(comments.size)
        val partial = ArrayList<Int>(comments.size)
        val derived = ArrayList<Int>(comments.size)
        comments.forEachIndexed { index, comment ->
            val code = normalize(comment)
            val codeSyllables = comment.split(' ', '\'').filter { it.isNotEmpty() }.map { normalize(it) }
            // 简拼精确：输入每个音节都是候选对应音节的前缀
            // （ni z d → 你知道 ni zhi dao）；模糊派生的你觉得
            // （ni jue de，z 不是 jue 前缀）不算精确，排后面。
            // 但输入音节本身已是完整音节时（jin 对 jing、chen 对 cheng），
            // 前缀关系是前后鼻音模糊派生，不是简拼，不算精确；相等音节恒通过。
            val abbrevExact = codeSyllables.size == syllables.size &&
                syllables.indices.all {
                    codeSyllables[it].startsWith(syllables[it]) &&
                        (codeSyllables[it] == syllables[it] || syllables[it] !in COMPLETE_SYLLABLES)
                }
            when {
                abbrevExact -> exact += index
                // 空 comment 无法判定来源，按精确处理（整句候选等不降级）；
                // code 以输入为前缀的是整句/补全的更长词，同样算精确。
                code.isEmpty() || code.startsWith(input) -> exact += index
                // code 是输入的前缀：只覆盖前几个音节的词/单字，逐字选词靠它，
                // 排在精确候选之后、派生候选之前，不被派生封顶误伤。
                input.startsWith(code) -> partial += index
                else -> derived += index
            }
        }
        // 没有精确候选（多半是打错了/简拼）：保持 librime 原序，
        // 也不封顶——这时派生候选就是用户要找的词。
        if (exact.isEmpty()) return identity
        if (partial.isEmpty() && derived.isEmpty()) return identity
        // 有精确候选时，派生候选（纠错/模糊）只保留前 maxDerived 个：
        // 够纠错用，其余不相关的不塞进候选页凑数。逐字选词的单字在
        // partial 组，单独封顶防单字刷屏。
        return exact + partial.take(MAX_PARTIAL_CANDIDATES) + derived.take(maxDerived)
    }

    /**
     * 精确 / 部分 / 派生三桶（下标），封顶规则与 [exactFirstOrder] 一致；
     * 没有精确候选时全部候选放进第一桶并保持原序（不封顶）。
     * 供整句分组在精确划分之后进行，避免派生整句挤掉精确整句。
     */
    fun exactBuckets(
        comments: List<String>,
        preedit: String,
        maxDerived: Int = Int.MAX_VALUE,
    ): List<List<Int>> {
        val order = exactFirstOrder(comments, preedit, maxDerived)
        // exactFirstOrder 已封顶；按同一判定把保留下来的下标分回三桶，
        // 桶内保持 exactFirstOrder 的相对顺序。
        val syllables = preedit.split(' ', '\'').filter { it.isNotEmpty() }.map { normalize(it) }
        val input = normalize(preedit)
        if (syllables.isEmpty() || input.isEmpty() ||
            preedit.any { !it.isLetter() && it != ' ' && it != '\'' }
        ) {
            return listOf(order, emptyList(), emptyList())
        }
        val exact = ArrayList<Int>()
        val partial = ArrayList<Int>()
        val derived = ArrayList<Int>()
        var sawExact = false
        order.forEach { index ->
            val comment = comments[index]
            val code = normalize(comment)
            val codeSyllables = comment.split(' ', '\'').filter { it.isNotEmpty() }.map { normalize(it) }
            val abbrevExact = codeSyllables.size == syllables.size &&
                syllables.indices.all {
                    codeSyllables[it].startsWith(syllables[it]) &&
                        (codeSyllables[it] == syllables[it] || syllables[it] !in COMPLETE_SYLLABLES)
                }
            when {
                abbrevExact || code.isEmpty() || code.startsWith(input) -> {
                    exact += index
                    sawExact = true
                }
                input.startsWith(code) -> partial += index
                else -> derived += index
            }
        }
        if (!sawExact) return listOf(order, emptyList(), emptyList())
        return listOf(exact, partial, derived)
    }

    /**
     * 长输入（≥3 音节）候选顺序：先精确划分，再在每个桶内做
     * 「整句（全局只留 1 个）→ 词（2–4 字）→ 单字」分组。
     * 整句名额优先给精确桶的整句，派生整句不能挤掉精确整句；
     * 没有词/单字可选时整句全保留，避免无候选。
     */
    fun groupedExactOrder(
        texts: List<String>,
        comments: List<String>,
        preedit: String,
        syllables: Int,
        maxDerived: Int = Int.MAX_VALUE,
    ): List<Int> {
        if (syllables < 3 || texts.size < 2) {
            return exactFirstOrder(comments, preedit, maxDerived)
        }
        val buckets = exactBuckets(comments, preedit, maxDerived)
        val hasWordOrChar = buckets.flatten().any { texts[it].length in 1..4 }
        val out = ArrayList<Int>(texts.size)
        var sentenceKept = false
        buckets.forEach { bucket ->
            val sentences = bucket.filter { texts[it].length > 4 }
            val words = bucket.filter { texts[it].length in 2..4 }
            val chars = bucket.filter { texts[it].length <= 1 }
            if (!hasWordOrChar) {
                out += sentences
            } else if (!sentenceKept && sentences.isNotEmpty()) {
                out += sentences.first()
                sentenceKept = true
            }
            out += words
            out += chars
        }
        return out
    }

    /** 逐字选词候选（只覆盖前几个音节的词/单字）上限 */
    private const val MAX_PARTIAL_CANDIDATES = 40

    /** 编码归一化：小写、ü 写成 v（词库编码 nv/lv 与 preedit nü/lü 对齐），其余只留字母 */
    private fun normalize(code: String): String =
        code.lowercase().replace('ü', 'v').filter { it in 'a'..'z' }

    /** 完整拼音音节表（取自词库编码）：判定简拼前缀是否只是未打完的音节 */
    private val COMPLETE_SYLLABLES: Set<String> =
        ("""a ai an ang ao ba bai ban bang bao bei ben beng bi bian biang biao bie bin bing bo bu ca cai can cang cao ce cei cen ceng cha chai chan chang chao che chen cheng chi chong chou chu chua chuai chuan chuang chui chun chuo ci cong cou cu cuan cui cun cuo da dai dan dang dao de dei den deng di dia dian diao die din ding diu dong dou du duan dui dun duo e eh ei en eng er fa fan fang fei fen feng fiao fo fong fou fu ga gai gan gang gao ge gei gen geng gong gou gu gua guai guan guang gui gun guo ha hai han hang hao he hei hen heng hong hou hu hua huai huan huang hui hun huo ji jia jian jiang jiao jie jin jing jiong jiu ju juan jue jun ka kai kan kang kao ke kei ken keng kong kou ku kua kuai kuan kuang kui kun kuo la lai lan lang lao le lei leng li lia lian liang liao lie lin ling liu lo long lou lu luan lun luo lv lvan lve ma mai man mang mao me mei men meng mi mian miao mie min ming miu mo mou mu na nai nan nang nao ne nei nen neng ni nia nian niang niao nie nin ning niu nong nou nu nuan nun nuo nv nve o ou pa pai pan pang pao pei pen peng pi pia pian piao pie pin ping po pou pu qi qia qian qiang qiao qie qin qing qiong qiu qu quan que qun ran rang rao re ren reng ri rong rou ru rua ruan rui run ruo sa sai san sang sao se sei sen seng sha shai shan shang shao she shei shen sheng shi shou shu shua shuai shuan shuang shui shun shuo si song sou su suan sui sun suo ta tai tan tang tao te tei teng ti tian tiao tie ting tong tou tu tuan tui tun tuo wa wai wan wang wei wen weng wo wong wu xi xia xian xiang xiao xie xin xing xiong xiu xu xuan xue xun ya yai yan yang yao ye yi yin ying yo yong you yu yuan yue yun za zai zan zang zao ze zei zen zeng zha zhai zhan zhang zhao zhe zhei zhen zheng zhi zhong zhou zhu zhua zhuai zhuan zhuang zhui zhun zhuo zi zong zou zu zuan zui zun zuo""").split(' ').toSet()
}
