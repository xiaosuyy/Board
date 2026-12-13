package com.board.ime.clipboard

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 剪贴板墓碑判定**纯逻辑**单测（离线、不碰 DB）。
 *
 * 覆盖：面板补抓不复活、真实重新复制可复活、远端事件与 deletedAt 的
 * 早于 / 等于 / 晚于 / 未知、老数据 deletedAt=null 时退化用 updatedAt。
 */
class ClipboardTombstoneTest {

    // ---- 本机抓取 ----

    @Test
    fun panelRecaptureBlockedByTombstone() {
        assertTrue(ClipboardTombstone.blocksCapture(isDeleted = true, allowRestoreDeleted = false))
    }

    @Test
    fun realRecopyMayRevive() {
        assertFalse(ClipboardTombstone.blocksCapture(isDeleted = true, allowRestoreDeleted = true))
    }

    @Test
    fun aliveItemNeverBlocked() {
        assertFalse(ClipboardTombstone.blocksCapture(isDeleted = false, allowRestoreDeleted = false))
        assertFalse(ClipboardTombstone.blocksCapture(isDeleted = false, allowRestoreDeleted = true))
    }

    // ---- 远端事件 ----

    @Test
    fun remoteEventBeforeDeletionBlocked() {
        assertTrue(
            ClipboardTombstone.blocksRemote(
                isDeleted = true, deletedAt = 1_000L, updatedAt = 1_000L, eventAt = 999L,
            ),
        )
    }

    @Test
    fun remoteEventExactlyAtDeletionBlocked() {
        // 严格晚于才复活：恰好相等不算「删除之后又复制」
        assertTrue(
            ClipboardTombstone.blocksRemote(
                isDeleted = true, deletedAt = 1_000L, updatedAt = 1_000L, eventAt = 1_000L,
            ),
        )
    }

    @Test
    fun remoteEventAfterDeletionRevives() {
        assertFalse(
            ClipboardTombstone.blocksRemote(
                isDeleted = true, deletedAt = 1_000L, updatedAt = 1_000L, eventAt = 1_001L,
            ),
        )
    }

    @Test
    fun remoteEventUnknownTimeBlocked() {
        // 旧客户端不带 timestamp（null / 0）：无法证明晚于删除，不复活
        assertTrue(
            ClipboardTombstone.blocksRemote(
                isDeleted = true, deletedAt = 1_000L, updatedAt = 1_000L, eventAt = null,
            ),
        )
        assertTrue(
            ClipboardTombstone.blocksRemote(
                isDeleted = true, deletedAt = 1_000L, updatedAt = 1_000L, eventAt = 0L,
            ),
        )
    }

    @Test
    fun remoteAliveItemNeverBlocked() {
        assertFalse(
            ClipboardTombstone.blocksRemote(
                isDeleted = false, deletedAt = null, updatedAt = 1_000L, eventAt = null,
            ),
        )
        assertFalse(
            ClipboardTombstone.blocksRemote(
                isDeleted = false, deletedAt = null, updatedAt = 1_000L, eventAt = 1L,
            ),
        )
    }

    @Test
    fun legacyDeletedRowWithoutDeletedAtFallsBackToUpdatedAt() {
        // markDeleted 同时写 deletedAt 与 updatedAt；老数据缺 deletedAt 时用 updatedAt 比
        assertTrue(
            ClipboardTombstone.blocksRemote(
                isDeleted = true, deletedAt = null, updatedAt = 1_000L, eventAt = 999L,
            ),
        )
        assertFalse(
            ClipboardTombstone.blocksRemote(
                isDeleted = true, deletedAt = null, updatedAt = 1_000L, eventAt = 1_001L,
            ),
        )
    }
}
