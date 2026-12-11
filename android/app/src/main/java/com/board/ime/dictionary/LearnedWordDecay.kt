package com.board.ime.dictionary

import android.content.Context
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
 * 纯 SharedPreferences，不联网、不上传。只记录汉字词
 * （1–[MAX_WORD_LENGTH] 字），整句上屏与英文不进入这张表。
 */
class LearnedWordDecay(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val lastUsed: MutableMap<String, Long> = load()
    private var lastFlushAt = 0L

    fun record(word: String, now: Long = System.currentTimeMillis()) {
        if (word.isEmpty() || word.length > MAX_WORD_LENGTH) return
        synchronized(this) {
            lastUsed[word] = now
            if (lastUsed.size > MAX_WORDS) trim()
            flushLocked(now, force = false)
        }
    }

    /** 60 天没用：可以从用户词典移除学习加成 */
    fun expiredWords(now: Long = System.currentTimeMillis()): Set<String> = synchronized(this) {
        lastUsed.filterValues { now - it >= FORGET_AFTER_DAYS * DAY_MS }.keys.toSet()
    }

    fun forget(words: Collection<String>) {
        if (words.isEmpty()) return
        synchronized(this) {
            words.forEach { lastUsed.remove(it) }
            flushLocked(System.currentTimeMillis(), force = true)
        }
    }

    /** 一天最多扫一次 userdb；返回 true 表示这次应该扫 */
    fun isSweepDue(now: Long = System.currentTimeMillis()): Boolean =
        now - prefs.getLong(KEY_LAST_SWEEP, 0L) >= DAY_MS

    fun markSwept(now: Long = System.currentTimeMillis()) {
        prefs.edit().putLong(KEY_LAST_SWEEP, now).apply()
    }

    private fun load(): MutableMap<String, Long> {
        val raw = prefs.getString(KEY_LAST_USED, null) ?: return HashMap()
        return runCatching {
            val json = JSONObject(raw)
            val map = HashMap<String, Long>(json.length())
            json.keys().forEach { key -> map[key] = json.optLong(key, 0L) }
            map
        }.getOrElse { HashMap() }
    }

    private fun trim() {
        lastUsed.entries
            .sortedBy { it.value }
            .take((lastUsed.size - MAX_WORDS).coerceAtLeast(0))
            .forEach { lastUsed.remove(it.key) }
    }

    private fun flushLocked(now: Long, force: Boolean) {
        if (!force && now - lastFlushAt < FLUSH_INTERVAL_MS) return
        lastFlushAt = now
        val json = JSONObject()
        lastUsed.forEach { (word, at) -> json.put(word, at) }
        prefs.edit().putString(KEY_LAST_USED, json.toString()).apply()
    }

    companion object {
        /** 30 天不用：候选靠后 */

        /** 60 天不用：移除学习加成 */
        const val FORGET_AFTER_DAYS = 60

        private const val PREFS = "learned_decay"
        private const val KEY_LAST_USED = "last_used"
        private const val KEY_LAST_SWEEP = "last_sweep"
        private const val DAY_MS = 24L * 60 * 60 * 1000
        private const val MAX_WORDS = 4000
        private const val MAX_WORD_LENGTH = 12
        private const val FLUSH_INTERVAL_MS = 30_000L
    }
}
