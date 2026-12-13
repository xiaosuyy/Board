package com.board.ime.dictionary

import com.board.ime.database.dao.DictionaryDao
import com.board.ime.database.dao.DictionarySourceDao
import com.board.ime.database.entity.DictionaryEntry
import com.board.ime.sync.SyncWordRecord
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 词库仓库：同词多编码、墓碑重添加、编辑撞词、导入闭环与计数、
 * enabled / frequency 生效、同步合并收拢多编码。
 * 用内存假 DAO 模拟 Room 的 word 唯一索引（IGNORE 返回 -1）。
 */
class DictionaryRepositoryTest {

    private class FakeDao : DictionaryDao {
        val rows = LinkedHashMap<Long, DictionaryEntry>()
        private var nextId = 1L

        private fun alive() = rows.values.filter { !it.isDeleted }

        override fun observeAll(limit: Int): Flow<List<DictionaryEntry>> =
            flowOf(alive().take(limit))

        override fun observeByType(type: WordType, limit: Int): Flow<List<DictionaryEntry>> =
            flowOf(alive().filter { it.type == type }.take(limit))

        override fun observeTop(limit: Int): Flow<List<DictionaryEntry>> =
            flowOf(alive().filter { it.enabled }.take(limit))

        override suspend fun suggestByPrefix(prefix: String, limit: Int) =
            alive().filter { it.enabled && it.word.startsWith(prefix) }.take(limit)

        override suspend fun findByWord(word: String) =
            alive().firstOrNull { it.word == word }

        override suspend fun findByWordAny(word: String) =
            rows.values.filter { it.word == word }.maxByOrNull { it.updatedAt }

        override suspend fun findById(id: Long) = rows[id]
        override suspend fun allWords() = alive().map { it.word }
        override suspend fun wordsByType(type: WordType) =
            alive().filter { it.type == type }.map { it.word }

        override suspend fun byType(type: WordType) =
            alive().filter { it.type == type }.sortedBy { it.word }

        override suspend fun all() = alive().sortedWith(compareBy({ it.type }, { it.word }))
        override suspend fun count() = alive().size
        override suspend fun countByType(type: WordType) = alive().count { it.type == type }
        override suspend fun exportAll(types: List<WordType>) =
            rows.values.filter { it.type in types && it.source != "imported" }
                .sortedBy { it.word }

        override suspend fun bySource(source: String) =
            rows.values.filter { it.source == source }

        override suspend fun bySourcePaged(source: String, limit: Int, offset: Int) =
            bySource(source).drop(offset).take(limit)

        override suspend fun countBySource(source: String) =
            rows.values.count { it.source == source }

        override suspend fun insertAll(entries: List<DictionaryEntry>): List<Long> =
            entries.map { insert(it) }

        override suspend fun insert(entry: DictionaryEntry): Long {
            if (rows.values.any { it.word == entry.word }) return -1L
            val id = if (entry.id != 0L) entry.id else nextId++
            rows[id] = entry.copy(id = id)
            return id
        }

        override suspend fun upsert(entry: DictionaryEntry): Long {
            rows.values.firstOrNull { it.word == entry.word }?.let { rows.remove(it.id) }
            return insert(entry)
        }

        override suspend fun delete(entry: DictionaryEntry) {
            rows.remove(entry.id)
        }

        override suspend fun deleteById(id: Long): Int =
            if (rows.remove(id) != null) 1 else 0

        override suspend fun deleteByType(type: WordType): Int {
            val ids = rows.values.filter { it.type == type }.map { it.id }
            ids.forEach { rows.remove(it) }
            return ids.size
        }

        override suspend fun deleteBySource(source: String): Int {
            val ids = rows.values.filter { it.source == source }.map { it.id }
            ids.forEach { rows.remove(it) }
            return ids.size
        }

        override suspend fun updateFields(
            id: Long,
            word: String,
            code: String?,
            frequency: Int,
            type: WordType,
            enabled: Boolean,
            updatedAt: Long,
        ) {
            val existing = rows[id] ?: return
            check(rows.values.none { it.id != id && it.word == word }) {
                "UNIQUE constraint failed: dictionary_entry.word"
            }
            rows[id] = existing.copy(
                word = word,
                code = code,
                frequency = frequency,
                type = type,
                enabled = enabled,
                updatedAt = updatedAt,
            )
        }

        override suspend fun markDeleted(id: Long, deletedAt: Long, updatedAt: Long) {
            rows[id]?.let {
                rows[id] = it.copy(isDeleted = true, deletedAt = deletedAt, updatedAt = updatedAt)
            }
        }

