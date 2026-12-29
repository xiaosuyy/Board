package com.board.ime.settings

import androidx.annotation.ColorInt

/**
 * 可以单独自定义的颜色项。
 *
 * 默认全部不覆盖 —— 不设置时沿用 `colors.xml` 里的
 * 白 / 黑 / 灰 + 少量蓝，保证默认视觉和现在完全一致。
 */
enum class AppearanceColor(val label: String, val hint: String) {
    ACCENT("强调色", "选中候选、面板高亮"),
    KEYBOARD_BACKGROUND("键盘背景", "键盘最底层"),
    KEY_BACKGROUND("按键背景", "普通按键"),
    KEY_TEXT("按键文字", "字母与数字"),
    CANDIDATE_TEXT("候选文字", "候选词本身"),
    CANDIDATE_SELECTED("选中候选", "当前高亮的那一个"),
    ;

    companion object {
        fun fromName(value: String?): AppearanceColor? =
            entries.firstOrNull { it.name.equals(value, ignoreCase = true) }
    }
}

/**
 * 可以单独调节的圆角项。
 *
 * **每一项都有上下限**，避免用户拖出畸形 UI（例如圆角大过键高）。
 */
enum class AppearanceRadius(val label: String, val minDp: Float, val maxDp: Float) {
    KEYBOARD("键盘圆角", 0f, 32f),
    KEY("按键圆角", 0f, 24f),
    CANDIDATE_CHIP("候选 Chip 圆角", 0f, 16f),
    CLIPBOARD_CARD("剪贴板卡片圆角", 0f, 20f),
    ;

        /** 默认值（dp），与 `dimens.xml` 一致 */
        val defaultDp: Float
            get() = when (this) {
                KEYBOARD -> 24f
                KEY -> 10f
                CANDIDATE_CHIP -> 6f
                CLIPBOARD_CARD -> 10f
            }

    companion object {
        fun fromName(value: String?): AppearanceRadius? =
            entries.firstOrNull { it.name.equals(value, ignoreCase = true) }
    }
}

/**
 * 外观覆盖配置。
 *
 * - [colors]：只放**用户显式改过**的颜色（没有的项走默认）
 * - [radii]：同上，`-1f` 表示默认
 */
data class AppearanceConfig(
    val colors: Map<AppearanceColor, Int> = emptyMap(),
    val radii: Map<AppearanceRadius, Float> = emptyMap(),
    /**
     * 键盘背景不透明度（0～1，1 = 完全不透明）。
     * 普通皮肤只作用于键盘底色（托盘），按键保持实心；悬浮模块皮肤
     * 托盘恒不透明，此值改为缩放模块面色（圆钮/主条等玻璃面）的
     * alpha，见 KeyboardTheme.withOverrides。无整窗背景模糊：
     * 半透明处透出的是清晰的宿主内容。
     */
    val keyboardBackgroundAlpha: Float = DEFAULT_KEYBOARD_BACKGROUND_ALPHA,
    /**
     * 悬浮胶囊开关：与配色主题正交，任意皮肤都可开。开启后顶栏
     * （候选/工具/更多/工具箱/子面板页眉）分离悬浮为圆形更多钮 +
     * 主条胶囊，水滴融合/窄胶囊/状态动画同悬浮模块形态；皮肤自身
     * 配色、键帽、图标保留。关闭恢复该皮肤原顶栏。
     */
    val floatingCapsule: Boolean = false,
    /**
     * 拟物琴键开关：与配色主题、悬浮胶囊正交，任意皮肤都可开。
     * 开启后键盘区换合成器拟物面板（银白/深灰铝面板、黑显示屏+
     * 旋钮、走带行、白/黑圆形键帽），皮肤配色让位；顶栏候选/工具
     * 逻辑不变只换材质。关闭完全恢复原样。
     */
    val pianoKeys: Boolean = false,
) {
    @ColorInt
    fun colorOr(target: AppearanceColor, fallback: Int): Int = colors[target] ?: fallback

    fun color(target: AppearanceColor): Int? = colors[target]

    /** 取圆角（dp）；没有设置时返回 [fallbackDp]，并夹在允许范围内 */
    fun radiusDp(target: AppearanceRadius, fallbackDp: Float): Float {
        val value = radii[target] ?: return fallbackDp
        // NaN 的 coerceIn 仍是 NaN，会让圆角变 NaN（绘制异常/键帽消失）
        if (!value.isFinite()) return fallbackDp
        return value.coerceIn(target.minDp, target.maxDp)
    }

    companion object {
        val DEFAULT = AppearanceConfig()
        const val UNSET_RADIUS = -1f

        /**
         * 键盘背景不透明度默认值 0.97：接近不透明，只留极轻的透出感；
         * 用户在外观页拖到 1 即完全不透明，拖低则宿主内容清晰透出
         * （不做整窗模糊）。只影响「从未存过该值」的默认读取，
         * 已保存过不透明度的用户不受影响。
         */
        const val DEFAULT_KEYBOARD_BACKGROUND_ALPHA = 0.97f

        /** 下限不能太低，否则键位看不清、误触增加 */
        const val MIN_KEYBOARD_BACKGROUND_ALPHA = 0.2f
        const val MAX_KEYBOARD_BACKGROUND_ALPHA = 1f
    }
}
