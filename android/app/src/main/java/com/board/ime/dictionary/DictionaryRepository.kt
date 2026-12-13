package com.board.ime.dictionary

import android.content.Context
import android.util.Log
import com.board.ime.clipboard.ClipboardHasher
import com.board.ime.database.BoardDatabase
import com.board.ime.database.dao.DictionaryDao
import com.board.ime.database.dao.DictionarySourceDao
import com.board.ime.database.entity.DictionaryCodes
import com.board.ime.database.entity.DictionaryEntry
import com.board.ime.engine.rime.RimeDataInstaller
import com.board.ime.engine.rime.RimeDeployCoordinator
import com.board.ime.engine.rime.RimeRuntime
import com.board.ime.engine.rime.RimeSchemaOptions
import com.board.ime.settings.BoardPreferences
import com.board.ime.sync.SyncWordMerge
import com.board.ime.sync.SyncWordRecord
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

/** 导入结果（计数都是实际生效的「词 + 编码」对数，死词 / 重复不算导入成功） */
data class ImportResult(
    val imported: Int,
    val skipped: Int,
    val failed: Int,
    /** 走「大型词库数据源」时：数据源文件名 */
    val sourceName: String? = null,
    /** 走「大型词库数据源」时的有效条目数（过滤屏蔽词 / 停用词 / 无编码后） */
    val sourceEntries: Int = 0,
    /** 大型词库是否已部署进 Rime 并真的参与候选（table.bin 已生成） */
    val sourceReady: Boolean = false,
    /** 大型词库数据源是否启用（停用的数据源不部署、不进候选） */
    val sourceEnabled: Boolean = true,
) {
    val summary: String
        get() = if (sourceName != null) {
            val state = when {
                sourceReady -> "已部署到 Rime，参与候选"
                !sourceEnabled -> "数据源处于停用状态，未接入候选"
                else -> "尚未接入候选（需在设置里点「部署到 Rime」" +
                    "，或等 Rime 初始化后自动部署）"
            }
            "已保存为词库数据源：$sourceName（$sourceEntries 条有效词条）\n" +
                "$state；跳过重复 $skipped 条，无法解析或已过滤 $failed 条" +
                if (imported > 0) {
                    "；另有 $imported 条屏蔽 / 停用 / 固定 / 学习 / 多行词条已保留到我的词库" +
                        "（不进候选词库，类型与启用状态不变）"
                } else {
                    "（屏蔽词 / 停用词 / 无编码词不会进候选词库）"
                }
        } else {
            "成功导入 $imported 条，跳过重复 $skipped 条，无法解析或已过滤 $failed 条"
        }
}

/** 导出范围 */
enum class ExportScope(val label: String) {
    ALL("全部词条"),
    USER("用户词（自定义 + 固定 + 屏蔽）"),
    LEARNED("学习词"),
    ;

    companion object {
        fun types(scope: ExportScope): List<WordType> = when (scope) {
            ALL -> WordType.entries.toList()
            USER -> listOf(WordType.CUSTOM, WordType.PINNED, WordType.BLOCKED)
            LEARNED -> listOf(WordType.LEARNED)
        }
    }
}

/**
 * 词库仓库。
 *
 * 两层含义：
 * - **Board 侧**：`dictionary_entry` 表就是「我的词库」，支持增删改查、导入导出；
 * - **Rime 侧**：自定义词 / 固定词会同步进 `<user_data_dir>/custom_phrase.txt`（Rime 标准机制，
 *   优先级高于普通词库）；学习词是从 librime 的 userdb 导出后的只读镜像。
 *
 * 学习本身由 librime 完成（用户选词 → userdb），这里只负责镜像、统计、导出与清空。
 */