        override suspend fun updateFromSync(
            id: Long,
            code: String?,
            frequency: Int,
            type: WordType,
            enabled: Boolean,
            isDeleted: Boolean,
            deletedAt: Long?,
            source: String,
            sourceDeviceId: String?,
            updatedAt: Long,
        ) {
            rows[id]?.let {
                rows[id] = it.copy(
                    code = code,
                    frequency = frequency,
                    type = type,
                    enabled = enabled,
                    isDeleted = isDeleted,
                    deletedAt = deletedAt,
                    source = source,
                    sourceDeviceId = sourceDeviceId,
                    updatedAt = updatedAt,
                )
            }
        }

        override suspend fun increaseFrequency(word: String, updatedAt: Long) {
            rows.values.firstOrNull { it.word == word }?.let {
                rows[it.id] = it.copy(frequency = it.frequency + 1, updatedAt = updatedAt)
            }
        }
    }

    private class FakeSourceDao : DictionarySourceDao {
        val sources = ArrayList<DictionarySource>()
        override fun observeAll(): Flow<List<DictionarySource>> = flowOf(sources)
        override suspend fun all() = sources.toList()
        override suspend fun count() = sources.size
        override suspend fun countByType(type: DictionarySourceType) =
            sources.count { it.type == type }
        override suspend fun findById(id: Long) = sources.firstOrNull { it.id == id }
        override suspend fun findByName(name: String) = sources.firstOrNull { it.name == name }
        override suspend fun findBySourceId(sourceId: String) =
            sources.firstOrNull { it.sourceId == sourceId }
        override suspend fun allByType(type: DictionarySourceType) =
            sources.filter { it.type == type }
        override suspend fun upsert(source: DictionarySource): Long {
            sources.removeAll { it.id == source.id && source.id != 0L }
            sources += source
            return source.id
        }
        override suspend fun deleteById(id: Long) =
            if (sources.removeAll { it.id == id }) 1 else 0
        override suspend fun setEnabled(id: Long, enabled: Boolean, updatedAt: Long) = Unit
        override suspend fun setReady(id: Long, ready: Boolean, version: Long, updatedAt: Long) =
            Unit
        override suspend fun updateMeta(
            id: Long, sourceId: String, hash: String, entryCount: Int,
            sizeBytes: Long, version: Long, path: String, updatedAt: Long,
        ) = Unit
    }

    private fun repo() = DictionaryRepository(FakeDao())

    @Test
    fun `same word second code is merged not swallowed`() = runBlocking {
        val repository = repo()
        assertTrue(repository.addWord("行", "xing"))
        assertTrue("多音字第二个编码应并入", repository.addWord("行", "hang"))
        assertFalse("同词同编码重复应拒绝", repository.addWord("行", "xing"))
        val entry = repository.findByWord("行")!!
        assertEquals(listOf("xing", "hang"), entry.codes)
        assertEquals(2, repository.countByType(WordType.CUSTOM))
    }

    @Test
    fun `tombstone word can be re-added`() = runBlocking {
        val repository = repo()
        assertTrue(repository.addWord("旧词", "jiu ci"))
        repository.delete(repository.findByWord("旧词")!!)
        assertEquals(null, repository.findByWord("旧词"))
        assertTrue("墓碑重添加应复活", repository.addWord("旧词", "jiu ci", frequency = 5))
        val revived = repository.findByWord("旧词")!!
        assertFalse(revived.isDeleted)
        assertEquals(5, revived.frequency)
    }

    @Test
    fun `edit clashing with existing word fails without crash`() = runBlocking {
        val repository = repo()
        repository.addWord("甲词", "jia ci")
        repository.addWord("乙词", "yi ci")
        val yi = repository.findByWord("乙词")!!
        assertFalse(
            repository.updateWord(yi.id, "甲词", "jia ci", 0, WordType.CUSTOM, true),
        )
        // 改名撞墓碑：清墓碑后成功
        repository.delete(repository.findByWord("甲词")!!)
        assertTrue(
            repository.updateWord(yi.id, "甲词", "jia ci", 0, WordType.CUSTOM, true),
        )
        assertEquals("甲词", repository.findByWord("甲词")?.word)
    }

