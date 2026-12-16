package com.board.ime.ui.panel

import com.board.ime.keyboard.KeyType
import com.board.ime.ui.ThemeReveal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 面板审计修复的纯逻辑测试（View 表现真机验证） */
class PanelAuditFixesTest {

    // ------------------------------------------------ PanelIconSlot 长按

    @Test
    fun `普通动作长按松手照常触发`() {
        assertTrue(
            PanelIconSlotLogic.shouldTriggerClick(
                dangerousAction = false,
                wasPressed = true,
                pressedDurationMs = 2_000L,
                longPressTimeoutMs = 400L,
                inside = true,
            ),
        )
    }

    @Test
    fun `危险动作长按松手不触发短按触发`() {
        assertFalse(
            PanelIconSlotLogic.shouldTriggerClick(true, true, 400L, 400L, inside = true),
        )
        assertTrue(
            PanelIconSlotLogic.shouldTriggerClick(true, true, 399L, 400L, inside = true),
        )
    }

    @Test
    fun `滑出或按钮外松手不触发`() {
        assertFalse(
            PanelIconSlotLogic.shouldTriggerClick(false, false, 10L, 400L, inside = true),
        )
        assertFalse(
            PanelIconSlotLogic.shouldTriggerClick(false, true, 10L, 400L, inside = false),
        )
    }

    // ------------------------------------------------ ThemeReveal 层级

    @Test
    fun `晕开覆盖层 elevation 高于键盘卡片 24dp`() {
        assertTrue(ThemeReveal.OVERLAY_ELEVATION_DP > ThemeReveal.KEYBOARD_CARD_ELEVATION_DP)
        assertEquals(32f, ThemeReveal.OVERLAY_ELEVATION_DP, 0.001f)
        assertTrue(ThemeReveal.overlayElevationPx(3f) > 24f * 3f)
    }

    @Test
    fun `晕开快照半分辨率截取不卡首帧`() {
        assertEquals(0.35f, ThemeReveal.CAPTURE_SCALE, 0.001f)
        assertEquals(378, ThemeReveal.scaledDimension(1080))
        assertEquals(840, ThemeReveal.scaledDimension(2400))
        // 极小尺寸不为 0（Bitmap.createBitmap 不接受 0）
        assertEquals(1, ThemeReveal.scaledDimension(1))
    }

    @Test
    fun `晕开 dest 恒为源尺寸不拉伸到全窗口`() {
        // 键盘区源高远小于窗口高：dest 必须等于源尺寸，
        // 否则旧主题快照纵向拉伸全屏（真机实测键帽变形）
        assertEquals(1080 to 900, ThemeReveal.destSize(1080, 900))
    }

    @Test
    fun `晕开圆心钳制到源 bounds 内`() {
        assertEquals(540f, ThemeReveal.clampCenter(-1f, 1080), 0.001f)
        assertEquals(0f, ThemeReveal.clampCenter(-50f, 1080), 0.001f)
        assertEquals(1080f, ThemeReveal.clampCenter(2000f, 1080), 0.001f)
        assertEquals(300f, ThemeReveal.clampCenter(300f, 1080), 0.001f)
    }

    // ------------------------------------------------ MorePanel

    @Test
    fun `拖到收起按钮上不触发左边缘自动滚动`() {
        // 手指压在 ⌃ 上（viewportLeft 为 ⌃ 右缘，手指在其左侧）
        assertEquals(
            0f,
            MoreDragMath.edgeScrollVelocity(
                fingerX = 22f,
                viewportLeft = 44f,
                viewportRight = 400f,
                edgePx = 56f,
                maxPxPerSec = 720f,
                leftScrollBlocked = true,
            ),
            0.001f,
        )
        // 未挡时同一位置是最高速左滚（旧 bug）
        assertEquals(
            -720f,
            MoreDragMath.edgeScrollVelocity(22f, 44f, 400f, 56f, 720f),
            0.001f,
        )
        // 挡左滚不影响右滚
        assertTrue(
            MoreDragMath.edgeScrollVelocity(
                390f, 44f, 400f, 56f, 720f, leftScrollBlocked = true,
            ) > 0f,
        )
    }

    @Test
    fun `更多首项左内边距包含渐隐带`() {
        assertEquals(44 + 16, MoreDragMath.firstItemLeftPadding(44, 16))
    }

    // ------------------------------------------------ 切换键盘防误选

