package com.board.ime.phrase

import com.board.ime.database.dao.PhraseDao
import com.board.ime.database.entity.PhraseEntry
import kotlinx.coroutines.flow.Flow
import java.util.UUID

/**
 * 常用语仓库。
 *
 * 身份规则：本机用自增 `id`，**跨设备只用 `phraseId`**（UUID）。
 * 因此两台设备各自自增出的 `id=1` 永远不会被当成同一条；
 * 而「不同 phraseId、正文一模一样」的两条可以并存（表对 `phraseId` 建唯一索引，不对正文建）。
 */
class PhraseRepository(private val dao: PhraseDao) {

    companion object {
        /** 常用语长度上限：超长拒绝保存，不撑爆同步/上屏 */
        const val MAX_PHRASE_CHARS = 2_000
    }

    /** 正常列表（墓碑不出现），按用户顺序 */
    fun observe(): Flow<List<PhraseEntry>> = dao.observeActive()

    suspend fun count(): Int = dao.countActive()

    suspend fun all(): List<PhraseEntry> = dao.all()

    /**
     * 新增一条常用语。
     *
     * - 前后空白去掉；空文本拒绝保存（返回 null）；
     * - 生成**稳定 phraseId**；
     * - 默认排在最前面（sortOrder 取当前最小值 - 1）。
     */
    suspend fun add(text: String, sourceDeviceId: String? = null): String? {
        val normalized = text.trim()
        if (normalized.isEmpty() || normalized.length > MAX_PHRASE_CHARS) return null
        val now = System.currentTimeMillis()
        val minOrder = dao.all()
            .filter { it.deletedAt == null }
            .minOfOrNull { it.sortOrder } ?: 0
        val entry = PhraseEntry(
            phraseId = UUID.randomUUID().toString(),
            text = normalized,
            sortOrder = minOrder - 1,
            createdAt = now,
            updatedAt = now,
            sourceDeviceId = sourceDeviceId,
        )
        dao.insert(entry)
        return entry.phraseId
    }

    /**
     * 编辑正文：**保留 phraseId 与排序位置**，只更新 text + updatedAt。
     * 返回是否真的修改了（空文本 / 内容没变都返回 false，避免无意义同步）。
     */
    suspend fun updateText(phraseId: String, text: String): Boolean {
        val normalized = text.trim()
        if (normalized.isEmpty() || normalized.length > MAX_PHRASE_CHARS) return false
        val existing = dao.findByPhraseId(phraseId) ?: return false
        if (existing.deletedAt != null) return false
        if (existing.text == normalized) return false
        val now = System.currentTimeMillis()
        dao.updateText(phraseId, normalized, now, existing.sourceDeviceId)
        return true
    }

    /** 软删除（墓碑），删除才会被同步传播，不会被另一台设备复活 */
    suspend fun delete(phraseId: String): Boolean {
        val existing = dao.findByPhraseId(phraseId) ?: return false
        if (existing.deletedAt != null) return false
        val now = System.currentTimeMillis()
        dao.markDeleted(phraseId, now, now)
        return true
    }

    /**
     * 拖动排序：传入**最终的 phraseId 顺序**。
     *
     * 一次性归一化成 0..n-1 写回；只有顺序真的变了才返回 true
     * （避免拖动过程中的每一帧都写库 / 触发同步）。
     */
    suspend fun reorder(orderedPhraseIds: List<String>): Boolean {
        val active = dao.all().filter { it.deletedAt == null }
        val byId = active.associateBy { it.phraseId }
        val current = active.sortedWith(
            compareBy({ it.sortOrder }, { it.updatedAt }, { it.phraseId }),
        ).map { it.phraseId }
        // 入参可能是过期列表（拖动期间新增/删除）：去重、剔除未知 id，
        // 缺失的存活条目按当前顺序补到末尾——绝不把它们挤出排序或重复写
        val sanitized = orderedPhraseIds.distinct().filter { it in byId } +
            current.filter { it !in orderedPhraseIds }
        if (current == sanitized) return false
        // 只有真正发生位置变化的条目需要更新；同一个时间戳 + 一个事务
        val changed = sanitized.filterIndexed { index, phraseId ->
            byId[phraseId]?.sortOrder != index
        }
        dao.applyOrder(sanitized, changed, System.currentTimeMillis())
        return true
    }

    /**
     * 多设备同步：**只合并，不本地归一化**（方案 B）。
     *
     * 远端同步回来的 `sortOrder` 是"当前同步事实"，本机不得按自己的旧顺序重排，
     * 否则两端顺序会各自演化、无法收敛。仅在**用户主动拖动**时才重排（见 [reorder]）。
     */
    suspend fun mergeFromSync(remote: List<PhraseEntry>) {
        remote.forEach { incoming ->
            if (incoming.phraseId.isBlank()) return@forEach
            // 远端数据不可信：存活条目正文为空/超长不落库（墓碑正文可空，照常传播）
            if (incoming.deletedAt == null &&
                (incoming.text.isBlank() || incoming.text.length > MAX_PHRASE_CHARS)
            ) {
                return@forEach
            }
            val local = dao.findByPhraseId(incoming.phraseId)
            if (local == null) {
                dao.insert(incoming.copy(id = 0L))
            } else if (newer(incoming, local) === incoming) {
                dao.overwrite(
                    phraseId = local.phraseId,
                    text = incoming.text,
                    sortOrder = incoming.sortOrder,
                    deletedAt = incoming.deletedAt,
                    createdAt = incoming.createdAt,
                    updatedAt = incoming.updatedAt,
                    sourceDeviceId = incoming.sourceDeviceId,
                )
            }
        }
    }

    private fun newer(a: PhraseEntry, b: PhraseEntry): PhraseEntry = when {
        // 墓碑按时间判胜负：删除除非被"更新的活着版本"盖过，否则一直生效
        (a.deletedAt != null) != (b.deletedAt != null) ->
            if (a.deletedAt != null && a.updatedAt >= b.updatedAt) a
            else if (b.deletedAt != null && b.updatedAt >= a.updatedAt) b
            else if (a.deletedAt != null) b else a

        else -> if (a.updatedAt >= b.updatedAt) a else b
    }
}