    @Test
    fun `import keeps blocked learned disabled and counts honestly`() = runBlocking {
        val repository = repo()
        val content = buildString {
            append("自定义\tzi ding yi\t3\tCUSTOM\t1\n")
            append("屏蔽词\tping bi ci\t0\tBLOCKED\t1\n")
            append("停用屏蔽\t\t0\tBLOCKED\t0\n")
            append("学习词\txue xi ci\t9\tLEARNED\t1\n")
            append("停用词\tting yong ci\t0\tCUSTOM\t0\n")
            append("死词\t\t0\tCUSTOM\t1\n")
            append("系统词\txi tong ci\t0\tSYSTEM\t1\n")
            append("行\txing\t0\tCUSTOM\t1\n")
            append("行\thang\t0\tCUSTOM\t1\n")
            append("行\txing\t0\tCUSTOM\t1\n")
        }
        val result = repository.import(content, DictionaryFormat.TXT, WordType.CUSTOM)
        // 自定义1 + 屏蔽1 + 停用屏蔽1 + 学习1 + 停用1 + 行2 = 7
        assertEquals(7, result.imported)
        assertEquals(1, result.skipped)
        assertEquals(2, result.failed) // 死词 + 系统词
        assertEquals(WordType.BLOCKED, repository.findByWord("屏蔽词")?.type)
        assertEquals(false, repository.findByWord("停用词")?.enabled)
        assertEquals(listOf("xing", "hang"), repository.findByWord("行")?.codes)
        // 屏蔽词 enabled 才生效；停用的屏蔽词不屏蔽
        assertEquals(setOf("屏蔽词"), repository.blockedWords())
        // 无编码死词不计数
        assertEquals(0, repository.countByType(WordType.SYSTEM))
    }

    @Test
    fun `import does not silently convert blocked word to candidate`() = runBlocking {
        val repository = repo()
        repository.addWord("坏词", "huai ci", WordType.BLOCKED)
        val result = repository.import(
            "坏词\thuai ci\t0\tCUSTOM\t1\n",
            DictionaryFormat.TXT,
            WordType.CUSTOM,
        )
        assertEquals(0, result.imported)
        assertEquals(WordType.BLOCKED, repository.findByWord("坏词")?.type)
    }

    @Test
    fun `export count matches serialized rows`() = runBlocking {
        val repository = repo()
        repository.addWord("行", "xing")
        repository.addWord("行", "hang")
        repository.addWord("屏蔽词", "ping bi ci", WordType.BLOCKED)
        repository.addWord("死词", null)
        assertEquals(3, repository.exportCount(ExportScope.ALL, DictionaryFormat.TXT))
        assertEquals(2, repository.exportCount(ExportScope.ALL, DictionaryFormat.RIME_DICT))
        val exported = repository.export(ExportScope.ALL, DictionaryFormat.TXT)
        assertEquals(
            3,
            DictionaryCodec.parse(exported, DictionaryFormat.TXT).entries.size,
        )
    }

    @Test
    fun `merge records collects multi code and removes tombstoned code`() = runBlocking {
        val repository = repo()
        repository.addWord("行", "xing")
        val now = System.currentTimeMillis()
        val touched = repository.mergeRecords(
            listOf(
                SyncWordRecord("行", "hang", type = "CUSTOM", updatedAt = now),
                SyncWordRecord("行", "xing", type = "CUSTOM", deleted = true, updatedAt = now),
            ),
        )
        assertTrue(touched > 0)
        assertEquals(listOf("hang"), repository.findByWord("行")?.codes)
    }

    @Test
    fun `custom phrase lines respect enabled frequency and pinned`() {
        val entries = listOf(
            DictionaryEntry(word = "低频", code = "di pin", frequency = 1),
            DictionaryEntry(word = "高频", code = "gao pin", frequency = 50),
            DictionaryEntry(word = "停用", code = "ting yong", enabled = false),
            DictionaryEntry(
                word = "固定",
                code = "gu ding",
                frequency = 1,
                type = WordType.PINNED,
            ),
            DictionaryEntry(word = "屏蔽", code = "ping bi", type = WordType.BLOCKED),
            DictionaryEntry(word = "行", code = "xing | hang"),
        )
        val built = DictionaryRepository.buildCustomPhraseLines(entries)
        assertEquals(5, built.primaryCount) // 低频/高频/固定/行×2
        assertTrue(built.lines.none { it.startsWith("停用") })
        assertTrue(built.lines.none { it.startsWith("屏蔽") })
        fun weightOf(word: String) = built.lines
            .first { it.startsWith("$word\t") }
            .split('\t')[2].toInt()
        assertTrue("词频应影响权重", weightOf("高频") > weightOf("低频"))
        assertTrue("固定词应抬档", weightOf("固定") > weightOf("低频"))
        assertTrue(built.lines.any { it.startsWith("行\txing\t") })
        assertTrue(built.lines.any { it.startsWith("行\thang\t") })
    }

