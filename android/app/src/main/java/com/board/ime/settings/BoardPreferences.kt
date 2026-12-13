package com.board.ime.settings

import android.content.Context
import android.content.SharedPreferences
import com.board.ime.engine.InputMode
import com.board.ime.engine.rime.RimeFuzzyGroup
import com.board.ime.engine.rime.ShuangpinScheme
import com.board.ime.sync.SyncContent
import com.board.ime.sync.SyncContentGate

/**
 * 键盘设置。
 *
 * 阶段一只存少量开关；后续的同步账号、主题商城等配置会扩展到这里，
 * 因此对上层只暴露属性，不暴露 SharedPreferences。
 */
class BoardPreferences(context: Context) : SyncContentGate {

    private val appContext: Context = context.applicationContext

    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    /**
     * 当前输入模式（中文 / 英文）。
     *
     * 取值优先级：
     * 1. **用户显式选择过**（`input_mode` 已落盘）→ 就用用户的（升级、重启都不会被覆盖）；
     * 2. 没有任何偏好 + **全新安装** → 默认**中文**（老版本默认是英文，正是这次要修的体验问题）；
     * 3. 没有任何偏好 + **覆盖升级** → 沿用老默认英文，避免把老用户的语言悄悄切走。
     *
     * 注意：只在「读取默认值」时判断，写入永远只发生在用户主动切换时
     * （见 `BoardInputMethodService.persistLetterMode`）。
     */
    var mode: InputMode
        get() {
            val saved = prefs.getString(KEY_MODE, null)
            if (saved != null) return InputMode.fromName(saved)
            // 首次读取即落盘默认值：之后升级/重装判定变化也不会悄悄切语言
            val initial = if (isUpgradeInstall()) InputMode.ENGLISH else DEFAULT_MODE_FRESH_INSTALL
            prefs.edit().putString(KEY_MODE, initial.name).apply()
            return initial
        }
        set(value) = prefs.edit().putString(KEY_MODE, value.name).apply()

    /**
     * 是否属于「覆盖升级」安装（这台设备上装过更早的 Board）。
     *
     * 只用于上面那个默认值判断：`firstInstallTime == lastUpdateTime` 表示全新安装。
     * 读不到包信息时按全新安装处理（宁可给中文默认，也不给老用户乱切）。
     */
    @Suppress("DEPRECATION")
    private fun isUpgradeInstall(): Boolean = runCatching {
        val info = appContext.packageManager.getPackageInfo(appContext.packageName, 0)
        info.lastUpdateTime > info.firstInstallTime
    }.getOrDefault(false)

    /** 键盘布局种类：全键盘 / 九键 / 日语（工具栏「切换键盘」图标循环切换） */
    var keyboardKind: KeyboardKind
        get() = KeyboardKind.fromName(prefs.getString(KEY_KEYBOARD_KIND, null))
        set(value) = prefs.edit().putString(KEY_KEYBOARD_KIND, value.name).apply()

    /** 键盘外观（类型被写坏时按跟随系统，不崩设置页/输入法） */
    var themeMode: ThemeMode
        get() = ThemeMode.fromName(
            runCatching { prefs.getString(KEY_THEME_MODE, null) }.getOrNull(),
        )
        set(value) = prefs.edit().putString(KEY_THEME_MODE, value.name).apply()

    /** 按键音效 */
    var soundEnabled: Boolean
        get() = prefs.getBoolean(KEY_SOUND, true)
        set(value) = prefs.edit().putBoolean(KEY_SOUND, value).apply()

    /** 按键音效音量（0~100，默认 50）。关闭音效时保留上次值。 */
    var soundVolume: Int
        get() = prefs.getInt(KEY_SOUND_VOLUME, 50)
        set(value) = prefs.edit().putInt(KEY_SOUND_VOLUME, value.coerceIn(0, 100)).apply()

    /** 按键音效风格（"DEFAULT" / "PURE"，默认 DEFAULT）。 */
    var soundStyle: String
        get() = prefs.getString(KEY_SOUND_STYLE, "DEFAULT") ?: "DEFAULT"
        set(value) = prefs.edit().putString(KEY_SOUND_STYLE, value).apply()

