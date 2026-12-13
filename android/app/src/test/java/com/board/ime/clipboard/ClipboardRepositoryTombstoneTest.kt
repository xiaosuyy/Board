package com.board.ime.clipboard

import com.board.ime.database.dao.ClipboardDao
import com.board.ime.database.dao.FileRow
import com.board.ime.database.dao.InlineRow
import com.board.ime.database.entity.ClipboardItem
import java.io.File
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 删除复活回归单测（内存 fake DAO，不碰真 DB / 网络）。
 *
 * 复现原 bug：删除软删落盘后，重开面板补抓当前系统剪贴板无条件
 * `touchAndRestore` 把已删条目复活。修复后：
 * - 面板补抓（allowRestoreDeleted=false）命中已删直接返回，不复活；
 * - 真实重新复制（allowRestoreDeleted=true，监听路径）仍可复活；
 * - 清空历史后当前系统剪贴板条不回来；
 * - applyRemote 按事件时间 vs deletedAt 判墓碑；
 * - 图片 capture 同理（applyRemoteImage 的判定与 applyRemote 共用
 *   [ClipboardTombstone.blocksRemote]，其解码依赖 Bitmap，只能真机验证）。
 */
class ClipboardRepositoryTombstoneTest {

    private lateinit var dao: FakeClipboardDao
    private lateinit var repository: ClipboardRepository
    private var tempDir: File? = null

    @Before
    fun setUp() {
        dao = FakeClipboardDao()
        repository = ClipboardRepository(dao)
    }

    @After
    fun tearDown() {
        tempDir?.deleteRecursively()
        tempDir = null
    }

    private fun summaryOf(text: String): ClipboardSummary =
        runBlocking { repository.findByHash(ClipboardHasher.hash(text))!! }

    @Test
    fun panelRecaptureDoesNotReviveDeletedButRealRecopyDoes() = runBlocking {
        val text = "hello tombstone panel recapture"
        assertEquals(ClipboardCaptureResult.INSERTED, repository.capture(text))
        repository.remove(summaryOf(text).id)
        assertTrue(summaryOf(text).isDeleted)
        assertNotNull(summaryOf(text).deletedAt)

        // 重开面板补抓当前系统剪贴板：不复活、不出现在列表
        assertEquals(
            ClipboardCaptureResult.UPDATED,
            repository.capture(text, enqueuePush = false, allowRestoreDeleted = false),
        )
        assertTrue(summaryOf(text).isDeleted)
        assertTrue(repository.list().isEmpty())

        // 真实重新复制（监听路径）：复活
        assertEquals(ClipboardCaptureResult.UPDATED, repository.capture(text))
        assertFalse(summaryOf(text).isDeleted)
        assertEquals(1, repository.list().size)
    }

    @Test
    fun clearHistoryCurrentClipboardItemDoesNotComeBack() = runBlocking {
        val older = "hello tombstone older item"
        val current = "hello tombstone current system item"
        repository.capture(older)
        repository.capture(current)
        assertEquals(2, repository.clearHistory(includeProtected = false))
        assertTrue(repository.list().isEmpty())

        // 清空后当前系统剪贴板还是 current：重开面板补抓不许把它带回来
        repository.capture(current, enqueuePush = false, allowRestoreDeleted = false)
        assertTrue(summaryOf(current).isDeleted)
        assertTrue(repository.list().isEmpty())
    }

    @Test
    fun applyRemoteRespectsTombstoneByEventTime() = runBlocking {
        val text = "hello tombstone remote event"
        repository.capture(text)
        repository.remove(summaryOf(text).id)
        val deletedAt = summaryOf(text).deletedAt!!

        // 删除之前产生的远端旧事件：不复活
        assertNull(repository.applyRemote(text, eventAt = deletedAt - 1))
        assertTrue(summaryOf(text).isDeleted)
        // 恰好等于删除时刻：不复活
        assertNull(repository.applyRemote(text, eventAt = deletedAt))
        assertTrue(summaryOf(text).isDeleted)
        // 事件时间未知（旧客户端无 timestamp）：不复活
        assertNull(repository.applyRemote(text, eventAt = null))
        assertTrue(summaryOf(text).isDeleted)

        // 删除之后对端又复制了同一内容：复活
        val applied = repository.applyRemote(text, eventAt = deletedAt + 1_000L)
        assertNotNull(applied)
        assertFalse(summaryOf(text).isDeleted)
        assertEquals(1, repository.list().size)
    }

    @Test
    fun applyRemoteNewItemStillInserted() = runBlocking {
        val applied = repository.applyRemote("hello tombstone brand new remote", eventAt = 1L)
        assertNotNull(applied)
        assertFalse(applied!!.isDeleted)
        assertEquals(1, repository.list().size)
    }