    @Test
    fun `切换条打开后短暂窗口内点选被忽略`() {
        assertFalse(KeyboardSwitchPickGuard.shouldAccept(shownAtMs = 1_000L, nowMs = 1_100L))
        assertFalse(KeyboardSwitchPickGuard.shouldAccept(shownAtMs = 1_000L, nowMs = 1_299L))
        assertTrue(KeyboardSwitchPickGuard.shouldAccept(shownAtMs = 1_000L, nowMs = 1_300L))
        assertTrue(KeyboardSwitchPickGuard.shouldAccept(shownAtMs = 0L, nowMs = 10L))
    }

    // ------------------------------------------------ 返回键逐级关闭 / 搜索放行

    @Test
    fun `返回键覆盖更多常用语翻译语音面板逐级关闭`() {
        assertEquals(
            PanelBackLogic.Action.CLOSE_MORE,
            PanelBackLogic.actionFor(TopPanelState.MORE),
        )
        assertEquals(
            PanelBackLogic.Action.CLOSE_PHRASES,
            PanelBackLogic.actionFor(TopPanelState.PHRASES),
        )
        assertEquals(
            PanelBackLogic.Action.CLOSE_TRANSLATION,
            PanelBackLogic.actionFor(TopPanelState.TRANSLATION),
        )
        assertEquals(
            PanelBackLogic.Action.CANCEL_VOICE,
            PanelBackLogic.actionFor(TopPanelState.VOICE),
        )
        assertEquals(
            PanelBackLogic.Action.CLIPBOARD_BACK,
            PanelBackLogic.actionFor(TopPanelState.CLIPBOARD),
        )
        assertEquals(
            PanelBackLogic.Action.EMOJI_BACK,
            PanelBackLogic.actionFor(TopPanelState.EMOJI),
        )
        // 工具栏 / 候选栏无面板可关，返回交给系统
        assertEquals(
            PanelBackLogic.Action.NONE,
            PanelBackLogic.actionFor(TopPanelState.TOOLBAR),
        )
        assertEquals(
            PanelBackLogic.Action.NONE,
            PanelBackLogic.actionFor(TopPanelState.CANDIDATES),
        )
    }

    @Test
    fun `搜索态语言键放行其余打字键不放行`() {
        assertTrue(SearchKeyLogic.passesThrough(KeyType.LANGUAGE))
        assertFalse(SearchKeyLogic.passesThrough(KeyType.CHARACTER))
        assertFalse(SearchKeyLogic.passesThrough(KeyType.T9_DIGIT))
        assertFalse(SearchKeyLogic.passesThrough(KeyType.BACKSPACE))
    }

    // ------------------------------------------------ 表情隐私门

    @Test
    fun `表情记最近过隐私门`() {
        // 接了带标志回调：永远走它，标志决定记不记
        assertEquals(
            EmojiInsertGate.Route.GATED,
            EmojiInsertGate.decide(recordRecentAllowed = false, hasGatedHandler = true),
        )
        assertEquals(
            EmojiInsertGate.Route.GATED,
            EmojiInsertGate.decide(recordRecentAllowed = true, hasGatedHandler = true),
        )
        // 只接旧回调：允许记录才走，密码/无联想 fail-closed 不漏记
        assertEquals(
            EmojiInsertGate.Route.LEGACY,
            EmojiInsertGate.decide(recordRecentAllowed = true, hasGatedHandler = false),
        )
        assertEquals(
            EmojiInsertGate.Route.BLOCKED,
            EmojiInsertGate.decide(recordRecentAllowed = false, hasGatedHandler = false),
        )
    }

    // ------------------------------------------------ 常用语乐观态

    @Test
    fun `乐观删除窗口内隐藏确认后清失败恢复`() {
        val pending = mapOf("b" to 5_000L)
        // 窗口内宿主还有 b：继续隐藏
        val waiting = PhrasesOptimisticLogic.reconcileDelete(
            listOf("a", "b", "c"), pending, nowMs = 1_000L,
        )
        assertEquals(listOf("a", "c"), waiting.visibleIds)
        assertEquals(pending, waiting.stillPendingDeadlines)
        // 宿主已删：确认
        val confirmed = PhrasesOptimisticLogic.reconcileDelete(
            listOf("a", "c"), pending, nowMs = 1_000L,
        )
        assertEquals(listOf("a", "c"), confirmed.visibleIds)
        assertTrue(confirmed.stillPendingDeadlines.isEmpty())
        // 超时宿主还有：失败恢复显示（普通行）
        val failed = PhrasesOptimisticLogic.reconcileDelete(
            listOf("a", "b", "c"), pending, nowMs = 5_000L,
        )
        assertEquals(listOf("a", "b", "c"), failed.visibleIds)
        assertTrue(failed.stillPendingDeadlines.isEmpty())
    }

