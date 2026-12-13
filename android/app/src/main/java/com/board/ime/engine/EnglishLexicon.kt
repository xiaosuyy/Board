package com.board.ime.engine

import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 英文词表（按词频排序）。
 *
 * 对齐微信输入法的英文候选（本地部分，不含云端）：
 * - 微信英文候选来自 `EnglishStaticDictV3/V5` + 模型预测，**按常用度**给出补全；
 * - 这里用一份**按词频排序**的英文词表（`assets/english_words.txt`，10k 高频词，
 *   顺序即词频名次，见 [EnglishLexiconLoader]），按前缀补全、**常用词优先**。
 *
 * 兜底：assets 未装入（加载失败 / 单测）时回退到内置的少量常用词，
 * 兜底表本身也按常用度排序（旧版是字母序，the 排在倒数，补全顺序全错）。
 *
 * 缩略词（don't / can't / it's …）词频表里没有（表里只有 dont 这类无撇号形），
 * 这里内置一份并始终并入词表：打 don 给 don't、打 dont 纠正到 don't、
 * 打 don' 补全 don't。纯内存、无 Android 依赖，可单测。
 *
 * 个人学习：[learn] 记录选过 / 上屏过的英文词计数，计数 ≥2 的个人词在
 * 补全 / 纠错里排到词频表前面，只学过一次的个人新词只补位、不压常用词。
 * 配置 [configurePersonalFile] 后计数防抖落盘（临时文件 + rename 原子写），
 * 失败见 [lastPersonalSaveError]；未配置则纯内存（进程结束即忘）。
 */
object EnglishLexicon {

    /**
     * 兜底词表：assets 未装入时仍可用，**按常用度排序**（顺序即名次）。
     * 词集与旧版基本一致，只是从字母序改成词频序并补了几个最高频词。
     */
    val fallbackWords: List<String> = listOf(
        "the", "of", "and", "to", "a", "in", "is", "you", "that", "it",
        "he", "was", "for", "on", "are", "as", "with", "his", "they", "i",
        "at", "be", "this", "have", "from", "or", "one", "had", "by", "word",
        "but", "not", "what", "all", "were", "we", "when", "your", "can", "said",
        "there", "use", "an", "each", "which", "she", "do", "how", "their", "if",
        "will", "up", "other", "about", "out", "many", "then", "them", "these", "so",
        "some", "her", "would", "make", "like", "him", "into", "time", "has", "look",
        "two", "more", "go", "see", "number", "no", "way", "could", "people", "my",
        "than", "first", "water", "been", "call", "who", "now", "find", "long", "down",
        "day", "did", "get", "come", "made", "may", "over", "know", "take", "good",
        "new", "very", "just", "also", "after", "because", "most", "us", "great", "between",
        "need", "large", "under", "often", "hand", "high", "place", "hold", "free", "however",
        "always", "again", "answer", "any", "around", "back", "bad", "before", "best", "better", "big",
        "bit", "both", "change", "check", "done", "early", "easy", "end", "even", "ever",
        "every", "feel", "few", "found", "give", "going", "got", "hello", "help", "here",
        "home", "hope", "hour", "its", "keep", "kind", "last", "later", "leave", "left",
        "let", "life", "line", "little", "live", "man", "mean", "menu", "might", "much",
        "must", "name", "never", "next", "nice", "note", "nothing", "off", "ok", "okay",
        "old", "once", "only", "open", "our", "own", "part", "please", "point", "put",
        "question", "quite", "read", "really", "right", "room", "run", "same", "say", "seem",
        "send", "set", "should", "show", "side", "since", "small", "something", "sorry", "still",
        "such", "sure", "tell", "thank", "thanks", "thing", "think", "those", "though", "three",
        "through", "today", "together", "tomorrow", "too", "try", "turn", "until", "used", "want",
        "watch", "well", "went", "where", "while", "why", "without", "work", "world", "write",
        "year", "yes", "yesterday", "yet", "young",
    )

