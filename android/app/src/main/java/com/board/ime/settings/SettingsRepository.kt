package com.board.ime.settings

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.annotation.ColorInt

/**
 * 键盘外观 / 尺寸参数仓库。
 *
 * ## 为什么单独一个存储
 * - 这些参数**每秒可能被拖动好几次**（SeekBar），放进 Room 既没必要也会拖慢
 * - 需求明确：UI 参数不进数据库，也不参与数据库迁移
 * - 独立文件 + 独立监听，输入法服务可以只订阅它做**实时预览**
 *
 * 存储位置：`board_ui_settings`（普通 SharedPreferences）。
 * 主题（跟随系统 / 浅色 / 深色）与候选字号仍然沿用原有的 `board_settings`，
 * 这样升级上来的用户不会因为换存储而丢失已有选择。
 */
class SettingsRepository(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    // ---------------------------------------------------------------- 监听

    fun registerListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs.registerOnSharedPreferenceChangeListener(listener)
    }

    fun unregisterListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
    }

    // ---------------------------------------------------------------- 键盘尺寸

    fun geometry(scope: KeyboardScope): KeyboardGeometry = KeyboardGeometry(
        level = KeyboardHeightLevel.fromName(prefs.getString(key(scope, KEY_LEVEL), null)),
        customHeightFactor = finiteOrDefault(
            prefs.getFloat(key(scope, KEY_HEIGHT_FACTOR), 1f),
            1f,
        ).coerceIn(KeyboardGeometry.MIN_CUSTOM_FACTOR, KeyboardGeometry.MAX_CUSTOM_FACTOR),
        // 间距同样夹在可调范围：坏值（如 999dp）会把键挤没、键盘空白
        keyGapDp = readOptionalFloat(scope, KEY_GAP).let { gap ->
            if (gap >= 0f) {
                gap.coerceIn(KeyboardGeometry.MIN_GAP_DP, KeyboardGeometry.MAX_GAP_DP)
            } else {
                KeyboardGeometry.UNSET
            }
        },
        keyCornerRadiusDp = readOptionalFloat(scope, KEY_RADIUS).let { radius ->
            if (radius >= 0f) {
                radius.coerceIn(KeyboardGeometry.MIN_RADIUS_DP, KeyboardGeometry.MAX_RADIUS_DP)
            } else {
                KeyboardGeometry.UNSET
            }
        },
        functionKeyWidthRatio = finiteOrDefault(prefs.getFloat(key(scope, KEY_FN_RATIO), 1f), 1f)
            .coerceIn(KeyboardGeometry.MIN_FN_RATIO, KeyboardGeometry.MAX_FN_RATIO),
    )

    /**
     * 读一个「可不设置」的浮点值。
     *
     * 做了两层保护，避免坏值把键盘弄成畸形甚至看不见：
     * - 不是有限数（NaN / Infinity）→ 当作「未设置」
     * - 存的是别的类型（历史/手改）→ 当作「未设置」，**不抛异常**
     */
    private fun readOptionalFloat(scope: KeyboardScope, suffix: String): Float = try {
        finiteOrDefault(prefs.getFloat(key(scope, suffix), KeyboardGeometry.UNSET), KeyboardGeometry.UNSET)
    } catch (throwable: ClassCastException) {
        Log.w(TAG, "键盘尺寸值类型不对，按未设置处理：$suffix")
        KeyboardGeometry.UNSET
    }

    private fun finiteOrDefault(value: Float, fallback: Float): Float =
        if (value.isFinite()) value else fallback

    /** 改一个作用域的几何参数（读-改-写，只落这一组键）。 */
    fun updateGeometry(scope: KeyboardScope, transform: (KeyboardGeometry) -> KeyboardGeometry) {
        val geometry = transform(geometry(scope))
        prefs.edit()
            .putString(key(scope, KEY_LEVEL), geometry.level.name)
            .putFloat(
                key(scope, KEY_HEIGHT_FACTOR),
                // NaN 的 coerceIn 仍是 NaN：落盘前先规范化，读端不用兜底猜
                finiteOrDefault(geometry.customHeightFactor, 1f)
                    .coerceIn(KeyboardGeometry.MIN_CUSTOM_FACTOR, KeyboardGeometry.MAX_CUSTOM_FACTOR),
            )
            .putFloat(
                key(scope, KEY_GAP),
                if (geometry.hasCustomGap) {
                    geometry.keyGapDp
                        .coerceIn(KeyboardGeometry.MIN_GAP_DP, KeyboardGeometry.MAX_GAP_DP)
                } else {
                    KeyboardGeometry.UNSET
                },
            )
            .putFloat(
                key(scope, KEY_RADIUS),
                if (geometry.keyCornerRadiusDp >= 0f) {
                    geometry.keyCornerRadiusDp.coerceIn(
                        KeyboardGeometry.MIN_RADIUS_DP,
                        KeyboardGeometry.MAX_RADIUS_DP,
                    )
                } else {
                    KeyboardGeometry.UNSET
                },
            )
            .putFloat(
                key(scope, KEY_FN_RATIO),
                finiteOrDefault(geometry.functionKeyWidthRatio, 1f)
                    .coerceIn(KeyboardGeometry.MIN_FN_RATIO, KeyboardGeometry.MAX_FN_RATIO),
            )
            .apply()
    }

    /** 恢复某个作用域的键盘尺寸默认值 */
    fun resetGeometry(scope: KeyboardScope) {
        prefs.edit()
            .remove(key(scope, KEY_LEVEL))
            .remove(key(scope, KEY_HEIGHT_FACTOR))
            .remove(key(scope, KEY_GAP))
            .remove(key(scope, KEY_RADIUS))
            .remove(key(scope, KEY_FN_RATIO))
            .apply()
    }

    // ---------------------------------------------------------------- 外观

    /** 配色主题（默认「标准」，即原有的白 / 黑 / 灰 + 蓝） */
    var palette: KeyboardPalette
        // 类型被写坏（同步/手改）时按默认处理，不让设置页/输入法崩
        get() {
            val stored = KeyboardPalette.fromName(
                runCatching { prefs.getString(KEY_PALETTE, null) }.getOrNull(),
            )
            if (stored != KeyboardPalette.FLOATING_MODULE) return stored
            // 旧「悬浮模块」皮肤迁移：本质是默认皮肤 + 悬浮胶囊开启。
            // 落盘映射（标准 + 开关开），不丢已选用户的形态；之后
            // 关开关只回标准顶栏，不再跳回旧皮肤条目。
            prefs.edit()
                .putString(KEY_PALETTE, KeyboardPalette.STANDARD.name)
                .putBoolean(KEY_FLOATING_CAPSULE, true)
                .apply()
            return KeyboardPalette.STANDARD
        }
        set(value) = prefs.edit().putString(
            KEY_PALETTE,
            // 旧条目不再作为皮肤写入（设置页已不展示），防外部误写复活
            if (value == KeyboardPalette.FLOATING_MODULE) {
                KeyboardPalette.STANDARD.name
            } else {
                value.name
            },
        ).apply()

    /** 悬浮胶囊开关（与配色主题正交，任意皮肤可开） */
    var floatingCapsule: Boolean
        get() = runCatching {
            if (prefs.contains(KEY_FLOATING_CAPSULE)) {
                prefs.getBoolean(KEY_FLOATING_CAPSULE, false)
            } else {
                // 迁移前旧皮肤用户：appearance() 可能先于 palette 读取，
                // 按旧条目判开，palette 读取时再落盘映射
                prefs.getString(KEY_PALETTE, null) == KeyboardPalette.FLOATING_MODULE.name
            }
        }.getOrDefault(false)
        set(value) = prefs.edit().putBoolean(KEY_FLOATING_CAPSULE, value).apply()

    /** 拟物琴键开关（与配色主题、悬浮胶囊正交，任意皮肤可开） */
    var pianoKeys: Boolean
        get() = runCatching { prefs.getBoolean(KEY_PIANO_KEYS, false) }.getOrDefault(false)
        set(value) = prefs.edit().putBoolean(KEY_PIANO_KEYS, value).apply()

    fun appearance(): AppearanceConfig {
        val colors = HashMap<AppearanceColor, Int>()
        AppearanceColor.entries.forEach { target ->
            // 类型不对 / 读取异常都不能让设置页或输入法挂掉
            val value = runCatching { prefs.getInt(colorKey(target), NO_COLOR) }.getOrDefault(NO_COLOR)
            if (value != NO_COLOR) colors[target] = value
        }
        val radii = HashMap<AppearanceRadius, Float>()
        AppearanceRadius.entries.forEach { target ->
            val value = runCatching {
                prefs.getFloat(radiusKey(target), AppearanceConfig.UNSET_RADIUS)
            }.getOrDefault(AppearanceConfig.UNSET_RADIUS)
            if (value.isFinite() && value != AppearanceConfig.UNSET_RADIUS) {
                radii[target] = value.coerceIn(target.minDp, target.maxDp)
            }
        }
        val backgroundAlpha = finiteOrDefault(
            runCatching {
                prefs.getFloat(
                    KEY_KEYBOARD_BACKGROUND_ALPHA,
                    AppearanceConfig.DEFAULT_KEYBOARD_BACKGROUND_ALPHA,
                )
            }.getOrDefault(AppearanceConfig.DEFAULT_KEYBOARD_BACKGROUND_ALPHA),
            AppearanceConfig.DEFAULT_KEYBOARD_BACKGROUND_ALPHA,
        ).coerceIn(
            AppearanceConfig.MIN_KEYBOARD_BACKGROUND_ALPHA,
            AppearanceConfig.MAX_KEYBOARD_BACKGROUND_ALPHA,
        )
        return AppearanceConfig(
            colors,
            radii,
            keyboardBackgroundAlpha = backgroundAlpha,
            floatingCapsule = floatingCapsule,
            pianoKeys = pianoKeys,
        )
    }

    /** 设置 / 清除某个颜色项（传 null 表示恢复默认） */
    fun setColor(target: AppearanceColor, @ColorInt value: Int?) {
        prefs.edit().apply {
            if (value == null) remove(colorKey(target)) else putInt(colorKey(target), value)
        }.apply()
    }

    /** 设置 / 清除某个圆角项（传 null 表示恢复默认） */
    fun setRadius(target: AppearanceRadius, value: Float?) {
        prefs.edit().apply {
            if (value == null || !value.isFinite()) {
                remove(radiusKey(target))
            } else {
                putFloat(radiusKey(target), value.coerceIn(target.minDp, target.maxDp))
            }
        }.apply()
    }

    /** 设置键盘背景不透明度（0～1） */
    fun setKeyboardBackgroundAlpha(value: Float) {
        prefs.edit()
            .putFloat(
                KEY_KEYBOARD_BACKGROUND_ALPHA,
                finiteOrDefault(value, AppearanceConfig.DEFAULT_KEYBOARD_BACKGROUND_ALPHA)
                    .coerceIn(
                        AppearanceConfig.MIN_KEYBOARD_BACKGROUND_ALPHA,
                        AppearanceConfig.MAX_KEYBOARD_BACKGROUND_ALPHA,
                    ),
            )
            .apply()
    }

    // 无模糊强度设置：不透明度只改 alpha，不做整窗背景模糊。
    // 旧版本遗留的 keyboard_blur_strength 键不再读取，仅在恢复默认时清掉。

    /** 一键恢复默认外观（白 / 黑 / 灰 + 少量蓝，配色主题回到「标准」） */
    fun resetAppearance() {
        prefs.edit().apply {
            AppearanceColor.entries.forEach { remove(colorKey(it)) }
            AppearanceRadius.entries.forEach { remove(radiusKey(it)) }
            remove(KEY_KEYBOARD_BACKGROUND_ALPHA)
            remove(KEY_KEYBOARD_BLUR_STRENGTH)
            remove(KEY_PALETTE)
            remove(KEY_FLOATING_CAPSULE)
            remove(KEY_PIANO_KEYS)
        }.apply()
    }

    // ---------------------------------------------------------------- 内部

    private fun key(scope: KeyboardScope, suffix: String): String =
        "kbd_${scope.name.lowercase()}_$suffix"

    private fun colorKey(target: AppearanceColor): String = "color_${target.name.lowercase()}"

    private fun radiusKey(target: AppearanceRadius): String = "radius_${target.name.lowercase()}"

    companion object {
        const val FILE_NAME = "board_ui_settings"

        private const val TAG = "BoardUiSettings"

        /** 颜色未设置时的哨兵值 */
        private const val NO_COLOR = 0

        private const val KEY_PALETTE = "palette"
        private const val KEY_FLOATING_CAPSULE = "floating_capsule"
        private const val KEY_PIANO_KEYS = "piano_keys"
        private const val KEY_KEYBOARD_BACKGROUND_ALPHA = "keyboard_background_alpha"
        private const val KEY_KEYBOARD_BLUR_STRENGTH = "keyboard_blur_strength"
        private const val KEY_LEVEL = "height_level"
        private const val KEY_HEIGHT_FACTOR = "height_factor"
        private const val KEY_GAP = "key_gap"
        private const val KEY_RADIUS = "key_radius"
        private const val KEY_FN_RATIO = "fn_width_ratio"
    }
}
