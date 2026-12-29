package com.board.ime.settings

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.board.ime.BuildConfig
import com.board.ime.R
import com.board.ime.clipboard.ClipboardRepository
import com.board.ime.database.BoardDatabase
import com.board.ime.dictionary.DictionaryRepository
import com.board.ime.engine.rime.RimeRuntime
import com.board.ime.ime.BoardInputMethodService
import com.board.ime.sync.SyncEngineHolder
import com.board.ime.sync.SyncStatusKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 设置首页。
 *
 * 只做三件事：
 * 1. 最上方显示**最重要的状态**（输入法 / Rime / 同步 / 数据库）—— 不显示日志、HTTP 状态码、堆栈
 * 2. 列出 8 个一级分类入口，详细设置进二级页面
 * 3. 最下方是版本号；**连续点 5 次**才开启开发者模式并露出「日志详情」入口
 */
class BoardSettingsActivity : AppCompatActivity() {

    private lateinit var preferences: BoardPreferences
    private lateinit var dictionaryRepository: DictionaryRepository
    private lateinit var clipboardRepository: ClipboardRepository

    private val statusRows = HashMap<String, LinearLayout>()
    private var tapCount = 0
    private var lastTapAt = 0L
    private var logEntryRow: LinearLayout? = null
    private var headerAvatar: com.board.ime.ui.AvatarView? = null
    private var homeScroll: android.widget.ScrollView? = null
    private var homeSearch: android.widget.EditText? = null
    private var pendingHomeScrollY = 0
    private var pendingHomeSearch = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        preferences = BoardPreferences(this)
        // 首页同样同步夜间模式，不按旧明暗渲染
        AppTheme.apply(preferences.themeMode)
        pendingHomeScrollY = savedInstanceState?.getInt("home_scroll_y", 0) ?: 0
        pendingHomeSearch = savedInstanceState?.getString("home_search", "") ?: ""
        tapCount = savedInstanceState?.getInt("home_tap_count", 0) ?: 0
        dictionaryRepository = DictionaryRepository(BoardDatabase.get(this).dictionaryDao(), this)
        // B1（D1）：与输入法服务 / SyncEngine 共用**同一个** repository 实例
        clipboardRepository = com.board.ime.sync.SyncEngineHolder.clipboardRepository(this)

