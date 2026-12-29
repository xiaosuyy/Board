package com.board.ime.ui

import android.content.Context
import android.content.res.Configuration
import android.util.TypedValue
import androidx.annotation.ColorInt
import androidx.annotation.ColorRes
import androidx.annotation.DimenRes
import com.board.ime.R
import com.board.ime.settings.CandidateTextSize
import com.board.ime.settings.KeyboardPalette
import com.board.ime.settings.ThemeMode
import kotlin.math.roundToInt

/**
 * 键盘渲染参数：颜色 + 尺寸（一次性解析好，View 层不再读资源）。
 *
 * - 颜色全部来自 res/values/colors.xml（kb_light_* / kb_dark_*）
 * - 尺寸来自 dimens.xml；候选词字号来自设置（[CandidateTextSize]），可即时生效
 * - 顶部面板高度是**唯一固定值**（[topPanelHeight]），各面板状态共用
 */
data class KeyboardTheme(
    val isDark: Boolean,

    @param:ColorInt val keyboardBackground: Int,
    @param:ColorInt val keyBackground: Int,
    @param:ColorInt val keyPressedBackground: Int,
    @param:ColorInt val functionKeyBackground: Int,
    @param:ColorInt val functionKeyPressedBackground: Int,
    @param:ColorInt val keyText: Int,
    @param:ColorInt val functionKeyText: Int,
    @param:ColorInt val accent: Int,
    @param:ColorInt val accentText: Int,
    @param:ColorInt val divider: Int,

    /** 顶部面板背景：TOOLBAR / CANDIDATES / MORE / CLIPBOARD 全部使用同一个颜色 */
    @param:ColorInt val panelBackground: Int,
    /** 工具栏背景（默认与 [panelBackground] 相同，可单独自定义） */
    @param:ColorInt val toolbarBackground: Int,
    @param:ColorInt val candidateText: Int,
    @param:ColorInt val candidateMutedText: Int,
    @param:ColorInt val candidateSelectedBackground: Int,
    @param:ColorInt val candidateSelectedText: Int,
    @param:ColorInt val panelSurface: Int,
    @param:ColorInt val panelSurfacePressed: Int,
    @param:ColorInt val iconColor: Int,

    // ---- 键盘尺寸（竖屏默认值；横屏悬浮尺寸由 KeyboardLayoutCalculator 计算）----
    val keyCornerRadius: Float,
    val keyGapHorizontal: Float,
    val keyGapVertical: Float,
    val keyHeight: Float,
    val keyboardPaddingHorizontal: Float,
    val keyboardPaddingVertical: Float,
    val keyTextSize: Float,
    val functionKeyTextSize: Float,

    // ---- 顶部面板：固定高度 + 各状态内部尺寸 ----
    val topPanelHeight: Int,
    val panelHorizontalPadding: Int,
    val panelCornerRadius: Float,
    val panelPillCornerRadius: Float,
    val dividerHeight: Int,
    val toolRowHeight: Int,
    val toolIconSize: Float,
    val toolHitSize: Int,
    val toolSidePadding: Int,
    val moreItemWidth: Int,
    val moreIconSize: Float,
    val moreLabelSize: Float,

    // ---- 候选词 ----
    val candidateTextSize: Float,
    val pinyinTextSize: Float,
    /** 候选英文释义字号（辅助信息，明显小于 [candidateTextSize]） */
    val candidateEnglishTextSize: Float,
    /** 候选 / 拼音 pill 的紧凑高度：无论面板多高，背景都只是一小块圆角 */
    val candidateChipHeight: Int,
    val candidateCornerRadius: Float,
    val candidateMinWidth: Int,
    val candidatePaddingHorizontal: Int,

    // ---- 剪贴板内容区 ----
    val clipboardCardMinHeight: Int,
    val clipboardCardRadius: Float,
    val clipboardGridGap: Int,
    val clipboardPadding: Int,
    val clipboardTextSize: Float,
    val clipboardTitleSize: Float,
    val clipboardSectionSize: Float,
    /** 搜索模式下结果区的高度上限：既要看得见几条，又不能把输入法顶得很高 */
    val clipboardSearchMaxHeight: Int,
    /** 卡片底部动作条（收藏 / 固定 / 删除…）按钮高度 */
    val clipboardActionHeight: Int,
    val clipboardActionTextSize: Float,
    /** 卡片右上角「固定 / 收藏」小标记尺寸 */
    val clipboardBadgeSize: Float,
    /** 搜索框里的光标宽度 */
    val clipboardCaretWidth: Float,

    // ---- 统一设计令牌（只有三档圆角 / 一档间距梯度 / 三档图标尺寸）----
    val radiusSmall: Float,
    val radiusMedium: Float,
    val radiusLarge: Float,
    val spaceXs: Int,
    val spaceS: Int,
    val spaceM: Int,
    val spaceL: Int,
    val spaceXl: Int,
    val iconSmall: Float,
    val iconMedium: Float,
    val iconLarge: Float,

    // ---- 皮肤专用（粉白胶囊等）；null = 沿用通用配色 ----
    /** 底行键专用底色（空格 / 符号 / 123 / 中英 / 回车） */
    @param:ColorInt val bottomKeyBackground: Int? = null,
    @param:ColorInt val bottomKeyPressedBackground: Int? = null,
    @param:ColorInt val bottomKeyText: Int? = null,
    /** 工具栏胶囊条底色；null = 工具栏透明 */
    @param:ColorInt val toolbarCapsuleBackground: Int? = null,
    /** 配色主题自带键帽圆角（px）；用户显式圆角（外观/几何）优先于它 */
    val paletteKeyCornerRadiusPx: Float? = null,
    /** 皮肤自带可爱手写字体（粉白胶囊）：键面/候选/工具栏/底行文字使用 */
    val useHandwrittenFont: Boolean = false,
    /** 「更多」入口专属形象（仅粉白胶囊） */
    val useKittyMoreIcon: Boolean = false,
    /** 字母键小写显示（雾灰）；Shift / 大写锁定时仍大写 */
    val lowercaseLetters: Boolean = false,
    /** 空格用中文「空格」标签（雾灰，含英文层） */
    val chineseSpaceLabel: Boolean = false,
    /** 键帽柔和投影 + 弱高光边（雾灰扁平） */
    val softKeyShadow: Boolean = false,
    /**
     * 悬浮胶囊形态（设置开关，与皮肤正交）：主条与圆形更多钮分离，
     * 展开时融合。旧「悬浮模块」皮肤已映射为标准皮肤 + 此开关。
     */
    val floatingModule: Boolean = false,
    /**
     * 悬浮模块面色（圆钮/主条/融合胶囊共用，半透磨砂）：由当前皮肤
     * 派生——胶囊皮肤用其胶囊面、其它皮肤用 panelSurface，alpha 封顶
     * 80% 只透模块本身；不借其它皮肤颜色，避免串色。
     */
    @param:ColorInt val floatingModuleSurface: Int = 0,
    /**
     * 拟物琴键形态（设置开关，与皮肤/悬浮胶囊正交）：键盘区换合成器
     * 面板渲染，皮肤配色让位给拟物银白（深色为深灰铝）；顶栏候选/
     * 工具逻辑不变，材质随本主题的面板色走。
     */
    val pianoKeys: Boolean = false,
) {
    /**
     * 键盘背景板（tray）圆角：粉白胶囊皮肤背景板方角铺满（半径 0，
     * 停靠/悬浮均方角，用户显式键盘圆角也不覆盖皮肤要求）；
     * 其它主题沿用 [radiusLarge]。
     */
    val trayRadiusPx: Float
        get() = if (toolbarCapsuleBackground != null && !floatingModule) 0f else radiusLarge

    companion object {

        fun from(
            context: Context,
            mode: ThemeMode,
            candidateSize: CandidateTextSize = CandidateTextSize.STANDARD,
            geometry: com.board.ime.settings.KeyboardGeometry =
                com.board.ime.settings.KeyboardGeometry.DEFAULT,
            appearance: com.board.ime.settings.AppearanceConfig =
                com.board.ime.settings.AppearanceConfig.DEFAULT,
            palette: KeyboardPalette = KeyboardPalette.STANDARD,
        ): KeyboardTheme {
            // 粉白胶囊手写字体后台预热，视图 applyTheme 时大概率已缓存
            if (palette == KeyboardPalette.CAPSULE) CapsuleFont.get(context)
            val isDark = when (mode) {
                ThemeMode.SYSTEM -> isSystemNight(context)
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
            }
            return create(context, isDark, candidateSize, geometry, appearance, palette)
        }

        fun isSystemNight(context: Context): Boolean {
            val uiMode = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
            return uiMode == Configuration.UI_MODE_NIGHT_YES
        }

        private fun create(
            context: Context,
            isDark: Boolean,
            candidateSize: CandidateTextSize,
            geometry: com.board.ime.settings.KeyboardGeometry,
            appearance: com.board.ime.settings.AppearanceConfig,
            palette: KeyboardPalette,
        ): KeyboardTheme {
            val res = context.resources
            // 配色主题只覆盖「默认值」；手动改过的颜色仍由 withOverrides 优先
            val paletteColors = palette.colors(isDark)

            fun color(@ColorRes light: Int, @ColorRes dark: Int): Int =
                res.getColor(if (isDark) dark else light, null)

            fun color(paletteValue: Int?, @ColorRes light: Int, @ColorRes dark: Int): Int =
                paletteValue ?: color(light, dark)

            fun dimen(@DimenRes id: Int): Float = res.getDimensionPixelSize(id).toFloat()

            fun sp(value: Float): Float = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP,
                value,
                res.displayMetrics,
            )

            val density = res.displayMetrics.density
            // 悬浮胶囊开关与皮肤正交；旧悬浮模块条目直传时仍按开处理（兼容）
            val floatingModule = appearance.floatingCapsule ||
                palette == KeyboardPalette.FLOATING_MODULE
            val pianoKeys = appearance.pianoKeys

            val base = KeyboardTheme(
                isDark = isDark,

                keyboardBackground = color(
                    paletteColors?.keyboardBackground,
                    R.color.kb_light_background,
                    R.color.kb_dark_background,
                ),
                keyBackground = color(
                    paletteColors?.keyBackground,
                    R.color.kb_light_key,
                    R.color.kb_dark_key,
                ),
                keyPressedBackground = color(
                    paletteColors?.keyPressedBackground,
                    R.color.kb_light_key_pressed,
                    R.color.kb_dark_key_pressed,
                ),
                functionKeyBackground = color(
                    paletteColors?.functionKeyBackground,
                    R.color.kb_light_key_functional,
                    R.color.kb_dark_key_functional,
                ),
                functionKeyPressedBackground = color(
                    paletteColors?.functionKeyPressedBackground,
                    R.color.kb_light_key_functional_pressed,
                    R.color.kb_dark_key_functional_pressed,
                ),
                keyText = color(
                    paletteColors?.keyText,
                    R.color.kb_light_key_text,
                    R.color.kb_dark_key_text,
                ),
                functionKeyText = color(
                    paletteColors?.functionKeyText,
                    R.color.kb_light_key_text_functional,
                    R.color.kb_dark_key_text_functional,
                ),
                accent = color(paletteColors?.accent, R.color.kb_light_accent, R.color.kb_dark_accent),
                accentText = color(
                    paletteColors?.accentText,
                    R.color.kb_light_accent_text,
                    R.color.kb_dark_accent_text,
                ),
                divider = color(
                    paletteColors?.divider,
                    R.color.kb_light_divider,
                    R.color.kb_dark_divider,
                ),

                panelBackground = color(
                    paletteColors?.panelBackground,
                    R.color.kb_light_candidate_bar,
                    R.color.kb_dark_candidate_bar,
                ),
                toolbarBackground = color(
                    paletteColors?.toolbarBackground,
                    R.color.kb_light_candidate_bar,
                    R.color.kb_dark_candidate_bar,
                ),
                candidateText = color(
                    paletteColors?.candidateText,
                    R.color.kb_light_candidate_text,
                    R.color.kb_dark_candidate_text,
                ),
                candidateMutedText = color(
                    paletteColors?.candidateMutedText,
                    R.color.kb_light_candidate_text_muted,
                    R.color.kb_dark_candidate_text_muted,
                ),
                candidateSelectedBackground = color(
                    paletteColors?.candidateSelectedBackground,
                    R.color.kb_light_candidate_selected_bg,
                    R.color.kb_dark_candidate_selected_bg,
                ),
                candidateSelectedText = color(
                    paletteColors?.candidateSelectedText,
                    R.color.kb_light_candidate_selected_text,
                    R.color.kb_dark_candidate_selected_text,
                ),
                panelSurface = color(
                    paletteColors?.panelSurface,
                    R.color.kb_light_panel_surface,
                    R.color.kb_dark_panel_surface,
                ),
                panelSurfacePressed = color(
                    paletteColors?.panelSurfacePressed,
                    R.color.kb_light_panel_surface_pressed,
                    R.color.kb_dark_panel_surface_pressed,
                ),
                iconColor = color(paletteColors?.iconColor, R.color.kb_light_icon, R.color.kb_dark_icon),

                keyCornerRadius = paletteColors?.keyCornerRadiusDp?.times(density)
                    ?: dimen(R.dimen.kb_key_corner_radius),
                keyGapHorizontal = dimen(R.dimen.kb_key_gap_horizontal),
                keyGapVertical = dimen(R.dimen.kb_key_gap_vertical),
                keyHeight = dimen(R.dimen.kb_key_height),
                keyboardPaddingHorizontal = dimen(R.dimen.kb_keyboard_padding_horizontal),
                keyboardPaddingVertical = dimen(R.dimen.kb_keyboard_padding_vertical),
                keyTextSize = dimen(R.dimen.kb_key_text_size),
                functionKeyTextSize = dimen(R.dimen.kb_key_text_size_function),

                // 悬浮胶囊：顶栏降一档，圆钮与候选/工具主条同为 38dp 等高对齐
                topPanelHeight = if (floatingModule) {
                    (com.board.ime.ui.panel.FloatingModuleGeometry.PANEL_HEIGHT_DP * density)
                        .roundToInt()
                } else {
                    dimen(R.dimen.kb_top_panel_height).toInt()
                },
                panelHorizontalPadding = dimen(R.dimen.kb_panel_horizontal_padding).toInt(),
                panelCornerRadius = dimen(R.dimen.kb_panel_corner_radius),
                panelPillCornerRadius = dimen(R.dimen.kb_panel_pill_corner_radius),
                dividerHeight = dimen(R.dimen.kb_divider_height).toInt().coerceAtLeast(1),
                toolRowHeight = dimen(R.dimen.kb_tool_row_height).toInt(),
                toolIconSize = dimen(R.dimen.kb_tool_icon_size),
                toolHitSize = dimen(R.dimen.kb_tool_hit_size).toInt(),
                toolSidePadding = dimen(R.dimen.kb_tool_side_padding).toInt(),
                moreItemWidth = dimen(R.dimen.kb_more_item_width).toInt(),
                moreIconSize = dimen(R.dimen.kb_more_icon_size),
                moreLabelSize = dimen(R.dimen.kb_more_label_size),

                candidateTextSize = sp(candidateSize.candidateSp),
                pinyinTextSize = sp(candidateSize.pinyinSp),
                candidateEnglishTextSize = sp(candidateSize.englishGlossSp),
                candidateChipHeight = dimen(R.dimen.kb_candidate_chip_height).toInt(),
                candidateCornerRadius = dimen(R.dimen.kb_panel_pill_corner_radius),
                candidateMinWidth = dimen(R.dimen.kb_candidate_min_width).toInt(),
                candidatePaddingHorizontal = (candidateSize.horizontalPaddingDp * density).toInt(),

                clipboardCardMinHeight = dimen(R.dimen.kb_clipboard_card_min_height).toInt(),
                clipboardCardRadius = dimen(R.dimen.kb_clipboard_card_radius),
                clipboardGridGap = dimen(R.dimen.kb_clipboard_grid_gap).toInt(),
                clipboardPadding = dimen(R.dimen.kb_clipboard_padding).toInt(),
                clipboardTextSize = dimen(R.dimen.kb_clipboard_text_size),
                clipboardTitleSize = dimen(R.dimen.kb_clipboard_title_size),
                clipboardSectionSize = dimen(R.dimen.kb_clipboard_section_size),
                clipboardSearchMaxHeight = dimen(R.dimen.kb_clipboard_search_max_height).toInt(),
                clipboardActionHeight = dimen(R.dimen.kb_clipboard_action_height).toInt(),
                clipboardActionTextSize = dimen(R.dimen.kb_clipboard_action_text_size),
                clipboardBadgeSize = dimen(R.dimen.kb_clipboard_badge_size),
                clipboardCaretWidth = dimen(R.dimen.kb_clipboard_caret_width),
                radiusSmall = dimen(R.dimen.kb_radius_small),
                radiusMedium = dimen(R.dimen.kb_radius_medium),
                radiusLarge = dimen(R.dimen.kb_radius_large),
                spaceXs = dimen(R.dimen.kb_space_xs).toInt(),
                spaceS = dimen(R.dimen.kb_space_s).toInt(),
                spaceM = dimen(R.dimen.kb_space_m).toInt(),
                spaceL = dimen(R.dimen.kb_space_l).toInt(),
                spaceXl = dimen(R.dimen.kb_space_xl).toInt(),
                iconSmall = dimen(R.dimen.kb_icon_small),
                iconMedium = dimen(R.dimen.kb_icon_medium),
                iconLarge = dimen(R.dimen.kb_icon_large),
                bottomKeyBackground = paletteColors?.bottomKeyBackground,
                bottomKeyPressedBackground = paletteColors?.bottomKeyPressedBackground,
                bottomKeyText = paletteColors?.bottomKeyText,
                toolbarCapsuleBackground = paletteColors?.toolbarCapsuleBackground,
                paletteKeyCornerRadiusPx = paletteColors?.keyCornerRadiusDp?.times(density),
                useHandwrittenFont = paletteColors?.useHandwrittenFont ?: false,
                useKittyMoreIcon = paletteColors?.useKittyMoreIcon ?: false,
                lowercaseLetters = paletteColors?.lowercaseLetters ?: false,
                chineseSpaceLabel = paletteColors?.chineseSpaceLabel ?: false,
                softKeyShadow = paletteColors?.softKeyShadow ?: false,
                floatingModule = floatingModule,
                pianoKeys = pianoKeys,
                floatingModuleSurface = moduleSurface(
                    paletteColors?.toolbarCapsuleBackground
                        ?: color(
                            paletteColors?.panelSurface,
                            R.color.kb_light_panel_surface,
                            R.color.kb_dark_panel_surface,
                        ),
                ),
            )
            return base.withOverrides(geometry, appearance, density)
        }

        /**
         * 叠加用户自定义的尺寸 / 颜色 / 圆角。
         *
         * 原则：**没配置的项一律保持设计默认**，所以默认视觉与旧版本一致。
         * 另外还会做两件防御：
         * 1. 用户改了底色但没改文字色时，自动挑黑 / 白保证对比度（不会出现「白底白字」）
         * 2. 所有圆角都夹在 `AppearanceRadius` 的上下限内，拖不出畸形 UI
         */
        private fun KeyboardTheme.withOverrides(
            geometry: com.board.ime.settings.KeyboardGeometry,
            appearance: com.board.ime.settings.AppearanceConfig,
            density: Float,
        ): KeyboardTheme {
            val keyRadius = appearance.radiusDp(
                com.board.ime.settings.AppearanceRadius.KEY,
                keyCornerRadius / density,
            ) * density
            val chipRadius = appearance.radiusDp(
                com.board.ime.settings.AppearanceRadius.CANDIDATE_CHIP,
                candidateCornerRadius / density,
            ) * density
            val keyboardRadius = appearance.radiusDp(
                com.board.ime.settings.AppearanceRadius.KEYBOARD,
                radiusLarge / density,
            ) * density
            val cardRadius = appearance.radiusDp(
                com.board.ime.settings.AppearanceRadius.CLIPBOARD_CARD,
                clipboardCardRadius / density,
            ) * density

            val keyBackgroundOverride = appearance.color(
                com.board.ime.settings.AppearanceColor.KEY_BACKGROUND,
            )
            val selectedBackgroundOverride = appearance.color(
                com.board.ime.settings.AppearanceColor.CANDIDATE_SELECTED,
            )
            val accentOverride = appearance.color(com.board.ime.settings.AppearanceColor.ACCENT)
            val keyboardBackgroundOverride = appearance.color(
                com.board.ime.settings.AppearanceColor.KEYBOARD_BACKGROUND,
            )

            val keyTextOverride =
                appearance.color(com.board.ime.settings.AppearanceColor.KEY_TEXT)
            val resolvedKeyText = keyTextOverride
                ?: keyBackgroundOverride?.let(::autoTextColor)
                ?: keyText
            // 胶囊皮肤候选/工具栏文字落在胶囊面（白/梅紫/蓝灰）上，不落在
            // 键盘底色上：用户只改键盘背景时不能按新底色自动换候选字色，
            // 否则浅色胶囊面会出现白字（改深底）或深面出现黑字（改浅底）。
            val resolvedCandidateText = appearance.color(
                com.board.ime.settings.AppearanceColor.CANDIDATE_TEXT,
            )
                ?: if (toolbarCapsuleBackground == null) {
                    keyboardBackgroundOverride?.let(::autoTextColor)
                } else {
                    null
                }
                ?: candidateText
            // 无胶囊面时工具栏图标 / 次要字 / 分隔线同样落在整体背景上：
            // 只改背景不改字色时一并按新底色派生，避免深底上留深灰图标。
            // 有胶囊面时它们落在胶囊面上，保持皮肤原色。
            val onCustomBackground = keyboardBackgroundOverride != null &&
                toolbarCapsuleBackground == null
            val resolvedMutedText = if (onCustomBackground) {
                blend(resolvedCandidateText, keyboardBackgroundOverride!!, 0.42f)
            } else {
                candidateMutedText
            }
            val resolvedIconColor = if (onCustomBackground) {
                blend(resolvedCandidateText, keyboardBackgroundOverride!!, 0.18f)
            } else {
                iconColor
            }
            val resolvedDivider = if (onCustomBackground) {
                blend(keyboardBackgroundOverride!!, resolvedCandidateText, 0.16f)
            } else {
                divider
            }
            val safeGapDp = geometry.keyGapDp.takeIf { it.isFinite() }
                ?.coerceIn(
                    com.board.ime.settings.KeyboardGeometry.MIN_GAP_DP,
                    com.board.ime.settings.KeyboardGeometry.MAX_GAP_DP,
                )

            // 不透明度滑块的作用范围按皮肤分：
            // - 普通皮肤：键盘/工具栏/候选栏背景合并为「整体键盘背景」，
            //   三个区域同色、同透明度，中间不再有分界线；
            // - 悬浮模块：托盘（按键区背景板）恒不透明，滑块不得把整个
            //   背景板变透（否则按键悬空、顶栏模块与托盘一起糊掉），
            //   改为只缩放模块面色 alpha（圆钮/主条玻璃面及其同族的
            //   panelSurface 面），默认 0.97 时几乎无变化，拖低模块变透、
            //   托盘与按键保持实心。
            if (pianoKeys) {
                // 拟物琴键：皮肤与自定义颜色全部让位给合成器面板配色
                // （银白铝 / 深灰铝），只保留几何高度/间距；手写字体与
                // 胶囊面关闭，键帽由 KeyboardView 拟物分支绘制。
                val panel = if (isDark) 0xFF3A3D42.toInt() else 0xFFE8E9EB.toInt()
                val panelText = if (isDark) 0xFFF0F1F3.toInt() else 0xFF232527.toInt()
                return copy(
                    keyboardBackground = panel,
                    keyBackground = if (isDark) 0xFF4A4D52.toInt() else 0xFFF7F7F5.toInt(),
                    keyPressedBackground = if (isDark) 0xFF5A5D62.toInt() else 0xFFE2E3E5.toInt(),
                    functionKeyBackground = if (isDark) 0xFF43464B.toInt() else 0xFFECECEE.toInt(),
                    functionKeyPressedBackground = if (isDark) 0xFF54575C.toInt() else 0xFFDCDDDF.toInt(),
                    keyText = panelText,
                    functionKeyText = panelText,
                    accent = 0xFFD8402E.toInt(),
                    accentText = 0xFFFFFFFF.toInt(),
                    divider = if (isDark) 0xFF26282C.toInt() else 0xFFC9CACD.toInt(),
                    panelBackground = panel,
                    toolbarBackground = panel,
                    candidateText = panelText,
                    candidateMutedText = if (isDark) 0xFFB9BCC1.toInt() else 0xFF6E7073.toInt(),
                    candidateSelectedBackground = if (isDark) 0xFF26282C.toInt() else 0xFF232527.toInt(),
                    candidateSelectedText = 0xFFFFFFFF.toInt(),
                    panelSurface = if (isDark) 0xFF2E3034.toInt() else 0xFFF2F2F0.toInt(),
                    panelSurfacePressed = if (isDark) 0xFF3E4045.toInt() else 0xFFE0E1E3.toInt(),
                    iconColor = panelText,
                    bottomKeyBackground = null,
                    bottomKeyPressedBackground = null,
                    bottomKeyText = null,
                    toolbarCapsuleBackground = null,
                    useHandwrittenFont = false,
                    // 琴键键面是自己的拟物语言：小写 / 中文空格标签 / 雾灰柔影不带入
                    lowercaseLetters = false,
                    chineseSpaceLabel = false,
                    softKeyShadow = false,
                    floatingModuleSurface = moduleSurface(panel),
                    keyHeight = keyHeight * geometry.heightFactor,
                    keyGapHorizontal = if (geometry.hasCustomGap && safeGapDp != null) {
                        safeGapDp * density
                    } else {
                        keyGapHorizontal
                    },
                    keyGapVertical = if (geometry.hasCustomGap && safeGapDp != null) {
                        safeGapDp * density
                    } else {
                        keyGapVertical
                    },
                )
            }
            val backgroundAlpha = if (appearance.keyboardBackgroundAlpha.isFinite()) {
                appearance.keyboardBackgroundAlpha.coerceIn(0f, 1f)
            } else {
                1f
            }
            val resolvedKeyboardBackground = applyBackgroundAlpha(
                keyboardBackgroundOverride ?: keyboardBackground,
                if (floatingModule) 1f else backgroundAlpha,
            )
            val moduleAlphaScale = if (floatingModule) backgroundAlpha else 1f

            return copy(
                keyboardBackground = resolvedKeyboardBackground,
                keyBackground = keyBackgroundOverride ?: keyBackground,
                keyPressedBackground = keyBackgroundOverride?.let { pressedShade(it, 0.10f) }
                    ?: keyPressedBackground,
                functionKeyBackground = keyBackgroundOverride?.let { pressedShade(it, 0.04f) }
                    ?: functionKeyBackground,
                functionKeyPressedBackground = keyBackgroundOverride?.let { pressedShade(it, 0.12f) }
                    ?: functionKeyPressedBackground,
                keyText = resolvedKeyText,
                // 没改键色/键字时保留皮肤自己的功能键字色（深色胶囊与字母键
                // 字色并不相同）；旧实现无条件等于字母键字色，把皮肤差异抹掉
                functionKeyText = if (keyTextOverride != null || keyBackgroundOverride != null) {
                    resolvedKeyText
                } else {
                    functionKeyText
                },
                divider = resolvedDivider,
                accent = accentOverride ?: accent,
                accentText = accentOverride?.let(::autoTextColor) ?: accentText,
                panelBackground = resolvedKeyboardBackground,
                toolbarBackground = resolvedKeyboardBackground,
                candidateText = resolvedCandidateText,
                candidateMutedText = resolvedMutedText,
                iconColor = resolvedIconColor,
                // 悬浮模块面色随不透明度滑块缩放；非悬浮 scale=1 原样保留，
                // 胶囊等其它皮肤的胶囊面/面板面不受滑块影响（与旧行为一致）
                toolbarCapsuleBackground = toolbarCapsuleBackground?.let {
                    scaleAlpha(it, moduleAlphaScale)
                },
                // 模块面随不透明度滑块缩放；用户改键盘背景且皮肤无胶囊面时
                // 模块面跟随新底色（候选/图标字色已按新底色派生，不串色）
                floatingModuleSurface = scaleAlpha(
                    if (floatingModule && keyboardBackgroundOverride != null &&
                        toolbarCapsuleBackground == null
                    ) {
                        moduleSurface(keyboardBackgroundOverride)
                    } else {
                        floatingModuleSurface
                    },
                    moduleAlphaScale,
                ),
                panelSurface = scaleAlpha(panelSurface, moduleAlphaScale),
                panelSurfacePressed = scaleAlpha(panelSurfacePressed, moduleAlphaScale),
                candidateSelectedBackground = selectedBackgroundOverride ?: candidateSelectedBackground,
                candidateSelectedText = selectedBackgroundOverride?.let(::autoTextColor)
                    ?: candidateSelectedText,
                keyHeight = keyHeight * geometry.heightFactor,
                keyGapHorizontal = if (geometry.hasCustomGap && safeGapDp != null) {
                    safeGapDp * density
                } else {
                    keyGapHorizontal
                },
                keyGapVertical = if (geometry.hasCustomGap && safeGapDp != null) {
                    safeGapDp * density
                } else {
                    keyGapVertical
                },
                keyCornerRadius = keyRadius,
                candidateCornerRadius = chipRadius,
                panelPillCornerRadius = chipRadius,
                clipboardCardRadius = cardRadius,
                radiusLarge = keyboardRadius,
            )
        }

        /**
         * 按背景亮度自动挑黑 / 白文字，避免用户改色后文字看不见。
         * 阈值取黑白对比度交叉点附近（约 0.21）；旧阈值 0.55 会让
         * 中亮度底色（亮度 0.25~0.5）配白字，对比度只有 2~3.5:1。
         */
        private fun autoTextColor(background: Int): Int {
            val luminance = androidx.core.graphics.ColorUtils.calculateLuminance(background)
            return if (luminance > 0.21) {
                android.graphics.Color.rgb(0x22, 0x22, 0x24)
            } else {
                android.graphics.Color.rgb(0xF2, 0xF2, 0xF4)
            }
        }

        /**
         * 自定义键色的按下 / 功能键派生：浅键压深、深键提亮（方向按
         * 键色自身亮度，不按深浅模式——用户可以在浅色模式选深键）。
         * 旧实现一律乘系数压深，深键按下后与底色糊成一片。
         */
        private fun pressedShade(color: Int, amount: Float): Int {
            val luminance = androidx.core.graphics.ColorUtils.calculateLuminance(color)
            return if (luminance > 0.21) {
                blend(color, android.graphics.Color.BLACK, amount)
            } else {
                blend(color, android.graphics.Color.WHITE, amount)
            }
        }

        /** 从 [from] 向 [to] 混色（不透明）；只用于同色系派生 */
        private fun blend(from: Int, to: Int, amount: Float): Int {
            val t = amount.coerceIn(0f, 1f)
            fun channel(a: Int, b: Int): Int =
                (a + (b - a) * t).roundToInt().coerceIn(0, 255)
            return android.graphics.Color.rgb(
                channel(android.graphics.Color.red(from), android.graphics.Color.red(to)),
                channel(android.graphics.Color.green(from), android.graphics.Color.green(to)),
                channel(android.graphics.Color.blue(from), android.graphics.Color.blue(to)),
            )
        }

        /** 键盘背景不透明度：只改 alpha，不改变底色 RGB；坏值（NaN）按不透明 */
        private fun applyBackgroundAlpha(color: Int, alpha: Float): Int =
            androidx.core.graphics.ColorUtils.setAlphaComponent(
                color,
                ((if (alpha.isFinite()) alpha else 1f).coerceIn(0f, 1f) * 255).roundToInt(),
            )

        /** 模块面色：保留皮肤 RGB，alpha 封顶 80%（磨砂半透只在模块上） */
        private fun moduleSurface(color: Int): Int =
            KeyboardPalette.moduleSurfaceColor(color)

        /**
         * 按比例缩放颜色**自身**的 alpha（悬浮模块面色用）：面色本就是
         * 半透玻璃（alpha<255），滑块是乘数而非绝对值，拖到 1 恢复
         * 皮肤原面色、拖低更透；坏值按不缩放。
         */
        private fun scaleAlpha(color: Int, scale: Float): Int {
            val safeScale = if (scale.isFinite()) scale.coerceIn(0f, 1f) else 1f
            if (safeScale >= 1f) return color
            return androidx.core.graphics.ColorUtils.setAlphaComponent(
                color,
                (android.graphics.Color.alpha(color) * safeScale).roundToInt(),
            )
        }
    }
}
