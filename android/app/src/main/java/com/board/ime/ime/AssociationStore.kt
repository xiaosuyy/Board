package com.board.ime.ime

import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 联想词存储：上屏一个词之后，预测接下来最可能输入的词。
 *
 * 两层数据，与大厂输入法的通行做法一致：
 * - **L1 内置搭配**：随包发布的常用词对种子表（assets/association_seeds.tsv），开箱即用；
 * - **L2 个人词频**：本地学习的相邻词对计数（prev → next → 次数），越用越贴合个人习惯。
 *
 * 隐私边界：只在本地记「词 → 词」的计数对，**不保存句子原文、不联网**；
 * 是否学习由 [InputController] 按输入框属性拦截（密码 / 邮箱 / 网址 /
 * 声明不要联想或禁止个性化学习的输入框既不学习也不展示）。
 *
 * 个人数据用 TSV 文本存私有目录（prev \t next \t count \t lastUsed \t displayNext，
 * 旧版三列文件仍可读），规模有上限。淘汰规则：
 * - 单桶满时淘汰「计数最低、其次最久未用」的**旧**条目，刚学的新词绝不被自己挤掉
 *   （旧实现按最小计数淘汰，满桶时 count=1 的新词就是最小值，永远学不进去）；
 * - 全局超限时逐条淘汰最低计数 / 最久未用，不再整桶删最旧的 prev。
 *
 * 预测分层：个人计数 ≥2 的词在前 → 内置种子 → 个人计数 =1 的词补位。
 * 只用过一次的个人词不压种子、也挤不空种子（旧实现个人词全排种子前，
 * 12 个 count=1 就把种子全挤出候选）。
 *
 * 大小写归一：prev / next 的键统一小写（Hello / hello 同一桶、同一词），
 * 展示保留最近一次学到的写法。中文不受影响。
 *
 * 落盘：learn 只标脏并防抖（[saveDelayMs] 内合并为一次后台全量写），
 * 不再每学一词在调用线程同步重写全表；[flush] 可同步落盘并返回成败，
 * 失败原因见 [lastSaveError]（旧实现 runCatching 吞掉一切失败，无信号）。
 * 写临时文件 + fsync + rename 原子替换，rename 失败不再 copyTo 覆盖
 * （那会先截断原文件、写一半崩溃就丢全表）。
 */