        setContentView(buildHome())
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("home_scroll_y", homeScroll?.scrollY ?: pendingHomeScrollY)
        outState.putString("home_search", homeSearch?.text?.toString() ?: pendingHomeSearch)
        outState.putInt("home_tap_count", tapCount)
    }

    override fun onResume() {
        super.onResume()
        if (::preferences.isInitialized) AppTheme.apply(preferences.themeMode)
        headerAvatar?.setAvatar(com.board.ime.profile.AvatarStore.loadBitmap(this))
        refreshStatuses()
    }

    // ---------------------------------------------------------------- 首页

    private fun buildHome(): LinearLayout {
        statusRows.clear()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // 固定壁纸（照 GitHub 项目库空间）：玻璃卡片靠它折射出层次
            background = SettingsUi.wallpaper(this@BoardSettingsActivity)
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20f), dp(18f), dp(20f), 0)
        }
        val titles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        titles.addView(
            TextView(this).apply {
                text = "设置"
                setTextSize(
                    android.util.TypedValue.COMPLEX_UNIT_PX,
                    resources.getDimensionPixelSize(R.dimen.app_text_display).toFloat(),
                )
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(settingsPrimary())
            },
        )
        titles.addView(
            TextView(this).apply {
                text = "Board 输入法"
                setTextSize(
                    android.util.TypedValue.COMPLEX_UNIT_PX,
                    resources.getDimensionPixelSize(R.dimen.app_text_callout).toFloat(),
                )
                setTextColor(settingsSecondary())
                setPadding(0, dp(2f), 0, 0)
            },
        )
        header.addView(
            titles,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        val avatar = com.board.ime.ui.AvatarView(this).apply {
            contentDescription = "账号与同步"
            isClickable = true
            isFocusable = true
            setAvatar(com.board.ime.profile.AvatarStore.loadBitmap(this@BoardSettingsActivity))
            setOnClickListener { openSection(SettingsSection.ACCOUNT) }
        }
        headerAvatar = avatar
        header.addView(avatar, LinearLayout.LayoutParams(dp(44f), dp(44f)).apply { marginStart = dp(12f) })
        root.addView(header)

        val scroll = android.widget.ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(SettingsUi.screen(this@BoardSettingsActivity))
        }
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        homeScroll = scroll
        if (pendingHomeScrollY > 0) {
            scroll.post { scroll.scrollTo(0, pendingHomeScrollY) }
        }

        val content = scroll.getChildAt(0) as LinearLayout

        // 搜索过滤登记表：入口卡 + 所属分组标题 + 可搜文本（标题/说明/别名）。
        // 此前搜索框只存文本不过滤，是假功能；现在输入即过滤下方入口。
        class SearchEntry(
            val view: android.view.View,
            val heading: android.view.View?,
            val text: String,
        )
        val searchEntries = ArrayList<SearchEntry>()
        var statusCardView: android.view.View? = null
        var versionView: android.view.View? = null
        val noResultView = TextView(this).apply {
            text = "没有匹配的设置"
            gravity = Gravity.CENTER
            setTextColor(settingsSecondary())
            setPadding(0, dp(32f), 0, dp(8f))
            visibility = android.view.View.GONE
        }
        fun applyHomeSearch(raw: String) {
            val query = raw.trim()
            pendingHomeSearch = raw
            if (query.isEmpty()) {
                searchEntries.forEach {
                    it.view.visibility = android.view.View.VISIBLE
                    it.heading?.visibility = android.view.View.VISIBLE
                }
                statusCardView?.visibility = android.view.View.VISIBLE
                versionView?.visibility = android.view.View.VISIBLE
                noResultView.visibility = android.view.View.GONE
                return
            }
            var anyVisible = false
            val headingVisible = HashSet<android.view.View>()
            searchEntries.forEach { entry ->
                val hit = entry.text.contains(query, ignoreCase = true)
                entry.view.visibility =
                    if (hit) android.view.View.VISIBLE else android.view.View.GONE
                if (hit) {
                    anyVisible = true
                    entry.heading?.let { headingVisible += it }
                }
            }
            searchEntries.forEach { entry ->
                val heading = entry.heading ?: return@forEach
                heading.visibility = if (heading in headingVisible) {
                    android.view.View.VISIBLE
                } else {
                    android.view.View.GONE
                }
            }
            statusCardView?.visibility = android.view.View.GONE
            versionView?.visibility = android.view.View.GONE
            noResultView.visibility =
                if (anyVisible) android.view.View.GONE else android.view.View.VISIBLE
        }

        content.addView(
            android.widget.EditText(this).apply {
                homeSearch = this
                if (pendingHomeSearch.isNotEmpty()) setText(pendingHomeSearch)
                setSingleLine(true)
                gravity = Gravity.CENTER_VERTICAL
                val searchIcon = androidx.core.content.ContextCompat.getDrawable(
                    this@BoardSettingsActivity, R.drawable.ic_board_search,
                )?.mutate()
                searchIcon?.setTint(settingsSecondary())
                searchIcon?.setBounds(0, 0, dp(20f), dp(20f))
                setCompoundDrawables(searchIcon, null, null, null)
                compoundDrawablePadding = dp(10f)
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                    cornerRadius = dp(999f).toFloat()
                    setColor(SettingsUi.glassColor(this@BoardSettingsActivity))
                    setStroke(1, SettingsUi.glassBorder(this@BoardSettingsActivity))
                }
                setPadding(dp(20f), dp(15f), dp(20f), dp(15f))
                setTextSize(
                    android.util.TypedValue.COMPLEX_UNIT_PX,
                    resources.getDimension(R.dimen.app_text_body),
                )
                setTextColor(settingsPrimary())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(16f) }
                hint = "搜索设置"
                addTextChangedListener(object : android.text.TextWatcher {
                    override fun beforeTextChanged(
                        s: CharSequence?, start: Int, count: Int, after: Int,
                    ) = Unit

                    override fun onTextChanged(
                        s: CharSequence?, start: Int, before: Int, count: Int,
                    ) {
                        applyHomeSearch(s?.toString().orEmpty())
                    }

                    override fun afterTextChanged(s: android.text.Editable?) = Unit
                })
            },
        )
        content.addView(noResultView)

        // ---- 重要状态（只显示状态，不显示账号 / 服务器 / 日志）----
        val statusCard = SettingsUi.card(this)
        statusCard.addView(SettingsUi.heading(this, "状态"))
        listOf("Board", "Rime", "同步", "数据库").forEachIndexed { index, name ->
            if (index > 0) statusCard.addView(SettingsUi.divider(this))
            val row = SettingsUi.statusRow(this, name, "检查中…", ok = true)
            statusRows[name] = row
            statusCard.addView(row)
        }
        statusCard.background = null
        statusCard.setOnClickListener { showInputMethodPicker() }
        statusCardView = SettingsUi.cardView(this, statusCard)
        content.addView(statusCardView)

        // ---- 一级分类：按用途分三组（每组一张卡片，标签在卡片外）----
        val groups = listOf(
            "输入与外观" to listOf(
                SettingsSection.INPUT,
                SettingsSection.KEYBOARD,
                SettingsSection.APPEARANCE,
                SettingsSection.DICTIONARY,
            ),
            "数据与同步" to listOf(
                SettingsSection.CLIPBOARD,
                SettingsSection.LIBRARY,
                SettingsSection.ACCOUNT,
            ),
            "服务" to listOf(
                SettingsSection.TRANSLATION,
                SettingsSection.VOICE,
            ),
            "高级与关于" to listOf(
                SettingsSection.ADVANCED,
                SettingsSection.ABOUT,
            ),
        )
        for ((title, sections) in groups) {
            // 分组标签在卡外；每行独立悬浮玻璃卡、12dp 间距（非连体分隔线）
            val groupHeading = SettingsUi.heading(this, title).apply {
                setPadding(dp(6f), dp(24f), 0, dp(8f))
            }
            content.addView(groupHeading)
            sections.forEach { section ->
                val rowCard = SettingsUi.card(this)
                rowCard.addView(
                    SettingsUi.entryRow(
                        this, section.icon, section.title, section.summary,
                        section.tintStart, section.tintEnd,
                    ) {
                        openSection(section)
                    },
                )
                val entryCard = SettingsUi.cardView(this, rowCard)
                (entryCard.getChildAt(entryCard.childCount - 1)
                    as? com.google.android.material.card.MaterialCardView)?.apply {
                    isClickable = true
                    isFocusable = true
                    rippleColor = android.content.res.ColorStateList.valueOf(0x1A000000)
                    setOnClickListener { openSection(section) }
                }
                content.addView(
                    entryCard.apply {
                        (layoutParams as LinearLayout.LayoutParams).topMargin = dp(12f)
                    },
                )
                searchEntries += SearchEntry(
                    entryCard,
                    groupHeading,
                    title + section.title + section.summary + searchAliases(section),
                )
            }
        }

        // ---- 开发者模式才出现的日志入口 ----
        if (preferences.developerMode) {
            val dev = SettingsUi.card(this)
            dev.addView(SettingsUi.heading(this, "开发者"))
            val row = SettingsUi.entryRow(
                this,
                R.drawable.ic_board_search,
                "日志详情",
                "同步与输入法运行日志（不含剪贴板正文）",
            ) {
                openSection(SettingsSection.ADVANCED, showLogs = true)
            }
            logEntryRow = row
            dev.addView(row)
            val devCard = SettingsUi.cardView(this, dev)
            content.addView(devCard)
            searchEntries += SearchEntry(devCard, null, "开发者日志详情同步输入法运行日志")
        }

        // ---- 版本号：连续点 5 次开开发者模式 ----
        content.addView(
            TextView(this).apply {
                versionView = this
                text = "Board ${BuildConfig.VERSION_NAME}"
                textSize = 12f
                gravity = Gravity.CENTER
                setTextColor(settingsSecondary())
                setPadding(0, dp(26f), 0, dp(8f))
                isClickable = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
                setOnClickListener { onVersionTapped() }
            },
        )

        if (preferences.developerMode) {
            content.addView(
                TextView(this).apply {
                    text = "开发者模式已开启"
                    textSize = 12f
                    gravity = Gravity.CENTER
                    setTextColor(settingsSecondary())
                },
            )
        }
        // 重建恢复的搜索词立即生效（setText 在登记表建好前已发生）
        if (pendingHomeSearch.isNotEmpty()) applyHomeSearch(pendingHomeSearch)
        SettingsUi.applySystemBarInset(root)
        return root
    }

    /** 首页搜索别名：用户按功能词找设置（主题/头像/高亮都在外观里） */
    private fun searchAliases(section: SettingsSection): String = when (section) {
        SettingsSection.APPEARANCE -> "主题配色粉白胶囊白胶囊悬浮胶囊拟物琴键合成器深色浅色头像更多图标首个候选高亮颜色圆角字号"
        SettingsSection.ACCOUNT -> "头像登录同步WebDAV账号"
        SettingsSection.INPUT -> "拼音双拼模糊音联想简繁"
        SettingsSection.KEYBOARD -> "布局九键日语键盘切换"
        SettingsSection.CLIPBOARD -> "剪贴板常用语"
        SettingsSection.VOICE -> "语音识别长按"
        SettingsSection.TRANSLATION -> "翻译语言"
        else -> ""
    }

    private fun onVersionTapped() {
        val now = System.currentTimeMillis()
        tapCount = if (now - lastTapAt > TAP_WINDOW_MS) 1 else tapCount + 1
        lastTapAt = now
        if (tapCount >= TAP_TARGET) {
            tapCount = 0
            val enabled = !preferences.developerMode
            preferences.developerMode = enabled
            Toast.makeText(
                this,
                if (enabled) "已开启开发者模式：首页出现「日志详情」" else "已关闭开发者模式",
                Toast.LENGTH_SHORT,
            ).show()
            // 重建首页（入口显示 / 隐藏）
            setContentView(buildHome())
            refreshStatuses()
        }
    }

    private fun openSection(section: SettingsSection, showLogs: Boolean = false) {
        startActivity(
            Intent(this, SettingsSectionActivity::class.java)
                .putExtra(SettingsSectionActivity.EXTRA_SECTION, section.name)
                .putExtra(SettingsSectionActivity.EXTRA_SHOW_LOGS, showLogs),
        )
    }

    private fun showInputMethodPicker() {
        runCatching {
            getSystemService(InputMethodManager::class.java)?.showInputMethodPicker()
        }
    }

    // ---------------------------------------------------------------- 状态

    private fun refreshStatuses() {
        val enabled = isImeEnabled()
        setStatus("Board", if (enabled) "输入法正常运行" else "未启用", enabled)

        val rimeReady = runCatching { RimeRuntime.isReady }.getOrDefault(false)
        setStatus(
            "Rime",
            runCatching {
                when {
                    !RimeRuntime.isNativeAvailable -> "不可用"
                    rimeReady -> preferences.shuangpin.label
                    // 部署失败要如实显示并给出重试入口，不能一直写「打开键盘后自动初始化」
                    RimeRuntime.lastError != null ->
                        "部署失败：${RimeRuntime.lastError}（到「输入」页重新部署）"
                    else -> "未初始化（打开键盘后自动初始化）"
                }
            }.getOrDefault("不可用"),
            rimeReady,
        )

        // 同步引擎的构造包含加密存储与数据库，任何异常都退化成「未配置」
        val syncKind = runCatching { SyncEngineHolder.get(this).status.value.kind }
            .getOrDefault(SyncStatusKind.NOT_CONFIGURED)
        setStatus(
            "同步",
            when (syncKind) {
                SyncStatusKind.NOT_CONFIGURED -> "未配置"
                SyncStatusKind.CONNECTED -> "已连接"
                SyncStatusKind.SYNCING -> "同步中…"
                SyncStatusKind.SUCCESS -> "已连接"
                SyncStatusKind.FAILED -> "同步失败"
            },
            syncKind != SyncStatusKind.NOT_CONFIGURED && syncKind != SyncStatusKind.FAILED,
        )

        lifecycleScope.launch {
            val counts = withContext(Dispatchers.IO) {
                runCatching { dictionaryRepository.countAll() to clipboardRepository.counts().total }
                    .getOrDefault(0 to 0)
            }
            runCatching {
                setStatus("数据库", "正常 · 词条 ${counts.first} · 剪贴板 ${counts.second}", ok = true)
            }
        }
    }

    private fun setStatus(name: String, value: String, ok: Boolean) {
        val row = statusRows[name] ?: return
        row.removeAllViews()
        val rebuilt = SettingsUi.statusRow(this, name, value, ok)
        while (rebuilt.childCount > 0) {
            val child = rebuilt.getChildAt(0)
            rebuilt.removeViewAt(0)
            row.addView(child)
        }
    }

    private fun isImeEnabled(): Boolean = ImeStatus.isBoardEnabled(this)

    private fun background(): Int {
        val value = android.util.TypedValue()
        theme.resolveAttribute(android.R.attr.colorBackground, value, true)
        return if (value.resourceId != 0) {
            androidx.core.content.ContextCompat.getColor(this, value.resourceId)
        } else {
            value.data
        }
    }

    private fun settingsPrimary(): Int {
        val value = android.util.TypedValue()
        theme.resolveAttribute(com.google.android.material.R.attr.colorOnSurface, value, true)
        return if (value.resourceId != 0) {
            androidx.core.content.ContextCompat.getColor(this, value.resourceId)
        } else {
            value.data
        }
    }

    private fun settingsSecondary(): Int {
        val value = android.util.TypedValue()
        theme.resolveAttribute(com.google.android.material.R.attr.colorOnSurfaceVariant, value, true)
        return if (value.resourceId != 0) {
            androidx.core.content.ContextCompat.getColor(this, value.resourceId)
        } else {
            value.data
        }
    }

    private fun dp(value: Float): Int = (value * resources.displayMetrics.density).toInt()

    private companion object {
        const val TAP_TARGET = 5
        const val TAP_WINDOW_MS = 1_500L
    }
}
