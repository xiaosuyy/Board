package com.board.ime.settings

import androidx.annotation.ColorInt
import kotlin.math.roundToInt

/**
 * 一套配色在某个深浅模式下解析出的完整键盘颜色表。
 *
 * 每一项都对应 [com.board.ime.ui.KeyboardTheme] 的同名颜色字段，
 * View 层不需要知道颜色是「主题给的」还是「用户手改的」。
 */
data class PaletteColors(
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
    @param:ColorInt val panelBackground: Int,
    @param:ColorInt val toolbarBackground: Int,
    @param:ColorInt val candidateText: Int,
    @param:ColorInt val candidateMutedText: Int,
    @param:ColorInt val candidateSelectedBackground: Int,
    @param:ColorInt val candidateSelectedText: Int,
    @param:ColorInt val panelSurface: Int,
    @param:ColorInt val panelSurfacePressed: Int,
    @param:ColorInt val iconColor: Int,
    /** 底行键（空格/符号/中英/回车等）专属底色；null 表示沿用普通/功能键色。 */
    @param:ColorInt val bottomKeyBackground: Int? = null,
    @param:ColorInt val bottomKeyPressedBackground: Int? = null,
    /** 底行字色（深色胶囊底行仍浅粉时需深灰字）；null 沿用功能键字色 */
    @param:ColorInt val bottomKeyText: Int? = null,
    /** 工具栏胶囊条底色；null 表示不画胶囊条。 */
    @param:ColorInt val toolbarCapsuleBackground: Int? = null,
    /** 皮肤自带键帽圆角（dp）；null 表示用默认/用户几何设置。 */
    val keyCornerRadiusDp: Float? = null,
    /** 皮肤自带可爱手写字体（粉白胶囊）；false 沿用系统字体。 */
    val useHandwrittenFont: Boolean = false,
    /** 「更多」入口用专属形象替代原图标（仅粉白胶囊）；false 用原图标/头像逻辑。 */
    val useKittyMoreIcon: Boolean = false,
    /**
     * 悬浮模块皮肤：左侧圆形「更多」按钮与候选/工具主条分离悬浮，
     * 点更多时圆形底座延展与主条融合为连续功能栏（分离⇄融合动画）。
     */
    val floatingModule: Boolean = false,
    /** 字母键小写显示（雾灰）：Shift / 大写锁定时仍显示大写 */
    val lowercaseLetters: Boolean = false,
    /** 空格用中文「空格」标签（雾灰，含英文层）；回车仍用图标/动作名 */
    val chineseSpaceLabel: Boolean = false,
    /** 键帽柔和投影 + 弱玻璃高光边（雾灰扁平干净）；false 沿用默认投影/描边 */
    val softKeyShadow: Boolean = false,
)

/**
 * 键盘配色主题（外观 → 配色主题）。
 *
 * 每套主题都**同时**带浅色与深色两版；实际用哪版由「主题：跟随系统 / 浅色 / 深色」
 * 解析出的 isDark 决定，因此系统切到深色时键盘会自己跟着变。
 *
 * [STANDARD] 返回 null，表示继续用 `colors.xml` 里的默认配色（白 / 黑 / 灰 + 蓝），
 * 保证老用户升级后视觉不变。
 *
 * 每套主题只定义 5 个锚点（底色 / 按键 / 强调 / 文字 / 面板），
 * 按下态、功能键、分隔线、候选高亮等全部由锚点推导，避免手写色值互相打架。
 */
enum class KeyboardPalette(val label: String, val caption: String) {
    STANDARD("标准", "白 / 黑 / 灰 + 蓝"),
    CELADON("青瓷", "青绿 · 沉静"),
    SEASALT("海盐", "湛蓝 · 清爽"),
    TERRACOTTA("暖陶", "陶土 · 温暖"),
    SAKURA("樱雪", "樱粉 · 柔和"),
    WISTERIA("紫藤", "雾紫 · 雅致"),
    INKGOLD("墨金", "炭灰 · 琥珀"),
    CAPSULE("粉白胶囊", "胶囊键帽 · 粉白"),
    WHITE_CAPSULE("白胶囊", "胶囊键帽 · 白蓝"),
    MIST_GRAY("雾灰", "灰蓝底 · 白键帽"),
    // 旧条目仅作兼容解析：已映射为「标准 + 悬浮胶囊开关」，设置页不再展示
    FLOATING_MODULE("悬浮模块", "分离悬浮 · 融合展开"),
    ;