    /** 按键震动 */
    var vibrateEnabled: Boolean
        get() = prefs.getBoolean(KEY_VIBRATE, true)
        set(value) = prefs.edit().putBoolean(KEY_VIBRATE, value).apply()

    /** 中文引擎：Rime 或占位引擎 */
    var engineKind: EngineKind
        get() = EngineKind.fromName(prefs.getString(KEY_ENGINE, null))
        set(value) = prefs.edit().putString(KEY_ENGINE, value.name).apply()

    /** 候选词字号 */
    var candidateTextSize: CandidateTextSize
        get() = CandidateTextSize.fromName(prefs.getString(KEY_CANDIDATE_SIZE, null))
        set(value) = prefs.edit().putString(KEY_CANDIDATE_SIZE, value.name).apply()

    /**
     * 候选栏英文释义（P3）。
     *
     * 默认**关闭**。只影响候选栏是否在中文候选下方显示一行本地英文释义；
     * 不参与候选生成 / 排序 / 上屏，也不读取或保存任何用户输入内容。
     */
    var candidateEnglishGlossEnabled: Boolean
        get() = prefs.getBoolean(KEY_CANDIDATE_ENGLISH_GLOSS, false)
        set(value) = prefs.edit().putBoolean(KEY_CANDIDATE_ENGLISH_GLOSS, value).apply()

    /**
     * 简洁模式（默认关闭）：
     * - 待机时工具栏只显示最右「收起键盘」图标；
     * - 输入时不显示组词拼音，只显示候选词；
     * - 候选词无选中色、候选之间无分割线。
     */
    var minimalMode: Boolean
        get() = prefs.getBoolean(KEY_MINIMAL_MODE, false)
        set(value) = prefs.edit().putBoolean(KEY_MINIMAL_MODE, value).apply()