    /**
     * 内置缩略词 -> 伪词频名次（大致按真实常用度）。
     * 词频表没有撇号词、只有 dont / cant 这类无撇号形，不并入就永远补不出 don't。
     */
    private val contractions: Map<String, Int> = linkedMapOf(
        "don't" to 90, "can't" to 160, "it's" to 180, "i'm" to 200,
        "that's" to 260, "won't" to 320, "isn't" to 340, "didn't" to 360,
        "doesn't" to 380, "you're" to 400, "i've" to 430, "we're" to 460,
        "they're" to 480, "what's" to 500, "there's" to 520, "let's" to 540,
        "aren't" to 580, "couldn't" to 600, "wouldn't" to 620, "shouldn't" to 640,
        "haven't" to 660, "hasn't" to 680, "i'll" to 700, "you'll" to 720,
        "we've" to 740, "they've" to 760, "we'll" to 780, "you've" to 800,
        "he's" to 820, "she's" to 840, "here's" to 880, "wasn't" to 920,
        "weren't" to 960, "hadn't" to 1000, "o'clock" to 1100,
    )

    /** 去撇号形 -> 缩略词（dont -> don't），纠错用 */
    private val contractionByStem: Map<String, String> =
        contractions.keys.associateBy { it.replace("'", "") }

    private val lock = Any()

    @Volatile
    private var words: List<String> = emptyList()

    /** word -> 词频名次（越小越常用） */
    @Volatile
    private var rank: Map<String, Int> = emptyMap()

    @Volatile
    private var byFirstChar: Map<Char, List<String>> = emptyMap()

    /** 前两字母索引：前缀 ≥2 时只扫这一小桶，不扫整个首字母桶 */
    @Volatile
    private var byFirstTwoChars: Map<String, List<String>> = emptyMap()

    /** 按词长索引：纠错只扫长度 ±1 的桶，不再每键复制整张词表扫描 */
    @Volatile
    private var byLength: Map<Int, List<String>> = emptyMap()

    // ------------------------------------------------------------ 个人学习

    private class PersonalEntry(var count: Int, var lastUsed: Long)

    /** 个人词（小写）-> 计数；含词表外的新词（人名 / 术语） */
    private val personal = LinkedHashMap<String, PersonalEntry>()
    private var personalSeq = 0L

    @Volatile
    private var personalFile: File? = null

    @Volatile
    private var pendingSave: ScheduledFuture<*>? = null

    private val saveScheduled = AtomicBoolean(false)
    private val saveLock = Any()

    /** 最近一次个人词落盘失败的原因；成功后清零 */
    @Volatile
    var lastPersonalSaveError: String? = null
        private set

    init {
        apply(fallbackWords)
    }

    /** 当前生效词条数（日志 / 诊断，含并入的缩略词） */
    val size: Int get() = words.size

    /** 个人词条数（测试 / 诊断） */
    fun personalCount(): Int = synchronized(lock) { personal.size }

    /**
     * 整表替换（由 [EnglishLexiconLoader] 装入）。
     *
     * - 过滤空串、去重；**保留传入顺序**作为词频名次；
     * - 数量少于 [MIN_INSTALL_SIZE] 视为无效，保持现有（避免坏资源把词表清空）。
     */
    fun install(list: List<String>) {
        val cleared = normalize(list)
        if (cleared.size < MIN_INSTALL_SIZE) return
        apply(cleared)
    }

    /** 仅供测试：跳过最小规模保护。 */
    internal fun installUnchecked(list: List<String>) = apply(normalize(list))

    private fun normalize(list: List<String>): List<String> {
        val cleaned = LinkedHashSet<String>()
        for (raw in list) {
            val w = raw.trim().lowercase()
            if (w.isNotEmpty()) cleaned += w
        }
        return cleaned.toList()
    }

    private fun apply(ordered: List<String>) {
        // 缩略词始终并入（词频表里没有），名次用伪名次参与排序
        val merged = LinkedHashSet(ordered)
        merged += contractions.keys
        val list = merged.toList()
        synchronized(lock) {
            words = list
            rank = index(list)
            byFirstChar = list.groupBy { it.first() }
            byFirstTwoChars = list.filter { it.length >= 2 }.groupBy { it.substring(0, 2) }
            byLength = list.groupBy { it.length }
        }
    }

    /** 有效名次：词频名次与缩略词伪名次取小 */
    private fun effectiveRank(word: String): Int =
        minOf(rank[word] ?: Int.MAX_VALUE, contractions[word] ?: Int.MAX_VALUE)

