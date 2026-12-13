package com.board.ime.sync

import com.board.ime.database.entity.DictionaryCodes
import com.board.ime.dictionary.DictionaryCodec
import com.board.ime.dictionary.WordType
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * 词库同步的**统一记录**。
 *
 * 一个结构承载三种同步实体，字段对得上用户要求：
 * - [WordType.LEARNED] → 学习词（word / pinyin / frequency / createdAt / updatedAt / sourceDeviceId）
 * - [WordType.PHRASE] → 常用语
 * - [WordType.CUSTOM] / [WordType.PINNED] / [WordType.BLOCKED] → 自定义 / 固定 / 屏蔽词
 *
 * 墓碑：`deleted = true` 表示这条被删除了，用来把「删除」传播到别的设备，
 * 避免下次同步又被另一端恢复回来。学习词的**词级墓碑**（衰减 / 清空产生）
 * 编码为 null，表示这个词的全部编码都已删除，合并时展开到各编码上。
 */
data class SyncWordRecord(
    val word: String,
    val code: String? = null,
    val frequency: Int = 0,
    val type: String = WordType.CUSTOM.name,
    val enabled: Boolean = true,
    val deleted: Boolean = false,
    val sourceDeviceId: String? = null,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
) {
    /**
     * 合并用的键：**同词不同拼音算两条**，不会被互相覆盖。
     * 编码先归一化（ü→v、撇号→空格），`lü` 与 `lv` 是同一条，
     * 不会因为写法不同在两台设备上各存一份。
     */
    val key: String get() = word + "\u0000" + DictionaryCodes.normalize(code)

    /** 归一化后的副本（词去 tab 污染、编码归一化、空编码归一为 null） */
    fun normalized(): SyncWordRecord = copy(
        word = DictionaryCodes.sanitizeWord(word),
        code = DictionaryCodes.normalize(code).takeIf { it.isNotEmpty() },
    )
}

/** 一个同步文件（一种实体一个文件，不塞进一个巨大 JSON） */
data class SyncWordFile(
    val schema: Int = SCHEMA,
    val device: String? = null,
    val exportedAt: Long = 0L,
    val words: List<SyncWordRecord> = emptyList(),
) {
    companion object {
        const val SCHEMA = 1
    }
}

/** 词库同步文件 ⇄ JSON */
object SyncWordCodec {

    fun toJson(file: SyncWordFile): String = JSONObject().apply {
        put("schema", file.schema)
        put("device", file.device ?: JSONObject.NULL)
        put("exportedAt", file.exportedAt)
        put("words", JSONArray().apply {
            file.words.forEach { record ->
                put(
                    JSONObject().apply {
                        put("word", record.word)
                        put("code", record.code ?: JSONObject.NULL)
                        put("frequency", record.frequency)
                        put("type", record.type)
                        put("enabled", record.enabled)
                        put("deleted", record.deleted)
                        put("sourceDeviceId", record.sourceDeviceId ?: JSONObject.NULL)
                        put("createdAt", record.createdAt)
                        put("updatedAt", record.updatedAt)
                    },
                )
            }
        })
    }.toString()

    /** 解析失败返回 null（调用方安全忽略，不动本地数据） */
    fun fromJson(json: String): SyncWordFile? = try {
        val root = JSONObject(json)
        val array = root.optJSONArray("words") ?: JSONArray()
        val words = ArrayList<SyncWordRecord>(array.length())
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val word = DictionaryCodes.sanitizeWord(item.optString("word"))
            if (word.isEmpty()) continue
            words += SyncWordRecord(
                word = word,
                code = DictionaryCodes.normalize(
                    item.optString("code").takeIf { !item.isNull("code") },
                ).takeIf { it.isNotEmpty() },
                // frequency 可能是浮点 / 百分比字符串，保住数值再取整
                frequency = DictionaryCodec.parseWeight(
                    item.opt("frequency")?.toString(),
                ).roundToInt(),
                type = item.optString("type", WordType.CUSTOM.name),
                enabled = tolerantBoolean(item, "enabled", default = true),
                deleted = tolerantBoolean(item, "deleted", default = false),
                sourceDeviceId = item.optString("sourceDeviceId")
                    .takeIf { it.isNotEmpty() && !item.isNull("sourceDeviceId") },
                createdAt = clampRemoteTime(item.optLong("createdAt", 0L)),
                updatedAt = clampRemoteTime(item.optLong("updatedAt", 0L)),
            )
        }
        SyncWordFile(
            schema = root.optInt("schema", SyncWordFile.SCHEMA),
            device = root.optString("device").takeIf { it.isNotEmpty() && !root.isNull("device") },
            exportedAt = root.optLong("exportedAt", 0L),
            words = words,
        )
    } catch (throwable: Throwable) {
        null
    }

    /** 布尔字段宽容解析（true/false、1/0、"true"/"false" 都认） */
    private fun tolerantBoolean(item: JSONObject, name: String, default: Boolean): Boolean {
        if (!item.has(name) || item.isNull(name)) return default
        return when (val value = item.opt(name)) {
            is Boolean -> value
            is Number -> value.toInt() != 0
            // 只认明确写法：未知字符串用默认值，绝不把 "garbage" 读成已删除
            is String -> when (value.trim().lowercase()) {
                "true", "1", "yes", "on", "y", "t" -> true
                "false", "0", "no", "off", "n", "f", "" -> false
                else -> default
            }
            else -> default
        }
    }

    /** 远端时间钳制：时钟超前的设备不能让墓碑/活记录永久胜出 */
    fun clampRemoteTime(at: Long, now: Long = System.currentTimeMillis()): Long =
        at.coerceIn(0L, now + 24L * 60 * 60 * 1000)
}

