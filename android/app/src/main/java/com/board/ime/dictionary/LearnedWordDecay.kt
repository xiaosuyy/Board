package com.board.ime.dictionary

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

/**
 * 学习词的「最后使用时间」与 60 天清理。
 *
 * librime 用户词典的动态权重负责学习加成的衰减，候选排序不再做
 * Board 层二次降级（曾有 30 天未用排到全部候选之后的做法，会把
 * 精确词压到纠错派生词后面，已删除）。这里只保留使用时间记录：
 * 60 天没用的词从 librime 用户词典移除学习加成（词库本身的词还在，
 * 再用一次会重新学习），避免用户词典无限膨胀。
 *
 * ## 衰减墓碑（防同步复活）
 * 只把词从本机 userdb 删掉是不够的：另一台设备同步时还带着活记录，
 * 合并后会把衰减掉的词重新写回本机。所以 [forget]（衰减扫除确认移除后
 * 调用）同时落一条**墓碑**（词 → 衰减时间），学习词同步把墓碑带上云端，
 * 合并时墓碑按时间判定：比对端最后使用时间新的墓碑让删除生效，
 * 对端在衰减之后真的又用过这个词则活记录胜出。词被重新使用
 * （[record]）时墓碑立即清除，不会误杀新学习。
 *
 * 纯 SharedPreferences，不联网、不上传（墓碑只随用户自己开启的
 * 学习词同步走）。只记录汉字词（1–[MAX_WORD_LENGTH] 字），
 * 整句上屏与英文不进入这张表。
 *
 * 多实例安全：输入法服务与词库仓库各持一个实例、共用同一份 prefs，
 * 所以每次读写前都从 prefs 重新加载，避免某个实例用旧缓存整表覆盖
 * 另一个实例刚写的使用时间 / 墓碑。
 */
class LearnedWordDecay internal constructor(private val prefs: SharedPreferences) {