    /** 当前深浅模式下的完整颜色表；[STANDARD] 返回 null（沿用资源默认） */
    fun colors(isDark: Boolean): PaletteColors? {
        val table = when (this) {
            STANDARD -> return null
            CELADON -> if (isDark) DARK_CELADON else LIGHT_CELADON
            SEASALT -> if (isDark) DARK_SEASALT else LIGHT_SEASALT
            TERRACOTTA -> if (isDark) DARK_TERRACOTTA else LIGHT_TERRACOTTA
            SAKURA -> if (isDark) DARK_SAKURA else LIGHT_SAKURA
            WISTERIA -> if (isDark) DARK_WISTERIA else LIGHT_WISTERIA
            INKGOLD -> if (isDark) DARK_INKGOLD else LIGHT_INKGOLD
            CAPSULE -> return if (isDark) DARK_CAPSULE else LIGHT_CAPSULE
            WHITE_CAPSULE -> return if (isDark) DARK_WHITE_CAPSULE else LIGHT_WHITE_CAPSULE
            MIST_GRAY -> return if (isDark) DARK_MIST_GRAY else LIGHT_MIST_GRAY
            FLOATING_MODULE -> return if (isDark) DARK_FLOATING else LIGHT_FLOATING
        }
        return table.resolve(isDark)
    }

