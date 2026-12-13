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
    /** 键盘背景不透明度（0～1，1 = 完全不透明）。只作用于键盘底色，按键 / 候选栏保持实心。 */
    val keyboardBackgroundAlpha: Float = DEFAULT_KEYBOARD_BACKGROUND_ALPHA,
    /** 键盘背景毛玻璃强度（0～1，0 = 关闭，只半透明；1 = 最大模糊）。需 Android 12+ 才真正模糊。 */
    val keyboardBlurStrength: Float = DEFAULT_KEYBOARD_BLUR_STRENGTH,
) {
    @ColorInt
    fun colorOr(target: AppearanceColor, fallback: Int): Int = colors[target] ?: fallback

    /**
     * 实际生效的毛玻璃强度：显式设置优先；没设过时由不透明度推出
     * （越透明越模糊），保证外观页「半透明自动毛玻璃」的说明真实成立。
     */
    val effectiveBlurStrength: Float
        get() {
            // 坏值（NaN/Infinity，同步或手改 prefs 可能写入）不能透传：
            // NaN 参与 maxOf/coerceIn 仍是 NaN，下游模糊半径会变 NaN
            val alpha = if (keyboardBackgroundAlpha.isFinite()) {
                keyboardBackgroundAlpha.coerceIn(0f, 1f)
            } else {
                DEFAULT_KEYBOARD_BACKGROUND_ALPHA
            }
            val blur = if (keyboardBlurStrength.isFinite()) {
                keyboardBlurStrength.coerceIn(0f, 1f)
            } else {
                DEFAULT_KEYBOARD_BLUR_STRENGTH
            }
            return maxOf(blur, 1f - alpha)
        }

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
         * 键盘背景不透明度：默认 0.85（Liquid Glass）。
         * 底板半透明 + 窗口级 FLAG_BLUR_BEHIND（强度由 1-alpha 推出 ≈ 0.15）
         * 形成 iOS 式毛玻璃；用户在外观页拖到 1 即恢复完全不透明。
         * 只影响「从未存过该值」的默认读取，已保存过不透明度的用户不受影响。
         */
        const val DEFAULT_KEYBOARD_BACKGROUND_ALPHA = 0.97f

        /** 下限不能太低，否则键位看不清、误触增加 */
        const val MIN_KEYBOARD_BACKGROUND_ALPHA = 0.2f
        const val MAX_KEYBOARD_BACKGROUND_ALPHA = 1f

        /** 键盘背景毛玻璃：不单独设置，由不透明度推出（1 - alpha）；此为未推出时的兜底值 */
        const val DEFAULT_KEYBOARD_BLUR_STRENGTH = 0f
        const val MIN_KEYBOARD_BLUR_STRENGTH = 0f
        const val MAX_KEYBOARD_BLUR_STRENGTH = 1f
    }
}