    /**
     * 排序分层：个人强词（计数 ≥2，计数降序）→ 词频表词（有效名次）→
     * 只学过一次的个人新词（补位，不压常用词）。
     */
    private fun tier(word: String): Int {
        val count = personal[word]?.count ?: 0
        return when {
            count >= PERSONAL_STRONG_COUNT -> 0
            count == 1 && word !in rank && word !in contractions -> 2
            else -> 1
        }
    }

    private fun candidateComparator(): Comparator<String> = Comparator { a, b ->
        val countA = personal[a]?.count ?: 0
        val countB = personal[b]?.count ?: 0
        val tierA = tier(a)
        val tierB = tier(b)
        when {
            tierA != tierB -> tierA.compareTo(tierB)
            tierA == 0 && countA != countB -> countB.compareTo(countA)
            else -> {
                val byRank = effectiveRank(a).compareTo(effectiveRank(b))
                if (byRank != 0) byRank
                else if (a.length != b.length) a.length.compareTo(b.length)
                else a.compareTo(b)
            }
        }
    }

    /**
     * 按前缀补全，**常用词优先**（词频名次升序），个人强词置顶。
     * 前缀大小写不敏感；返回小写词，展示大小写由调用方处理。
     * 缩略词额外按去撇号形匹配：前缀 dont 也能补出 don't。
     */
    fun suggest(prefix: String, limit: Int): List<String> {
        val normalized = prefix.trim().lowercase()
        if (normalized.isEmpty() || limit <= 0) return emptyList()
        synchronized(lock) {
            val pool = LinkedHashSet<String>()
            // 前缀 ≥2 走两字母桶（通常几十词），单字母才走首字母桶；
            // 缩略词去撇号形（dont→don't）同桶，不会漏。
            val bucket = if (normalized.length >= 2) {
                byFirstTwoChars[normalized.substring(0, 2)]
            } else {
                byFirstChar[normalized.first()]
            }
            bucket?.let { pool += it }
            // 个人新词（词表外）也要能补全
            for (word in personal.keys) {
                if (word.startsWith(normalized)) pool += word
            }
            return pool.asSequence()
                .filter { word ->
                    word != normalized && (
                        (word.length > normalized.length && word.startsWith(normalized)) ||
                            // dont -> don't：去撇号形与前缀相等也算补全
                            contractionByStem[normalized] == word
                        )
                }
                .sortedWith(candidateComparator())
                .take(limit)
                .toList()
        }
    }

    /** 词表里是否有这个词（大小写不敏感，含缩略词与个人词） */
    fun contains(word: String): Boolean {
        val normalized = word.trim().lowercase()
        return rank.containsKey(normalized) || synchronized(lock) { personal.containsKey(normalized) }
    }

    /**
     * 拼写纠错候选：与 [word] 编辑距离为 1（替换 / 插入 / 删除 / 相邻换位）
     * 的词表词，按词频名次排序，个人强词置顶。
     * 输入本身是词表词或太短时返回空——大厂通则：正确拼写不纠错，短词纠错噪音大。
     * 例外：dont / cant 这类无撇号形即使在词频表里，也纠正到 don't / can't。
     */
    fun correct(word: String, limit: Int): List<String> {
        val normalized = word.trim().lowercase()
        if (normalized.length < 3 || limit <= 0) return emptyList()
        synchronized(lock) {
            val contraction = contractionByStem[normalized]
            // 个人词（人名 / 术语）是用户确认过的拼写，不再每键纠错它
            if (contraction == null &&
                (rank.containsKey(normalized) || personal.containsKey(normalized))
            ) return emptyList()
            // 只扫长度 ±1 的词长桶 + 个人词，不再每键复制整张 10k 词表。
            val pool = LinkedHashSet<String>()
            for (length in normalized.length - 1..normalized.length + 1) {
                byLength[length]?.let { pool += it }
            }
            for (word in personal.keys) {
                if (kotlin.math.abs(word.length - normalized.length) <= 1) pool += word
            }
            val edited = pool.asSequence()
                .filter {
                    it != normalized && isEditDistanceOne(normalized, it)
                }
                .sortedWith(
                    // 输入已带撇号（don'）时缩略词优先于 done / dont 这类普通词
                    compareByDescending<String> {
                        normalized.contains('\'') && it.contains('\'')
                    }.then(candidateComparator()),
                )
                .toList()
            val out = ArrayList<String>(minOf(limit, 64))
            if (contraction != null) out += contraction
            for (candidate in edited) {
                if (out.size >= limit) break
                if (candidate !in out) out += candidate
            }
            return out.take(limit)
        }
    }