    companion object {
        /**
         * 悬浮胶囊模块面色派生：保留皮肤面色 RGB（胶囊皮肤用胶囊面、
         * 其它皮肤用 panelSurface，调用方选基色），alpha 封顶 80%，
         * 磨砂半透只落在模块本身，不借其它皮肤颜色。
         */
        fun moduleSurfaceColor(base: Int): Int {
            val alpha = minOf((base ushr 24) and 0xFF, 0xCC)
            return (alpha shl 24) or (base and 0x00FFFFFF)
        }

        fun fromName(value: String?): KeyboardPalette =
            entries.firstOrNull { it.name == value } ?: STANDARD

        // 锚点：底色 / 按键 / 强调 / 文字 / 面板
        private val LIGHT_CELADON = Anchors(c(0xFFE8F0EC), c(0xFFFAFDFB), c(0xFF2E7D5B), c(0xFF16241D), c(0xFFF3F8F5))
        private val DARK_CELADON = Anchors(c(0xFF0F1714), c(0xFF1D2823), c(0xFF63C89B), c(0xFFE8F3ED), c(0xFF151F1A))
        private val LIGHT_SEASALT = Anchors(c(0xFFE8EFF8), c(0xFFFBFDFF), c(0xFF245FB8), c(0xFF141E2C), c(0xFFF1F6FC))
        private val DARK_SEASALT = Anchors(c(0xFF0C1420), c(0xFF18232F), c(0xFF5A9BFF), c(0xFFE4EEFB), c(0xFF111B28))
        private val LIGHT_TERRACOTTA = Anchors(c(0xFFF5ECE2), c(0xFFFFFCF8), c(0xFFB45A36), c(0xFF2B1C13), c(0xFFFAF3EB))
        private val DARK_TERRACOTTA = Anchors(c(0xFF1B1310), c(0xFF2B211A), c(0xFFE08A5F), c(0xFFF5E9DE), c(0xFF231913))
        private val LIGHT_SAKURA = Anchors(c(0xFFF9EDF1), c(0xFFFFFBFD), c(0xFFB94E76), c(0xFF2F1A22), c(0xFFFDF4F7))
        private val DARK_SAKURA = Anchors(c(0xFF1C1216), c(0xFF2C1E24), c(0xFFEC7FA2), c(0xFFF8EAF0), c(0xFF241820))
        private val LIGHT_WISTERIA = Anchors(c(0xFFF1EEF9), c(0xFFFEFCFF), c(0xFF6349BF), c(0xFF221B33), c(0xFFF7F4FD))
        private val DARK_WISTERIA = Anchors(c(0xFF13101D), c(0xFF221C2E), c(0xFFA78BF0), c(0xFFEDE8FA), c(0xFF1B1626))
        private val LIGHT_INKGOLD = Anchors(c(0xFFF0F0EB), c(0xFFFFFFFF), c(0xFFA06A18), c(0xFF201F1B), c(0xFFF7F6F1))
        private val DARK_INKGOLD = Anchors(c(0xFF121417), c(0xFF1F2328), c(0xFFD9A443), c(0xFFECEEF1), c(0xFF1A1D21))


        // 粉白胶囊：浅灰底 + 白色大圆角胶囊键帽 + 粉色底行 + 白色工具栏胶囊条。
        // 功能键与字母键同为白色（不压灰），底行单独粉色，故不用锚点推导、显式给全表。
        private val LIGHT_CAPSULE = PaletteColors(
            keyboardBackground = c(0xFFE9E9EC),
            keyBackground = c(0xFFFFFFFF),
            keyPressedBackground = c(0xFFF0F0F3),
            functionKeyBackground = c(0xFFFFFFFF),
            functionKeyPressedBackground = c(0xFFF0F0F3),
            keyText = c(0xFF2B2B2E),
            functionKeyText = c(0xFF2B2B2E),
            accent = c(0xFFB84A6B),
            accentText = c(0xFFFFFFFF),
            divider = c(0xFFDEDEE3),
            panelBackground = c(0xFFE9E9EC),
            toolbarBackground = c(0xFFE9E9EC),
            candidateText = c(0xFF2B2B2E),
            candidateMutedText = c(0xFF73737D),
            candidateSelectedBackground = c(0xFFFBE9EE),
            candidateSelectedText = c(0xFFAD4263),
            panelSurface = c(0xFFFFFFFF),
            panelSurfacePressed = c(0xFFF0F0F3),
            iconColor = c(0xFF3A3A3E),
            bottomKeyBackground = c(0xFFFBE9EE),
            bottomKeyPressedBackground = c(0xFFF6D7E0),
            bottomKeyText = c(0xFF2B2B2E),
            toolbarCapsuleBackground = c(0xFFFFFFFF),
            keyCornerRadiusDp = 20f,
            useHandwrittenFont = true,
            useKittyMoreIcon = true,
        )
        // 深色粉白：不是把浅色整表压成中灰，而是同色相的梅紫深色层次——
        // 深梅底托住灰玫键帽，顶部面再亮一档，文字转暖白，底行保留浅粉。
        // 各层带粉紫色相，避免发黑/发灰脏；侧壁由键面压深派生，投影落在深梅底上。
        private val DARK_CAPSULE = PaletteColors(
            keyboardBackground = c(0xFF332A31),
            keyBackground = c(0xFF584A55),
            keyPressedBackground = c(0xFF6A5966),
            functionKeyBackground = c(0xFF4B3F49),
            functionKeyPressedBackground = c(0xFF5D4D5A),
            keyText = c(0xFFFFF3F7),
            functionKeyText = c(0xFFF2E3EA),
            accent = c(0xFFFFABC6),
            accentText = c(0xFF351923),
            divider = c(0xFF7D6A76),
            panelBackground = c(0xFF332A31),
            toolbarBackground = c(0xFF332A31),
            candidateText = c(0xFFFFF3F7),
            candidateMutedText = c(0xFFE8D8E0),
            candidateSelectedBackground = c(0xFF7A4B61),
            candidateSelectedText = c(0xFFFFE3EE),
            panelSurface = c(0xFF5F505C),
            panelSurfacePressed = c(0xFF71616E),
            iconColor = c(0xFFF3E2EA),
            // 深色模式底行粉色不变：仍浅粉 + 深梅字（用户指定）
            bottomKeyBackground = c(0xFFFBE9EE),
            bottomKeyPressedBackground = c(0xFFF6D7E0),
            bottomKeyText = c(0xFF3A2731),
            toolbarCapsuleBackground = c(0xFF685864),
            keyCornerRadiusDp = 20f,
            useHandwrittenFont = true,
            useKittyMoreIcon = true,
        )


        // 白胶囊：粉白胶囊同款立体/胶囊/顶部白胶囊，区别：底行用默认键盘色
        // （白键/功能键同白、回车强调蓝，不设 bottomKey*）、强调色默认蓝、
        // 默认字体、更多用原图标/头像。
        private val LIGHT_WHITE_CAPSULE = LIGHT_CAPSULE.copy(
            accent = c(0xFF2560E8),
            candidateSelectedBackground = c(0xFFE8EFFF),
            candidateSelectedText = c(0xFF2560E8),
            bottomKeyBackground = null,
            bottomKeyPressedBackground = null,
            bottomKeyText = null,
            useHandwrittenFont = false,
            useKittyMoreIcon = false,
        )
        // 深色白胶囊：独立蓝灰色系（不借粉白的梅紫底）——深蓝灰底、蓝灰键帽、
        // 顶部面亮一档、文字冷白、强调亮蓝；底行走默认色（功能键深一档、回车强调蓝）。
        private val DARK_WHITE_CAPSULE = DARK_CAPSULE.copy(
            keyboardBackground = c(0xFF26303E),
            keyBackground = c(0xFF46566C),
            keyPressedBackground = c(0xFF556A84),
            functionKeyBackground = c(0xFF39485D),
            functionKeyPressedBackground = c(0xFF485A72),
            keyText = c(0xFFF2F6FF),
            functionKeyText = c(0xFFDFE9F8),
            accent = c(0xFF9DBEFF),
            accentText = c(0xFF10203F),
            divider = c(0xFF647892),
            panelBackground = c(0xFF26303E),
            toolbarBackground = c(0xFF26303E),
            candidateText = c(0xFFF2F6FF),
            candidateMutedText = c(0xFFD8E3F2),
            candidateSelectedBackground = c(0xFF3D5A8A),
            candidateSelectedText = c(0xFFEAF1FF),
            panelSurface = c(0xFF4A5B72),
            panelSurfacePressed = c(0xFF5A6E89),
            iconColor = c(0xFFE4ECF8),
            bottomKeyBackground = null,
            bottomKeyPressedBackground = null,
            bottomKeyText = null,
            toolbarCapsuleBackground = c(0xFF53667F),
            useHandwrittenFont = false,
            useKittyMoreIcon = false,
        )

        // 雾灰：浅灰蓝底板 + 白色小圆角键帽 + 灰色功能键，小写字母、
        // 空格中文标签、回车图标，扁平干净。空格走普通键
        // 白色、123 / 符号 / 中EN / 回车走功能键灰，不设 bottomKey*；
        // 候选栏 / 工具栏与底板同色，子面板用白色面，与键帽同质感。
        // 与悬浮胶囊 / 拟物琴键正交：模块面由 panelSurface（白）派生。
        private val LIGHT_MIST_GRAY = PaletteColors(
            keyboardBackground = c(0xFFD6DAE0),
            keyBackground = c(0xFFFFFFFF),
            keyPressedBackground = c(0xFFE6EAF0),
            functionKeyBackground = c(0xFFB9BFC9),
            functionKeyPressedBackground = c(0xFFA7AEBB),
            keyText = c(0xFF1F2328),
            functionKeyText = c(0xFF22262D),
            accent = c(0xFF1D6FF2),
            accentText = c(0xFFFFFFFF),
            divider = c(0xFFC0C6D0),
            panelBackground = c(0xFFD6DAE0),
            toolbarBackground = c(0xFFD6DAE0),
            candidateText = c(0xFF1F2328),
            candidateMutedText = c(0xFF4C545F),
            candidateSelectedBackground = c(0xFFFFFFFF),
            candidateSelectedText = c(0xFF1663D9),
            panelSurface = c(0xFFFFFFFF),
            panelSurfacePressed = c(0xFFE6EAF0),
            iconColor = c(0xFF363D47),
            keyCornerRadiusDp = 7f,
            lowercaseLetters = true,
            chineseSpaceLabel = true,
            softKeyShadow = true,
        )
        // 深色雾灰：照用户截图——纯黑底板（候选栏同黑）、字母键中灰、
        // 功能键更深灰、白字；空格走字母键中灰、123/符号/中EN/回车
        // 走功能键深灰。强调蓝提亮配深字保对比度；
        // 小写 / 中文空格标签 / 柔影与浅色一致。
        private val DARK_MIST_GRAY = PaletteColors(
            keyboardBackground = c(0xFF000000),
            keyBackground = c(0xFF555555),
            keyPressedBackground = c(0xFF666666),
            functionKeyBackground = c(0xFF2C2C2C),
            functionKeyPressedBackground = c(0xFF3A3A3A),
            keyText = c(0xFFFFFFFF),
            functionKeyText = c(0xFFF2F2F2),
            accent = c(0xFF5B93FF),
            accentText = c(0xFF0A1428),
            divider = c(0xFF333333),
            panelBackground = c(0xFF000000),
            toolbarBackground = c(0xFF000000),
            candidateText = c(0xFFFFFFFF),
            candidateMutedText = c(0xFFB8B8B8),
            candidateSelectedBackground = c(0xFF555555),
            candidateSelectedText = c(0xFFD6E6FF),
            panelSurface = c(0xFF2C2C2C),
            panelSurfacePressed = c(0xFF3A3A3A),
            iconColor = c(0xFFF2F2F2),
            keyCornerRadiusDp = 7f,
            lowercaseLetters = true,
            chineseSpaceLabel = true,
            softKeyShadow = true,
        )

        // 悬浮模块·液态玻璃：底/键帽/文字与正常默认键盘一致，
        // 只在模块表面保留半透磨砂（主条/圆形更多钮同面色，融合无色差）。
        // 模块面不透明度足够高：浅色键盘压在深色宿主上时不透成灰条，
        // 与下方浅色键盘同属一套深浅判定（isDark 单一来源）。
        private val LIGHT_FLOATING = PaletteColors(
            keyboardBackground = c(0xFFF2F3F7),
            keyBackground = c(0xD9FFFFFF),
            keyPressedBackground = c(0xFFD9DCE1),
            functionKeyBackground = c(0xCCFFFFFF),
            functionKeyPressedBackground = c(0xFFD9DCE1),
            keyText = c(0xFF111418),
            functionKeyText = c(0xFF3C4248),
            accent = c(0xFF3D52D6),
            accentText = c(0xFFFFFFFF),
            divider = c(0xFFD8DADE),
            panelBackground = c(0xFFF7F8F9),
            toolbarBackground = c(0xFFF7F8F9),
            candidateText = c(0xFF111418),
            candidateMutedText = c(0xFF454B5E),
            candidateSelectedBackground = c(0xFFD9DDE3),
            candidateSelectedText = c(0xFF111418),
            panelSurface = c(0xCCFFFFFF),
            panelSurfacePressed = c(0xFFE6E9EC),
            iconColor = c(0xFF3C4248),
            toolbarCapsuleBackground = c(0xCCFFFFFF),
            keyCornerRadiusDp = 10f,
            floatingModule = true,
        )
        // 深色悬浮：与正常默认键盘深色模式完全一致（colors.xml kb_dark_*），
        // 不自创灰蓝；模块面取默认候选栏色半透磨砂。
        private val DARK_FLOATING = PaletteColors(
            keyboardBackground = c(0xFF262628),
            keyBackground = c(0xE64E4E52),
            keyPressedBackground = c(0xFF6A6A6E),
            functionKeyBackground = c(0xE64E4E52),
            functionKeyPressedBackground = c(0xFF6A6A6E),
            keyText = c(0xFFF2F4F6),
            functionKeyText = c(0xFFC3C9CF),
            accent = c(0xFF5B8CFF),
            accentText = c(0xFF0E1012),
            divider = c(0xFF2E2E32),
            panelBackground = c(0xFF232527),
            toolbarBackground = c(0xFF232527),
            candidateText = c(0xFFF2F4F6),
            candidateMutedText = c(0xFFC3C9CF),
            candidateSelectedBackground = c(0xFF45454A),
            candidateSelectedText = c(0xFFF2F4F6),
            panelSurface = c(0xCC2A2D31),
            panelSurfacePressed = c(0xFF45454A),
            iconColor = c(0xFFD7DCE1),
            toolbarCapsuleBackground = c(0xCC232527),
            keyCornerRadiusDp = 10f,
            floatingModule = true,
        )

        private fun c(value: Long): Int = value.toInt()
    }
}