class AssociationStore(
    private val personalFile: File?,
    seeds: Map<String, List<String>>,
    private val saveDelayMs: Long = DEFAULT_SAVE_DELAY_MS,
) {

    private class Entry(var count: Int, var lastUsed: Long, var display: String)

    private val lock = Any()
    private val saveLock = Any()

    /** normPrev -> (normNext -> Entry) */
    private val personal = LinkedHashMap<String, LinkedHashMap<String, Entry>>()
    private var personalPairs = 0

    /** 单调递增的使用序号（不是墙钟，避免时钟回拨 / 同毫秒并列） */
    private var seq = 0L

    /** 归一化后的种子：normPrev -> 展示词列表（按种子表顺序） */
    private val seedMap: Map<String, List<String>> = normalizeSeeds(seeds)

    @Volatile
    private var dirty = false

    @Volatile
    private var pendingSave: ScheduledFuture<*>? = null

    /** 已排期未开始的防抖写（任务一开始就清掉，写期间的新 learn 能再排一次） */
    private val saveScheduled = AtomicBoolean(false)

    /** 最近一次落盘失败的原因；成功落盘后清零。null = 无失败记录 */
    @Volatile
    var lastSaveError: String? = null
        private set

    /** 累计落盘失败次数（诊断 / 测试用） */
    @Volatile
    var saveFailureCount: Int = 0
        private set

    init {
        loadPersonal()
    }

    /** 记录一次相邻上屏：prev 之后输入了 next */
    fun learn(prev: String, next: String) {
        val prevKey = normalizeKey(prev) ?: return
        val nextKey = normalizeKey(next) ?: return
        if (prevKey == nextKey) return
        val nextDisplay = next.trim()
        synchronized(lock) {
            val bucket = personal.getOrPut(prevKey) { LinkedHashMap() }
            val existing = bucket[nextKey]
            if (existing == null) {
                bucket[nextKey] = Entry(count = 1, lastUsed = ++seq, display = nextDisplay)
                personalPairs++
            } else {
                // 计数饱和封顶，防 Int 溢出翻负后排序 / 淘汰全乱
                if (existing.count < MAX_COUNT) existing.count++
                existing.lastUsed = ++seq
                existing.display = nextDisplay
            }
            if (bucket.size > MAX_PER_KEY) {
                // 淘汰旧条目中计数最低 / 最久未用者；刚学的词受保护，
                // 否则满桶时 count=1 的新词必被自己挤掉、永远学不进去
                val victim = bucket.entries
                    .filter { it.key != nextKey }
                    .minWithOrNull(compareBy({ it.value.count }, { it.value.lastUsed }))
                if (victim != null) {
                    bucket.remove(victim.key)
                    personalPairs--
                }
            }
            if (personalPairs > MAX_PAIRS) evictGlobalLocked(protectPrev = prevKey, protectNext = nextKey)
            if (bucket.isEmpty()) personal.remove(prevKey)
        }
        scheduleSave()
    }

    /**
     * 预测 prev 之后的候选，最多 [limit] 个。分层：
     * 个人计数 ≥2（计数降序、其次最近使用）→ 内置种子 → 个人计数 =1（最近使用优先）。
     */
    fun predict(prev: String, limit: Int = MAX_PREDICTIONS): List<String> {
        if (limit <= 0) return emptyList()
        val prevKey = normalizeKey(prev) ?: return emptyList()
        val personalEntries: List<Entry> = synchronized(lock) {
            personal[prevKey]?.values?.map { Entry(it.count, it.lastUsed, it.display) }.orEmpty()
        }
        val out = ArrayList<String>(minOf(limit, 64))
        val seen = HashSet<String>()
        fun add(display: String) {
            if (out.size >= limit) return
            val key = display.lowercase()
            if (key == prevKey || !seen.add(key)) return
            out += display
        }
        personalEntries
            .filter { it.count >= PERSONAL_STRONG_COUNT }
            .sortedWith(compareByDescending<Entry> { it.count }.thenByDescending { it.lastUsed })
            .forEach { add(it.display) }
        seedMap[prevKey]?.forEach(::add)
        personalEntries
            .filter { it.count < PERSONAL_STRONG_COUNT }
            .sortedByDescending { it.lastUsed }
            .forEach { add(it.display) }
        return out
    }

    /** 个人词对总数（测试 / 诊断用） */
    fun personalPairCount(): Int = synchronized(lock) { personalPairs }

    /**
     * 同步落盘（取消待执行的防抖写）。无文件（纯内存）视为成功。
     * @return 是否写成功；失败原因见 [lastSaveError]
     */
    fun flush(): Boolean {
        pendingSave?.cancel(false)
        pendingSave = null
        saveScheduled.set(false)
        return saveNow()
    }

    /** 是否有尚未落盘的学习记录 */
    fun hasUnsavedChanges(): Boolean = dirty

    /** 全局超限逐条淘汰：计数最低、其次最久未用；刚学的词受保护 */
    private fun evictGlobalLocked(protectPrev: String, protectNext: String) {
        while (personalPairs > MAX_PAIRS) {
            var victimPrev: String? = null
            var victimNext: String? = null
            var victimEntry: Entry? = null
            for ((prevKey, bucket) in personal) {
                for ((nextKey, entry) in bucket) {
                    if (prevKey == protectPrev && nextKey == protectNext) continue
                    val current = victimEntry
                    if (current == null ||
                        entry.count < current.count ||
                        (entry.count == current.count && entry.lastUsed < current.lastUsed)
                    ) {
                        victimPrev = prevKey
                        victimNext = nextKey
                        victimEntry = entry
                    }
                }
            }
            val prevKey = victimPrev ?: return
            val bucket = personal[prevKey] ?: return
            if (bucket.remove(victimNext) != null) personalPairs-- else return
            if (bucket.isEmpty()) personal.remove(prevKey)
        }
    }

    private fun loadPersonal() {
        val file = personalFile ?: return
        runCatching {
            if (!file.isFile) return
            var scanned = 0
            file.bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (line in lines) {
                    // 溢出防护：坏文件 / 被塞爆的文件不无限读、不无限占内存
                    if (++scanned > MAX_LOAD_LINES) break
                    if (line.length > MAX_LINE_LENGTH) continue
                    val parts = line.split('\t')
                    if (parts.size !in 3..5) continue
                    val prevKey = normalizeKey(parts[0]) ?: continue
                    val nextKey = normalizeKey(parts[1]) ?: continue
                    if (prevKey == nextKey) continue
                    // 用 Long 解析再封顶：超大计数不溢出、不整行丢弃
                    val count = parts[2].trim().toLongOrNull() ?: continue
                    if (count <= 0) continue
                    val lastUsed = parts.getOrNull(3)?.trim()?.toLongOrNull() ?: scanned.toLong()
                    val display = parts.getOrNull(4)?.trim()?.takeIf { it.isNotEmpty() }
                        ?: parts[1].trim()
                    val bucket = personal.getOrPut(prevKey) { LinkedHashMap() }
                    val existing = bucket[nextKey]
                    if (existing == null) {
                        bucket[nextKey] = Entry(
                            count = count.coerceAtMost(MAX_COUNT.toLong()).toInt(),
                            lastUsed = lastUsed,
                            display = display,
                        )
                        personalPairs++
                    } else {
                        // 重复行合并：计数相加封顶，最近使用取大者
                        existing.count = (existing.count.toLong() + count)
                            .coerceAtMost(MAX_COUNT.toLong()).toInt()
                        if (lastUsed >= existing.lastUsed) {
                            existing.lastUsed = lastUsed
                            existing.display = display
                        }
                    }
                }
            }
            enforceLimitsAfterLoad()
        }.onFailure { lastSaveError = "load: ${it.message ?: it.javaClass.simpleName}" }
    }

    /**
     * 加载后强制上限（旧实现加载不设限，文件多大内存就多大，
     * 且 personalPairs 可远超 MAX_PAIRS，后续淘汰也救不回来）：
     * 单桶保留计数高 / 最近用的 [MAX_PER_KEY] 条，全局保留 [MAX_PAIRS] 条。
     * 最后按 lastUsed 重编序号，防文件里的极大值让 ++seq 溢出。
     */
    private fun enforceLimitsAfterLoad() {
        val bucketIterator = personal.entries.iterator()
        while (bucketIterator.hasNext()) {
            val bucket = bucketIterator.next().value
            if (bucket.size > MAX_PER_KEY) {
                val keep = bucket.entries
                    .sortedWith(
                        compareByDescending<Map.Entry<String, Entry>> { it.value.count }
                            .thenByDescending { it.value.lastUsed },
                    )
                    .take(MAX_PER_KEY)
                    .map { it.key }
                    .toSet()
                val before = bucket.size
                bucket.keys.retainAll(keep)
                personalPairs -= before - bucket.size
            }
            if (bucket.isEmpty()) bucketIterator.remove()
        }
        if (personalPairs > MAX_PAIRS) {
            val all = ArrayList<Triple<String, String, Entry>>(personalPairs)
            for ((prevKey, bucket) in personal) {
                for ((nextKey, entry) in bucket) all += Triple(prevKey, nextKey, entry)
            }
            // 一次排序批量淘汰，避免逐条扫描的 O(n²)
            all.sortWith(compareBy({ it.third.count }, { it.third.lastUsed }))
            var excess = personalPairs - MAX_PAIRS
            for ((prevKey, nextKey, _) in all) {
                if (excess <= 0) break
                val bucket = personal[prevKey] ?: continue
                if (bucket.remove(nextKey) != null) {
                    personalPairs--
                    excess--
                    if (bucket.isEmpty()) personal.remove(prevKey)
                }
            }
        }
        val entries = personal.values.flatMap { it.values }.sortedBy { it.lastUsed }
        entries.forEachIndexed { index, entry -> entry.lastUsed = index + 1L }
        seq = entries.size.toLong()
    }

    private fun scheduleSave() {
        if (personalFile == null) return
        dirty = true
        // 固定窗口防抖：窗口内多次 learn 只写一次，且不被连续输入无限推迟
        if (!saveScheduled.compareAndSet(false, true)) return
        pendingSave = saveExecutor.schedule(
            {
                saveScheduled.set(false)
                saveNow()
            },
            saveDelayMs.coerceAtLeast(0),
            TimeUnit.MILLISECONDS,
        )
    }

    private fun saveNow(): Boolean {
        val file = personalFile ?: return true
        synchronized(saveLock) {
            // 快照在锁内取、写文件在锁外（saveLock 只串行化写本身）
            var snapshotSeq = 0L
            val snapshot: List<String> = synchronized(lock) {
                snapshotSeq = seq
                val rows = ArrayList<Pair<Long, String>>(personalPairs)
                for ((prevKey, bucket) in personal) {
                    for ((nextKey, entry) in bucket) {
                        rows += entry.lastUsed to
                            "$prevKey\t$nextKey\t${entry.count}\t${entry.lastUsed}\t${entry.display}"
                    }
                }
                rows.sortBy { it.first }
                rows.map { it.second }
            }
            // dirty 在写成功后才清：写前清掉，期间 learn 标的脏会被
            // 覆盖，hasUnsavedChanges 误报已落盘（防抖写仍会兜底）
            return try {
                file.parentFile?.mkdirs()
                val parent = file.parentFile ?: File(".")
                // 唯一临时名：多实例 / 并发写不互相踩；同目录保证 rename 原子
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
                        // 不 copyTo 覆盖：那不是原子写，写一半崩溃会截断原表
                        throw IllegalStateException("rename ${tmp.name} -> ${file.name} failed")
                    }
                } finally {
                    if (tmp.exists()) tmp.delete()
                }
                lastSaveError = null
                // 写期间又有 learn 时仍是脏的（其防抖写会随后落盘）
                dirty = synchronized(lock) { seq != snapshotSeq }
                true
            } catch (throwable: Throwable) {
                dirty = true
                saveFailureCount++
                lastSaveError = throwable.message ?: throwable.javaClass.simpleName
                false
            }
        }
    }

    companion object {
        const val MAX_PREDICTIONS = 12
        const val MAX_PER_KEY = 24
        const val MAX_PAIRS = 6000

        /** 个人词计数达到此值才排到种子前面；=1 只补位 */
        const val PERSONAL_STRONG_COUNT = 2

        /** 单词计数上限（饱和），防溢出 */
        const val MAX_COUNT = 100_000

        const val DEFAULT_SAVE_DELAY_MS = 1500L

        private const val MAX_WORD_LENGTH = 64
        private const val MAX_LOAD_LINES = 100_000
        private const val MAX_LINE_LENGTH = 512

        /** 防抖写共用一个守护线程，不随实例数增长 */
        private val saveExecutor = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "board-association-save").apply { isDaemon = true }
        }

        /** 键归一：去空白、小写；空 / 超长 / 含 TSV 分隔符的词拒绝 */
        private fun normalizeKey(word: String): String? {
            val trimmed = word.trim()
            if (trimmed.isEmpty() || trimmed.length > MAX_WORD_LENGTH) return null
            if (trimmed.any { it == '\t' || it == '\n' || it == '\r' }) return null
            return trimmed.lowercase()
        }

        private fun normalizeSeeds(seeds: Map<String, List<String>>): Map<String, List<String>> {
            if (seeds.isEmpty()) return emptyMap()
            val map = LinkedHashMap<String, MutableList<String>>()
            val seenByKey = HashMap<String, MutableSet<String>>()
            for ((prev, nexts) in seeds) {
                val prevKey = normalizeKey(prev) ?: continue
                val bucket = map.getOrPut(prevKey) { mutableListOf() }
                val seen = seenByKey.getOrPut(prevKey) { HashSet() }
                for (next in nexts) {
                    val display = next.trim()
                    val nextKey = normalizeKey(display) ?: continue
                    if (nextKey == prevKey || !seen.add(nextKey)) continue
                    bucket += display
                }
            }
            return map
        }

        /** 解析种子表：每行 prev \t next1 \t next2 …；同 prev 多行时合并去重 */
        fun parseSeeds(text: String): Map<String, List<String>> {
            val map = LinkedHashMap<String, MutableList<String>>()
            text.lineSequence().forEach { line ->
                val trimmed = line.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) return@forEach
                val parts = trimmed.split('\t').map { it.trim() }.filter { it.isNotEmpty() }
                if (parts.size < 2) return@forEach
                val bucket = map.getOrPut(parts[0]) { mutableListOf() }
                parts.drop(1).forEach { word ->
                    if (word != parts[0] && word !in bucket) bucket += word
                }
            }
            return map
        }
    }
}