    // ------------------------------------------------------------ 学习 / 持久化

    /**
     * 记录一次英文词使用（选词 / 空格上屏）。只收字母 + 词内撇号的词，
     * 长度 2..32；计数封顶防溢出，条数超限淘汰低计数 / 最久未用。
     * 调用方负责隐私门控（密码 / 无联想框不调用，见 BasicEngine.suggestionsEnabled）。
     */
    fun learn(rawWord: String) {
        val word = rawWord.trim().lowercase().trim('\'')
        if (word.length !in 2..MAX_PERSONAL_WORD_LENGTH) return
        if ("''" in word) return // 双撇号是误打，不是词形，学了会污染补全
        if (!word.all { it.isLetter() || it == '\'' }) return
        if (word.none { it.isLetter() }) return
        synchronized(lock) {
            val existing = personal[word]
            if (existing == null) {
                personal[word] = PersonalEntry(count = 1, lastUsed = ++personalSeq)
                if (personal.size > MAX_PERSONAL_WORDS) {
                    val victim = personal.entries
                        .filter { it.key != word }
                        .minWithOrNull(compareBy({ it.value.count }, { it.value.lastUsed }))
                    if (victim != null) personal.remove(victim.key)
                }
            } else {
                if (existing.count < MAX_PERSONAL_COUNT) existing.count++
                existing.lastUsed = ++personalSeq
            }
        }
        schedulePersonalSave()
    }

    /** 某词的个人计数（测试 / 诊断） */
    fun personalUseCount(word: String): Int =
        synchronized(lock) { personal[word.trim().lowercase()]?.count ?: 0 }

