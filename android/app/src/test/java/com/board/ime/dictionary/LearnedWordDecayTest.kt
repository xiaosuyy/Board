package com.board.ime.dictionary

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 学习词衰减墓碑：衰减后落墓碑防同步复活，重新使用后墓碑清除，
 * 多实例共用 prefs 不互相覆盖。
 */
class LearnedWordDecayTest {

    private class FakePrefs : SharedPreferences {
        val values = HashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = HashMap(values)
        override fun getString(key: String, defValue: String?): String? =
            values[key] as? String ?: defValue

        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
            defValues

        override fun getInt(key: String, defValue: Int): Int =
            values[key] as? Int ?: defValue

        override fun getLong(key: String, defValue: Long): Long =
            values[key] as? Long ?: defValue

        override fun getFloat(key: String, defValue: Float): Float =
            values[key] as? Float ?: defValue

        override fun getBoolean(key: String, defValue: Boolean): Boolean =
            values[key] as? Boolean ?: defValue

        override fun contains(key: String): Boolean = key in values

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = HashMap<String, Any?>()
            private var clearAll = false

            override fun putString(key: String, value: String?) = apply { pending[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?) = this
            override fun putInt(key: String, value: Int) = apply { pending[key] = value }
            override fun putLong(key: String, value: Long) = apply { pending[key] = value }
            override fun putFloat(key: String, value: Float) = apply { pending[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { pending[key] = value }
            override fun remove(key: String) = apply { pending[key] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (clearAll) values.clear()
                pending.forEach { (key, value) ->
                    if (value == null) values.remove(key) else values[key] = value
                }
            }
        }

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
    }

    @Test
    fun `forget leaves tombstone and record revives`() {
        val decay = LearnedWordDecay(FakePrefs())
        decay.record("旧词", now = 1_700_000_000_000L)
        decay.forget(listOf("旧词"), now = 1_700_000_001_000L)
        assertEquals(mapOf("旧词" to 1_700_000_001_000L), decay.tombstones())
        assertEquals(0L, decay.lastUsedAt("旧词"))

        decay.record("旧词", now = 1_700_000_002_000L)
        assertTrue("重新使用后墓碑应清除", decay.tombstones().isEmpty())
        assertEquals(1_700_000_002_000L, decay.lastUsedAt("旧词"))
    }

    @Test
    fun `expired words are those unused for sixty days`() {
        val decay = LearnedWordDecay(FakePrefs())
        val day = 24L * 60 * 60 * 1000
        val base = 1_700_000_000_000L
        decay.record("久未用", now = base)
        decay.record("最近用", now = base + 59 * day)
        assertEquals(setOf("久未用"), decay.expiredWords(now = base + 60 * day))
    }

    @Test
    fun `two instances sharing prefs do not overwrite each other`() {
        val prefs = FakePrefs()
        val service = LearnedWordDecay(prefs)
        val repository = LearnedWordDecay(prefs)
        service.record("服务词", now = 1_700_000_000_000L)
        repository.forget(listOf("衰减词"), now = 1_700_000_001_000L)
        // 仓库实例落盘后，服务实例的使用记录不能丢
        assertEquals(1_700_000_000_000L, LearnedWordDecay(prefs).lastUsedAt("服务词"))
        assertEquals(mapOf("衰减词" to 1_700_000_001_000L), service.tombstones())
    }
}