    @Test
    fun imagePanelRecaptureDoesNotReviveDeletedButRealRecopyDoes() = runBlocking {
        val dir = File(
            System.getProperty("java.io.tmpdir"),
            "board-tombstone-test-" + System.nanoTime(),
        )
        tempDir = dir
        val imageRepository = ClipboardRepository(
            dao,
            contentStore = ClipboardRepository.contentStoreFor(dir),
        )
        val processed = ProcessedImage(ByteArray(16) { 7 }, "imghash123456")
        assertEquals(ClipboardCaptureResult.INSERTED, imageRepository.captureImage(processed))
        val id = dao.findSummaryByHash(processed.hash)!!.id
        imageRepository.remove(id)
        assertTrue(dao.findSummaryByHash(processed.hash)!!.isDeleted)

        // 面板补抓当前系统图片：不复活
        assertEquals(
            ClipboardCaptureResult.UPDATED,
            imageRepository.captureImage(
                processed, enqueuePush = false, allowRestoreDeleted = false,
            ),
        )
        assertTrue(dao.findSummaryByHash(processed.hash)!!.isDeleted)

        // 真实重新复制图片：复活
        assertEquals(ClipboardCaptureResult.UPDATED, imageRepository.captureImage(processed))
        assertFalse(dao.findSummaryByHash(processed.hash)!!.isDeleted)
    }

    @Test
    fun markRemoteCurrentDoesNotMarkDeletedItem() = runBlocking {
        val first = "hello tombstone remote current first"
        val second = "hello tombstone remote current second"
        repository.capture(first)
        repository.capture(second)
        assertNotNull(repository.markRemoteCurrent(ClipboardHasher.hash(second)))
        assertTrue(summaryOf(second).remoteCurrent)

        repository.remove(summaryOf(second).id)
        // 服务器当前仍是已删的 second：清旧标记，但不给墓碑打标记
        assertNull(repository.markRemoteCurrent(ClipboardHasher.hash(second)))
        assertFalse(summaryOf(second).remoteCurrent)
        assertFalse(summaryOf(first).remoteCurrent)
    }

    /** 内存版 [ClipboardDao]：只实现墓碑路径用到的语义，其余按最简行为返回。 */
    private class FakeClipboardDao : ClipboardDao {
        private val rows = LinkedHashMap<Long, ClipboardItem>()
        private var nextId = 1L

        private fun activeSummaries(limit: Int): List<ClipboardSummary> =
            rows.values.filter { !it.isDeleted }
                .sortedByDescending { it.updatedAt }
                .take(limit)
                .map { it.toSummary() }

        override fun observeActive(limit: Int): Flow<List<ClipboardSummary>> =
            flowOf(activeSummaries(limit))

        override suspend fun active(limit: Int): List<ClipboardSummary> = activeSummaries(limit)

        override fun observeSearch(query: String, limit: Int): Flow<List<ClipboardSummary>> =
            flowOf(activeSummaries(limit).filter { it.preview?.contains(query) == true })

        override fun observeRemoteCurrent(limit: Int): Flow<List<ClipboardSummary>> =
            flowOf(activeSummaries(limit).filter { it.remoteCurrent })

        override fun observeByOrigin(
            origin: ClipboardOrigin,
            limit: Int,
        ): Flow<List<ClipboardSummary>> =
            flowOf(activeSummaries(limit).filter { it.origin == origin })

        override fun observeSearchRemoteCurrent(
            query: String,
            limit: Int,
        ): Flow<List<ClipboardSummary>> = observeRemoteCurrent(limit)

        override fun observeSearchByOrigin(
            query: String,
            origin: ClipboardOrigin,
            limit: Int,
        ): Flow<List<ClipboardSummary>> = observeByOrigin(origin, limit)

        override suspend fun findSummaryById(id: Long): ClipboardSummary? =
            rows[id]?.toSummary()

        override suspend fun findSummaryByHash(hash: String): ClipboardSummary? =
            rows.values.filter { it.contentHash == hash }
                .sortedBy { it.isDeleted }
                .firstOrNull()
                ?.toSummary()

        override suspend fun latestSummary(): ClipboardSummary? =
            activeSummaries(1).firstOrNull()

        override suspend fun countActive(): Int = rows.values.count { !it.isDeleted }
        override suspend fun countPlain(): Int =
            rows.values.count { !it.isDeleted && !it.isPinned && !it.isFavorite }
        override suspend fun countPinned(): Int =
            rows.values.count { !it.isDeleted && it.isPinned }
        override suspend fun countFavorite(): Int =
            rows.values.count { !it.isDeleted && it.isFavorite && !it.isPinned }

        override suspend fun findById(id: Long): ClipboardItem? = rows[id]
        override suspend fun contentById(id: Long): String? = rows[id]?.content
        override suspend fun contentFilePathById(id: Long): String? =
            rows[id]?.contentFilePath

        override suspend fun inlineRowsLargerThan(
            minChars: Int,
            limit: Int,
        ): List<InlineRow> = emptyList()

        override suspend fun allFilePaths(): List<String> =
            rows.values.filter { it.contentStorage == ClipboardContentStorage.FILE }
                .map { it.contentFilePath }

        override suspend fun fileRowsWithoutSearchText(limit: Int): List<FileRow> = emptyList()
        override suspend fun searchTextOf(id: Long): String? = rows[id]?.searchText