/** 一套主题的 5 个锚点颜色 */
private data class Anchors(
    val background: Int,
    val key: Int,
    val accent: Int,
    val text: Int,
    val panel: Int,
)

/** 按锚点推导完整色表：按下态/功能键/分隔线/候选高亮都与底色同色相，不会花 */
private fun Anchors.resolve(isDark: Boolean): PaletteColors {
    val functionKey = blend(key, text, if (isDark) 0.10f else 0.13f)
    val keyPressed = blend(key, text, if (isDark) 0.20f else 0.16f)
    val functionPressed = blend(functionKey, text, if (isDark) 0.26f else 0.20f)
    val softAccent = blend(panel, accent, if (isDark) 0.28f else 0.16f)
    val surface = blend(panel, key, 0.55f)
    return PaletteColors(
        keyboardBackground = background,
        keyBackground = key,
        keyPressedBackground = keyPressed,
        functionKeyBackground = functionKey,
        functionKeyPressedBackground = functionPressed,
        keyText = text,
        functionKeyText = blend(text, key, 0.16f),
        accent = accent,
        accentText = autoTextColor(accent),
        divider = blend(background, text, if (isDark) 0.10f else 0.18f),
        panelBackground = panel,
        toolbarBackground = panel,
        candidateText = text,
        // 次要字（英文释义/提示，11sp 小字）：浅色混 0.42、深色混 0.50，
        // 旧值统一 0.55 时浅色对比度只有约 2.7:1，小字基本看不清
        candidateMutedText = blend(text, panel, if (isDark) 0.50f else 0.42f),
        candidateSelectedBackground = softAccent,
        candidateSelectedText = if (isDark) blend(accent, text, 0.30f) else blend(accent, text, 0.18f),
        panelSurface = surface,
        panelSurfacePressed = blend(surface, text, 0.10f),
        iconColor = blend(text, panel, 0.24f),
    )
}