    /**
     * 中英文之间自动加空格（默认关闭）：
     * 字母 / 数字**分别**开关，只作用于汉字与半角字符的交界处。
     */
    var autoSpaceLetters: Boolean
        get() = prefs.getBoolean(KEY_AUTO_SPACE_LETTERS, false)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_SPACE_LETTERS, value).apply()

    var autoSpaceDigits: Boolean
        get() = prefs.getBoolean(KEY_AUTO_SPACE_DIGITS, false)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_SPACE_DIGITS, value).apply()

    /** 联想词（上屏后预测下一个词）：设置 → 输入 可关，默认开 */
    var associationEnabled: Boolean
        get() = prefs.getBoolean(KEY_ASSOCIATION_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_ASSOCIATION_ENABLED, value).apply()

    /** 双击空格 = 句号（iOS 标志性行为；默认开。英文出「. 」，中文出全角「。」） */
    var doubleSpacePeriod: Boolean
        get() = prefs.getBoolean(KEY_DOUBLE_SPACE_PERIOD, true)
        set(value) = prefs.edit().putBoolean(KEY_DOUBLE_SPACE_PERIOD, value).apply()

    /** 英文句首自动大写（默认开；密码 / 邮箱 / 网址框不生效） */
    var autoCapitalizeSentences: Boolean
        get() = prefs.getBoolean(KEY_AUTO_CAPITALIZE, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_CAPITALIZE, value).apply()

    /** 符号层输完一个符号后自动回字母层（iOS 行为；默认关，保持大厂安卓的停留习惯） */
    var symbolAutoReturn: Boolean
        get() = prefs.getBoolean(KEY_SYMBOL_AUTO_RETURN, false)
        set(value) = prefs.edit().putBoolean(KEY_SYMBOL_AUTO_RETURN, value).apply()

    /**
     * 繁体输出（默认关闭 = 简体）。
     *
     * 只切换 Rime 的 simplification 开关：基础词库（luna_pinyin）是繁体词典，
     * 关闭简化即为繁体输出；用户词 / 扩展词保持自身字形。
     */
    var traditionalOutput: Boolean
        get() = prefs.getBoolean(KEY_TRADITIONAL_OUTPUT, false)
        set(value) = prefs.edit().putBoolean(KEY_TRADITIONAL_OUTPUT, value).apply()

    /** 双拼方案（默认全拼）。改方案需要重新部署 Rime 方案。 */
    var shuangpin: ShuangpinScheme
        get() = ShuangpinScheme.fromName(prefs.getString(KEY_SHUANGPIN, null))
        set(value) = prefs.edit().putString(KEY_SHUANGPIN, value.name).apply()

    /**
     * 模糊音总开关：开 = 12 组全开（含简拼 / 拼写容错 / 按键容错）；
     * 关 = 模糊音与拼写 / 按键纠错全部关闭，但**简拼保留**——简拼是
     * 正常输入方式（bjdx → 北京大学），不是模糊音，关模糊音不该把它杀掉。
     * 默认开。
     *
     * 旧版是 12 组单独开关（[KEY_RIME_FUZZY_GROUPS] 存 key 集合）：
     * 首次读取时按旧设置迁移——旧版开过任意一组视为开，全关视为关，
     * 从未设置过视为开。
     */
    var fuzzyEnabled: Boolean
        get() {
            if (prefs.contains(KEY_FUZZY_ENABLED)) {
                return prefs.getBoolean(KEY_FUZZY_ENABLED, true)
            }
            val legacy = prefs.getStringSet(KEY_RIME_FUZZY_GROUPS, null)
            return legacy == null || legacy.isNotEmpty()
        }
        set(value) = prefs.edit().putBoolean(KEY_FUZZY_ENABLED, value).apply()

    /**
     * 当前生效的拼写运算分组（由 [fuzzyEnabled] 总开关决定）。
     * 关时只留简拼：模糊音 9 组 + 拼写容错 + 按键容错全部去掉，
     * librime 原生纠错（enable_correction）由 RimeSchemaBuilder 同步关掉。
     */
    val rimeFuzzyGroups: Set<String>
        get() = if (fuzzyEnabled) {
            RimeFuzzyGroup.all()
        } else {
            setOf(RimeFuzzyGroup.ABBREVIATION.key)
        }

    /** 敏感剪贴板内容（验证码 / 密码）是否不写入历史 */
    var skipSensitiveClipboard: Boolean
        get() = prefs.getBoolean(KEY_SKIP_SENSITIVE, true)
        set(value) = prefs.edit().putBoolean(KEY_SKIP_SENSITIVE, value).apply()

    /**
     * 语音隐私说明是否已被用户确认（第一次点语音时弹一次）。
     *
     * **只存这一个布尔值**；绝不保存语音内容、识别文本或识别历史。
     */
    var voicePrivacyAcknowledged: Boolean
        get() = prefs.getBoolean(KEY_VOICE_PRIVACY_ACK, false)
        set(value) = prefs.edit().putBoolean(KEY_VOICE_PRIVACY_ACK, value).apply()

    /**
     * 长按空格触发语音输入的时长（毫秒）。默认 400ms。
     * 只存一个整数；绝不涉及语音内容或识别文本。
     *
     * 读写都规范化到 [VoiceLongPressDelay] 的档位（350 / 400 / 450 / 500）：
     * 设置页显示值、落盘值、输入法读到的值三者永远一致；
     * 旧版本存的零碎值（如 373）首次读取时就地改写成最近档位。
     */
    /** [voiceLongPressDelayMs] 的存储 key（KeyboardView 监听改动即时生效用） */
    val voiceLongPressKey: String
        get() = KEY_VOICE_LONG_PRESS_MS

    var voiceLongPressDelayMs: Int
        get() {
            val raw = prefs.getInt(KEY_VOICE_LONG_PRESS_MS, VoiceLongPressDelay.DEFAULT_MS)
            val canonical = VoiceLongPressDelay.canonical(raw)
            if (canonical != raw) {
                prefs.edit().putInt(KEY_VOICE_LONG_PRESS_MS, canonical).apply()
            }
            return canonical
        }
        set(value) = prefs.edit()
            .putInt(KEY_VOICE_LONG_PRESS_MS, VoiceLongPressDelay.canonical(value))
            .apply()

    /**
     * 翻译语言选择（只记住选过哪个语言）。
     *
     * 存的是语言 code（如 `auto` / `zh` / `en`）；
     * **绝不保存翻译原文或译文**，也不保存任何翻译历史。
     */
    var translationSourceLanguage: String?
        get() = prefs.getString(KEY_TRANSLATION_SOURCE, null)
        set(value) = prefs.edit().putString(KEY_TRANSLATION_SOURCE, value).apply()

    var translationTargetLanguage: String?
        get() = prefs.getString(KEY_TRANSLATION_TARGET, null)
        set(value) = prefs.edit().putString(KEY_TRANSLATION_TARGET, value).apply()

    /** 开发者模式：连续点版本号 5 次才打开，日志入口只在这个模式下出现 */
    var developerMode: Boolean
        get() = prefs.getBoolean(KEY_DEVELOPER, false)
        set(value) = prefs.edit().putBoolean(KEY_DEVELOPER, value).apply()

    /**
     * 工具栏 / 更多 的工具布局（逗号分隔的 storageKey）。
     *
     * **两个 key 都为 null 表示从未自定义过** → 上层用默认布局；
     * 因此 v1.1 升级到 v1.2 不会重置任何东西（不写就不覆盖）。
     */
    var toolbarTools: String?
        get() = prefs.getString(KEY_TOOLBAR_TOOLS, null)
        set(value) = prefs.edit().putString(KEY_TOOLBAR_TOOLS, value).apply()

    var moreTools: String?
        get() = prefs.getString(KEY_MORE_TOOLS, null)
        set(value) = prefs.edit().putString(KEY_MORE_TOOLS, value).apply()

    /** 工具栏默认布局迁移（外面只留剪贴板）是否已执行 */
    var toolbarDefaultV2: Boolean
        get() = prefs.getBoolean(KEY_TOOLBAR_DEFAULT_V2, false)
        set(value) = prefs.edit().putBoolean(KEY_TOOLBAR_DEFAULT_V2, value).apply()

    /**
     * 表情面板的最近使用（只存 emoji 字符本身）。
     *
     * 用不可见分隔符存成一个字符串，避免 SharedPreferences 的 StringSet 打乱顺序。
     */
    var recentEmojis: List<String>
        get() = prefs.getString(KEY_RECENT_EMOJIS, null)
            .orEmpty()
            .split(EMOJI_SEPARATOR)
            .filter { it.isNotEmpty() }
        set(value) = prefs.edit()
            .putString(KEY_RECENT_EMOJIS, value.joinToString(EMOJI_SEPARATOR.toString()))
            .apply()

    /**
     * 符号键盘的最近使用（只存符号字符本身，按最近优先）。
     *
     * 同样用不可见分隔符存成一个字符串，保证顺序。
     */
    var recentSymbols: List<String>
        get() = prefs.getString(KEY_RECENT_SYMBOLS, null)
            .orEmpty()
            .split(SYMBOL_SEPARATOR)
            .filter { it.isNotEmpty() }
        set(value) = prefs.edit()
            .putString(KEY_RECENT_SYMBOLS, value.joinToString(SYMBOL_SEPARATOR.toString()))
            .apply()

    /** 记录一个最近使用的符号（去重、移到最前、限制数量） */
    fun recordRecentSymbol(symbol: String) {
        if (symbol.isBlank() || symbol.length > 1) return
        val current = recentSymbols.filter { it != symbol }
        recentSymbols = (listOf(symbol) + current).take(MAX_RECENT_SYMBOLS)
    }

    /**
     * 登录头像作为「更多」图标（默认关闭）：开且有头像时，工具栏最左
     * 「更多」画成圆形头像（粉白胶囊的形象图也让位）；关则不被头像替代。
     */
    var avatarAsMoreIcon: Boolean
        get() = runCatching { prefs.getBoolean(KEY_AVATAR_AS_MORE_ICON, false) }
            .getOrDefault(false)
        set(value) = prefs.edit().putBoolean(KEY_AVATAR_AS_MORE_ICON, value).apply()

    /** [avatarAsMoreIcon] 的存储 key（ToolbarView 监听改动即时生效用） */
    val avatarAsMoreIconKey: String
        get() = KEY_AVATAR_AS_MORE_ICON

    /**
     * 首个候选 / 联想词高亮（默认开，保持原有效果）：开时首个候选带选中
     * 遮罩底 + 特殊字体颜色；关时整个候选 / 联想列无遮罩、无特殊字体
     * 颜色，统一普通色（展开网格首格同样）。
     */
    var firstCandidateHighlightEnabled: Boolean
        get() = runCatching { prefs.getBoolean(KEY_FIRST_CANDIDATE_HIGHLIGHT, true) }
            .getOrDefault(true)
        set(value) = prefs.edit().putBoolean(KEY_FIRST_CANDIDATE_HIGHLIGHT, value).apply()

    /** [firstCandidateHighlightEnabled] 的存储 key（候选栏 / 展开网格监听即时生效用） */
    val firstCandidateHighlightKey: String
        get() = KEY_FIRST_CANDIDATE_HIGHLIGHT

    /** 头像更新时间（0 = 没有头像）。文件本体在 `files/profile/avatar.jpg`。 */
    var avatarUpdatedAt: Long
        get() = runCatching {
            prefs.getLong(com.board.ime.profile.AvatarStore.KEY_AVATAR_UPDATED_AT, 0L)
        }.getOrDefault(0L)
        set(value) = prefs.edit()
            .putLong(com.board.ime.profile.AvatarStore.KEY_AVATAR_UPDATED_AT, value)
            .apply()

    /** 同步内容开关（剪贴板 / 用户词库 / 学习词 / 常用语 / 自定义词 / 主题 / 键盘设置） */
    override fun isEnabled(content: SyncContent): Boolean =
        prefs.getBoolean(content.storageKey, content.defaultEnabled)

    override fun setEnabled(content: SyncContent, enabled: Boolean) {
        prefs.edit().putBoolean(content.storageKey, enabled).apply()
    }

    /**
     * Cloud Library 的**本机隐藏**集合（只存 hash）。
     *
     * 语义：**只影响本机 UI 显示**，绝不动云端 ——
     * 不 DELETE binary、不改 index、不改 `uploadedAt`、不影响其他设备、不影响 24h TTL。
     *
     * 只保存 hash 字符串；**绝不保存**正文 / 图片二进制 / 本地路径 / URL / 任何大对象。
     */
    var hiddenLibraryHashes: Set<String>
        get() = runCatching { prefs.getStringSet(KEY_HIDDEN_LIBRARY, emptySet())?.toSet() ?: emptySet() }
            .getOrDefault(emptySet())
        set(value) = prefs.edit().putStringSet(KEY_HIDDEN_LIBRARY, value.toSet()).apply()

    /** 本机隐藏一个 Library hash（幂等） */
    fun hideLibraryHash(hash: String) {
        if (hash.isBlank()) return
        hiddenLibraryHashes = hiddenLibraryHashes + hash
    }

    /** 解除本机隐藏（例如**本机主动重新上传**同一 hash 时） */
    fun unhideLibraryHash(hash: String) {
        if (hash.isBlank()) return
        val current = hiddenLibraryHashes
        if (!current.contains(hash)) return
        hiddenLibraryHashes = current - hash
    }

    fun registerListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs.registerOnSharedPreferenceChangeListener(listener)
    }

    fun unregisterListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
    }

    private companion object {
        const val FILE_NAME = "board_settings"
        const val KEY_MODE = "input_mode"
        const val KEY_KEYBOARD_KIND = "keyboard_kind"

        /** 全新安装、且用户还没有任何偏好时的默认语言：中文 */
        val DEFAULT_MODE_FRESH_INSTALL = InputMode.CHINESE
        const val KEY_THEME_MODE = "theme_mode"
        const val KEY_SOUND = "sound_enabled"
        const val KEY_SOUND_VOLUME = "sound_volume"
        const val KEY_SOUND_STYLE = "sound_style"
        const val KEY_VIBRATE = "vibrate_enabled"
        const val KEY_ENGINE = "engine_kind"
        /** 键盘抬升（底部留白 92px / 24px） */
        const val KEY_CANDIDATE_SIZE = "candidate_text_size"
        /** 候选栏英文释义开关（默认关闭） */
        const val KEY_CANDIDATE_ENGLISH_GLOSS = "candidate_english_gloss_enabled"
        /** 简洁模式（默认关闭） */
        const val KEY_MINIMAL_MODE = "minimal_mode"
        /** 中英文自动空格（字母 / 数字分别开关，默认都关） */
        const val KEY_AUTO_SPACE_LETTERS = "auto_space_letters"
        const val KEY_AUTO_SPACE_DIGITS = "auto_space_digits"
        const val KEY_DOUBLE_SPACE_PERIOD = "double_space_period"
        const val KEY_ASSOCIATION_ENABLED = "association_enabled"
        const val KEY_AUTO_CAPITALIZE = "auto_capitalize_sentences"
        const val KEY_SYMBOL_AUTO_RETURN = "symbol_auto_return"
        /** 繁体输出 / 双拼方案 / 模糊音分组 */
        const val KEY_TRADITIONAL_OUTPUT = "traditional_output"
        const val KEY_SHUANGPIN = "shuangpin_scheme"
        const val KEY_RIME_FUZZY_GROUPS = "rime_fuzzy_groups"
        const val KEY_FUZZY_ENABLED = "fuzzy_enabled"
        const val KEY_SKIP_SENSITIVE = "skip_sensitive_clipboard"
        const val KEY_VOICE_PRIVACY_ACK = "voice_privacy_acknowledged"
        const val KEY_VOICE_LONG_PRESS_MS = "voice_long_press_ms"
        const val KEY_TRANSLATION_SOURCE = "translation_source_language"
        const val KEY_TRANSLATION_TARGET = "translation_target_language"
        const val KEY_DEVELOPER = "developer_mode"
        const val KEY_TOOLBAR_TOOLS = "toolbar_tools"
        const val KEY_MORE_TOOLS = "more_tools"
        const val KEY_TOOLBAR_DEFAULT_V2 = "toolbar_default_v2"
        /** 登录头像作为更多图标（默认关） */
        const val KEY_AVATAR_AS_MORE_ICON = "avatar_as_more_icon"
        /** 首个候选 / 联想词高亮（默认开） */
        const val KEY_FIRST_CANDIDATE_HIGHLIGHT = "first_candidate_highlight_enabled"
        const val KEY_RECENT_EMOJIS = "recent_emojis"
        const val KEY_RECENT_SYMBOLS = "recent_symbols"
        const val EMOJI_SEPARATOR = '\u001F'
        const val SYMBOL_SEPARATOR = '\u001F'
        const val MAX_RECENT_SYMBOLS = 5

        /** Cloud Library 本机隐藏（只存 hash；不存正文/路径/URL） */
        const val KEY_HIDDEN_LIBRARY = "hidden_library_hashes"
    }
}