class DictionaryRepository(
    private val dao: DictionaryDao,
    context: Context? = null,
    /** 大型词库数据源（可选：老调用点不传也能工作） */
    private val sourceDao: DictionarySourceDao? = null,
    /** 数据库本体（VACUUM 回收空间用；可选） */
    private val database: BoardDatabase? = null,
) {

    /** 旧种子词清理标记（每个进程一次） */
    @Volatile
    private var legacyCleaned = false

    /**
     * 用户数据目录。
     *
     * 设置页可能在输入法服务启动之前打开，此时 [RimeRuntime] 还没初始化，
     * 所以这里优先用 Context 直接算出来，保证学习记录统计 / 自定义短语同步都能用。
     */
    private val installerUserDir: File? = context?.let { RimeDataInstaller(it).userDir() }

    /** 设置页 / 输入法都可以通过它读取当前方案配置（模糊音 / 繁体 / 双拼） */
    private val preferences: BoardPreferences? = context?.let { BoardPreferences(it) }

    private val installerSharedDir: File? = context?.let { RimeDataInstaller(it).sharedDir() }

    /** 学习词衰减墓碑 / 最后使用时间（与输入法服务共用同一份 prefs） */
    private val learnedDecay: LearnedWordDecay? = context?.let { LearnedWordDecay(it) }

    /** 衰减 / 清空产生的学习词墓碑（词级），供学习词同步传播删除、防复活 */
    fun learnedDecayTombstones(): List<SyncWordRecord> =
        learnedDecay?.tombstones().orEmpty().map { (word, at) ->
            SyncWordRecord(
                word = word,
                code = null,
                type = WordType.LEARNED.name,
                deleted = true,
                updatedAt = at,
            )
        }

    /** 学习词最后使用时间（同步合并按时间判定墓碑 vs 活记录） */
    fun learnedLastUsedAt(word: String): Long = learnedDecay?.lastUsedAt(word) ?: 0L

    fun currentSchemaOptions(): RimeSchemaOptions = preferences?.let {
        RimeSchemaOptions(
            fuzzyGroups = it.rimeFuzzyGroups,
            traditional = it.traditionalOutput,
            shuangpin = it.shuangpin,
        )
    } ?: RimeSchemaOptions()

    /**
     * 按当前设置重写 Rime 方案文件（影子 schema / patch / 方案列表）。
     *
     * 只写文件，不部署 —— 部署由调用方决定（启动路径 / 设置变更路径）。
     * @return false 表示缺少目录或文件写入失败
     */
    suspend fun syncRimeSchemaConfig(): Boolean = withContext(Dispatchers.IO) {
        val userDir = userDir() ?: return@withContext false
        val sharedDir = installerSharedDir ?: return@withContext false
        val sources = sourceDao?.allByType(DictionarySourceType.IMPORTED).orEmpty()
            .filter { it.enabled }
        RimeSchemaBuilder.applyAll(sharedDir, userDir, currentSchemaOptions(), sources)
    }

    private fun userDir(): File? = installerUserDir ?: RimeRuntime.userDataDir()

    // ---------------------------------------------------------------- 查询

    fun observeAll(limit: Int = DEFAULT_LIMIT): Flow<List<DictionaryEntry>> = dao.observeAll(limit)

    fun observeByType(type: WordType, limit: Int = DEFAULT_LIMIT): Flow<List<DictionaryEntry>> =
        dao.observeByType(type, limit)

    /**
     * 有效词条计数：按「词 + 编码」对数计，无编码死词不计数，
     * 同词多编码逐个计（与导入 / 导出计数口径一致）。
     */
    suspend fun countAll(): Int = dao.all().sumOf { it.effectivePairCount }

    suspend fun countByType(type: WordType): Int =
        dao.byType(type).sumOf { it.effectivePairCount }

    suspend fun findByWord(word: String): DictionaryEntry? = dao.findByWord(word.trim())

    /** 生效中的屏蔽词（停用的屏蔽词不屏蔽，enabled 必须被消费） */
    suspend fun blockedWords(): Set<String> =
        dao.byType(WordType.BLOCKED).filter { it.enabled }.map { it.word }.toSet()

    /**
     * 纯数字自定义编码：`code -> 词条列表`（同 code 多词全部保留）。
     *
     * 只读取当前有效（enabled、非墓碑）、code 去掉空格后为纯数字的自定义 / 固定 / 常用语词条，
     * 与 [syncCustomPhrasesToRime] 同源。调用方应在**非按键路径**（进入输入框时）刷新并缓存。
     */
    suspend fun numericCustomPhrases(): Map<String, List<String>> {
        val types = WordType.entries.filter { it.syncedToRime }
        return buildNumericCodeMap(types.flatMap { dao.byType(it) })
    }

    /**
     * 含换行的自定义词 / 固定词（长句、多行地址）。
     *
     * Rime 的 `custom_phrase` 是逐行文本，词条里的换行放不进去，
     * 这类词条由 Board 在候选层直接上屏。调用方在进入输入框时刷新并缓存索引。
     */
    suspend fun multilineCustomWords(): List<CustomWord> =
        listOf(WordType.CUSTOM, WordType.PINNED, WordType.PHRASE)
            .flatMap { dao.byType(it) }
            .filter {
                it.enabled && it.word.isNotBlank() && it.codes.isNotEmpty() &&
                    (it.word.contains('\n') || it.word.contains('\r'))
            }
            .flatMap { entry ->
                entry.codes.map { code ->
                    CustomWord(word = entry.word.trim('\n', '\r'), code = code)
                }
            }

    /**
     * 实际写入 Rime `custom_phrase` 的「词 + 编码」全表（含简拼别名行）。
     *
     * 供候选层在隐私门（邮箱 / 网址 / NO_SUGGESTIONS / 禁止个性化学习）内
     * 识别自定义词候选并降序：librime 候选无来源标记，只能按这张表匹配。
     * 直接解析 [buildCustomPhraseLines] 的行，保证词面清洗、enabled /
     * 墓碑 / 换行过滤、简拼别名与写入文件时完全一致，不另维护一套口径。
     * 调用方在进入输入框 / 词库变化时刷新并缓存，按键路径不查库。
     */
    suspend fun customPhraseWords(): List<CustomWord> {
        val types = WordType.entries.filter { it.syncedToRime }
        val entries = types.flatMap { dao.byType(it) }
        return parseCustomPhraseLines(buildCustomPhraseLines(entries).lines)
    }

    // ---------------------------------------------------------------- 增删改

    /**
     * 新增词条。
     *
     * - 同词同编码已存在 → false（不覆盖）
     * - 同词**新编码**（多音字）→ 把编码并进已有行，返回 true，不吞编码
     * - 同词是墓碑（删过）→ 复活该行并写入新字段，返回 true
     *   （旧实现 insert 被唯一索引 IGNORE 掉却报成功，词永远加不回来）
     * - 同词不同类型（已有屏蔽词又加自定义词）→ false，不静默改类型
     *
     * @return true 表示真的新增 / 并入 / 复活成功
     */
    suspend fun addWord(
        word: String,
        code: String? = null,
        type: WordType = WordType.CUSTOM,
        frequency: Int = 0,
        enabled: Boolean = true,
    ): Boolean {
        val normalized = DictionaryCodes.sanitizeWord(word)
        // 与导入上限一致：能手动加的词，导出后必须能导回来
        if (normalized.isEmpty() || normalized.length > DictionaryCodec.MAX_PHRASE_LENGTH) {
            return false
        }
        val newCodes = DictionaryCodes.split(code)
        val existing = dao.findByWordAny(normalized)
        if (existing == null) {
            val id = dao.insert(
                DictionaryEntry(
                    word = normalized,
                    code = DictionaryCodes.join(newCodes),
                    frequency = frequency,
                    enabled = enabled,
                    type = type,
                    source = SOURCE_LOCAL,
                ),
            )
            return id > 0L
        }
        if (existing.isDeleted) {
            // 墓碑重添加：复活原行（保留 id，同步侧看到的是更新的活记录）
            dao.updateFromSync(
                id = existing.id,
                code = DictionaryCodes.join(newCodes),
                frequency = frequency,
                type = type,
                enabled = enabled,
                isDeleted = false,
                deletedAt = null,
                source = SOURCE_LOCAL,
                sourceDeviceId = null,
                updatedAt = System.currentTimeMillis(),
            )
            return true
        }
        if (existing.type != type) return false
        val mergedCodes = (existing.codes + newCodes).distinct()
        if (mergedCodes.size == existing.codes.size) return false
        dao.updateFields(
            id = existing.id,
            word = existing.word,
            code = DictionaryCodes.join(mergedCodes),
            frequency = maxOf(existing.frequency, frequency),
            type = existing.type,
            enabled = existing.enabled,
            updatedAt = System.currentTimeMillis(),
        )
        return true
    }

    /**
     * 编辑词条。改名撞上已有活词条返回 false（界面提示已存在），
     * 绝不让唯一索引异常冒泡崩溃；撞上墓碑则先清掉墓碑行再改名
     * （同名词条以活记录为准，同步合并按时间判定也不会复活旧墓碑）。
     */
    suspend fun updateWord(
        id: Long,
        word: String,
        code: String?,
        frequency: Int,
        type: WordType,
        enabled: Boolean,
    ): Boolean {
        val normalized = DictionaryCodes.sanitizeWord(word)
        if (normalized.isEmpty() || normalized.length > DictionaryCodec.MAX_PHRASE_LENGTH) {
            return false
        }
        val clash = dao.findByWordAny(normalized)
        if (clash != null && clash.id != id) {
            if (!clash.isDeleted) return false
            dao.deleteById(clash.id)
        }
        return runCatching {
            dao.updateFields(
                id = id,
                word = normalized,
                code = DictionaryCodes.join(DictionaryCodes.split(code)),
                frequency = frequency,
                type = type,
                enabled = enabled,
                updatedAt = System.currentTimeMillis(),
            )
            true
        }.getOrElse { throwable ->
            Log.w(TAG, "编辑词条撞词，已拒绝：${throwable.message}")
            false
        }
    }

    /** 软删除（墓碑）：列表里看不到，但能把「删除」同步到别的设备 */
    suspend fun delete(entry: DictionaryEntry) {
        val now = System.currentTimeMillis()
        dao.markDeleted(id = entry.id, deletedAt = now, updatedAt = now)
    }

    suspend fun deleteById(id: Long): Int = dao.deleteById(id)

    suspend fun deleteByType(type: WordType): Int = dao.deleteByType(type)

    // ---------------------------------------------------------------- 同步（词库 / 学习词 / 常用语）

    /**
     * 导出给同步用的记录（**含墓碑**，删除才能传播）。
     *
     * 只导出用户勾选的类型；`BLOCKED` 属于用户词库的一部分。
     * 同词多编码展开成多条记录；无编码的活词是死词，不同步
     * （屏蔽词与墓碑除外：它们按词生效 / 传播删除）。
     */
    suspend fun exportRecords(types: List<WordType>): List<SyncWordRecord> =
        dao.exportAll(types).flatMap { entry ->
            when {
                // 墓碑 / 屏蔽词：全部编码都导出（墓碑只导一个编码的话，
                // 另一个编码的旧活记录会把整词复活）；无编码时导一条词级记录
                entry.isDeleted || entry.type == WordType.BLOCKED ->
                    if (entry.codes.isEmpty()) {
                        listOf(entry.toSyncRecord(null))
                    } else {
                        entry.codes.map { code -> entry.toSyncRecord(code) }
                    }
                entry.codes.isEmpty() -> emptyList()
                else -> entry.codes.map { code -> entry.toSyncRecord(code) }
            }
        }

    /**
     * 把远端记录合并进本地（**合并，不是覆盖**）。
     *
     * 规则见 [SyncWordMerge]：同词不同拼音算两条、墓碑按时间生效，
     * 删除过的词条不会被另一端重新恢复。这里负责把「同词多编码」
     * 的多条记录收回一行存储：活编码并集、墓碑编码剔除，
     * 全部编码都是墓碑时整行成墓碑。
     *
     * 只接受 [SYNC_TYPES] 的记录：学习词走 userdb 通道，
     * 同步文件里混进的 LEARNED / SYSTEM 记录不能把用户词改型。
     *
     * @return 实际写入 / 更新的行数
     */
    suspend fun mergeRecords(remote: List<SyncWordRecord>): Int {
        if (remote.isEmpty()) return 0
        // 安全阀：远端文件异常（例如误把整份词典当成同步文件）时不要往本地灌几十万条，
        // 直接拒绝并记日志，避免「词条数量爆炸」这种不可逆的破坏。
        if (remote.size > MAX_MERGE_RECORDS) {
            Log.w(
                TAG,
                "拒绝合并：远端记录数 ${remote.size} 超过上限 $MAX_MERGE_RECORDS，疑似文件异常",
            )
            return 0
        }
        val accepted = remote.map { it.normalized() }
            .filter {
                WordType.fromName(it.type) in SYNC_TYPES && it.word.isNotEmpty() &&
                    it.word.length <= DictionaryCodec.MAX_PHRASE_LENGTH
            }
        if (accepted.isEmpty()) return 0
        val local = exportRecords(SYNC_TYPES)
        val merged = SyncWordMerge.merge(local, accepted)
        var touched = 0
        merged.groupBy { it.word }.forEach { (word, records) ->
            val alive = records.filter { !it.deleted }
            val existing = dao.findByWordAny(word)
            if (alive.isEmpty()) {
                // 全部编码都是墓碑：整行删除（本地没有就不必建墓碑行，
                // 云端文件里的墓碑会继续传播）
                if (existing == null || existing.isDeleted) return@forEach
                val tombstone = records.maxByOrNull { it.updatedAt } ?: return@forEach
                dao.updateFromSync(
                    id = existing.id,
                    code = existing.code,
                    frequency = existing.frequency,
                    type = existing.type,
                    enabled = existing.enabled,
                    isDeleted = true,
                    deletedAt = tombstone.updatedAt.takeIf { it > 0 }
                        ?: System.currentTimeMillis(),
                    source = SOURCE_SYNCED,
                    sourceDeviceId = tombstone.sourceDeviceId,
                    updatedAt = maxOf(tombstone.updatedAt, existing.updatedAt),
                )
                touched++
                return@forEach
            }
            // 类型 / 启用 / 词频听最新的一条活记录；编码取活编码并集
            val newest = alive.maxByOrNull { it.updatedAt } ?: return@forEach
            val type = WordType.fromName(newest.type)
            val codes = alive.mapNotNull { it.code }.distinct()
            // 无编码活词（屏蔽词除外）是死词：不落库、不计数
            if (codes.isEmpty() && type != WordType.BLOCKED) return@forEach
            val code = DictionaryCodes.join(codes)
            if (existing == null) {
                val id = dao.insert(
                    DictionaryEntry(
                        word = word,
                        code = code,
                        frequency = newest.frequency,
                        type = type,
                        enabled = newest.enabled,
                        source = SOURCE_SYNCED,
                        sourceDeviceId = newest.sourceDeviceId,
                        createdAt = alive.minOfOrNull { it.createdAt }?.takeIf { it > 0 }
                            ?: System.currentTimeMillis(),
                        updatedAt = newest.updatedAt.takeIf { it > 0 }
                            ?: System.currentTimeMillis(),
                    ),
                )
                if (id > 0L) touched++
                return@forEach
            }
            // 本地学习词镜像不被同步记录改型：用户词与学习词同名时
            // 以本地镜像为准（userdb 里还有它），避免镜像被吞
            if (existing.type == WordType.LEARNED && !existing.isDeleted) return@forEach
            if (!existing.isDeleted &&
                existing.frequency == newest.frequency &&
                existing.code == code &&
                existing.enabled == newest.enabled &&
                existing.type == type
            ) {
                return@forEach
            }
            dao.updateFromSync(
                id = existing.id,
                code = code,
                frequency = newest.frequency,
                type = type,
                enabled = newest.enabled,
                isDeleted = false,
                deletedAt = null,
                source = SOURCE_SYNCED,
                sourceDeviceId = newest.sourceDeviceId,
                updatedAt = maxOf(newest.updatedAt, existing.updatedAt),
            )
            touched++
        }
        return touched
    }

    private fun DictionaryEntry.toSyncRecord(code: String?): SyncWordRecord = SyncWordRecord(
        word = word,
        code = code,
        frequency = frequency,
        type = type.name,
        enabled = enabled,
        deleted = isDeleted,
        sourceDeviceId = sourceDeviceId,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )

    // ---------------------------------------------------------------- 导入 / 导出

    /**
     * 导入词条（小词表进 Room）。
     *
     * - 按 word+code 去重，同词多编码全部保留（并进同一行）
     * - type / enabled 按文件原样落库：屏蔽词导入后仍是屏蔽词
     *   （不进 custom_phrase、不会变候选），停用词导入后仍停用，
     *   学习词导入后写回 librime userdb（停用的学习词写墓碑）
     * - SYSTEM / IMPORTED 是系统 / 大词库类型，不进用户词表，计入过滤数
     * - 无编码的非屏蔽词是死词，不落库、不计数，计入过滤数
     * - 已有同词不同类型 / 不同启用状态时不静默覆盖，计入跳过 / 过滤
     * @throws DictionaryFormatException 文件内容与所选格式不符
     */
    suspend fun import(content: String, format: DictionaryFormat, defaultType: WordType): ImportResult =
        importParsed(DictionaryCodec.parse(content, format), defaultType)

    /** 已解析词条进 Room（小词表全量 / 大词库里需要保留类型与启用状态的那部分） */
    private suspend fun importParsed(outcome: ParseOutcome, defaultType: WordType): ImportResult {
        var skipped = 0
        var rejected = 0
        var importedPairs = 0

        // 先按词分组（同词多编码、多行重复都在这里收拢）
        data class Pending(
            val word: String,
            val type: WordType,
            val enabled: Boolean,
            var frequency: Int,
            val codes: LinkedHashSet<String?> = LinkedHashSet(),
        )
        val pendingByWord = LinkedHashMap<String, Pending>()
        outcome.entries.forEach { parsed ->
            val word = DictionaryCodes.sanitizeWord(parsed.word)
            if (word.isEmpty() || word.length > DictionaryCodec.MAX_PHRASE_LENGTH) {
                rejected++
                return@forEach
            }
            val type = parsed.type ?: defaultType
            if (type == WordType.SYSTEM || type == WordType.IMPORTED) {
                rejected++
                return@forEach
            }
            val code = DictionaryCodes.normalize(parsed.code).takeIf { it.isNotEmpty() }
            if (code == null && type != WordType.BLOCKED) {
                rejected++ // 无编码死词：打不出来，不落库不计数
                return@forEach
            }
            val pending = pendingByWord[word]
            if (pending == null) {
                pendingByWord[word] = Pending(
                    word = word,
                    type = type,
                    enabled = parsed.enabled,
                    frequency = parsed.frequency,
                    codes = linkedSetOf(code),
                )
            } else if (pending.type != type || pending.enabled != parsed.enabled) {
                rejected++ // 同词在文件里自相矛盾（类型/启用不同）：不猜
            } else if (!pending.codes.add(code)) {
                skipped++
            } else {
                pending.frequency = maxOf(pending.frequency, parsed.frequency)
            }
        }

        val learnedToWrite = ArrayList<DictionaryEntry>()
        val learnedToTombstone = ArrayList<DictionaryEntry>()
        pendingByWord.values.forEach { pending ->
            val existing = dao.findByWordAny(pending.word)
            when {
                existing == null -> {
                    val entry = DictionaryEntry(
                        word = pending.word,
                        code = DictionaryCodes.join(pending.codes.filterNotNull()),
                        frequency = pending.frequency,
                        enabled = pending.enabled,
                        type = pending.type,
                        // 小词表导入后就是「用户自己的词」：用 local，
                        // 不能再标成 legacy 的 'imported'（那个标记只属于历史大词库行，
                        // 会被迁移逻辑搬走、也会被同步导出排除）
                        source = SOURCE_LOCAL,
                    )
                    if (dao.insert(entry) > 0L) {
                        importedPairs += pending.codes.size
                        if (pending.type == WordType.LEARNED) {
                            if (pending.enabled) learnedToWrite += entry
                            else learnedToTombstone += entry
                        }
                    } else {
                        skipped += pending.codes.size
                    }
                }
                existing.isDeleted -> {
                    // 墓碑词重新导入 = 复活
                    dao.updateFromSync(
                        id = existing.id,
                        code = DictionaryCodes.join(pending.codes.filterNotNull()),
                        frequency = pending.frequency,
                        type = pending.type,
                        enabled = pending.enabled,
                        isDeleted = false,
                        deletedAt = null,
                        source = SOURCE_LOCAL,
                        sourceDeviceId = null,
                        updatedAt = System.currentTimeMillis(),
                    )
                    importedPairs += pending.codes.size
                    if (pending.type == WordType.LEARNED) {
                        val entry = existing.copy(
                            code = DictionaryCodes.join(pending.codes.filterNotNull()),
                            frequency = pending.frequency,
                            enabled = pending.enabled,
                            type = pending.type,
                            isDeleted = false,
                        )
                        if (pending.enabled) learnedToWrite += entry
                        else learnedToTombstone += entry
                    }
                }
                existing.type != pending.type || existing.enabled != pending.enabled -> {
                    // 不静默改类型 / 启用状态（屏蔽词不能被导入文件改成候选词，
                    // 停用词也不能被文件悄悄启用）
                    rejected += pending.codes.size
                }
                else -> {
                    val newCodes = pending.codes.filterNotNull()
                        .filter { it !in existing.codes }
                    skipped += pending.codes.size - newCodes.size
                    if (newCodes.isNotEmpty()) {
                        val merged = (existing.codes + newCodes).distinct()
                        dao.updateFields(
                            id = existing.id,
                            word = existing.word,
                            code = DictionaryCodes.join(merged),
                            frequency = maxOf(existing.frequency, pending.frequency),
                            type = existing.type,
                            enabled = existing.enabled,
                            updatedAt = System.currentTimeMillis(),
                        )
                        importedPairs += newCodes.size
                        if (pending.type == WordType.LEARNED) {
                            val entry = existing.copy(
                                code = DictionaryCodes.join(newCodes),
                                frequency = maxOf(existing.frequency, pending.frequency),
                            )
                            if (pending.enabled) learnedToWrite += entry
                            else learnedToTombstone += entry
                        }
                    }
                }
            }
        }

        // 学习词写回 librime 用户词典（全部 userdb）：
        // 「导出 → 清空学习记录 → 再导入」能真正恢复候选排序，而不只是本地列表。
        // 停用的学习词写墓碑，确保它不参与候选。
        if (learnedToWrite.isNotEmpty()) {
            importLearnedIntoRime(learnedToWrite, tombstone = false)
        }
        if (learnedToTombstone.isNotEmpty()) {
            importLearnedIntoRime(learnedToTombstone, tombstone = true)
        }
        Log.i(TAG, "导入完成：$importedPairs 条，跳过 $skipped，过滤/失败 ${outcome.failed + rejected}")
        return ImportResult(
            imported = importedPairs,
            skipped = skipped,
            failed = outcome.failed + rejected,
        )
    }

    /** [scope] 决定导出哪些词；行数与 [exportCount] 口径一致 */
    suspend fun export(scope: ExportScope, format: DictionaryFormat): String {
        val types = ExportScope.types(scope)
        val entries = types.flatMap { dao.byType(it) }.sortedWith(
            compareBy({ it.type.ordinal }, { it.word }),
        )
        return DictionaryCodec.serialize(entries, format)
    }

    /**
     * 导出行数（实际写出的行数：多编码展开、死词 / 屏蔽词按格式过滤后）。
     * [format] 必须与实际导出格式一致，RIME_DICT 不含屏蔽词 / 停用词。
     */
    suspend fun exportCount(
        scope: ExportScope,
        format: DictionaryFormat = DictionaryFormat.TXT,
    ): Int {
        val types = ExportScope.types(scope)
        val entries = types.flatMap { dao.byType(it) }
        return DictionaryCodec.serializedRowCount(entries, format)
    }

    // ---------------------------------------------------------------- 大型词库 / 迁移

    private val migrationMutex = kotlinx.coroutines.sync.Mutex()

    /**
     * 历史遗留的大型导入词条 → [DictionarySource]（幂等，可在启动/打开设置时重复调用）。
     *
     * 注意：服务启动和设置页可能**同时**触发，所以这里用 Mutex 串行化，
     * 否则会写出两份文件、插两条 source。
     *
     * @return 迁移报告；没有待迁移数据时返回 null
     */
    suspend fun migrateLegacyImportedEntries(): DictionarySourceMigrator.Report? {
        val sources = sourceDao ?: return null
        if (!migrationMutex.tryLock()) return null
        try {
            val dir = userDir()?.let { File(it, "imported") }
            val report = runCatching {
                DictionarySourceMigrator(dao, sources, dir).migrate()
            }.getOrElse { throwable ->
                Log.e(TAG, "词库迁移失败（原数据保留）", throwable)
                null
            }
            // 迁移后立即回收空间：SQLite 删行不会自动缩小文件，不 VACUUM 的话
            // 数据库文件仍然占着那 100MB
            if (report != null) {
                runCatching { vacuum() }.onFailure { Log.w(TAG, "VACUUM 失败：${it.message}") }
            }
            dropDuplicateSources(sources)
            // 老数据（v7 之前）没有 sourceId，顺手补齐（幂等）
            ensureSourceIds()
            return report
        } finally {
            migrationMutex.unlock()
        }
    }

    /** 同名 / 同 hash 的重复数据源只留一条（并发迁移可能产生重复） */
    private suspend fun dropDuplicateSources(sources: DictionarySourceDao) {
        runCatching {
            val seen = HashSet<String>()
            sources.all().forEach { source ->
                val key = source.hash.ifEmpty { source.path }
                if (!seen.add(key)) {
                    sources.deleteById(source.id)
                    Log.i(TAG, "删除重复词库数据源：${source.name}")
                }
            }
        }
    }

    /** 回收 SQLite 空闲页（真机上 111MB → 迁移后需要它才能真正变小） */
    private suspend fun vacuum() {
        val db = database ?: return
        withContext(kotlinx.coroutines.Dispatchers.IO) {
            db.openHelper.writableDatabase.execSQL("VACUUM")
        }
        Log.i(TAG, "数据库 VACUUM 完成")
    }

    /** 待迁移的历史导入行数 */
    suspend fun legacyImportedCount(): Int = dao.countBySource(SOURCE_IMPORTED)

    /** 词库数据源数量（导入的大词库） */
    suspend fun sourceCount(): Int = sourceDao?.count() ?: 0

    /** 导入词库数据源列表（用于设置页展示具体文件 / 大小 / 是否 ready） */
    suspend fun importedSources(): List<DictionarySource> =
        sourceDao?.allByType(DictionarySourceType.IMPORTED) ?: emptyList()

    /**
     * 给老数据补 `sourceId`（v6→v7 迁移时留空）。
     *
     * `sourceId` 由名字派生，两台设备对同一个词库得到同一个值，云端目录才对得上。
     * 幂等，可以在每次启动 / 打开设置页时调用。
     */
    suspend fun ensureSourceIds(): Int {
        val sources = sourceDao ?: return 0
        var fixed = 0
        runCatching {
            sources.all().forEach { source ->
                val expected = stableSourceId(source.name)
                if (source.sourceId != expected) {
                    sources.updateMeta(
                        id = source.id,
                        sourceId = expected,
                        hash = source.hash,
                        entryCount = source.entryCount,
                        sizeBytes = source.sizeBytes,
                        version = source.version,
                        path = source.path,
                        updatedAt = source.updatedAt,
                    )
                    fixed++
                }
            }
        }.onFailure { Log.w(TAG, "补齐词库 sourceId 失败：${it.message}") }
        return fixed
    }

    /**
     * 把一个导入词库接入 Rime：
     * 生成 `.dict.yaml` → （规模允许时）deploy → 成功才标记 ready。
     *
     * 停用的数据源不部署；超过自动部署上限的等用户手动部署；
     * Rime 未初始化时保持待部署状态（文案如实，不假装已接入）。
     * 与手动部署共用同一条管线（含等异步产物轮询），
     * 不会再出现「deploy 返回就删临时文件、table 永远建不出来」。
     *
     * @return 是否已经 ready（真的参与候选）
     */
    suspend fun installSourceIntoRime(source: DictionarySource): Boolean {
        if (!source.enabled) {
            Log.i(TAG, "词库已停用，不部署：${source.name}")
            sourceDao?.setReady(source.id, false, source.version, System.currentTimeMillis())
            return false
        }
        if (!RimeDictionaryBridge.canAutoDeploy(source)) {
            Log.i(TAG, "词库 ${source.name}（${source.entryCount} 条）超过自动部署上限，等待手动部署")
            return false
        }
        if (!RimeDictionaryBridge.isRimeReady()) {
            Log.i(TAG, "Rime 未初始化，词库保持压缩存储待部署：${source.name}")
            return false
        }
        if (RimeDeployCoordinator.externalDeployCooldownActive()) {
            // 外部部署刚失败在冷却：自动接入不逐次重试，待部署状态保留，
            // 冷却后下次触发 / 手动部署再接入（手动部署不查冷却）
            Log.i(TAG, "外部部署冷却中，词库待部署：${source.name}")
            return false
        }
        val (ready, _) = deploySources(autoOnly = true)
        return ready > 0 && sourceDao?.findById(source.id)?.ready == true
    }

    /**
     * 手动部署全部**启用**的导入词库（大词库不自动部署，用户点按钮走这里）。
     * 停用的数据源从 schema patch 里摘掉并清 ready，候选随之消失。
     * @return (ready 数量, 启用总数)
     */
    suspend fun deployImportedSources(): Pair<Int, Int> = deploySources(autoOnly = false)

    /**
     * 部署管线：schema 挂接（只挂启用数据源）→ 展开临时词典 →
     * full deploy → 轮询等 table.bin → 按产物逐个标记 ready。
     *
     * ready 只认「本次部署后 table.bin 真的存在」：逻辑词典名由内容
     * hash 派生，同名重导入内容变了 table 名也变，旧产物不会假阳性。
     */
    private suspend fun deploySources(autoOnly: Boolean): Pair<Int, Int> =
        // 与种类切换 / 设置部署同一把锁 + 同一门控，不并发关会话清组词
        RimeDeployCoordinator.withDeploy { deploySourcesLocked(autoOnly) }

    private suspend fun deploySourcesLocked(autoOnly: Boolean): Pair<Int, Int> {
        val sources = sourceDao ?: return 0 to 0
        val dir = userDir() ?: return 0 to 0
        val imported = importedDir() ?: return 0 to 0
        if (!RimeDictionaryBridge.isRimeReady()) return 0 to 0
        return withContext(Dispatchers.IO) {
            val all = sources.allByType(DictionarySourceType.IMPORTED)
            val enabled = all.filter { it.enabled }
            // 停用数据源：摘挂接、清 ready、清临时文件
            all.filter { !it.enabled }.forEach { source ->
                RimeDictionaryBridge.removeStaged(dir, source)
                if (source.ready) {
                    sources.setReady(source.id, false, source.version, System.currentTimeMillis())
                }
            }
            // schema patch 永远按当前启用集合重写（停用立即生效）
            if (!RimeDictionaryBridge.applySchemaPatch(dir, enabled, currentSchemaOptions())) {
                Log.w(TAG, "schema patch 未就位（存在用户自己的 custom.yaml？），本次不部署")
                return@withContext 0 to enabled.size
            }
            val targets = if (autoOnly) {
                enabled.filter { RimeDictionaryBridge.canAutoDeploy(it) }
            } else {
                enabled
            }
            if (targets.isEmpty()) return@withContext 0 to enabled.size

            val staged = HashMap<Long, File>()
            targets.forEach { source ->
                RimeDictionaryBridge.stageForDeploy(dir, source, imported)
                    ?.let { staged[source.id] = it }
            }
            if (staged.isEmpty()) {
                targets.forEach { source ->
                    sources.setReady(source.id, false, source.version, System.currentTimeMillis())
                }
                Log.w(TAG, "没有可用的数据源，跳过部署")
                return@withContext 0 to enabled.size
            }

            // 记录部署前产物时间：旧 table.bin 还在时不能误判「本次已生成」
            // 而提前删临时词典（异步 worker 还没读就被删，永远建不出新表）
            val stagedSources = targets.filter { staged.containsKey(it.id) }
            val tablesBefore = stagedSources.associate { source ->
                source.id to RimeDictionaryBridge.tableFile(dir, source)
                    .takeIf { it.isFile }?.lastModified()
            }
            // full deploy：schema 变了必须整体重建
            val started = System.currentTimeMillis()
            var deployed = RimeRuntime.deploy(fullCheck = true)
            // ★ 关键：librime 的维护可能是**异步**的（真机实测 deploy 150ms 就返回）。
            // 如果紧接着删掉临时 .dict.yaml，Rime 的 worker 去读时文件已经不在了，
            // 于是永远建不出 table.bin（表现：deploy=true 但 build/ 里什么都没有）。
            // 所以这里先**轮询等产物出现**，超时后再补一次 deploy，最后才清理临时文件。
            var waited = 0L
            while (waited < DEPLOY_WAIT_MS && !allTablesReady(dir, stagedSources, tablesBefore)) {
                RimeDeployCoordinator.heartbeat()
                Thread.sleep(DEPLOY_POLL_MS)
                waited += DEPLOY_POLL_MS
            }
            if (!allTablesReady(dir, stagedSources, tablesBefore)) {
                Log.i(TAG, "首次部署未生成产物（已等 ${waited}ms），补一次 deploy")
                deployed = RimeRuntime.deploy(fullCheck = true) || deployed
                waited = 0L
                while (waited < DEPLOY_WAIT_MS && !allTablesReady(dir, stagedSources, tablesBefore)) {
                    RimeDeployCoordinator.heartbeat()
                    Thread.sleep(DEPLOY_POLL_MS)
                    waited += DEPLOY_POLL_MS
                }
            }
            val cost = System.currentTimeMillis() - started

            var ready = 0
            targets.forEach { source ->
                val table = RimeDictionaryBridge.tableFile(dir, source)
                val ok = deployed && staged.containsKey(source.id) &&
                    table.isFile && table.length() > 0L
                if (ok) ready++
                RimeDictionaryBridge.removeStaged(dir, source)
                sources.setReady(source.id, ok, source.version, System.currentTimeMillis())
                if (ok) {
                    Log.i(TAG, "部署成功：${source.name} table=${table.name}（${table.length()} B）")
                } else {
                    Log.w(
                        TAG,
                        "部署未生效：${source.name} deploy=$deployed table=${table.isFile} " +
                            "（gz 与 build/ 均未改动）",
                    )
                }
            }
            Log.i(
                TAG,
                "部署完成：ready=$ready/${targets.size} 耗时=${cost}ms，临时 .dict.yaml 已清理",
            )
            ready to enabled.size
        }
    }

    /** 长期存储目录：`files/rime/user/imported` */
    fun importedDir(): File? = userDir()?.let { File(it, "imported") }

    /** 所有数据源的 Rime 部署产物（table.bin）是否都已生成 */
    private fun allTablesReady(
        dir: File,
        list: List<DictionarySource>,
        tablesBefore: Map<Long, Long?> = emptyMap(),
    ): Boolean = list.all { source ->
        val table = RimeDictionaryBridge.tableFile(dir, source)
        if (!table.isFile || table.length() <= 0L) return@all false
        // 部署前就存在的旧产物必须被本次部署刷新过才算就绪
        val before = tablesBefore[source.id]
        before == null || table.lastModified() > before
    }

    /** 由名字派生稳定 sourceId（sha256 前 16 位） */
    fun stableSourceId(name: String): String = ClipboardHasher.hash(name.trim()).take(16)

    fun observeSources(): Flow<List<DictionarySource>> =
        sourceDao?.observeAll() ?: kotlinx.coroutines.flow.flowOf(emptyList())

    /**
     * 导入入口：大词库走「文件 + 元信息」，小词表才进 Room。
     * 规模由 [DictionarySourceMigrator.LARGE_IMPORT_THRESHOLD] 决定。
     *
     * 大文件不是整份塞进数据源就完事：数据源是候选词典，承载不了
     * type / enabled。屏蔽词、停用词、固定词、常用语、学习词、多行 / 长词
     * 若直接过滤掉，「导出全部 → 清空 → 导回大文件」就会把它们弄丢，
     * 屏蔽词甚至可能因为数据源里有同词而重新变成候选。所以先按
     * [partitionLargeImport] 分流：普通启用词进数据源，其余进 Room
     * 原样保留类型与启用状态，计数合并汇报。
     */
    suspend fun importIntoStore(
        content: String,
        format: DictionaryFormat,
        defaultType: WordType = WordType.CUSTOM,
        sourceName: String,
    ): ImportResult {
        val parsed = DictionaryCodec.parse(content, format)
        val sourceDao = this.sourceDao
        if (parsed.entries.size <= DictionarySourceMigrator.LARGE_IMPORT_THRESHOLD ||
            sourceDao == null
        ) {
            return importParsed(parsed, defaultType)
        }
        // 本地已停用 / 固定 / 常用语 / 学习词同名词：不能让数据源把它们
        // 绕过本地状态重新变成普通候选，这类词整组走 Room 路径判定
        val protectedWords = dao.all()
            .filter {
                // 屏蔽词必须保护：否则大文件里同词的普通行会绕过屏蔽重新变成候选
                !it.enabled || it.type == WordType.BLOCKED || it.type == WordType.PINNED ||
                    it.type == WordType.PHRASE || it.type == WordType.LEARNED
            }
            .map { it.word }
            .toHashSet()
        val partition = partitionLargeImport(parsed.entries, defaultType, protectedWords)
        val preserved = if (partition.roomEntries.isEmpty()) {
            ImportResult(0, 0, 0)
        } else {
            importParsed(ParseOutcome(partition.roomEntries, failed = 0), defaultType)
        }
        if (partition.sourceEntries.isEmpty()) {
            return ImportResult(
                imported = preserved.imported,
                skipped = preserved.skipped,
                failed = parsed.failed + preserved.failed,
            )
        }
        val source = saveAsSource(
            partition.sourceEntries, format, sourceName, sourceDao, parsed.failed,
        )
        return source.copy(
            imported = preserved.imported,
            skipped = source.skipped + preserved.skipped,
            failed = source.failed + preserved.failed,
        )
    }

    /**
     * 大词库的普通启用词：只写文件 + 一行元信息，**不进 Room**
     * （需要保留 type / enabled 的词已在 [importIntoStore] 分流进 Room）。
     *
     * 写入前再过滤一遍兜底（大词库是候选词典，过滤不严屏蔽词就会变候选）：
     * - 屏蔽词 / 学习词 / 固定词 / 常用语 / 系统词不写；停用词不写
     * - 无编码死词、多行 / 超长词不写、不计数
     * - 同「词 + 编码」重复只写一次，重复数计入 skipped
     * - 编码归一化（ü→v、撇号→空格、去 tab/换行污染），
     *   权重保留浮点 / 百分比原值（相对排序不丢）
     *
     * 保存后规模允许且 Rime 就绪时立即部署接入候选；
     * 否则结果里如实标注尚未接入。同名重导入：内容变了 ready 清零
     * （旧 table 对应旧内容，不能假阳性），enabled 保留用户原设置，
     * 内容没变则 version 不递增（避免无意义的同步重传）。
     */
    private suspend fun saveAsSource(
        sourceEntries: List<ParsedWord>,
        format: DictionaryFormat,
        sourceName: String,
        sources: DictionarySourceDao,
        parseFailed: Int,
    ): ImportResult {
        val dir = importedDir() ?: return ImportResult(0, 0, parseFailed)
        dir.mkdirs()
        val displayName = sourceName.ifBlank { "imported_${System.currentTimeMillis()}" } + ".dict.yaml"

        val tmpPlain = File(dir, "import-${System.nanoTime()}.plain.tmp")
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        var written = 0
        var skipped = 0
        var rejected = 0
        try {
            tmpPlain.bufferedWriter().use { writer ->
                val header = buildString {
                    append("---\n")
                    append("name: ").append(
                        displayName.removeSuffix(".dict.yaml")
                            .replace(Regex("[^A-Za-z0-9_-]"), "_"),
                    ).append('\n')
                    append("version: \"1\"\n")
                    append("sort: by_weight\n")
                    append("use_preset_vocabulary: false\n")
                    append("columns:\n  - text\n  - code\n  - weight\n")
                    append("...\n")
                }
                writer.write(header)
                digest.update(header.toByteArray(Charsets.UTF_8))
                val seen = HashSet<Pair<String, String>>()
                sourceEntries.forEach { entry ->
                    val word = DictionaryCodes.sanitizeWordForLine(entry.word)
                    val code = DictionaryCodes.normalize(entry.code)
                    val type = entry.type
                    if (word.isEmpty() || code.isEmpty() || !entry.enabled ||
                        word.length > DictionaryCodec.MAX_WORD_LENGTH ||
                        entry.word.contains('\n') || entry.word.contains('\r') ||
                        type == WordType.BLOCKED || type == WordType.LEARNED ||
                        type == WordType.PINNED || type == WordType.PHRASE ||
                        type == WordType.SYSTEM
                    ) {
                        rejected++
                        return@forEach
                    }
                    if (!seen.add(word to code)) {
                        skipped++
                        return@forEach
                    }
                    val line = buildString {
                        append(word).append('\t')
                        append(code).append('\t')
                        append(DictionaryCodec.formatWeight(entry.weight)).append('\n')
                    }
                    writer.write(line)
                    digest.update(line.toByteArray(Charsets.UTF_8))
                    written++
                }
            }
        } catch (throwable: Throwable) {
            Log.e(TAG, "写入大词库失败（未入库）", throwable)
            tmpPlain.delete()
            return ImportResult(0, skipped, parseFailed + rejected)
        }

        if (written == 0) {
            tmpPlain.delete()
            return ImportResult(0, skipped, parseFailed + rejected)
        }

        val hash = digest.digest().joinToString(separator = "") { byte -> "%02x".format(byte) }
        val plainBytes = tmpPlain.length()
        // 去重：内容相同就直接复用已有 gz，不再产生第二份物理数据
        val stored = DictionaryStore.writeCompressed(dir, hash, tmpPlain)
        tmpPlain.delete()
        if (stored == null) {
            return ImportResult(0, skipped, parseFailed + rejected)
        }

        // Room 里同一份内容最多一条 source
        val existingByHash = sources.all().firstOrNull { it.hash == hash }
        val existing = existingByHash ?: sources.findBySourceId(stableSourceId(displayName))
        val sameContent = existing != null && existing.hash == hash
        val saved = DictionarySource(
            id = existing?.id ?: 0L,
            sourceId = existing?.sourceId?.ifBlank { stableSourceId(displayName) }
                ?: stableSourceId(displayName),
            name = existing?.name ?: displayName,
            type = DictionarySourceType.IMPORTED,
            path = stored.absolutePath,
            hash = hash,
            entryCount = written,
            sizeBytes = plainBytes,
            // 保留用户对该数据源的启用设置，重导入不擅自启用
            enabled = existing?.enabled ?: true,
            format = format.name,
            version = when {
                existing == null -> 1L
                sameContent -> existing.version
                else -> existing.version + 1L
            },
            // 内容变了旧 table 已不对应新词库，ready 必须清零等重新部署；
            // 内容没变且之前已部署，才保持 ready
            ready = sameContent && existing?.ready == true,
            createdAt = existing?.createdAt ?: System.currentTimeMillis(),
            updatedAt = System.currentTimeMillis(),
        )
        val savedId = sources.upsert(saved)
        Log.i(
            TAG,
            "大型词库已压缩存储：${stored.name}（$written 条，$plainBytes → ${stored.length()} B）",
        )

        // 接入候选：规模允许就立即部署；部署结果如实反映在 ImportResult 里
        val toInstall = saved.copy(id = if (saved.id != 0L) saved.id else savedId)
        // ready 标志还要有 table.bin 实物背书（build 被清过时标志会说谎）
        val tableExists = userDir()?.let { dir ->
            RimeDictionaryBridge.tableFile(dir, saved).let { it.isFile && it.length() > 0L }
        } ?: false
        val ready = when {
            saved.ready && tableExists -> true
            !saved.enabled -> false
            else -> installSourceIntoRime(toInstall)
        }
        return ImportResult(
            imported = 0,
            skipped = skipped,
            failed = parseFailed + rejected,
            sourceName = saved.name,
            sourceEntries = written,
            sourceReady = ready,
            sourceEnabled = saved.enabled,
        )
    }

    // ---------------------------------------------------------------- gz 迁移

    /** 迁移结果（用于日志与设置页提示） */
    data class GzipMigrationReport(
        val migrated: Int = 0,
        val alreadyCompressed: Int = 0,
        val failed: Int = 0,
        val removedLegacyFiles: Int = 0,
        val plainBytes: Long = 0,
        val storedBytes: Long = 0,
    ) {
        val savedBytes: Long get() = (plainBytes - storedBytes).coerceAtLeast(0)
    }

    /**
     * 一次性把旧的长期存储（`.dict.yaml` / 裸 `.dict.txt`）迁移成 `<sha256>.dict.yaml.gz`。
     *
     * 安全铁律：**校验通过才删原文件**。
     * 1. 取「带 YAML 头的完整词典文本」（优先用已生成的 `.dict.yaml`，否则用数据源补头）
     * 2. 算内容 SHA-256 → 压成 `<hash>.dict.yaml.gz`
     * 3. **把 gz 解压回来再算一次 hash**，必须与原内容完全一致
     * 4. 通过后才把 DB 指向 gz，并删除旧文件；任何一步失败都保留原文件
     *
     * 已存在的 gz 直接复用（同内容不会产生第二份）。
     */
    suspend fun migrateToCompressedStore(): GzipMigrationReport {
        val sources = sourceDao ?: return GzipMigrationReport()
        val userDir = userDir() ?: return GzipMigrationReport()
        val dir = importedDir() ?: return GzipMigrationReport()
        return withContext(Dispatchers.IO) {
            var report = GzipMigrationReport()
            var plainTotal = 0L
            var storedTotal = 0L
            val list = sources.allByType(DictionarySourceType.IMPORTED)

            list.forEach { source ->
                if (DictionaryStore.isCompressedStore(source.path) && File(source.path).isFile) {
                    report = report.copy(alreadyCompressed = report.alreadyCompressed + 1)
                    plainTotal += source.sizeBytes
                    storedTotal += File(source.path).length()
                    return@forEach
                }

                val current = File(source.path)
                val legacyYaml = RimeDictionaryBridge.rimeDictFile(userDir, source)
                val legacyFiles = ArrayList<File>()
                val prepared = preparePlainContent(source, current, legacyYaml, dir, legacyFiles)
                if (prepared == null) {
                    Log.w(TAG, "迁移跳过（找不到可用的词典内容）：${source.name}")
                    report = report.copy(failed = report.failed + 1)
                    return@forEach
                }

                val hash = DictionaryStore.hashOf(prepared)
                val plainBytes = prepared.length()
                val stored = DictionaryStore.writeCompressed(dir, hash, prepared)
                // prepared 可能是 legacyYaml 本体：校验通过前绝不能删原文件
                if (prepared.name.endsWith(".plain.tmp")) prepared.delete()
                if (stored == null || !verifyCompressed(stored, hash)) {
                    // 校验失败：什么都不删
                    Log.w(TAG, "迁移校验失败，保留原文件：${source.name}")
                    report = report.copy(failed = report.failed + 1)
                    return@forEach
                }

                sources.updateMeta(
                    id = source.id,
                    sourceId = source.remoteId,
                    hash = hash,
                    entryCount = source.entryCount,
                    sizeBytes = plainBytes,
                    version = source.version,
                    path = stored.absolutePath,
                    updatedAt = System.currentTimeMillis(),
                )
                // 校验通过，才清理旧文件（含旧 .dict.yaml / .bak / 旧命名的 yaml）
                legacyFiles.filter { it.isFile }.forEach { file ->
                    if (file.delete()) report = report.copy(removedLegacyFiles = report.removedLegacyFiles + 1)
                }
                if (current.isFile && !DictionaryStore.isCompressedStore(current.path)) {
                    if (current.delete()) report = report.copy(removedLegacyFiles = report.removedLegacyFiles + 1)
                }
                plainTotal += plainBytes
                storedTotal += stored.length()
                report = report.copy(migrated = report.migrated + 1)
                Log.i(TAG, "已迁移为 gz：${stored.name}（$plainBytes → ${stored.length()} B）")
            }

            // 收尾：删掉无引用的旧命名 yaml 与 .bak（有引用的绝不动）
            val live = sources.allByType(DictionarySourceType.IMPORTED)
            val liveNames = live.map { RimeDictionaryBridge.rimeDictName(it) }.toSet()
            val livePaths = live.map { File(it.path).absolutePath }.toSet()
            dir.listFiles()?.forEach { file ->
                if (!file.isFile) return@forEach
                val name = file.name
                val isLegacyYaml = name.endsWith(".dict.yaml") && name !in liveNames
                val isBackup = name.endsWith(".bak")
                // .plain.tmp 可能是正在进行的导入临时文件，绝不顺手删
                val isUnreferencedSource = !DictionaryStore.isCompressedStore(name) &&
                    file.absolutePath !in livePaths &&
                    name.endsWith(".dict.txt")
                if (isLegacyYaml || isBackup || isUnreferencedSource) {
                    if (file.delete()) {
                        report = report.copy(removedLegacyFiles = report.removedLegacyFiles + 1)
                    }
                }
            }

            report = report.copy(plainBytes = plainTotal, storedBytes = storedTotal)
            if (report.migrated > 0 || report.removedLegacyFiles > 0) {
                Log.i(
                    TAG,
                    "词库压缩迁移完成：迁移 ${report.migrated}，已压缩 ${report.alreadyCompressed}，" +
                        "失败 ${report.failed}，清理旧文件 ${report.removedLegacyFiles}，" +
                        "体积 $plainTotal → $storedTotal",
                )
            }
            report
        }
    }

    /** 准备一份「带 YAML 头的完整词典文本」临时文件（临时文件由调用方删除） */
    private fun preparePlainContent(
        source: DictionarySource,
        current: File,
        legacyYaml: File,
        dir: File,
        legacyFiles: MutableList<File>,
    ): File? {
        // 1) 已生成的 .dict.yaml 就是最终内容（带头），直接用
        if (legacyYaml.isFile) {
            legacyFiles += legacyYaml
            legacyFiles += File(legacyYaml.absolutePath + ".bak")
            return legacyYaml
        }
        // 2) 旧的数据源（裸 词条\t编码\t词频）→ 补上 YAML 头
        if (!current.isFile) return null
        if (DictionaryStore.isCompressedStore(current.path)) return null
        val tmp = File(dir, "migrate-${source.id}.plain.tmp")
        return try {
            tmp.bufferedWriter().use { writer ->
                val header = buildString {
                    append("---\n")
                    append("name: ").append(RimeDictionaryBridge.baseName(source)).append('\n')
                    append("version: \"").append(source.version).append("\"\n")
                    append("sort: by_weight\n")
                    append("use_preset_vocabulary: false\n")
                    append("columns:\n  - text\n  - code\n  - weight\n")
                    append("...\n")
                }
                writer.write(header)
                current.bufferedReader().useLines { lines ->
                    lines.forEach { line -> if (line.isNotBlank()) { writer.write(line); writer.write("\n") } }
                }
            }
            legacyFiles += current
            tmp
        } catch (throwable: Throwable) {
            Log.e(TAG, "准备迁移内容失败：${throwable.message}", throwable)
            tmp.delete()
            null
        }
    }

    /** 解压回来重新算 hash，必须与期望一致 */
    private fun verifyCompressed(file: File, expectedHash: String): Boolean =
        DictionaryStore.hashOfCompressed(file)?.equals(expectedHash, ignoreCase = true) == true

    // ---------------------------------------------------------------- 与 librime 联动

    /**
     * 把「自定义词 / 固定词 / 常用语」同步到 Rime 的 custom_phrase
     * （标准 Rime 机制，输入时优先出现）。
     *
     * enabled 决定是否写入；frequency 写成 custom_phrase 的权重列，
     * 固定词在此基础上再抬一档 —— 两个字段都真的影响候选排序，
     * 不是只存不用。同词多编码逐个写行。
     * @return 实际写入的「词 + 编码」条数（不含简拼别名行）
     */
    suspend fun syncCustomPhrasesToRime(): Int {
        val file = userDir()?.let { File(it, "${RimeRuntime.CUSTOM_PHRASE_DICT}.txt") } ?: return 0
        val types = WordType.entries.filter { it.syncedToRime }
        val entries = types.flatMap { dao.byType(it) }
        val built = buildCustomPhraseLines(entries)
        if (built.skippedMultiline > 0) {
            Log.i(TAG, "换行词条不写入 custom_phrase：${built.skippedMultiline} 条（改由 Board 候选层上屏）")
        }
        val content = if (built.lines.isEmpty()) {
            ""
        } else {
            built.lines.joinToString("\n", postfix = "\n")
        }
        return try {
            val cooling = RimeDeployCoordinator.externalDeployCooldownActive()
            // 写文件也在部署串行锁内：并发同步不互写同一文件，
            // 部署读 custom_phrase 时不会读到写一半的内容。
            // 冷却期只写文件不关门不重启会话，避免自动同步逐次触发部署；
            // 文件已落盘，下次部署 / 重启会话时生效
            RimeDeployCoordinator.withDeploy(gate = !cooling) {
                file.parentFile?.mkdirs()
                RimeDictionaryBridge.writeTextAtomic(file, content)
                if (cooling) {
                    Log.i(TAG, "外部部署冷却中，自定义短语已写文件待生效")
                } else {
                    // 让新的自定义短语在当前会话生效（restartSession 关会话
                    // 清组词时按键排队不丢；已在部署内重入直执不自锁）
                    RimeRuntime.restartSession()
                }
            }
            // 同时通知当前活跃的输入法刷新 Board 侧的内存映射（数字自定义编码等）：
            // 「设置页改完 → 回到原输入框」即可生效，不必重新进入输入法会话。
            // 没有活跃输入法时为空操作，不会抛异常。
            DictionaryChangeNotifier.notifyChanged()
            built.primaryCount
        } catch (throwable: Throwable) {
            if (throwable is CancellationException) throw throwable
            Log.e(TAG, "同步自定义短语失败", throwable)
            0
        }
    }

    /** custom_phrase 行构建结果（[primaryCount] 不含简拼别名） */
    data class CustomPhraseLines(
        val lines: List<String>,
        val primaryCount: Int,
        val skippedMultiline: Int,
    )

    /**
     * 把学习词写回 librime 用户词典（全部 userdb，见 [RimeRuntime.importUserDict]）。
     * [tombstone] 为 true 时写负次数：停用 / 删除的学习词不参与候选。
     */
    private suspend fun importLearnedIntoRime(
        entries: List<DictionaryEntry>,
        tombstone: Boolean,
    ) {
        val dir = userDir() ?: return
        val tmp = File(dir, LEARNED_IMPORT_FILE + "." + System.nanoTime())
        try {
            val lines = entries.flatMap { entry ->
                entry.codes.map { code ->
                    val count = if (tombstone) {
                        -maxOf(1, kotlin.math.abs(entry.frequency))
                    } else {
                        maxOf(0, entry.frequency)
                    }
                    "${DictionaryCodes.sanitizeWordForLine(entry.word)}\t$code\t$count"
                }
            }
            if (lines.isEmpty()) return
            tmp.writeText(lines.joinToString(separator = "\n", postfix = "\n"))
            val count = RimeRuntime.importUserDict(tmp)
            Log.i(TAG, "写回 librime 学习记录：${lines.size} 条（返回 $count，墓碑=$tombstone）")
        } catch (throwable: Throwable) {
            if (throwable is CancellationException) throw throwable
            Log.e(TAG, "写回 librime 学习记录失败", throwable)
        } finally {
            tmp.delete()
        }
    }

    /**
     * 从 librime 的用户词典（全部 userdb 合并导出）刷新学习词镜像。
     *
     * - 墓碑（负次数）与无编码记录不进镜像
     * - 同词多编码合并成一行，词频取最大
     * - 本地停用的学习词保留停用状态（刷新不把它悄悄启用）
     * - 与用户词同名的学习记录不吞用户词行（镜像跳过该词）
     * @return 镜像中的「词 + 编码」对数
     */
    suspend fun refreshLearnedFromRime(): Int {
        // 顺手清掉旧版本写入的英文种子词，避免污染统计（每个进程只做一次）
        removeLegacySeededWordsOnce()
        val dir = userDir() ?: return countByType(WordType.LEARNED)
        val tmp = File(dir, LEARNED_EXPORT_FILE + "." + System.nanoTime())
        val count = RimeRuntime.exportUserDict(tmp)
        if (count < 0) {
            // Rime 还没初始化（例如只打开了设置页）：保留上一次的镜像，不要清空
            tmp.delete()
            return countByType(WordType.LEARNED)
        }
        if (!tmp.exists()) {
            // 导出声称成功却没文件 = 导出失败：保留上一次镜像，不要清空
            return countByType(WordType.LEARNED)
        }
        val text = runCatching { tmp.readText() }.getOrNull()
        tmp.delete()
        if (text == null) return countByType(WordType.LEARNED)

        val outcome = DictionaryCodec.parseRimeUserDict(text)
        val byWord = LinkedHashMap<String, MutableList<ParsedWord>>()
        outcome.entries
            .filter { it.frequency >= 0 && !it.code.isNullOrEmpty() }
            .forEach { byWord.getOrPut(it.word) { ArrayList() } += it }

        val previousDisabled = dao.byType(WordType.LEARNED)
            .filter { !it.enabled }
            .associateBy { it.word }
        val nonLearnedWords = dao.all()
            .filter { it.type != WordType.LEARNED }
            .map { it.word }
            .toHashSet()

        val entries = byWord.entries
            .filter { (word, _) -> word !in nonLearnedWords }
            .map { (word, parsedList) ->
                DictionaryEntry(
                    word = word,
                    code = DictionaryCodes.join(parsedList.mapNotNull { it.code }),
                    frequency = parsedList.maxOf { it.frequency },
                    enabled = word !in previousDisabled,
                    type = WordType.LEARNED,
                    source = SOURCE_RIME,
                )
            }
        // 停用且已不在 userdb 里的学习词：保留行（用户显式停用的记录不被刷新吞掉）
        val retainedDisabled = previousDisabled.values
            .filter { it.word !in byWord && it.word !in nonLearnedWords }
        dao.deleteByType(WordType.LEARNED)
        val toInsert = entries + retainedDisabled.map { it.copy(id = 0L) }
        var insertedPairs = 0
        if (toInsert.isNotEmpty()) {
            val ids = dao.insertAll(toInsert)
            toInsert.forEachIndexed { index, entry ->
                if (ids.getOrNull(index)?.let { it > 0L } == true) {
                    insertedPairs += entry.effectivePairCount
                }
            }
        }
        Log.i(TAG, "同步学习记录：$insertedPairs 条（导出返回 $count）")
        return insertedPairs
    }

    /**
     * 清空学习记录：删除全部 userdb + 本地镜像，并落词级墓碑，
     * 否则下次学习词同步会把对端的记录整份复活回来。
     */
    suspend fun clearLearned(): Boolean {
        // 清空前先导出词表落墓碑（导出失败时至少清本地，不阻塞）
        val dir = userDir()
        if (dir != null) {
            val tmp = File(dir, LEARNED_EXPORT_FILE + "." + System.nanoTime())
            val exported = runCatching { RimeRuntime.exportUserDict(tmp) }.getOrDefault(-1)
            if (exported < 0) {
                // 拿不到词表就落不了墓碑：此时清空只会让同步把学习词整份复活，
                // 如实失败而不是假装清干净
                tmp.delete()
                return false
            }
            if (tmp.exists()) {
                val text = runCatching { tmp.readText() }.getOrNull()
                if (text == null) {
                    tmp.delete()
                    return false
                }
                val words = DictionaryCodec.parseRimeUserDict(text)
                    .entries.filter { it.frequency >= 0 }.map { it.word }.distinct()
                if (words.isNotEmpty()) learnedDecay?.forget(words)
            }
            tmp.delete()
        }
        val cleared = RimeRuntime.clearUserLearning(dir)
        dao.deleteByType(WordType.LEARNED)
        return cleared
    }

    /** 把学习记录导出成 Rime 用户词典文本（全部 userdb 合并，可直接再导入回去） */
    suspend fun exportLearnedAsRimeFile(destination: File): Int =
        RimeRuntime.exportUserDict(destination)

    /** 从 Rime 用户词典文本导入学习记录（写入全部 userdb） */
    suspend fun importLearnedFromRimeFile(source: File): Int =
        RimeRuntime.importUserDict(source)

    // ---------------------------------------------------------------- 维护

    /** 旧版本写入的英文种子词不属于「我的词库」，清理掉以免污染统计 */
    suspend fun removeLegacySeededWords(): Int {
        legacyCleaned = true
        return dao.deleteBySource(SOURCE_SEEDED)
    }

    /** 每个进程只清理一次（设置页可能在输入法服务之前打开） */
    private suspend fun removeLegacySeededWordsOnce(): Int {
        if (legacyCleaned) return 0
        return removeLegacySeededWords()
    }

    companion object {
        private const val TAG = "BoardDict"
        private const val LEARNED_EXPORT_FILE = "board_learned_export.txt"
        private const val LEARNED_IMPORT_FILE = "board_learned_import.txt"
        const val DEFAULT_LIMIT = 500
        const val SOURCE_LOCAL = "local"
        const val SOURCE_IMPORTED = "imported"
        const val SOURCE_RIME = "rime"
        const val SOURCE_SEEDED = "seeded"
        const val SOURCE_SYNCED = "synced"

        /** 单次合并允许的最大记录数：超出基本可以断定同步文件异常 */
        const val MAX_MERGE_RECORDS = 5_000

        /** 纯数字 code 的严格匹配（去掉空格后） */
        private val NUMERIC_CODE = Regex("^[0-9]+$")

        /** 大文件分流结果：进数据源的普通词 / 进 Room 保留语义的词 */
        data class LargeImportPartition(
            val sourceEntries: List<ParsedWord>,
            val roomEntries: List<ParsedWord>,
        )

        /**
         * 纯函数：大文件导入分流。
         *
         * 数据源（Rime 候选词典）只能承载「启用 + 有编码 + 单行短词」的
         * 普通词（CUSTOM / IMPORTED / 无类型取 [defaultType] 后同理）；
         * 其余一律进 Room 保留 type / enabled，绝不静默丢弃：
         * 屏蔽词、停用词、固定词、常用语、学习词、多行词、>64 字长词、
         * 无编码词（Room 路径会按死词计数拒绝，屏蔽词无编码有效）。
         *
         * 同词在文件里自相矛盾（类型 / 启用不同）时整组进 Room 判定，
         * 不让其中一行先进数据源变成候选、另一行屏蔽/停用却落空；
         * [protectedWords]（本地已停用 / 固定 / 常用语 / 学习词）同理整组进 Room。
         */
        fun partitionLargeImport(
            entries: List<ParsedWord>,
            defaultType: WordType,
            protectedWords: Set<String> = emptySet(),
        ): LargeImportPartition {
            fun effectiveType(entry: ParsedWord): WordType = entry.type ?: defaultType
            val contradictory = entries
                .groupBy { DictionaryCodes.sanitizeWord(it.word) }
                .filterValues { group ->
                    group.map { effectiveType(it) to it.enabled }.distinct().size > 1
                }
                .keys
            val source = ArrayList<ParsedWord>()
            val room = ArrayList<ParsedWord>()
            entries.forEach { entry ->
                val word = DictionaryCodes.sanitizeWord(entry.word)
                val type = effectiveType(entry)
                val sourceEligible = word.isNotEmpty() &&
                    word.length <= DictionaryCodec.MAX_WORD_LENGTH &&
                    !word.contains('\n') && !word.contains('\r') &&
                    entry.enabled &&
                    DictionaryCodes.normalize(entry.code).isNotEmpty() &&
                    (type == WordType.CUSTOM || type == WordType.IMPORTED) &&
                    word !in contradictory &&
                    word !in protectedWords
                if (sourceEligible) source += entry else room += entry
            }
            return LargeImportPartition(source, room)
        }

        /**
         * 纯函数：把词条集合筛选/归并为「纯数字 code → 词条列表」。
         *
         * - 只保留 enabled、非墓碑、word 非空、code（去掉空格后）严格为纯数字的条目；
         * - code 归一化与 [syncCustomPhrasesToRime] 一致（去掉空格），保证与 Rime 看到的一致；
         * - 同 code 多词全部保留，顺序沿用传入顺序（稳定）。
         */
        fun buildNumericCodeMap(entries: List<DictionaryEntry>): Map<String, List<String>> {
            val result = LinkedHashMap<String, MutableList<String>>()
            entries.forEach { entry ->
                if (!entry.enabled || entry.isDeleted) return@forEach
                val word = entry.word
                if (word.isBlank()) return@forEach
                // 同词多编码逐个展开（数字编码与拼音编码可以共存于一行）
                entry.codes.forEach { rawCode ->
                    val code = rawCode.replace(" ", "")
                    if (!NUMERIC_CODE.matches(code)) return@forEach
                    val list = result.getOrPut(code) { ArrayList() }
                    if (word !in list) list.add(word)
                }
            }
            return result
        }

        /**
         * 纯函数：词条 → custom_phrase 行（`词条\t编码\t权重`）。
         *
         * - 只写 enabled、非墓碑、有编码的自定义 / 固定 / 常用语
         * - 编码去空格（custom_phrase 按输入串前缀匹配，用户敲的是连写）
         * - 权重 = 1 + frequency，固定词再 ×10；简拼别名权重减半，
         *   保证同词精确编码排在简拼前面、词频高的排在词频低的前面
         * - 换行词条跳过（Board 候选层直接上屏），tab 污染清洗掉
         */
        fun buildCustomPhraseLines(entries: List<DictionaryEntry>): DictionaryRepository.CustomPhraseLines {
            val lines = ArrayList<String>()
            val seen = HashSet<String>()
            var primary = 0
            var skippedMultiline = 0
            entries
                .filter {
                    it.enabled && !it.isDeleted && it.word.isNotBlank() &&
                        it.type.syncedToRime && it.codes.isNotEmpty()
                }
                .forEach { entry ->
                    if (entry.word.contains('\n') || entry.word.contains('\r')) {
                        skippedMultiline++
                        return@forEach
                    }
                    val word = DictionaryCodes.sanitizeWordForLine(entry.word)
                    if (word.isEmpty()) return@forEach
                    val baseWeight = (1 + entry.frequency.coerceIn(0, 1_000_000)) *
                        if (entry.type == WordType.PINNED) 10 else 1
                    entry.codes.forEach { rawCode ->
                        val code = CustomWordCodes.normalize(rawCode)
                        if (code.isEmpty()) return@forEach
                        if (seen.add("$word\t$code")) {
                            lines += "$word\t$code\t$baseWeight"
                            primary++
                        }
                        // 简拼别名：bjdx 也能打出「北京大学」（Rime 本身不做简拼转换）
                        val initials = CustomWordCodes.initials(code)
                        if (initials.isNotEmpty() && initials != code &&
                            seen.add("$word\t$initials")
                        ) {
                            lines += "$word\t$initials\t${maxOf(1, baseWeight / 2)}"
                        }
                    }
                }
            return DictionaryRepository.CustomPhraseLines(lines, primary, skippedMultiline)
        }

        /**
         * 纯函数：custom_phrase 行（`词条\t编码\t权重`）→「词 + 编码」表。
         * 词面已清洗、无 tab，权重列丢弃；畸形行跳过不抛异常。
         */
        fun parseCustomPhraseLines(lines: List<String>): List<CustomWord> =
            lines.mapNotNull { line ->
                val parts = line.split('\t')
                if (parts.size < 2) return@mapNotNull null
                val word = parts[0]
                val code = CustomWordCodes.normalize(parts[1])
                if (word.isEmpty() || code.isEmpty()) null
                else CustomWord(word = word, code = code)
            }

        /** 部署后等产物的总时长 / 轮询间隔（librime 维护是异步的，必须等产物出现） */
        private const val DEPLOY_WAIT_MS = 120_000L
        private const val DEPLOY_POLL_MS = 1_500L

        /** 参与同步的类型（学习词单独走 librime 用户词典合并） */
        val SYNC_TYPES = listOf(
            WordType.CUSTOM,
            WordType.PINNED,
            WordType.BLOCKED,
            WordType.PHRASE,
        )
    }
}