    /**
     * 配置个人词持久化文件并加载已有计数（与内存取大合并，可重复调用）。
     * 传 null 关闭持久化（纯内存）。生产接线：服务层传 filesDir 下的文件即可。
     */
    fun configurePersonalFile(file: File?) {
        personalFile = file
        if (file == null) return
        runCatching {
            if (!file.isFile) return
            var scanned = 0
            val loaded = ArrayList<Pair<String, PersonalEntry>>()
            file.bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (line in lines) {
                    if (++scanned > MAX_PERSONAL_LOAD_LINES) break
                    val parts = line.split('\t')
                    if (parts.size != 2) continue
                    val word = parts[0].trim().lowercase()
                    if (word.length !in 2..MAX_PERSONAL_WORD_LENGTH) continue
                    if ("''" in word) continue
                    if (!word.all { it.isLetter() || it == '\'' }) continue
                    val count = parts[1].trim().toLongOrNull() ?: continue
                    if (count <= 0) continue
                    loaded += word to PersonalEntry(
                        count = count.coerceAtMost(MAX_PERSONAL_COUNT.toLong()).toInt(),
                        lastUsed = scanned.toLong(),
                    )
                }
            }
            synchronized(lock) {
                for ((word, entry) in loaded) {
                    val existing = personal[word]
                    if (existing == null) {
                        personal[word] = entry
                    } else if (entry.count > existing.count) {
                        existing.count = entry.count
                    }
                }
                // 加载后强制上限：保留计数高 / 文件中靠后（较新）的
                if (personal.size > MAX_PERSONAL_WORDS) {
                    val keep = personal.entries
                        .sortedWith(
                            compareByDescending<Map.Entry<String, PersonalEntry>> { it.value.count }
                                .thenByDescending { it.value.lastUsed },
                        )
                        .take(MAX_PERSONAL_WORDS)
                        .map { it.key }
                        .toSet()
                    personal.keys.retainAll(keep)
                }
                // 重编序号防文件极大值溢出
                personal.values.sortedBy { it.lastUsed }
                    .forEachIndexed { index, entry -> entry.lastUsed = index + 1L }
                personalSeq = personal.size.toLong()
            }
        }.onFailure { lastPersonalSaveError = "load: ${it.message ?: it.javaClass.simpleName}" }
    }

    /** 同步落盘个人计数。未配置文件视为成功；失败原因见 [lastPersonalSaveError] */
    fun flushPersonal(): Boolean {
        pendingSave?.cancel(false)
        pendingSave = null
        saveScheduled.set(false)
        return savePersonalNow()
    }

    private fun schedulePersonalSave() {
        if (personalFile == null) return
        if (!saveScheduled.compareAndSet(false, true)) return
        pendingSave = saveExecutor.schedule(
            {
                saveScheduled.set(false)
                savePersonalNow()
            },
            PERSONAL_SAVE_DELAY_MS,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun savePersonalNow(): Boolean {
        val file = personalFile ?: return true
        synchronized(saveLock) {
            val snapshot: List<String> = synchronized(lock) {
                personal.entries
                    .sortedBy { it.value.lastUsed }
                    .map { "${it.key}\t${it.value.count}" }
            }
            return try {
                file.parentFile?.mkdirs()
                val parent = file.parentFile ?: File(".")
                val tmp = File(parent, file.name + ".tmp." + System.nanoTime())
                try {
                    FileOutputStream(tmp).use { stream ->
                        val writer = stream.bufferedWriter(Charsets.UTF_8)
                        for (row in snapshot) {
                            writer.write(row)
                            writer.newLine()
                        }
                        writer.flush()
                        stream.fd.sync()
                    }
                    if (!tmp.renameTo(file)) {
                        throw IllegalStateException("rename ${tmp.name} -> ${file.name} failed")
                    }
                } finally {
                    if (tmp.exists()) tmp.delete()
                }
                lastPersonalSaveError = null
                true
            } catch (throwable: Throwable) {
                lastPersonalSaveError = throwable.message ?: throwable.javaClass.simpleName
                false
            }
        }
    }

    /** 仅供测试：清空个人学习与持久化配置，避免单例状态串扰其它用例 */
    internal fun resetPersonalForTest() {
        pendingSave?.cancel(false)
        pendingSave = null
        saveScheduled.set(false)
        synchronized(lock) {
            personal.clear()
            personalSeq = 0
        }
        personalFile = null
        lastPersonalSaveError = null
    }

    /** 编辑距离恰好为 1（含相邻换位，teh→the） */
    private fun isEditDistanceOne(a: String, b: String): Boolean {
        if (a == b) return false
        val (short, long) = if (a.length <= b.length) a to b else b to a
        if (long.length - short.length > 1) return false
        if (short.length == long.length) {
            var firstDiff = -1
            var secondDiff = -1
            for (i in short.indices) {
                if (short[i] != long[i]) {
                    if (firstDiff < 0) firstDiff = i
                    else if (secondDiff < 0) secondDiff = i
                    else return false
                }
            }
            return when {
                firstDiff < 0 -> false
                secondDiff < 0 -> true
                else -> secondDiff == firstDiff + 1 &&
                    short[firstDiff] == long[secondDiff] &&
                    short[secondDiff] == long[firstDiff]
            }
        }
        var i = 0
        var j = 0
        var skipped = false
        while (i < short.length && j < long.length) {
            if (short[i] == long[j]) {
                i++; j++
            } else {
                if (skipped) return false
                skipped = true
                j++
            }
        }
        return true
    }

    /**
     * 供 Room 词库做首次种子数据：word -> 初始词频（越靠前越高）。
     * 每次访问按当前词表计算（旧实现 by lazy，install 后仍是旧表）。
     */
    val seedEntries: List<Pair<String, Int>>
        get() {
            val current = words
            val total = current.size
            return current.mapIndexed { index, word -> word to (total - index) }
        }

    private fun index(list: List<String>): Map<String, Int> =
        list.withIndex().associate { (i, w) -> w to i }

    private const val MIN_INSTALL_SIZE = 500

    /** 个人计数达到此值才排到词频表前面 */
    private const val PERSONAL_STRONG_COUNT = 2

    private const val MAX_PERSONAL_WORDS = 2000
    private const val MAX_PERSONAL_COUNT = 100_000
    private const val MAX_PERSONAL_WORD_LENGTH = 32
    private const val MAX_PERSONAL_LOAD_LINES = 20_000
    private const val PERSONAL_SAVE_DELAY_MS = 1500L

    private val saveExecutor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "board-english-personal-save").apply { isDaemon = true }
    }
}