        override suspend fun updateSearchText(id: Long, text: String) {
            rows[id]?.let { rows[id] = it.copy(searchText = text) }
        }

        override suspend fun clearRemoteCurrent(): Int {
            var changed = 0
            rows.keys.toList().forEach { id ->
                val row = rows.getValue(id)
                if (row.remoteCurrent) {
                    rows[id] = row.copy(remoteCurrent = false)
                    changed++
                }
            }
            return changed
        }

        override suspend fun setRemoteCurrent(id: Long) {
            rows[id]?.let { rows[id] = it.copy(remoteCurrent = true) }
        }

        override suspend fun itemsWithEmptyHash(): List<ClipboardItem> =
            rows.values.filter { it.contentHash.isEmpty() }

        override suspend fun updateHash(id: Long, hash: String) {
            rows[id]?.let { rows[id] = it.copy(contentHash = hash) }
        }

        override suspend fun duplicateContents(): List<String> = emptyList()

        override suspend fun activeByContent(content: String): List<ClipboardItem> =
            rows.values.filter { !it.isDeleted && it.content == content }

        override suspend fun updateFlags(
            id: Long,
            pinned: Boolean,
            favorite: Boolean,
            updatedAt: Long,
        ) {
            rows[id]?.let {
                rows[id] = it.copy(isPinned = pinned, isFavorite = favorite, updatedAt = updatedAt)
            }
        }

        override suspend fun insert(item: ClipboardItem): Long {
            val id = nextId++
            rows[id] = item.copy(id = id)
            return id
        }

        override suspend fun touchAndRestore(id: Long, updatedAt: Long) {
            rows[id]?.let {
                rows[id] = it.copy(isDeleted = false, deletedAt = null, updatedAt = updatedAt)
            }
        }

        override suspend fun touch(id: Long, updatedAt: Long) {
            rows[id]?.let { rows[id] = it.copy(updatedAt = updatedAt) }
        }

        override suspend fun updatePinned(id: Long, pinned: Boolean, updatedAt: Long) {
            rows[id]?.let { rows[id] = it.copy(isPinned = pinned, updatedAt = updatedAt) }
        }

        override suspend fun updateFavorite(id: Long, favorite: Boolean, updatedAt: Long) {
            rows[id]?.let { rows[id] = it.copy(isFavorite = favorite, updatedAt = updatedAt) }
        }

        override suspend fun togglePinned(id: Long, updatedAt: Long) {
            rows[id]?.let { rows[id] = it.copy(isPinned = !it.isPinned, updatedAt = updatedAt) }
        }

        override suspend fun toggleFavorite(id: Long, updatedAt: Long) {
            rows[id]?.let { rows[id] = it.copy(isFavorite = !it.isFavorite, updatedAt = updatedAt) }
        }

        override suspend fun updateContent(
            id: Long,
            content: String,
            storage: ClipboardContentStorage,
            path: String,
            size: Long,
            searchText: String,
            updatedAt: Long,
        ) {
            rows[id]?.let {
                rows[id] = it.copy(
                    content = content,
                    contentStorage = storage,
                    contentFilePath = path,
                    contentSize = size,
                    searchText = searchText,
                    updatedAt = updatedAt,
                )
            }
        }

        override suspend fun markDeleted(id: Long, deletedAt: Long, updatedAt: Long) {
            rows[id]?.let {
                rows[id] = it.copy(isDeleted = true, deletedAt = deletedAt, updatedAt = updatedAt)
            }
        }

        override suspend fun markAllPlainDeleted(deletedAt: Long, updatedAt: Long): Int {
            var changed = 0
            rows.keys.toList().forEach { id ->
                val row = rows.getValue(id)
                if (!row.isDeleted && !row.isPinned && !row.isFavorite) {
                    rows[id] = row.copy(
                        isDeleted = true, deletedAt = deletedAt, updatedAt = updatedAt,
                    )
                    changed++
                }
            }
            return changed
        }

        override suspend fun markAllDeleted(deletedAt: Long, updatedAt: Long): Int {
            var changed = 0
            rows.keys.toList().forEach { id ->
                val row = rows.getValue(id)
                if (!row.isDeleted) {
                    rows[id] = row.copy(
                        isDeleted = true, deletedAt = deletedAt, updatedAt = updatedAt,
                    )
                    changed++
                }
            }
            return changed
        }

        override suspend fun purgeDeleted(): Int {
            val ids = rows.values.filter { it.isDeleted }.map { it.id }
            ids.forEach { rows.remove(it) }
            return ids.size
        }

        override suspend fun markRead(id: Long) {
            rows[id]?.let { rows[id] = it.copy(isUnread = false) }
        }

        override suspend fun deleteExpired(
            cutoff: Long,
            protectedHash: String,
            protectFiles: Int,
        ): Int = 0

        override suspend fun expirableFilePaths(
            cutoff: Long,
            protectedHash: String,
        ): List<String> = emptyList()

        override suspend fun deletedFilePaths(): List<String> =
            rows.values.filter {
                it.isDeleted && it.contentStorage == ClipboardContentStorage.FILE
            }.map { it.contentFilePath }
    }
}