    @Test
    fun `乐观排序不弹回确认与失败回滚`() {
        val previous = listOf("a", "b", "c")
        val pending = listOf("c", "a", "b")
        // 窗口内宿主回推旧顺序：保持乐观顺序
        val stale = PhrasesOptimisticLogic.reconcileReorder(
            previous, pending, previous, deadlineMs = 5_000L, nowMs = 1_000L,
        )
        assertEquals(pending, stale.visibleIds)
        assertTrue(stale.stillPending)
        // 宿主回推新顺序：确认
        val confirmed = PhrasesOptimisticLogic.reconcileReorder(
            pending, pending, previous, deadlineMs = 5_000L, nowMs = 1_000L,
        )
        assertEquals(pending, confirmed.visibleIds)
        assertFalse(confirmed.stillPending)
        // 超时仍旧顺序：回滚
        val failed = PhrasesOptimisticLogic.reconcileReorder(
            previous, pending, previous, deadlineMs = 5_000L, nowMs = 5_000L,
        )
        assertEquals(previous, failed.visibleIds)
        assertFalse(failed.stillPending)
        // 窗口内条目集变化：以宿主为准
        val changed = PhrasesOptimisticLogic.reconcileReorder(
            listOf("a", "b", "c", "d"), pending, previous,
            deadlineMs = 5_000L, nowMs = 1_000L,
        )
        assertEquals(listOf("a", "b", "c", "d"), changed.visibleIds)
        assertFalse(changed.stillPending)
    }

    @Test
    fun `常用语极窄宽固定件不挤没正文`() {
        // 120dp 面板：普通行与确认行固定件都给正文留至少 30dp
        val plan = PhrasesNarrowLogic.plan(120f)
        assertTrue(plan.hideEdit)
        assertTrue(120 - PhrasesNarrowLogic.fixedWidthDp(plan, confirmRow = false) >= 30)
        assertTrue(120 - PhrasesNarrowLogic.fixedWidthDp(plan, confirmRow = true) >= 30)
        // 正常宽不收缩
        val normal = PhrasesNarrowLogic.plan(360f)
        assertEquals(36, normal.handleDp)
        assertEquals(40, normal.slotDp)
        assertFalse(normal.hideEdit)
    }

    // ------------------------------------------------ 剪贴板极窄宽

    private fun clipboardPlan(cardWidthPx: Int) = ClipboardCardWidthLogic.plan(
        cardWidthPx = cardWidthPx,
        paddingPx = 24,
        thumbTotalWidthPx = 0,
        previewMinDesiredPx = 64,
        actionDesiredPx = 44,
        badgeWidthPx = 16,
        pinMarginPx = 8,
        starMarginPx = 4,
        originMinPx = 28,
        originMaxDesiredPx = 96,
        originPaddingPx = 8,
        wantPin = true,
        wantStar = true,
    )

    @Test
    fun `剪贴板宽卡徽标来源全显示`() {
        val plan = clipboardPlan(360)
        assertTrue(plan.showPin)
        assertTrue(plan.showStar)
        assertEquals(96, plan.originMaxWidthPx)
        assertEquals(64, plan.previewMinWidthPx)
        assertEquals(44, plan.actionWidthPx)
    }

    @Test
    fun `剪贴板极窄宽可选件隐藏且总宽不溢出`() {
        for (width in listOf(200, 160, 140, 120, 100, 80, 60, 40)) {
            val plan = clipboardPlan(width)
            val fixed = 24 + plan.actionWidthPx + plan.thumbTotalWidthPx +
                plan.previewMinWidthPx +
                (if (plan.showPin) 16 + 8 else 0) +
                (if (plan.showStar) 16 + 4 else 0) +
                (if (plan.originMaxWidthPx > 0) plan.originMaxWidthPx + 8 else 0)
            assertTrue("width=$width fixed=$fixed", fixed <= width)
        }
        val narrow = clipboardPlan(120)
        assertFalse(narrow.showPin)
        assertFalse(narrow.showStar)
        assertEquals(0, narrow.originMaxWidthPx)
        assertEquals(44, narrow.actionWidthPx)
        // 极端窄：⋮ 本身收缩
        assertTrue(clipboardPlan(60).actionWidthPx <= 36)
    }
}