/**
 * 合并规则（明确、可预测，**不做设备之间互相覆盖**）：
 *
 * 1. 键 = `词条 + 归一化编码` —— 同词不同拼音是两条，不会被错误覆盖
 * 2. 只有一边有 → 采用它（包括墓碑）
 * 3. 两边都有：
 *    - 一侧是墓碑，且它的 `updatedAt` 不比另一侧旧 → **删除生效**（不会被恢复）
 *    - 一侧是墓碑但更旧 → 新的一条（活着的）胜出（说明是删完又加回来的）
 *    - 都是活的 → 学习词 `frequency` 取**最大值**（保留并合并学习信息）；
 *      其余类型听较新的一条（用户手动改小的词频 / 停用状态不能被旧值顶回去）
 * 4. 学习词**词级墓碑**（deleted 且无编码，衰减 / 清空产生）展开到
 *    该词的全部编码上按时间判定，衰减掉的词不会被对端活记录复活；
 *    对端在衰减之后真的用过（updatedAt 更新）则活记录胜出。
 *
 * 结果按 (type, word, code) 排序，保证同样的输入产生同样的输出（便于测试与去重）。
 */
object SyncWordMerge {

    fun merge(local: List<SyncWordRecord>, remote: List<SyncWordRecord>): List<SyncWordRecord> {
        val all = (local + remote).map { it.normalized() }.filter { it.word.isNotEmpty() }
        val expanded = expandWordLevelTombstones(all)

        val merged = LinkedHashMap<String, SyncWordRecord>()
        expanded.forEach { incoming ->
            val existing = merged[incoming.key]
            merged[incoming.key] = if (existing == null) incoming else resolve(existing, incoming)
        }
        return merged.values.sortedWith(compareBy({ it.type }, { it.word }, { it.code ?: "" }))
    }

    /**
     * 词级墓碑（学习词衰减 / 清空：只知道词、不知道它在各 userdb 里的编码）
     * 展开成每个已知编码一条墓碑；没有任何已知编码时保留原样，
     * 这样墓碑本身能继续传播到还没见过这个词的设备。
     */
    private fun expandWordLevelTombstones(
        records: List<SyncWordRecord>,
    ): List<SyncWordRecord> {
        val wordTombstones = records.filter {
            it.deleted && it.code.isNullOrEmpty() && it.type == WordType.LEARNED.name
        }
        if (wordTombstones.isEmpty()) return records
        val codesByWord = records
            .filter { !it.code.isNullOrEmpty() }
            .groupBy({ it.word }, { it.code!! })
        val result = ArrayList<SyncWordRecord>(records.size)
        records.forEach { record ->
            val isWordTombstone = record.deleted && record.code.isNullOrEmpty() &&
                record.type == WordType.LEARNED.name
            if (!isWordTombstone) {
                result += record
                return@forEach
            }
            val codes = codesByWord[record.word].orEmpty().distinct()
            if (codes.isEmpty()) {
                result += record
            } else {
                codes.forEach { code -> result += record.copy(code = code) }
            }
        }
        return result
    }

    private fun resolve(a: SyncWordRecord, b: SyncWordRecord): SyncWordRecord {
        val isLearned = a.type == WordType.LEARNED.name || b.type == WordType.LEARNED.name

        // 墓碑按时间判定 —— 学习词也一样：衰减 / 删除过的词不能被对端
        // 旧的活记录复活（旧规则「学习词活着就保留」正是复活的来源）；
        // 活记录更新（删完又学回来）则活记录胜出。
        if (a.deleted != b.deleted) {
            val tombstone = if (a.deleted) a else b
            val alive = if (a.deleted) b else a
            return if (tombstone.updatedAt >= alive.updatedAt) {
                tombstone.copy(frequency = maxOf(tombstone.frequency, alive.frequency))
            } else {
                alive.copy(
                    frequency = if (isLearned) {
                        maxOf(a.frequency, b.frequency)
                    } else {
                        alive.frequency
                    },
                )
            }
        }
        if (a.deleted && b.deleted) {
            return newerOf(a, b).copy(frequency = maxOf(a.frequency, b.frequency))
        }

        // 都是活着的
        val newer = newerOf(a, b)
        return newer.copy(
            // 学习词是积累证据，词频取最大；用户词听较新的一条，
            // 手动调小词频 / 停用不能被对端旧值顶回去
            frequency = if (isLearned) maxOf(a.frequency, b.frequency) else newer.frequency,
            sourceDeviceId = newer.sourceDeviceId
                ?: (if (newer === a) b else a).sourceDeviceId,
            createdAt = minOf(
                a.createdAt.takeIf { it > 0 } ?: Long.MAX_VALUE,
                b.createdAt.takeIf { it > 0 } ?: Long.MAX_VALUE,
            ).takeIf { it != Long.MAX_VALUE } ?: 0L,
        )
    }

    private fun newerOf(a: SyncWordRecord, b: SyncWordRecord): SyncWordRecord =
        if (a.updatedAt >= b.updatedAt) a else b
}