/** 长按触发语音时长的唯一档位定义（设置页滑块与落盘规范化共用）。 */
object VoiceLongPressDelay {
    const val MIN_MS = 350
    const val MAX_MS = 500
    const val STEP_MS = 50
    const val DEFAULT_MS = 400

    /** 夹到 [MIN_MS, MAX_MS] 并吸附到最近的 [STEP_MS] 档位。 */
    fun canonical(ms: Int): Int {
        val clamped = ms.coerceIn(MIN_MS, MAX_MS)
        return MIN_MS + ((clamped - MIN_MS + STEP_MS / 2) / STEP_MS) * STEP_MS
    }
}

/**
 * 「汉字与字母 / 数字之间自动加空格」合并开关的显示语义（纯逻辑，便于单测）。
 *
 * 底层是字母 / 数字两个独立开关（旧版本 / 同步可能只开一个）。
 * 合并开关若按「两者都开才显示开」，半开状态会显示关闭却实际在加空格，
 * 文案与行为对不上。改为：任一开即显示开，半开时副标题如实说明；
 * 用户关一次 = 两者都关，再开 = 两者都开，回到一致状态。
 */
object AutoSpaceSwitch {
    fun checked(letters: Boolean, digits: Boolean): Boolean = letters || digits

    /** 半开时的说明；全开 / 全关不需要说明 */
    fun subtitle(letters: Boolean, digits: Boolean): String? = when {
        letters && !digits -> "当前仅汉字与字母之间生效；关闭后再开启将字母与数字都开"
        digits && !letters -> "当前仅汉字与数字之间生效；关闭后再开启将字母与数字都开"
        else -> null
    }
}
