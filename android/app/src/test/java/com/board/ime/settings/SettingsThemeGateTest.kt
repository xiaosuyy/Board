package com.board.ime.settings

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 设置页主题开关回归（中8 + willRecreate 误判）：
 * 是否重建只认有效明暗变化；枚举变了但明暗不变时不重建，
 * 快照应立即播放（硬切），不能留待一个永远不来的新实例。
 */
class SettingsThemeGateTest {

    @Test
    fun `effective dark resolves system against system night`() {
        assertTrue(effectiveThemeDark(ThemeMode.SYSTEM, systemNight = true))
        assertFalse(effectiveThemeDark(ThemeMode.SYSTEM, systemNight = false))
        assertFalse(effectiveThemeDark(ThemeMode.LIGHT, systemNight = true))
        assertTrue(effectiveThemeDark(ThemeMode.DARK, systemNight = false))
    }

    @Test
    fun `same effective dark does not recreate`() {
        // 系统浅色：跟随系统（浅）→ 浅色，枚举变、明暗不变
        assertFalse(themeWillRecreate(currentDark = false, ThemeMode.LIGHT, systemNight = false))
        // 系统浅色：浅色 → 跟随系统（浅）
        assertFalse(themeWillRecreate(currentDark = false, ThemeMode.SYSTEM, systemNight = false))
        // 系统深色：跟随系统（深）→ 深色
        assertFalse(themeWillRecreate(currentDark = true, ThemeMode.DARK, systemNight = true))
        // 系统深色：深色 → 跟随系统（深）
        assertFalse(themeWillRecreate(currentDark = true, ThemeMode.SYSTEM, systemNight = true))
    }

    @Test
    fun `effective dark change recreates`() {
        assertTrue(themeWillRecreate(currentDark = false, ThemeMode.DARK, systemNight = false))
        assertTrue(themeWillRecreate(currentDark = true, ThemeMode.LIGHT, systemNight = true))
        // 系统深色时切回跟随系统：浅 → 深
        assertTrue(themeWillRecreate(currentDark = false, ThemeMode.SYSTEM, systemNight = true))
        // 系统浅色时切回跟随系统：深 → 浅
        assertTrue(themeWillRecreate(currentDark = true, ThemeMode.SYSTEM, systemNight = false))
    }
}