    constructor(context: Context) : this(
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE),
    )

    private var lastFlushAt = 0L

    // 内存缓存（落盘有节流，不能每次都只认 prefs，否则节流窗口内的记录会丢）；
    // 每次操作前与 prefs 合并（按时间取新），多实例互不覆盖。
    private val lastUsedCache = HashMap<String, Long>()
    private val tombstoneCache = HashMap<String, Long>()

    /** 上次解析过的 prefs 原文：没变就不重复解析整表 JSON（record 在上屏路径上） */
    private var lastLoadedRaw = HashMap<String, String?>()

    private fun syncFromPrefsLocked() {
        loadMap(KEY_LAST_USED).forEach { (word, at) ->
            if (at > (lastUsedCache[word] ?: 0L)) lastUsedCache[word] = at
        }
        loadMap(KEY_TOMBSTONES).forEach { (word, at) ->
            if (at > (tombstoneCache[word] ?: 0L)) tombstoneCache[word] = at
        }
        // 使用与墓碑互斥：谁的时间新谁生效
        val iterator = tombstoneCache.entries.iterator()
        while (iterator.hasNext()) {
            val (word, decayedAt) = iterator.next()
            val usedAt = lastUsedCache[word] ?: 0L
            if (usedAt > decayedAt) iterator.remove()
            else if (usedAt > 0L) lastUsedCache.remove(word)
        }
    }

    fun record(word: String, now: Long = System.currentTimeMillis()) {
        if (word.isEmpty() || word.length > MAX_WORD_LENGTH) return
        synchronized(this) {
            syncFromPrefsLocked()
            val lastUsed = lastUsedCache
            val tombstones = tombstoneCache
            lastUsed[word] = now
            // 又用上了：衰减墓碑作废，否则下次同步会把刚学的词删掉
            val revived = tombstones.remove(word) != null
            if (lastUsed.size > MAX_WORDS) trim(lastUsed)
            flushLocked(lastUsed, tombstones, now, force = revived)
        }
    }

    /** 60 天没用：可以从用户词典移除学习加成 */
    fun expiredWords(now: Long = System.currentTimeMillis()): Set<String> = synchronized(this) {
        syncFromPrefsLocked()
        lastUsedCache
            .filterValues { now - it >= FORGET_AFTER_DAYS * DAY_MS }
            .keys.toSet()
    }

    /**
     * 衰减扫除已确认把这些词从 userdb 移除后调用：
     * 丢掉使用时间，并落墓碑防止同步把它们复活。
     */
    fun forget(words: Collection<String>, now: Long = System.currentTimeMillis()) {
        if (words.isEmpty()) return
        synchronized(this) {
            syncFromPrefsLocked()
            val lastUsed = lastUsedCache
            val tombstones = tombstoneCache
            words.forEach { word ->
                if (word.isEmpty() || word.length > MAX_WORD_LENGTH) return@forEach
                lastUsed.remove(word)
                // 保留最早的衰减时间：重复扫除不刷新墓碑，
                // 免得对端衰减之后的使用被一条「新墓碑」误杀
                if (word !in tombstones) tombstones[word] = now
            }
            if (tombstones.size > MAX_WORDS) trim(tombstones)
            flushLocked(lastUsed, tombstones, now, force = true)
        }
    }

    /** 全部衰减墓碑（词 → 衰减时间），供学习词同步传播删除 */
    fun tombstones(): Map<String, Long> = synchronized(this) {
        syncFromPrefsLocked()
        HashMap(tombstoneCache)
    }

    /** 某个词的最后使用时间（没记录返回 0），供同步合并按时间判定 */
    fun lastUsedAt(word: String): Long = synchronized(this) {
        syncFromPrefsLocked()
        lastUsedCache[word] ?: 0L
    }

    /** 一天最多扫一次 userdb；返回 true 表示这次应该扫 */
    fun isSweepDue(now: Long = System.currentTimeMillis()): Boolean =
        now - prefs.getLong(KEY_LAST_SWEEP, 0L) >= DAY_MS

    fun markSwept(now: Long = System.currentTimeMillis()) {
        prefs.edit().putLong(KEY_LAST_SWEEP, now).apply()
    }

    private fun loadMap(key: String): MutableMap<String, Long> {
        val raw = prefs.getString(key, null)
        if (raw == lastLoadedRaw[key]) return HashMap()
        lastLoadedRaw[key] = raw
        if (raw == null) return HashMap()
        return runCatching {
            val json = JSONObject(raw)
            val map = HashMap<String, Long>(json.length())
            json.keys().forEach { name ->
                val at = json.optLong(name, 0L)
                if (at > 0L && name.length <= MAX_WORD_LENGTH) map[name] = at
            }
            map
        }.getOrElse { HashMap() }
    }

    private fun trim(map: MutableMap<String, Long>) {
        map.entries
            .sortedBy { it.value }
            .take((map.size - MAX_WORDS).coerceAtLeast(0))
            .forEach { map.remove(it.key) }
    }

    private fun flushLocked(
        lastUsed: Map<String, Long>,
        tombstones: Map<String, Long>,
        now: Long,
        force: Boolean,
    ) {
        if (!force && now - lastFlushAt < FLUSH_INTERVAL_MS) return
        // 落盘前再与 prefs 合并一次，另一个实例刚写的内容不被整表覆盖
        syncFromPrefsLocked()
        lastFlushAt = now
        val lastUsedRaw = JSONObject(lastUsed).toString()
        val tombstonesRaw = JSONObject(tombstones).toString()
        lastLoadedRaw[KEY_LAST_USED] = lastUsedRaw
        lastLoadedRaw[KEY_TOMBSTONES] = tombstonesRaw
        prefs.edit()
            .putString(KEY_LAST_USED, lastUsedRaw)
            .putString(KEY_TOMBSTONES, tombstonesRaw)
            .apply()
    }

    companion object {
        /** 60 天不用：移除学习加成 */
        const val FORGET_AFTER_DAYS = 60

        private const val PREFS = "learned_decay"
        private const val KEY_LAST_USED = "last_used"
        private const val KEY_TOMBSTONES = "decay_tombstones"
        private const val KEY_LAST_SWEEP = "last_sweep"
        private const val DAY_MS = 24L * 60 * 60 * 1000
        private const val MAX_WORDS = 4000
        private const val MAX_WORD_LENGTH = 12
        private const val FLUSH_INTERVAL_MS = 30_000L
    }
}