    @Test
    fun `large import partition keeps blocked disabled pinned learned multiline in room`() {
        fun parsed(
            word: String,
            type: WordType?,
            enabled: Boolean = true,
            code: String? = "ci",
        ) = ParsedWord(word, code, 0, type, enabled)
        val entries = listOf(
            parsed("普通词", WordType.CUSTOM),
            parsed("无类型词", null),
            parsed("导入词", WordType.IMPORTED),
            parsed("屏蔽词", WordType.BLOCKED),
            parsed("无码屏蔽", WordType.BLOCKED, code = null),
            parsed("停用词", WordType.CUSTOM, enabled = false),
            parsed("固定词", WordType.PINNED),
            parsed("常用语", WordType.PHRASE),
            parsed("学习词", WordType.LEARNED),
            parsed("第一行\n第二行", WordType.CUSTOM),
            parsed("长".repeat(100), WordType.CUSTOM),
            // 同词自相矛盾：整组进 Room，不让启用行先进数据源变候选
            parsed("矛盾词", WordType.CUSTOM),
            parsed("矛盾词", WordType.BLOCKED),
            // 本地已停用的同名词：整组进 Room
            parsed("本地停用", WordType.CUSTOM),
        )
        val partition = DictionaryRepository.partitionLargeImport(
            entries, WordType.CUSTOM, protectedWords = setOf("本地停用"),
        )
        assertEquals(
            listOf("普通词", "无类型词", "导入词"),
            partition.sourceEntries.map { it.word },
        )
        assertEquals(entries.size - 3, partition.roomEntries.size)
        // 默认类型是屏蔽时，无类型词也不能进数据源
        val blockedDefault = DictionaryRepository.partitionLargeImport(
            listOf(parsed("无类型词", null)), WordType.BLOCKED,
        )
        assertEquals(0, blockedDefault.sourceEntries.size)
        assertEquals(1, blockedDefault.roomEntries.size)
    }

    @Test
    fun `import over 2000 preserves blocked disabled and pinned in room`() = runBlocking {
        val repository = DictionaryRepository(FakeDao(), sourceDao = FakeSourceDao())
        val content = buildString {
            repeat(2_001) { append("词$it\tci$it\t1\tCUSTOM\t1\n") }
            append("屏蔽词\tping bi ci\t0\tBLOCKED\t1\n")
            append("停用词\tting yong ci\t0\tCUSTOM\t0\n")
            append("固定词\tgu ding ci\t0\tPINNED\t1\n")
        }
        // 无 Context 时数据源目录不可用（source 保存失败），
        // 但保留进 Room 的屏蔽 / 停用 / 固定词不能跟着一起丢
        val result = repository.importIntoStore(
            content, DictionaryFormat.TXT, WordType.CUSTOM, sourceName = "big",
        )
        assertEquals(3, result.imported)
        assertEquals(WordType.BLOCKED, repository.findByWord("屏蔽词")?.type)
        assertEquals(setOf("屏蔽词"), repository.blockedWords())
        assertEquals(false, repository.findByWord("停用词")?.enabled)
        assertEquals(WordType.PINNED, repository.findByWord("固定词")?.type)
        // 普通词走数据源，不灌 Room
        assertEquals(null, repository.findByWord("词0"))
    }

    @Test
    fun `add word rejects overlong but keeps multiline phrase`() = runBlocking {
        val repository = repo()
        assertFalse(
            repository.addWord(
                "长".repeat(DictionaryCodec.MAX_PHRASE_LENGTH + 1), "chang",
            ),
        )
        assertTrue(repository.addWord("第一行\n第二行", "di zhi", WordType.PHRASE))
        assertEquals(
            listOf("di zhi"),
            repository.multilineCustomWords().map { it.code },
        )
        // 编辑器保存常用语不静默改成自定义词
        assertEquals(
            WordType.PHRASE,
            WordType.editorResultType(WordType.PHRASE, WordType.CUSTOM),
        )
        assertEquals(
            WordType.PINNED,
            WordType.editorResultType(WordType.CUSTOM, WordType.PINNED),
        )
        assertEquals(
            WordType.CUSTOM,
            WordType.editorResultType(null, WordType.CUSTOM),
        )
    }

    @Test
    fun `numeric map expands multi code rows`() {
        val entries = listOf(
            DictionaryEntry(word = "号码", code = "15823 | hao ma"),
            DictionaryEntry(word = "停用号", code = "10086", enabled = false),
        )
        val map = DictionaryRepository.buildNumericCodeMap(entries)
        assertEquals(listOf("号码"), map["15823"])
        assertEquals(null, map["10086"])
    }
}