/** 从 [from] 向 [to] 混色；只用于同色系推导，alpha 一律不透明 */
private fun blend(from: Int, to: Int, amount: Float): Int {
    val t = amount.coerceIn(0f, 1f)
    fun channel(shift: Int): Int {
        val a = (from shr shift) and 0xFF
        val b = (to shr shift) and 0xFF
        return (a + (b - a) * t).roundToInt().coerceIn(0, 255)
    }
    // 手工拼色不走 android.graphics.Color：单测 JVM 里 Color 是 stub
    // 返回 0，锚点皮肤色表在测试中会整表变黑、对比度无从验证
    return (0xFF shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
}

/**
 * 按背景亮度自动挑黑 / 白文字（强调色上要用）。
 * 阈值取黑白对比度交叉点附近（约 0.21）：旧阈值 0.55 会让所有深色
 * 配色的浅色强调色（亮度 0.33~0.46）配白字，对比度只有约 2:1，
 * 回车键文字基本看不清；改后配深字，对比度约 6~8:1。
 */
private fun autoTextColor(background: Int): Int {
    fun channel(shift: Int): Double {
        val c = ((background shr shift) and 0xFF) / 255.0
        return if (c <= 0.03928) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)
    }
    val luminance = 0.2126 * channel(16) + 0.7152 * channel(8) + 0.0722 * channel(0)
    return if (luminance > 0.21) 0xFF222224.toInt() else 0xFFF7F8FA.toInt()
}
