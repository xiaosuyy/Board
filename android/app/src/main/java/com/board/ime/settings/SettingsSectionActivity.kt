package com.board.ime.settings

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.board.ime.BuildConfig
import com.board.ime.R
import com.board.ime.clipboard.ClipboardRepository
import com.board.ime.clipboard.ClipboardStressTest
import com.board.ime.database.BoardDatabase
import com.board.ime.dictionary.DictionaryFormat
import com.board.ime.dictionary.DictionaryFormatException
import com.board.ime.dictionary.DictionaryRepository
import com.board.ime.dictionary.ExportScope
import com.board.ime.dictionary.WordType
import com.board.ime.engine.InputMode
import com.board.ime.engine.rime.RimeDeployCoordinator
import com.board.ime.engine.rime.RimeFuzzyGroup
import com.board.ime.engine.rime.RimeRuntime
import com.board.ime.engine.rime.ShuangpinScheme
import com.board.ime.ime.BoardInputMethodService
import com.board.ime.keyboard.KeyboardLayoutCalculator
import com.board.ime.ui.KeyboardTheme
import com.board.ime.sound.KeyboardSoundManager
import com.board.ime.sync.LearnedWordBridge
import com.board.ime.sync.SyncContent
import com.board.ime.sync.SyncEngineHolder
import com.board.ime.sync.SyncEvent
import com.board.ime.sync.SyncLog
import com.board.ime.sync.SyncPart
import com.board.ime.sync.SyncPartState
import com.board.ime.sync.SyncScheduler
import com.board.ime.sync.SyncStatusKind
import com.board.ime.sync.SyncTrigger
import com.board.ime.sync.webdav.WebDavConfig
import com.board.ime.update.UpdateChecker
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 二级设置页。
 *
 * 一个 Activity 承载 8 个分类：标题栏 + 按 [SettingsSection] 生成内容。
 * 具体控件全部由 [SettingsUi] 生成，避免再堆 XML，也让「首页只放入口」这件事更好维护。
 */
class SettingsSectionActivity : AppCompatActivity() {

    private lateinit var preferences: BoardPreferences
    private lateinit var dictionaryRepository: DictionaryRepository
    private lateinit var clipboardRepository: ClipboardRepository
    private lateinit var boardDatabase: BoardDatabase
    private lateinit var settingsRepository: SettingsRepository

    /** 键盘尺寸页当前编辑的作用域（竖屏 / 横屏 / 悬浮） */
    private var geometryScope: KeyboardScope = KeyboardScope.PORTRAIT

    private var section: SettingsSection = SettingsSection.INPUT
    private var showLogs = false

    private var pendingImportFormat: DictionaryFormat = DictionaryFormat.TXT
    private var pendingExportScope: ExportScope = ExportScope.ALL
    private var pendingExportFormat: DictionaryFormat = DictionaryFormat.TXT

    /** 导入 / 导出按钮（玻璃选择菜单的锚点） */
    private lateinit var importButton: View
    private lateinit var exportButton: View

    /** 本次「立即同步」是否已经超时（UI 结束等待、后台继续） */
    private var syncTimedOut = false

    /** 同步状态实时订阅（每次重建内容视图时先取消旧的，避免越积越多） */
    private var statusJob: Job? = null

    /** 检查更新的协程：重复点击时取消上一次 */
    private var updateCheckJob: Job? = null

    /** 当前页面的滚动容器：重建视图后恢复位置，避免改一项设置就跳回顶部 */
    private var currentScroll: android.widget.ScrollView? = null

    /**
     * 未保存文本输入的草稿表：`render()` 整页重建与键盘切主题触发的
     * Activity 重建都不丢输入（口径见 [SettingsDraftStore]）。
     * 字段构建时经 [registerDraftField] 登记稳定 id + 初始值，
     * 重建前 [captureDrafts] 收割当前值，构建时把脏草稿填回。
     */
    private val draftStore = SettingsDraftStore()

    private class DraftField(val edit: EditText, val initial: String)

    /** 当前页面上已登记的文本字段（key → 控件 + 构建时初始值） */
    private val draftFields = LinkedHashMap<String, DraftField>()

    /**
     * 已显式丢弃草稿的字段（清空凭据后）：字段重登记前收割跳过它们，
     * 否则 render() 收割旧控件会把刚删掉的密钥又存回草稿表复活。
     */
    private val discardedDraftKeys = mutableSetOf<String>()

    /** Activity 重建后待恢复的滚动位置 / 焦点字段（恢复后清掉） */
    private var pendingScrollY: Int? = null
    private var pendingFocusKey: String? = null

    /** 本实例是重建出来的：首个 onResume 不再整页 render（见 onResume） */
    private var justRecreated = false

    /** 当前打开的取色对话框状态：重建后按此重开，未保存的选色不丢 */
    private var openColorTarget: AppearanceColor? = null
    private var openColorValue: Int = 0

    /** 取色对话框之上的手输 hex 对话框文本；null = 没打开 */
    private var openHexText: String? = null

    /** 重建后待重开的取色对话框（目标、已选颜色、手输 hex 文本） */
    private var pendingColorDialog: Triple<AppearanceColor, Int, String?>? = null

    /** 外观页底部的键盘实时预览 */
    private var appearancePreview: KeyboardPreviewView? = null

    /** 预览对应的作用域 / 屏幕尺寸：刷新时按同一套参数重算，不能只改颜色 */
    private var previewFloating = false
    private var previewKeyboardLift = true
    private var previewScreenWidthPx = 0
    private var previewScreenHeightPx = 0

    /** 「剪贴板卡片圆角」的示例卡片（不在键盘预览里，单独展示） */
    private var clipboardCardSample: TextView? = null

    /** 配色主题横条的横向滚动位置：换主题会重建页面，位置要接着上次的 */
    private var paletteStripScrollX = 0
    private var paletteStripView: android.widget.HorizontalScrollView? = null

    /** 拖动「整体高度」时把档位同步到「自定义」，避免分段控件选中项与实际值对不上 */
    private var syncingHeightLevel = false

    private val timeFormat = SimpleDateFormat("MM-dd HH:mm", Locale.US)

    private val importLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri?.let { handleImport(it) }
        }

    private val importTextFileLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri?.let { handleTextFileImport(it) }
        }

    private val exportJsonLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            uri?.let { handleExport(it) }
        }

    private val exportCsvLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
            uri?.let { handleExport(it) }
        }

    private val exportTextLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
            uri?.let { handleExport(it) }
        }

    /** 账号页：从相册选头像（复制到应用私有目录，不申请存储权限） */
    private val avatarPickLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri == null) return@registerForActivityResult
            lifecycleScope.launch {
                val saved = withContext(Dispatchers.IO) {
                    com.board.ime.profile.AvatarStore.saveFromUri(this@SettingsSectionActivity, uri)
                }
                if (!saved) {
                    Toast.makeText(this@SettingsSectionActivity, "无法读取所选图片", Toast.LENGTH_SHORT).show()
                    return@launch
                }
                Toast.makeText(this@SettingsSectionActivity, "头像已更新", Toast.LENGTH_SHORT).show()
                render()
                val uploaded = withContext(Dispatchers.IO) {
                    runCatching { SyncEngineHolder.get(this@SettingsSectionActivity).syncProfileOnly() }
                        .getOrDefault(false)
                }
                if (uploaded) {
                    // 云端可能比本地新（另一台设备刚换过）→ 重新读一次本地头像
                    render()
                } else {
                    Toast.makeText(
                        this@SettingsSectionActivity,
                        "头像已保存，将在下次同步时上传",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        section = SettingsSection.fromName(intent.getStringExtra(EXTRA_SECTION))
        showLogs = intent.getBooleanExtra(EXTRA_SHOW_LOGS, false)
        // 重建（键盘切主题改夜间模式 / 旋转 / 系统回收）时先恢复未保存
        // 输入等状态，再 render：字段构建时按草稿表填回脏草稿
        if (savedInstanceState != null) {
            justRecreated = true
            restoreState(savedInstanceState)
        }
        preferences = BoardPreferences(this)
        settingsRepository = SettingsRepository(this)
        val boardDatabase = BoardDatabase.get(this)
        this.boardDatabase = boardDatabase
        dictionaryRepository = DictionaryRepository(
            boardDatabase.dictionaryDao(),
            this,
            boardDatabase.dictionarySourceDao(),
            boardDatabase,
        )
        // B1（D1）：与输入法服务 / SyncEngine 共用**同一个** repository 实例
        clipboardRepository = com.board.ime.sync.SyncEngineHolder.clipboardRepository(this)
        syncAppTheme()
        render()
    }

    override fun onResume() {
        super.onResume()
        syncAppTheme()
        if (justRecreated) {
            // 重建后的首个 onResume：内容刚在 onCreate 按最新偏好构建、
            // 草稿 / 滚动 / 焦点已恢复，再整页 render 只会把框架恢复的
            // view 状态（焦点、选区）冲掉，故跳过这一次；之后每次
            // 回到页面照常 render 刷新。取色对话框在此重开（窗口已就绪）。
            justRecreated = false
            pendingColorDialog?.let { (target, color, hexText) ->
                pendingColorDialog = null
                pickColor(target, color, appearanceTheme(), restoredHexText = hexText)
            }
            return
        }
        render()
    }

    /**
     * 保存未保存输入与页面状态：键盘切主题改夜间模式会重建本页，
     * 草稿、滚动、焦点、取色对话框、作用域等都要活过重建。
     * 文本字段另有稳定 id，框架 view 状态（文本 / 选区）作第二重保险；
     * 草稿表是主口径，因为页内 render() 重建框架状态帮不上忙。
     */
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        captureDrafts()
        val drafts = draftStore.snapshot()
        outState.putStringArray(STATE_DRAFT_KEYS, drafts.keys.toTypedArray())
        outState.putStringArray(
            STATE_DRAFT_TEXTS,
            drafts.values.map { it.text }.toTypedArray(),
        )
        outState.putIntArray(
            STATE_DRAFT_SEL_START,
            drafts.values.map { it.selectionStart }.toIntArray(),
        )
        outState.putIntArray(
            STATE_DRAFT_SEL_END,
            drafts.values.map { it.selectionEnd }.toIntArray(),
        )
        outState.putInt(STATE_SCROLL_Y, currentScroll?.scrollY ?: pendingScrollY ?: 0)
        outState.putInt(
            STATE_PALETTE_SCROLL_X,
            paletteStripView?.scrollX ?: paletteStripScrollX,
        )
        outState.putString(STATE_GEOMETRY_SCOPE, geometryScope.name)
        outState.putBoolean(STATE_SHOW_LOGS, showLogs)
        outState.putString(STATE_IMPORT_FORMAT, pendingImportFormat.name)
        outState.putString(STATE_EXPORT_SCOPE, pendingExportScope.name)
        outState.putString(STATE_EXPORT_FORMAT, pendingExportFormat.name)
        outState.putString(
            STATE_FOCUS_KEY,
            draftFields.entries.firstOrNull { it.value.edit.isFocused }?.key,
        )
        outState.putString(STATE_COLOR_TARGET, openColorTarget?.name)
        outState.putInt(STATE_COLOR_VALUE, openColorValue)
        outState.putString(STATE_HEX_TEXT, openHexText)
    }

    /** [onSaveInstanceState] 的逆操作；在首次 render 前调用 */
    private fun restoreState(state: Bundle) {
        val keys = state.getStringArray(STATE_DRAFT_KEYS).orEmpty()
        val texts = state.getStringArray(STATE_DRAFT_TEXTS).orEmpty()
        val selStarts = state.getIntArray(STATE_DRAFT_SEL_START) ?: IntArray(0)
        val selEnds = state.getIntArray(STATE_DRAFT_SEL_END) ?: IntArray(0)
        draftStore.restore(
            keys.indices.mapNotNull { index ->
                val text = texts.getOrNull(index) ?: return@mapNotNull null
                keys[index] to SettingsDraftStore.Draft(
                    text = text,
                    selectionStart = selStarts.getOrElse(index) { -1 },
                    selectionEnd = selEnds.getOrElse(index) { -1 },
                )
            }.toMap(),
        )
        pendingScrollY = state.getInt(STATE_SCROLL_Y, 0).takeIf { it > 0 }
        paletteStripScrollX = state.getInt(STATE_PALETTE_SCROLL_X, 0)
        geometryScope = KeyboardScope.fromName(state.getString(STATE_GEOMETRY_SCOPE))
        showLogs = state.getBoolean(STATE_SHOW_LOGS, showLogs)
        pendingImportFormat = DictionaryFormat.entries.firstOrNull {
            it.name == state.getString(STATE_IMPORT_FORMAT)
        } ?: pendingImportFormat
        pendingExportScope = ExportScope.entries.firstOrNull {
            it.name == state.getString(STATE_EXPORT_SCOPE)
        } ?: pendingExportScope
        pendingExportFormat = DictionaryFormat.entries.firstOrNull {
            it.name == state.getString(STATE_EXPORT_FORMAT)
        } ?: pendingExportFormat
        pendingFocusKey = state.getString(STATE_FOCUS_KEY)
        val colorTarget = AppearanceColor.fromName(state.getString(STATE_COLOR_TARGET))
        if (colorTarget != null) {
            pendingColorDialog = Triple(
                colorTarget,
                state.getInt(STATE_COLOR_VALUE, 0),
                state.getString(STATE_HEX_TEXT),
            )
        }
    }

    /**
     * 登记一个文本字段：设稳定 id（框架状态保存）、填回脏草稿。
     * [initial] 是落盘值，草稿与它不同才算未保存输入。
     */
    private fun registerDraftField(
        key: String,
        edit: EditText,
        initial: String,
        viewId: Int,
    ) {
        edit.id = viewId
        discardedDraftKeys.remove(key)
        val draft = draftStore.draftFor(key, initial)
        if (draft != null) {
            edit.setText(draft.text)
            val start = draft.selectionStart.coerceIn(0, draft.text.length)
            val end = draft.selectionEnd.coerceIn(start, draft.text.length)
            if (draft.selectionStart >= 0) edit.setSelection(start, end)
        }
        draftFields[key] = DraftField(edit, initial)
    }

    /** 显式丢弃字段草稿（清空凭据）：删草稿且重登记前收割不再收回 */
    private fun discardDrafts(vararg keys: String) {
        draftStore.clear(*keys)
        discardedDraftKeys += keys
    }

    /** 收割当前页面字段的未保存输入进草稿表（render 重建 / 保存状态前） */
    private fun captureDrafts() {
        draftFields.forEach { (key, field) ->
            if (key in discardedDraftKeys) return@forEach
            draftStore.capture(
                key = key,
                initial = field.initial,
                text = field.edit.text?.toString().orEmpty(),
                selectionStart = field.edit.selectionStart,
                selectionEnd = field.edit.selectionEnd,
            )
        }
    }

    /**
     * 进入 / 回到设置页时把 AppCompat 夜间模式同步到偏好的有效明暗。
     *
     * 键盘内切主题、同步等路径可能只改了偏好（键盘侧已调 AppTheme.apply，
     * 这里再兜底一次，幂等）：不同步时页面按旧明暗渲染、主题开关选中项
     * 却按新偏好显示，点已选项无反应、像开关点不动。有效明暗真的变了
     * 时 AppCompat 会重建本页，新实例再同步即为无操作，不会循环。
     */
    private fun syncAppTheme() {
        if (::preferences.isInitialized) AppTheme.apply(preferences.themeMode)
    }

    /** 重建间隙输入闩锁：willRecreate 后旧实例不接受连点，防误判 */
    private var recreateLatch = false

    /** 最近一次按下位置（decor 坐标）：主题晕开动画从点击点扩散 */
    private var lastDownX = -1f
    private var lastDownY = -1f

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        if (recreateLatch) return true
        if (ev.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
            lastDownX = ev.x
            lastDownY = ev.y
        }
        val handled = super.dispatchTouchEvent(ev)
        // 点击回调在 super 分发 ACTION_UP 时同步执行、已读到按下点；
        // 分发完即清，避免无障碍/程序化切换时误用旧触摸坐标
        if (ev.actionMasked == android.view.MotionEvent.ACTION_UP ||
            ev.actionMasked == android.view.MotionEvent.ACTION_CANCEL
        ) {
            lastDownX = -1f
            lastDownY = -1f
        }
        return handled
    }

    /** 切换前截旧画面存入待播放（跨夜间模式重建时由新实例 render 后播放） */
    private fun captureThemeReveal(): Boolean {
        val decor = window.decorView as? android.view.ViewGroup ?: return false
        pendingThemeReveal?.snapshot?.recycle()
        pendingThemeReveal = PendingThemeReveal(
            snapshot = com.board.ime.ui.ThemeReveal.capture(decor),
            centerX = lastDownX,
            centerY = lastDownY,
            owner = this,
            sectionName = section.name,
            capturedAtMs = android.os.SystemClock.uptimeMillis(),
        )
        return true
    }

    /** 无重建时立即播放；有重建时留给新实例（owner 不同才播，见 render） */
    private fun playThemeRevealIfNoRecreate(willRecreate: Boolean) {
        if (willRecreate) return
        val pending = pendingThemeReveal ?: return
        pendingThemeReveal = null
        val decor = window.decorView as? android.view.ViewGroup
        if (decor != null) {
            com.board.ime.ui.ThemeReveal.play(decor, pending.snapshot, pending.centerX, pending.centerY)
        } else {
            pending.snapshot?.recycle()
        }
    }

    private fun render() {
        // 整页重建前先收割未保存输入；登记表清空，旧控件（尤其切到
        // 另一组字段后脱离页面的）不能在下次收割时把草稿复活回来
        captureDrafts()
        draftFields.clear()
        // 配色横条位置同样跨 render 保留（回页面/改其它项不跳回开头）；
        // paletteStripView 为空时保留已有值（重建实例靠 Bundle 恢复）
        paletteStripView?.let { paletteStripScrollX = it.scrollX }
        val restoreScroll = currentScroll?.scrollY ?: pendingScrollY ?: 0
        pendingScrollY = null
        // 本实例截的快照若已过期还没被播放（误判重建 / 重建没发生），
        // 立即回收，不让整屏 Bitmap 在静态字段里滞留到页面销毁
        pendingThemeReveal?.takeIf {
            it.owner === this &&
                android.os.SystemClock.uptimeMillis() - it.capturedAtMs >= 2_000L
        }?.let { stale ->
            pendingThemeReveal = null
            stale.snapshot?.recycle()
        }
        setContentView(buildScreen())
        // 夜间模式重建后的新实例：旧主题快照从点击点晕开到新主题
        pendingThemeReveal?.takeIf {
            it.owner !== this && it.sectionName == section.name
        }?.let { pending ->
            pendingThemeReveal = null
            val decor = window.decorView as? android.view.ViewGroup
            val fresh = android.os.SystemClock.uptimeMillis() - pending.capturedAtMs < 2_000L
            if (decor != null && fresh) {
                // 同步挂覆盖层（动画内部等首帧再扩散），新主题不闪现
                com.board.ime.ui.ThemeReveal.play(
                    decor, pending.snapshot, pending.centerX, pending.centerY,
                )
            } else {
                pending.snapshot?.recycle()
            }
        }
        if (restoreScroll > 0) {
            currentScroll?.post { currentScroll?.scrollTo(0, restoreScroll) }
        }
        // 重建后把焦点还给正在编辑的字段（选区已在登记时恢复）
        pendingFocusKey?.let { key ->
            pendingFocusKey = null
            draftFields[key]?.edit?.post { draftFields[key]?.edit?.requestFocus() }
        }
    }

    private fun buildScreen(): LinearLayout {
        appearancePreview = null
        clipboardCardSample = null
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = SettingsUi.wallpaper(this@SettingsSectionActivity)
        }

        // 标题栏：裸返回箭头 + 下方大标题（Lyra 二级页的排版）
        root.addView(
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20f), dp(8f), dp(20f), 0)
                addView(
                    android.widget.FrameLayout(this@SettingsSectionActivity).apply {
                        isClickable = true
                        isFocusable = true
                        // 玻璃圆钮返回（照参考图左上）
                        background = android.graphics.drawable.GradientDrawable().apply {
                            shape = android.graphics.drawable.GradientDrawable.OVAL
                            setColor(SettingsUi.glassColor(this@SettingsSectionActivity))
                            setStroke(1, SettingsUi.glassBorder(this@SettingsSectionActivity))
                        }
                        elevation = 0f
                        setOnClickListener { finish() }
                        addView(
                            android.widget.ImageView(this@SettingsSectionActivity).apply {
                                setImageResource(R.drawable.ic_board_back)
                                setColorFilter(themeColor(com.google.android.material.R.attr.colorOnSurface))
                                layoutParams = android.widget.FrameLayout.LayoutParams(
                                    dp(22f),
                                    dp(22f),
                                    Gravity.CENTER,
                                )
                            },
                        )
                        layoutParams = LinearLayout.LayoutParams(dp(44f), dp(44f))
                    },
                )
                addView(
                    TextView(this@SettingsSectionActivity).apply {
                        text = if (showLogs) "日志详情" else section.title
                        setTextSize(
                            android.util.TypedValue.COMPLEX_UNIT_PX,
                            resources.getDimensionPixelSize(R.dimen.app_text_display).toFloat(),
                        )
                        setTypeface(typeface, android.graphics.Typeface.BOLD)
                        setTextColor(themeColor(com.google.android.material.R.attr.colorOnSurface))
                        setPadding(0, dp(12f), 0, dp(4f))
                    },
                )
            },
        )

        val scroll = android.widget.ScrollView(this).apply {
            id = R.id.settings_section_scroll
            isVerticalScrollBarEnabled = false
            addView(SettingsUi.screen(this@SettingsSectionActivity))
        }
        currentScroll = scroll

        val content = scroll.getChildAt(0) as LinearLayout
        if (showLogs) {
            buildLogs(content)
        } else {
            when (section) {
                SettingsSection.INPUT -> buildInput(content)
                SettingsSection.KEYBOARD -> buildKeyboard(content)
                SettingsSection.APPEARANCE -> buildAppearance(content)
                SettingsSection.DICTIONARY -> buildDictionary(content)
                SettingsSection.CLIPBOARD -> buildClipboard(content)
                SettingsSection.ACCOUNT -> buildAccount(content)
                SettingsSection.TRANSLATION -> buildTranslation(content)
                SettingsSection.VOICE -> buildVoice(content)
                SettingsSection.ADVANCED -> buildAdvanced(content)
                SettingsSection.LIBRARY -> buildLibrary(content)
                SettingsSection.ABOUT -> buildAboutPage(content)
            }
        }
        if (!showLogs && section == SettingsSection.APPEARANCE) {
            // 外观页：滚动设置项占剩余高度，底部键盘预览只占键盘本体高度贴底
            root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            root.addView(
                buildAppearancePreview(),
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        } else {
            root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        SettingsUi.applySystemBarInset(root)
        return root
    }

    /**
     * 外观页的键盘实时预览：竖屏按真实键盘 1:1 渲染，横屏 / 悬浮按比例缩小。
     * 作为滚动区里的最后一个区块展示，拖动上面的滑块 / 圆角 / 配色时实时联动。
     */
    private fun buildAppearancePreview(): View {
        val tools = com.board.ime.ui.panel.ToolLayout.parse(
            preferences.toolbarTools,
            preferences.moreTools,
        ).toolbar
        val display = resources.displayMetrics
        val scope = geometryScope
        val landscape = scope == KeyboardScope.LANDSCAPE
        // 与输入法服务相同的判定：布局固定自动，悬浮作用域或横屏即悬浮
        val floating = scope == KeyboardScope.FLOATING || landscape
        // 竖屏 1:1；横屏按「竖屏宽 / 横屏宽」缩小，保证整块横屏键盘能放进设置页
        val scale = if (landscape) display.widthPixels.toFloat() / display.heightPixels else 1f
        val previewContext =
            if (scale >= 0.999f) this else KeyboardPreviewView.scaledContext(this, scale)
        // 目标方向的屏幕尺寸，同样按预览比例换算
        val screenWidthPx = ((if (landscape) display.heightPixels else display.widthPixels) * scale).roundToInt()
        val screenHeightPx = ((if (landscape) display.widthPixels else display.heightPixels) * scale).roundToInt()
        previewFloating = floating
        // 预览不带键盘抬升留白：键区贴底，底部不留一层空背景
        previewKeyboardLift = false
        previewScreenWidthPx = screenWidthPx
        previewScreenHeightPx = screenHeightPx

        val geometry = settingsRepository.geometry(scope)
        val appearance = settingsRepository.appearance()
        val preview = KeyboardPreviewView(previewContext).apply {
            setTools(tools)
            applyTheme(
                appearanceTheme(previewContext),
                geometry,
                appearance,
                floating = floating,
                keyboardLift = previewKeyboardLift,
                screenWidthPx = screenWidthPx,
                screenHeightPx = screenHeightPx,
                minimal = preferences.minimalMode,
            )
            setSampleEnglishGloss(preferences.candidateEnglishGlossEnabled)
        }
        appearancePreview = preview

        // 宽度与输入法服务用同一套计算：铺满 = 屏宽；悬浮 = 按比例夹取后的宽度
        val previewMetrics = KeyboardLayoutCalculator.metrics(
            config = KeyboardLayoutCalculator.configFor(
                previewContext,
                floating,
                geometry,
                previewKeyboardLift,
            ),
            screenWidthPx = screenWidthPx,
            screenHeightPx = screenHeightPx,
            density = previewContext.resources.displayMetrics.density,
            rowCount = com.board.ime.keyboard.KeyboardLayouts.letters.rowCount,
        )
        val previewWidth = if (floating) previewMetrics.widthPx else screenWidthPx

        // dock 只包裹键盘本体高度，键盘贴底；调高度时向上生长。
        val dock = android.widget.FrameLayout(this)

        dock.addView(
            preview,
            android.widget.FrameLayout.LayoutParams(
                previewWidth,
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or if (floating) Gravity.END else Gravity.CENTER_HORIZONTAL,
            ).apply {
                if (floating) {
                    marginEnd = previewMetrics.edgeMarginPx
                    bottomMargin = previewMetrics.edgeMarginPx
                }
            },
        )
        return dock
    }

    // ---------------------------------------------------------------- 输入

    private fun buildInput(content: LinearLayout) {
        // ---- 智能候选（中英切换与简繁切换在键盘工具栏，不放设置里） ----
        val association = SettingsUi.card(this)
        association.addView(SettingsUi.heading(this, "智能候选"))
        association.addView(
            SettingsUi.switchRow(
                this,
                "联想词",
                preferences.associationEnabled,
                subtitle = "上屏后预测下一个词；邮箱域名补全不受此开关影响",
                            ) { enabled -> preferences.associationEnabled = enabled },
        )
        content.addView(SettingsUi.cardView(this, association))

        // 占位引擎只是排查工具，不对普通用户暴露；非开发者模式强制 Rime，
        // 避免旧设置停在占位引擎导致拼音/双拼/模糊音全部失效却无处改回。
        if (!preferences.developerMode && preferences.engineKind != EngineKind.RIME) {
            preferences.engineKind = EngineKind.RIME
        }
        if (preferences.developerMode) {
        val engine = SettingsUi.card(this)
        engine.addView(SettingsUi.heading(this, "中文输入引擎（开发者）"))
        engine.addView(
            SettingsUi.toggleGroup(
                this,
                listOf("Rime 朙月拼音", "内置占位引擎"),
                if (preferences.engineKind == EngineKind.RIME) 0 else 1,
            ) { index ->
                preferences.engineKind = if (index == 0) EngineKind.RIME else EngineKind.BASIC
            },
        )
        content.addView(SettingsUi.cardView(this, engine))
        }

        // ---- 输入方式：双拼方案 + 模糊音 ----
        val shuangpin = SettingsUi.card(this)
        shuangpin.addView(SettingsUi.heading(this, "输入方式"))
        shuangpin.addView(
            SettingsUi.choiceRow(
                this,
                "双拼方案",
                preferences.shuangpin.label,
                ShuangpinScheme.entries.map { it.label },
                preferences.shuangpin.ordinal,
            ) { which ->
                preferences.shuangpin = ShuangpinScheme.entries[which]
                render()
            },
        )
        shuangpin.addView(SettingsUi.divider(this))
        // 模糊音：单一总开关。生效范围如实标注——只对全拼 / 双拼生效；
        // 九键的数字编码与日语罗马字没有模糊音 / 导入中文词库（简繁在九键可用、日语不适用）。
        // 关闭后简拼仍保留，拼写 / 按键纠错一并关闭。
        shuangpin.addView(
            SettingsUi.switchRow(
                this,
                "模糊音",
                preferences.fuzzyEnabled,
                subtitle = "全拼 / 双拼生效；九键暂不支持模糊音与导入词库，日语不适用。" +
                    "关闭后简拼仍可用，拼写纠错一并关闭。",
            ) { checked ->
                preferences.fuzzyEnabled = checked
            },
        )
        shuangpin.addView(SettingsUi.divider(this))
        // Rime 部署失败重试：重写方案配置 + 全量部署 + 按当前键盘重开会话。
        // 部署在后台线程，按钮在完成前禁用，避免重复点并发部署。
        lateinit var redeployButton: View
        redeployButton = SettingsUi.button(this, "重新部署 Rime") {
            redeployRime(redeployButton)
        }
        shuangpin.addView(redeployButton)
        shuangpin.addView(
            SettingsUi.hint(
                this,
                "改了双拼 / 模糊音 / 简繁后候选没变化，或中文引擎初始化失败时，点这里重新部署。",
            ),
        )
        content.addView(SettingsUi.cardView(this, shuangpin))
    }

    /** 设置层手动重试 Rime 部署（与输入法启动路径同一套顺序：写配置 → 部署 → 开会话） */
    private fun redeployRime(button: View) {
        button.isEnabled = false
        Toast.makeText(this, "正在重新部署 Rime…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            // 与输入法种类切换同一把锁 + 同一门控：部署期按键排队，
            // 不并发关会话；门控结束服务回填 lastKnownSchema
            val ok = RimeDeployCoordinator.withDeploy {
                withContext(Dispatchers.IO) {
                    try {
                        if (!RimeRuntime.isReady) {
                            RimeRuntime.initialize(applicationContext, BuildConfig.VERSION_NAME)
                        }
                        dictionaryRepository.syncRimeSchemaConfig()
                        val schema = when (preferences.keyboardKind) {
                            KeyboardKind.T9 -> RimeRuntime.T9_SCHEMA
                            KeyboardKind.JAPANESE -> RimeRuntime.JP_SCHEMA
                            KeyboardKind.QWERTY -> preferences.shuangpin.schemaId
                        }
                        RimeRuntime.applySchemaChange(schema)
                    } catch (throwable: Throwable) {
                        if (throwable is kotlinx.coroutines.CancellationException) throw throwable
                        false
                    }
                }
            }
            button.isEnabled = true
            Toast.makeText(
                this@SettingsSectionActivity,
                if (ok) {
                    "Rime 重新部署完成"
                } else {
                    "Rime 部署失败${RimeRuntime.lastError?.let { "：$it" }.orEmpty()}，可再次点击重试"
                },
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    // ---------------------------------------------------------------- 外观

    /** 预览与设置页共用同一套主题解析（含颜色 / 圆角 / 候选字号 / 当前作用域尺寸） */
    private fun appearanceTheme(context: Context = this): KeyboardTheme = KeyboardTheme.from(
        context,
        preferences.themeMode,
        preferences.candidateTextSize,
        geometry = settingsRepository.geometry(geometryScope),
        appearance = settingsRepository.appearance(),
        palette = settingsRepository.palette,
    )

    private fun refreshAppearancePreview() {
        // 横屏 / 悬浮预览用的是缩小密度的 Context，主题也必须用它解析，尺寸才是同一比例
        val theme = appearanceTheme(appearancePreview?.context ?: this)
        appearancePreview?.applyTheme(
            theme,
            settingsRepository.geometry(geometryScope),
            settingsRepository.appearance(),
            floating = previewFloating,
            keyboardLift = previewKeyboardLift,
            screenWidthPx = previewScreenWidthPx,
            screenHeightPx = previewScreenHeightPx,
            minimal = preferences.minimalMode,
        )
        clipboardCardSample?.apply {
            (background as? android.graphics.drawable.GradientDrawable)?.cornerRadius =
                theme.clipboardCardRadius
            setTextColor(theme.candidateText)
        }
    }

    private fun buildAppearance(content: LinearLayout) {
        val appearance = settingsRepository.appearance()
        val resolvedTheme = KeyboardTheme.from(
            this,
            preferences.themeMode,
            preferences.candidateTextSize,
            palette = settingsRepository.palette,
        )

        val theme = SettingsUi.card(this)
        theme.addView(SettingsUi.heading(this, "主题"))
        theme.addView(
            SettingsUi.toggleGroup(
                this,
                listOf("跟随系统", "浅色", "深色"),
                preferences.themeMode.ordinal,
            ) { index ->
                val target = ThemeMode.entries[index]
                if (target != preferences.themeMode) {
                    captureThemeReveal()
                    // 是否重建只认**有效明暗**是否变化，不认夜间模式枚举：
                    // 跟随系统（系统浅）→ 浅色、浅色 → 跟随系统（系统浅）等
                    // 枚举变了但明暗没变，AppCompat 不重建；旧判法误判重建，
                    // 快照既不播放也不回收、整屏滞留。明暗不变时走硬切 +
                    // 立即播放晕开（playThemeRevealIfNoRecreate(false)）。
                    val currentDark = (resources.configuration.uiMode and
                        android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                        android.content.res.Configuration.UI_MODE_NIGHT_YES
                    val systemNight = (android.content.res.Resources.getSystem()
                        .configuration.uiMode and
                        android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                        android.content.res.Configuration.UI_MODE_NIGHT_YES
                    val willRecreate = themeWillRecreate(currentDark, target, systemNight)
                    preferences.themeMode = target
                    if (willRecreate) {
                        // 重建间隙闩锁输入且不 render 旧实例，连点不误判；
                        // 若重建没发生（误判），800ms 后解闩并补 render+晕开
                        recreateLatch = true
                        window.decorView.postDelayed({
                            if (recreateLatch && !isDestroyed) {
                                recreateLatch = false
                                render()
                                playThemeRevealIfNoRecreate(willRecreate = false)
                            }
                        }, 800L)
                    }
                    // 让设置页本身也切到对应夜间模式（会重建 Activity；键盘颜色由 KeyboardTheme 单独解析）
                    AppTheme.apply(preferences.themeMode)
                    if (!willRecreate) {
                        render()
                        playThemeRevealIfNoRecreate(willRecreate = false)
                    }
                }
            },
        )
        content.addView(SettingsUi.cardView(this, theme))

        // ---- 配色主题：六套配色，每套自带浅 / 深两版，跟随上面的「主题」切换 ----
        val palettes = SettingsUi.card(this)
        palettes.addView(SettingsUi.heading(this, "配色主题"))
        palettes.addView(paletteStrip(resolvedTheme.isDark))
        palettes.addView(
            SettingsUi.switchRow(
                this,
                "悬浮胶囊",
                settingsRepository.floatingCapsule,
                subtitle = "任意配色主题都可开启：顶栏分离悬浮为圆形更多钮与主条胶囊，" +
                    "点更多水滴融合展开；关闭恢复该主题原顶栏",
            ) { enabled ->
                settingsRepository.floatingCapsule = enabled
                refreshAppearancePreview()
            },
        )
        palettes.addView(
            SettingsUi.switchRow(
                this,
                "拟物琴键",
                settingsRepository.pianoKeys,
                subtitle = "任意配色主题都可开启：键盘变成合成器面板，黑显示屏与旋钮、" +
                    "白/黑圆形键帽，按键发出合成器音；可与悬浮胶囊同时开，关闭恢复原样",
            ) { enabled ->
                settingsRepository.pianoKeys = enabled
                refreshAppearancePreview()
            },
        )
        val hasAvatar = com.board.ime.profile.AvatarStore.hasAvatar(this)
        palettes.addView(
            SettingsUi.switchRow(
                this,
                "登录头像作为更多图标",
                preferences.avatarAsMoreIcon,
                subtitle = if (preferences.minimalMode) {
                    // 简洁模式工具栏不显示「更多」，头像暂时看不到
                    "简洁模式已开启：工具栏不显示「更多」，退出简洁模式后头像才显示"
                } else if (hasAvatar) {
                    "开启后工具栏「更多」显示登录头像；关闭则显示主题图标"
                } else {
                    // 没头像时开开关画面毫无变化，必须如实说明先去设置
                    "尚未设置头像：开启后仍显示主题图标，先到「账号与同步」设置头像"
                },
            ) { enabled ->
                preferences.avatarAsMoreIcon = enabled
                // 工具栏（含下方预览）监听偏好改动即时重绘；预览切回
                // 工具栏展示，否则停在候选栏时开关看起来没生效
                appearancePreview?.showCandidates(false)
            },
        )
        content.addView(SettingsUi.cardView(this, palettes))

        // ---- 候选词：字号 + 英文释义（调哪项，预览就切到候选栏展示哪项） ----
        val candidates = SettingsUi.card(this)
        candidates.addView(SettingsUi.heading(this, "候选词"))
        candidates.addView(
            SettingsUi.toggleGroup(
                this,
                CandidateTextSize.entries.map { it.label },
                preferences.candidateTextSize.ordinal,
            ) { index ->
                preferences.candidateTextSize = CandidateTextSize.entries[index]
                appearancePreview?.showCandidates(true)
                refreshAppearancePreview()
            },
        )
        candidates.addView(
            SettingsUi.switchRow(
                this,
                "在候选下方显示英文释义",
                preferences.candidateEnglishGlossEnabled,
            ) { enabled ->
                preferences.candidateEnglishGlossEnabled = enabled
                appearancePreview?.showCandidates(true)
                appearancePreview?.setSampleEnglishGloss(enabled)
            },
        )
        candidates.addView(
            SettingsUi.switchRow(
                this,
                "首个候选/联想词高亮",
                preferences.firstCandidateHighlightEnabled,
                subtitle = if (preferences.minimalMode) {
                    // 简洁模式下候选恒无选中色，此开关暂时看不到效果
                    "简洁模式已开启：候选栏恒无高亮（展开网格仍按此开关），退出后候选栏恢复"
                } else {
                    "开启时首个候选带遮罩底与特殊字体颜色；关闭则整个候选/联想列统一普通色"
                },
            ) { enabled ->
                preferences.firstCandidateHighlightEnabled = enabled
                // 预览候选栏监听偏好改动即时重绘，切到候选展示方便对照
                appearancePreview?.showCandidates(true)
            },
        )
        content.addView(SettingsUi.cardView(this, candidates))

        // ---- 键盘尺寸与精细调整：和颜色 / 圆角一样属于「外观」 ----
        buildAppearanceGeometryCard(content)

        val colors = SettingsUi.card(this)
        colors.addView(SettingsUi.heading(this, "颜色"))
        // 键盘背景 / 工具栏背景 / 候选栏背景已合并为「整体键盘背景」，工具栏与候选栏不再单独调色
        AppearanceColor.entries.forEach { target ->
                colors.addView(colorRow(target, appearance.color(target), resolvedTheme))
            }
        colors.addView(
            SettingsUi.sliderRow(
                this,
                "键盘背景不透明度",
                appearance.keyboardBackgroundAlpha * 100f,
                AppearanceConfig.MIN_KEYBOARD_BACKGROUND_ALPHA * 100f,
                AppearanceConfig.MAX_KEYBOARD_BACKGROUND_ALPHA * 100f,
                "%",
                step = 1f,
            ) { percent ->
                settingsRepository.setKeyboardBackgroundAlpha(percent / 100f)
                refreshAppearancePreview()
            },
        )
        colors.addView(
            SettingsUi.button(this, "恢复默认外观") {
                val captured = captureThemeReveal()
                settingsRepository.resetAppearance()
                Toast.makeText(this, "外观已恢复默认", Toast.LENGTH_SHORT).show()
                render()
                if (captured) playThemeRevealIfNoRecreate(willRecreate = false)
            },
        )
        content.addView(SettingsUi.cardView(this, colors))

        val radii = SettingsUi.card(this)
        radii.addView(SettingsUi.heading(this, "圆角"))
        // 「按键圆角」在上方「键盘尺寸与间距」里按作用域调，这里不再重复一份全局的
        AppearanceRadius.entries.filter { it != AppearanceRadius.KEY }.forEach { target ->
            val row = SettingsUi.sliderRow(
                this,
                target.label,
                appearance.radiusDp(target, target.defaultDp),
                target.minDp,
                target.maxDp,
                "dp",
                step = 1f,
            ) { value ->
                settingsRepository.setRadius(target, value)
                refreshAppearancePreview()
            }
            if (target == AppearanceRadius.CLIPBOARD_CARD) {
                // 剪贴板卡片不在键盘预览里，单独放一张示例卡片，否则这一项拖了没任何反馈
                val sampleTheme = appearanceTheme()
                val sample = TextView(this).apply {
                    text = "剪贴板卡片"
                    setTextSize(
                        android.util.TypedValue.COMPLEX_UNIT_PX,
                        resources.getDimensionPixelSize(R.dimen.app_text_body).toFloat(),
                    )
                    setTextColor(sampleTheme.candidateText)
                    setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
                    background = android.graphics.drawable.GradientDrawable().apply {
                        setColor(sampleTheme.panelSurface)
                        cornerRadius = sampleTheme.clipboardCardRadius
                    }
                }
                clipboardCardSample = sample
                row.addView(
                    sample,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(8f) },
                )
            }
            radii.addView(row)
        }
        content.addView(SettingsUi.cardView(this, radii))
    }

    /**
     * 配色主题横条：每张卡就是一套配色的迷你示意（候选栏 + 键帽 + 强调色）。
     *
     * 预览用的颜色就是当前深浅模式下真正会上键盘的颜色；点一下立即生效并重建页面。
     */
    private fun paletteStrip(isDark: Boolean): View {
        // 「标准」的预览取资源默认色（不含用户手改项），与其它主题一样展示主题本身
        val standard = KeyboardTheme.from(
            this,
            preferences.themeMode,
            preferences.candidateTextSize,
            palette = KeyboardPalette.STANDARD,
        )
        val selected = settingsRepository.palette
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(2f), 0, dp(2f))
        }
        // 旧「悬浮模块」已改为下方悬浮胶囊开关，不再作为皮肤条目展示
        KeyboardPalette.entries
            .filter { it != KeyboardPalette.FLOATING_MODULE }
            .forEach { palette ->
            val colors = palette.colors(isDark)
            val preview = if (colors == null) {
                PalettePreview(
                    background = standard.keyboardBackground,
                    key = standard.keyBackground,
                    functionKey = standard.functionKeyBackground,
                    panel = standard.panelBackground,
                    accent = standard.accent,
                    text = standard.keyText,
                    functionText = standard.functionKeyText,
                )
            } else {
                PalettePreview(
                    background = colors.keyboardBackground,
                    key = colors.keyBackground,
                    functionKey = colors.bottomKeyBackground ?: colors.functionKeyBackground,
                    // 胶囊皮肤顶部是胶囊面（白/梅紫/蓝灰），不是键盘底色；
                    // 预览条画底色会与真键盘对不上
                    panel = colors.toolbarCapsuleBackground ?: colors.panelBackground,
                    accent = colors.accent,
                    text = colors.keyText,
                    // 功能键示意用底行色时字色必须跟底行走：深色粉白底行
                    // 是浅粉，用暖白字母字色画上去完全看不见
                    functionText = colors.bottomKeyText ?: colors.functionKeyText,
                    keyRadiusDp = colors.keyCornerRadiusDp,
                )
            }
            row.addView(paletteCard(palette, preview, palette == selected))
        }
        return android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
            addView(row)
            paletteStripView = this
            post { scrollTo(paletteStripScrollX, 0) }
        }
    }

    private fun paletteCard(
        palette: KeyboardPalette,
        preview: PalettePreview,
        selected: Boolean,
    ): View {
        val card = com.google.android.material.card.MaterialCardView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(132f), LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { marginEnd = dp(10f) }
            radius = dp(18f).toFloat()
            cardElevation = 0f
            setCardBackgroundColor(preview.background)
            strokeWidth = dp(if (selected) 2f else 1f)
            strokeColor = if (selected) {
                preview.accent
            } else {
                androidx.core.graphics.ColorUtils.setAlphaComponent(preview.text, 40)
            }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                val captured = palette != settingsRepository.palette && captureThemeReveal()
                paletteStripScrollX = paletteStripView?.scrollX ?: 0
                settingsRepository.palette = palette
                render()
                if (captured) playThemeRevealIfNoRecreate(willRecreate = false)
            }
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10f), dp(10f), dp(10f), dp(9f))
        }
        // 候选栏示意条
        content.addView(
            View(this).apply {
                background = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = dp(4f).toFloat()
                    setColor(preview.panel)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(10f),
                )
            },
        )
        // 三个迷你键帽（普通键 + 功能键）
        val keys = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(30f),
            ).apply { topMargin = dp(8f) }
        }
        repeat(3) { index ->
            keys.addView(
                TextView(this).apply {
                    text = "Aa"
                    gravity = Gravity.CENTER
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 10f)
                    setTextColor(if (index == 0) preview.text else preview.functionText)
                    background = android.graphics.drawable.GradientDrawable().apply {
                        cornerRadius = dp(preview.keyRadiusDp?.coerceAtMost(15f) ?: 7f).toFloat()
                        setColor(if (index == 0) preview.key else preview.functionKey)
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        0,
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        1f,
                    ).apply { if (index > 0) marginStart = dp(6f) }
                },
            )
        }
        content.addView(keys)
        // 名称 + 一句说明 + 强调色圆点
        val labels = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(9f) }
        }
        val textColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        textColumn.addView(
            TextView(this).apply {
                text = palette.label
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(preview.text)
                if (selected) typeface = android.graphics.Typeface.DEFAULT_BOLD
            },
        )
        textColumn.addView(
            TextView(this).apply {
                text = palette.caption
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 9f)
                setTextColor(
                    androidx.core.graphics.ColorUtils.setAlphaComponent(
                        preview.text,
                        (0.62f * 255).toInt(),
                    ),
                )
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            },
        )
        labels.addView(textColumn)
        labels.addView(
            View(this).apply {
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(preview.accent)
                }
                layoutParams = LinearLayout.LayoutParams(dp(12f), dp(12f)).apply { marginStart = dp(6f) }
            },
        )
        content.addView(labels)
        card.addView(content)
        return card
    }

    /** 配色主题卡片上需要的最小颜色集合 */
    private data class PalettePreview(
        val background: Int,
        val key: Int,
        val functionKey: Int,
        val panel: Int,
        val accent: Int,
        val text: Int,
        /** 功能键/底行示意键的字色（与 [text] 可能不同，如深色粉白浅粉底行） */
        val functionText: Int,
        /** 皮肤自带键帽圆角（dp）；null = 卡片默认小圆角 */
        val keyRadiusDp: Float? = null,
    )

    /**
     * 键盘尺寸与精细调整（高度档位 / 整体高度 / 按键间距 / 按键圆角 / 功能键宽度）。
     *
     * 全部是**拖动即生效**：写进 [SettingsRepository] 后立刻刷新下方预览；
     * 输入法服务订阅同一个 SharedPreferences，收到变更后只重算尺寸 / 重绘键盘。
     */
    private fun buildAppearanceGeometryCard(content: LinearLayout) {
        val scope = geometryScope
        val geometry = settingsRepository.geometry(scope)

        val card = SettingsUi.card(this)
        card.addView(SettingsUi.heading(this, "键盘尺寸与间距"))
        card.addView(
            SettingsUi.toggleGroup(
                this,
                KeyboardScope.entries.map { it.label },
                scope.ordinal,
            ) { index ->
                geometryScope = KeyboardScope.entries[index]
                render()
            },
        )

        val levelGroup = SettingsUi.toggleGroup(
            this,
            KeyboardHeightLevel.entries.map { it.label },
            geometry.level.ordinal,
        ) { index ->
            if (syncingHeightLevel) return@toggleGroup
            settingsRepository.updateGeometry(scope) {
                it.copy(level = KeyboardHeightLevel.entries[index])
            }
            render()
        }
        card.addView(levelGroup)

        fun syncCustomLevel() {
            syncingHeightLevel = true
            SettingsUi.selectToggle(levelGroup, KeyboardHeightLevel.CUSTOM.ordinal)
            syncingHeightLevel = false
        }

        card.addView(
            SettingsUi.sliderRow(
                this,
                "整体高度",
                // 显示「当前实际高度」：大 / 特大 档位也各有倍率，显示自定义值会让人以为档位没生效
                value = geometry.heightFactor,
                min = KeyboardGeometry.MIN_CUSTOM_FACTOR,
                max = KeyboardGeometry.MAX_CUSTOM_FACTOR,
                unit = "x",
                step = 0.01f,
            ) { value ->
                // 拖「整体高度」自动切到自定义档，避免出现「档位是大、却拖了标准值」的困惑
                settingsRepository.updateGeometry(scope) {
                    it.copy(level = KeyboardHeightLevel.CUSTOM, customHeightFactor = value)
                }
                syncCustomLevel()
                refreshAppearancePreview()
            },
        )

        card.addView(
            SettingsUi.sliderRow(
                this,
                "按键间距",
                value = if (geometry.hasCustomGap) geometry.keyGapDp else 6f,
                min = KeyboardGeometry.MIN_GAP_DP,
                max = KeyboardGeometry.MAX_GAP_DP,
                unit = "dp",
                step = 1f,
            ) { value ->
                settingsRepository.updateGeometry(scope) { it.copy(keyGapDp = value) }
                refreshAppearancePreview()
            },
        )

        // 按键圆角按作用域调（与高度 / 间距同一张卡）；旧版全局「按键圆角」
        // （AppearanceRadius.KEY）仍会覆盖这里，所以显示先取当前真正生效的值，
        // 一拖就清掉全局覆盖、改走本作用域的值，预览与真键盘随即一致。
        var legacyRadiusCleared = false
        // 显示值必须与真键盘一致：无全局/作用域覆盖时，胶囊皮肤实际是
        // 皮肤自带 20dp，旧显示写死默认 10dp，一拖就从 20 跳到 10 附近
        val paletteRadius = settingsRepository.palette
            .colors(appearanceTheme().isDark)?.keyCornerRadiusDp
        val effectiveRadius = settingsRepository.appearance().radii[AppearanceRadius.KEY]
            ?: if (geometry.hasCustomRadius) {
                geometry.keyCornerRadiusDp
            } else {
                paletteRadius ?: KeyboardGeometry.DEFAULT_RADIUS_DP
            }
        card.addView(
            SettingsUi.sliderRow(
                this,
                "按键圆角",
                value = effectiveRadius,
                min = KeyboardGeometry.MIN_RADIUS_DP,
                max = KeyboardGeometry.MAX_RADIUS_DP,
                unit = "dp",
                step = 1f,
            ) { value ->
                if (!legacyRadiusCleared) {
                    legacyRadiusCleared = true
                    settingsRepository.setRadius(AppearanceRadius.KEY, null)
                }
                settingsRepository.updateGeometry(scope) { it.copy(keyCornerRadiusDp = value) }
                refreshAppearancePreview()
            },
        )

        card.addView(
            SettingsUi.sliderRow(
                this,
                "功能键宽度",
                value = geometry.functionKeyWidthRatio,
                min = KeyboardGeometry.MIN_FN_RATIO,
                max = KeyboardGeometry.MAX_FN_RATIO,
                unit = "x",
                step = 0.05f,
            ) { value ->
                settingsRepository.updateGeometry(scope) {
                    it.copy(functionKeyWidthRatio = value)
                }
                refreshAppearancePreview()
            },
        )

        card.addView(
            SettingsUi.button(this, "恢复${scope.label}默认尺寸") {
                settingsRepository.resetGeometry(scope)
                render()
            },
        )
        content.addView(SettingsUi.cardView(this, card))
    }

    /** 一行颜色项：名称 + 当前值 + 色块；点击选色 */
    private fun colorRow(
        target: AppearanceColor,
        current: Int?,
        theme: KeyboardTheme,
    ): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, dp(10f), 0, dp(10f))
        isClickable = true
        setOnClickListener { pickColor(target, current, theme) }
        addView(
            TextView(this@SettingsSectionActivity).apply {
                text = target.label
                textSize = 15f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        addView(
            TextView(this@SettingsSectionActivity).apply {
                text = if (current == null) "默认" else "#%06X".format(0xFFFFFF and current)
                textSize = 13f
                setTextColor(secondaryColor())
            },
        )
        addView(
            View(this@SettingsSectionActivity).apply {
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(current ?: defaultColorOf(target, theme))
                    setStroke(dp(1f), 0x33000000)
                }
                layoutParams = LinearLayout.LayoutParams(dp(26f), dp(26f)).apply { marginStart = dp(10f) }
            },
        )
    }

    /** 某一项在「默认」状态下实际使用的颜色（用于色块预览） */
    private fun defaultColorOf(target: AppearanceColor, theme: KeyboardTheme): Int = when (target) {
        AppearanceColor.ACCENT -> theme.accent
        AppearanceColor.KEYBOARD_BACKGROUND -> theme.keyboardBackground
        AppearanceColor.KEY_BACKGROUND -> theme.keyBackground
        AppearanceColor.KEY_TEXT -> theme.keyText
        AppearanceColor.CANDIDATE_TEXT -> theme.candidateText
        AppearanceColor.CANDIDATE_SELECTED -> theme.candidateSelectedBackground
    }

    /** 选色：预设色板 / 手输 #RRGGBB / 恢复默认 */
    /**
     * 选色器（参考开源 HSV 色轮的经典做法）：色轮选色相/饱和度 + 明度滑杆 +
     * 一排预设色卡 + 十六进制读数（点读数可手输）。确定才落盘，取消不改。
     */
    private fun pickColor(
        target: AppearanceColor,
        current: Int?,
        theme: KeyboardTheme,
        restoredHexText: String? = null,
    ) {
        val initial = current ?: defaultColorOf(target, theme)
        // 登记打开状态：重建时按目标 + 已选颜色重开，未保存选色不丢
        openColorTarget = target
        openColorValue = initial
        val wheel = ColorWheelView(this).apply {
            color = initial
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        val preview = View(this).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(initial)
                setStroke(dp(1f), 0x33000000)
            }
            layoutParams = LinearLayout.LayoutParams(dp(30f), dp(30f))
        }
        val hexText = TextView(this).apply {
            text = "#%06X".format(0xFFFFFF and initial)
            textSize = 15f
            setPadding(dp(10f), 0, 0, 0)
            isClickable = true
        }
        // 明度滑杆引用：预设/手输 hex 改了明度时滑杆要跟上，
        // 否则下一次碰滑杆明度会跳回旧位置
        var brightnessSeek: android.widget.SeekBar? = null
        fun syncFromWheel(picked: Int) {
            openColorValue = picked
            brightnessSeek?.let { seek ->
                val target = (wheel.brightness * 100f).roundToInt().coerceIn(0, seek.max)
                if (seek.progress != target) seek.progress = target
            }
            preview.background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(picked)
                setStroke(dp(1f), 0x33000000)
            }
            hexText.text = "#%06X".format(0xFFFFFF and picked)
        }
        hexText.setOnClickListener {
            promptHexColor(target, wheel.color) { picked ->
                wheel.color = picked
                syncFromWheel(picked)
            }
        }
        wheel.onColorChanged = { picked -> syncFromWheel(picked) }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20f), dp(8f), dp(20f), 0)
            addView(wheel)
            val brightnessRow = SettingsUi.sliderRow(
                this@SettingsSectionActivity,
                "明度",
                FloatArray(3).also { hsv ->
                    android.graphics.Color.colorToHSV(initial, hsv)
                }[2] * 100f,
                0f, 100f, "%",
            ) { percent -> wheel.brightness = percent / 100f }
            // sliderRow 结构：header + SeekBar
            brightnessSeek = brightnessRow.getChildAt(1) as? android.widget.SeekBar
            addView(brightnessRow)
            // 预设色卡：一排圆点，点一下轮盘跳过去
            val presets = LinearLayout(this@SettingsSectionActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(0, dp(12f), 0, 0)
            }
            COLOR_PRESETS.forEach { (_, value) ->
                presets.addView(
                    View(this@SettingsSectionActivity).apply {
                        background = android.graphics.drawable.GradientDrawable().apply {
                            shape = android.graphics.drawable.GradientDrawable.OVAL
                            setColor(value)
                            setStroke(dp(1f), 0x33000000)
                        }
                        layoutParams = LinearLayout.LayoutParams(dp(26f), dp(26f)).apply {
                            marginStart = dp(4f)
                            marginEnd = dp(4f)
                        }
                        isClickable = true
                        setOnClickListener {
                            wheel.color = value
                            syncFromWheel(value)
                        }
                    },
                )
            }
            addView(presets)
            val currentRow = LinearLayout(this@SettingsSectionActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(14f), 0, 0)
                addView(preview)
                addView(hexText)
            }
            addView(currentRow)
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(target.label)
            .setView(container)
            .setNeutralButton("恢复默认") { _, _ ->
                settingsRepository.setColor(target, null)
                render()
            }
            .setNegativeButton("取消", null)
            .setPositiveButton("确定") { _, _ ->
                settingsRepository.setColor(target, wheel.color)
                render()
            }
            .show()
        dialog.setOnDismissListener {
            // 正常关闭（确定 / 取消 / 恢复默认）清打开状态，不再重开；
            // 重建销毁时状态已进 Bundle，清旧实例字段无影响
            if (openColorTarget == target) {
                openColorTarget = null
                openHexText = null
            }
        }
        // 重建前手输 hex 对话框开着：连同已输入文本一起恢复
        if (restoredHexText != null) {
            promptHexColor(target, wheel.color, restoredText = restoredHexText) { picked ->
                wheel.color = picked
                syncFromWheel(picked)
            }
        }
    }

    private fun promptHexColor(
        target: AppearanceColor,
        initial: Int,
        restoredText: String? = null,
        onPicked: (Int) -> Unit,
    ) {
        val input = EditText(this).apply {
            id = R.id.settings_field_hex_color
            hint = "#RRGGBB"
            setText(restoredText ?: "#%06X".format(0xFFFFFF and initial))
            setSingleLine(true)
            setSelection(text?.length ?: 0)
        }
        // 登记打开状态与实时文本：重建时连同已输入内容一起恢复
        openHexText = input.text?.toString().orEmpty()
        input.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                openHexText = s?.toString().orEmpty()
            }

            override fun afterTextChanged(s: android.text.Editable?) = Unit
        })
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("${target.label} · 自定义颜色")
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("确定") { _, _ ->
                val parsed = parseHexColor(input.text?.toString().orEmpty())
                if (parsed == null) {
                    Toast.makeText(this, "格式不对，请用 #RRGGBB", Toast.LENGTH_SHORT).show()
                } else {
                    onPicked(parsed)
                }
            }
            .show()
        dialog.setOnDismissListener { openHexText = null }
    }

    /** 接受 `#RRGGBB` / `RRGGBB`（大小写均可） */
    private fun parseHexColor(value: String): Int? {
        val hex = value.trim().removePrefix("#")
        if (hex.length != 6 || hex.any { it !in "0123456789abcdefABCDEF" }) return null
        return runCatching { 0xFF000000.toInt() or hex.toLong(16).toInt() }.getOrNull()
    }

    private fun buildAdvanced(content: LinearLayout) {
        buildStorageCard(content)
        buildAbout(content)
    }

    /** 高级 → 存储空间：先看清楚占用，再分别清理（绝不动词库/学习数据/收藏） */
    private fun buildStorageCard(content: LinearLayout) {
        val card = SettingsUi.card(this)
        card.addView(SettingsUi.heading(this, "存储空间"))
        val out = SettingsUi.value(this, "统计中…")
        card.addView(out)

        fun cleanWith(label: String, action: suspend () -> com.board.ime.storage.CleanResult) {
            lifecycleScope.launch {
                val result = withContext(Dispatchers.IO) { runCatching { action() } }
                val message = result.fold(
                    onSuccess = { "$label：${it.summary}" },
                    onFailure = { "$label 失败：${it.javaClass.simpleName}" },
                )
                Toast.makeText(this@SettingsSectionActivity, message, Toast.LENGTH_LONG).show()
                out.text = renderStorage(auditStorage())
            }
        }

        card.addView(
            SettingsUi.buttonRow(
                this,
                listOf(
                    SettingsUi.button(this, "清理缓存") {
                        confirmAction("清理缓存？", "只清缓存，不动词库与收藏。", "清理") {
                            cleanWith("清理缓存") { storageManager().cleanCache() }
                        }
                    },
                    SettingsUi.button(this, "清理同步临时文件") {
                        confirmAction("清理同步临时文件？", "同步 / 部署留下的临时文件将被删除。", "清理") {
                            cleanWith("清理同步临时文件") { storageManager().cleanSyncTemp() }
                        }
                    },
                ),
            ),
        )
        card.addView(
            SettingsUi.buttonRow(
                this,
                listOf(
                    SettingsUi.button(this, "清理旧词库") {
                        confirmAction("清理旧词库？", "已无引用的旧词库文件将被删除。", "清理") {
                            cleanWith("清理旧词库") { storageManager().cleanOldDictionaries() }
                        }
                    },
                    SettingsUi.button(this, "回收已删除剪贴板") {
                        confirmAction("回收已删除剪贴板？", "已删除记录的正文文件将被彻底回收。", "回收") {
                            cleanWith("回收已删除剪贴板") { storageManager().cleanDeletedClipboard() }
                        }
                    },
                ),
            ),
        )
        card.addView(
            SettingsUi.button(this, "检查重复词库") {
                lifecycleScope.launch {
                    val groups = withContext(Dispatchers.IO) {
                        runCatching { storageManager().duplicateReport() }.getOrDefault(emptyList())
                    }
                    val text = if (groups.isEmpty()) {
                        "没有发现内容重复的词库文件 ✓"
                    } else {
                        buildString {
                            append("发现 ${groups.size} 组重复：\n")
                            groups.take(5).forEach { group ->
                                append("· ${group.label}，可省 ${group.wastedBytes / 1024 / 1024} MB\n")
                            }
                        }
                    }
                    MaterialAlertDialogBuilder(this@SettingsSectionActivity)
                        .setTitle("重复词库检查")
                        .setMessage(text)
                        .setPositiveButton("好", null)
                        .show()
                }
            },
        )
        content.addView(SettingsUi.cardView(this, card))

        lifecycleScope.launch { out.text = renderStorage(auditStorage()) }
    }

    private suspend fun auditStorage() = withContext(Dispatchers.IO) {
        runCatching { storageManager().audit() }.getOrNull()
    }

    private fun renderStorage(report: com.board.ime.storage.StorageReport?): String {
        if (report == null) return "统计失败（见日志）"
        fun mb(bytes: Long) = "%.1f MB".format(bytes / 1024.0 / 1024.0)
        return buildString {
            append("总占用：${mb(report.totalBytes)}（APK ${mb(report.apkBytes)} + 数据 ${mb(report.dataBytes)}）\n")
            report.items.forEach { append("├─ ${it.label}：${it.bytes / 1024 / 1024} MB\n") }
            append("可回收：${mb(report.reclaimableBytes)}")
            if (report.duplicates.isNotEmpty()) {
                append("（另有重复 ${mb(report.duplicateBytes)}）")
            }
        }
    }

    /**
     * 合并重复词库：本地按内容 hash 只留一条 source，并尽力清理云端多余目录。
     * 会联网（DELETE + 重写 index.json），失败不影响本地结果。
     */
    private fun mergeDuplicateSources(out: TextView) {
        val engine = SyncEngineHolder.get(this)
        val config = engine.loadConfig()
        if (!config.isConfigured) {
            Toast.makeText(this, "请先在「同步」里配置 WebDAV", Toast.LENGTH_SHORT).show()
            return
        }
        confirmAction("合并重复词库？", "本地只留一份，云端多余目录将被删除。", "合并") {
            out.text = "正在合并重复词库…"
            lifecycleScope.launch {
                val report = withContext(Dispatchers.IO) {
                    runCatching {
                        val client = com.board.ime.sync.OkHttpWebDavClientFactory.create(config)
                        com.board.ime.sync.DictionarySourceSync(
                            client = client,
                            sources = boardDatabase.dictionarySourceDao(),
                            install = { false },
                        ).mergeDuplicateSources(config.normalizedDir)
                    }.getOrNull()
                }
                Toast.makeText(
                    this@SettingsSectionActivity,
                    report?.summary ?: "合并失败（见日志）",
                    Toast.LENGTH_LONG,
                ).show()
                render()
            }
        }
    }
    /**
     * 扫描云端 `dictionary/sources/`，删除没有任何本地数据源引用的孤儿目录。
     * 会联网（PROPFIND + DELETE），属于破坏性操作 —— 因此只删「目录名不是任何存活数据源
     * 内容 hash」的目录，活的目录一律不碰。
     */
    private fun sweepRemoteOrphans(out: TextView) {
        val engine = SyncEngineHolder.get(this)
        val config = engine.loadConfig()
        if (!config.isConfigured) {
            Toast.makeText(this, "请先在「同步」里配置 WebDAV", Toast.LENGTH_SHORT).show()
            return
        }
        confirmAction("清理云端孤儿目录？", "云端无本地引用的词库目录将被删除。", "清理") {
            out.text = "正在扫描云端目录…"
            lifecycleScope.launch {
                val report = withContext(Dispatchers.IO) {
                    runCatching {
                        val client = com.board.ime.sync.OkHttpWebDavClientFactory.create(config)
                        com.board.ime.sync.DictionarySourceSync(
                            client = client,
                            sources = boardDatabase.dictionarySourceDao(),
                            install = { false },
                        ).sweepRemoteOrphans(config.normalizedDir)
                    }.getOrNull()
                }
                Toast.makeText(
                    this@SettingsSectionActivity,
                    report?.summary ?: "扫描失败（见日志）",
                    Toast.LENGTH_LONG,
                ).show()
                render()
            }
        }
    }
    /** 剪贴板通道的 5 态文案：**只有真实 HTTP 2xx 才显示「已同步」** */
    private fun clipboardStateText(status: com.board.ime.sync.SyncStatus): String =
        when (status.clipboardState) {
            com.board.ime.sync.ClipboardSyncState.IDLE -> "无需同步"
            com.board.ime.sync.ClipboardSyncState.PENDING -> "待同步"
            com.board.ime.sync.ClipboardSyncState.SYNCING -> "同步中…"
            com.board.ime.sync.ClipboardSyncState.SYNCED ->
                "已同步" + (status.lastPushedHash?.take(8)?.let { " · $it" } ?: "")

            com.board.ime.sync.ClipboardSyncState.FAILED ->
                "同步失败" + (status.clipboardError?.let { " · $it" } ?: "")
        }
    private fun storageManager() = com.board.ime.storage.StorageManager(
        this,
        boardDatabase.dictionarySourceDao(),
        boardDatabase.clipboardDao(),
    )

    // ---------------------------------------------------------------- 键盘

    private fun buildKeyboard(content: LinearLayout) {
        // 键盘布局固定自动（竖屏铺满、横屏 / 大屏悬浮），键盘位置固定抬升，
        // 均不再提供设置项。高度 / 间距 / 功能键宽度在「外观」里调整。

        val behaviour = SettingsUi.card(this)
        behaviour.addView(SettingsUi.heading(this, "按键反馈"))

        // 音效：进程级单例，开关 / 风格 / 音量三套配置与 IME 共用同一套
        KeyboardSoundManager.init(this)
        val currentStyle = KeyboardSoundManager.SoundStyle.fromName(preferences.soundStyle)

        // 音效风格切换（经典 / Pure）
        val styleRow = SettingsUi.toggleGroup(
            this,
            KeyboardSoundManager.SoundStyle.entries.map { it.label },
            currentStyle.ordinal,
        ) { index ->
            val newStyle = KeyboardSoundManager.SoundStyle.entries[index]
            preferences.soundStyle = newStyle.name
            KeyboardSoundManager.setStyle(newStyle)
            // SoundPool 异步加载，稍等一帧再试听，避免刚切换还没加载完没声音
            behaviour.postDelayed({ KeyboardSoundManager.preview() }, 60)
        }

        // 音效音量：拖动实时试听，调节与 IME 共用同一套配置
        val volumeRow = SettingsUi.sliderRow(
            this,
            "音效音量",
            value = preferences.soundVolume.toFloat(),
            min = 0f,
            max = 100f,
            unit = "%",
            step = 1f,
        ) { value ->
            val percent = value.roundToInt()
            preferences.soundVolume = percent
            KeyboardSoundManager.configure(preferences.soundEnabled, percent)
            KeyboardSoundManager.preview() // 拖动时实时试听
        }

        behaviour.addView(
            SettingsUi.switchRow(this, "按键音效", preferences.soundEnabled) { enabled ->
                preferences.soundEnabled = enabled
                KeyboardSoundManager.configure(enabled, preferences.soundVolume)
                // 关闭时隐藏风格 / 音量调节但保留上次值；开启时恢复显示并试听一次
                val visible = if (enabled) View.VISIBLE else View.GONE
                styleRow.visibility = visible
                volumeRow.visibility = visible
                if (enabled) KeyboardSoundManager.preview()
            },
        )
        behaviour.addView(styleRow)
        behaviour.addView(volumeRow)
        styleRow.visibility = if (preferences.soundEnabled) View.VISIBLE else View.GONE
        volumeRow.visibility = if (preferences.soundEnabled) View.VISIBLE else View.GONE

        behaviour.addView(SettingsUi.divider(this))
        behaviour.addView(
            SettingsUi.switchRow(this, "按键震动", preferences.vibrateEnabled) {
                preferences.vibrateEnabled = it
            },
        )
        content.addView(SettingsUi.cardView(this, behaviour))

        val habits = SettingsUi.card(this)
        habits.addView(SettingsUi.heading(this, "输入习惯"))
        habits.addView(
            SettingsUi.switchRow(
                this,
                "汉字与字母 / 数字之间自动加空格",
                // 底层字母 / 数字是两个开关，半开（旧设置 / 同步）时不能显示关闭却实际生效
                AutoSpaceSwitch.checked(
                    preferences.autoSpaceLetters,
                    preferences.autoSpaceDigits,
                ),
                subtitle = AutoSpaceSwitch.subtitle(
                    preferences.autoSpaceLetters,
                    preferences.autoSpaceDigits,
                ),
            ) {
                val wasHalfOpen = preferences.autoSpaceLetters != preferences.autoSpaceDigits
                preferences.autoSpaceLetters = it
                preferences.autoSpaceDigits = it
                // 只有半开说明需要刷新时才重建页面，正常开关不打断滚动位置
                if (wasHalfOpen) render()
            },
        )
        habits.addView(SettingsUi.divider(this))
        habits.addView(
            SettingsUi.switchRow(this, "双击空格输入句号", preferences.doubleSpacePeriod) {
                preferences.doubleSpacePeriod = it
            },
        )
        habits.addView(SettingsUi.divider(this))
        habits.addView(
            SettingsUi.switchRow(this, "英文句首自动大写", preferences.autoCapitalizeSentences) {
                preferences.autoCapitalizeSentences = it
            },
        )
        habits.addView(SettingsUi.divider(this))
        habits.addView(
            SettingsUi.switchRow(this, "符号输完自动回字母键盘", preferences.symbolAutoReturn) {
                preferences.symbolAutoReturn = it
            },
        )
        content.addView(SettingsUi.cardView(this, habits))

    }

    /**
     * 上屏测试：**走 Board 自己真实的 InputConnection**（不是 adb 注入）。
     *
     * 目标就是上面这个输入框，所以测的是「Board → 目标 App」这一跳，
     * 与「复制 → 入库」是两个不同的问题。
     */
    private fun runImeCommitTest(field: EditText, out: TextView) {
        val service = BoardInputMethodService.active
        if (service == null || !service.debugHasConnection()) {
            out.text = "上屏测试：Board 输入法当前没有输入连接（先点一下下面的输入框）"
            return
        }
        val sizes = listOf(10_000, 100_000, 500_000, 1_000_000, 2_000_000)
        out.text = "正在测试上屏…"
        lifecycleScope.launch(Dispatchers.Main) {
            val lines = ArrayList<String>()
            sizes.forEach { size ->
                val text = ClipboardStressTest.generate(size, "ime")
                field.setText("")
                val ok = service.debugCommitText(text)
                val actual = field.text?.length ?: -1
                lines += when {
                    !ok -> "${size / 1000}KB: ✗ 提交失败（IPC 异常）"
                    actual == size -> "${size / 1000}KB: ✓ 目标输入框已收下"
                    else -> "${size / 1000}KB: △ 提交返回 true，实际收下 $actual 字"
                }
                field.setText("")
            }
            out.text = "上屏测试结果：\n" + lines.joinToString("\n")
        }
    }

    // ---------------------------------------------------------------- 剪贴板

    // ================================================================
    // 云端资料库（1B）
    // ================================================================

    /**
     * Activity 生命周期内**只创建一次**（by lazy）。
     * 不建常驻 Service / 常驻线程；不碰 Clipboard / B1；deviceId 沿用项目现有 ANDROID_ID 表达式。
     */
    private val libraryRepository: com.board.ime.cloudlibrary.CloudLibraryRepository by lazy {
        val config = com.board.ime.sync.webdav.WebDavConfigStore(applicationContext).load()
        val client = com.board.ime.sync.OkHttpWebDavClientFactory.create(config)
        val deviceId = android.provider.Settings.Secure.getString(
            contentResolver,
            android.provider.Settings.Secure.ANDROID_ID,
        ).orEmpty()
        com.board.ime.cloudlibrary.CloudLibraryRepository(
            remote = com.board.ime.cloudlibrary.CloudLibraryRemote(client, deviceId),
            sink = com.board.ime.cloudlibrary.AndroidLibraryFileSink(applicationContext),
            uploadSource = com.board.ime.cloudlibrary.AndroidLibraryUploadSource(contentResolver),
            deviceId = deviceId,
        )
    }

    private var libraryPanel: com.board.ime.cloudlibrary.LibraryPanel? = null

    /** SAF 单文件上传（与既有 OpenDocument 用法一致；单文件、不接受文件夹） */
    private val libraryUploadLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) libraryPanel?.upload(uri)
    }

    private fun buildLibrary(content: LinearLayout) {
        val panel = com.board.ime.cloudlibrary.LibraryPanel(
            this,
            libraryRepository,
            com.board.ime.cloudlibrary.LibraryCacheStore(this),
        )
        libraryPanel = panel
        content.addView(
            panel,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        panel.onPickUpload = {
            libraryUploadLauncher.launch(arrayOf("image/*", "application/*", "*/*"))
        }
        // 本机隐藏（只存 hash；只影响本机 UI，不动云端）
        panel.hiddenHashesProvider = { preferences.hiddenLibraryHashes }
        panel.onHide = { hash -> preferences.hideLibraryHash(hash) }
        panel.onUnhide = { hash -> preferences.unhideLibraryHash(hash) }
        // 打开即显示 UI；refresh/prune 在后台；页面 RESUMED 时每 60s 自动刷新
        panel.bindLifecycle(this)
        panel.start()
    }

    override fun onDestroy() {
        // 非配置变更的销毁（用户离开）：清掉待播放快照防静态持有大图；重建时保留给新实例
        if (!isChangingConfigurations && pendingThemeReveal?.owner === this) {
            pendingThemeReveal?.snapshot?.recycle()
            pendingThemeReveal = null
        }
        libraryPanel?.release()
        libraryPanel = null
        super.onDestroy()
    }


    private fun buildClipboard(content: LinearLayout) {
        val card = SettingsUi.card(this)
        card.addView(SettingsUi.heading(this, "剪贴板历史"))
        val counts = SettingsUi.value(this, "统计中…")
        card.addView(counts)
        card.addView(
            SettingsUi.buttonRow(
                this,
                listOf(
                    SettingsUi.button(this, "导入文本文件") { importTextFileLauncher.launch(arrayOf("text/*")) },
                    SettingsUi.button(this, "清空全部历史") { confirmClearClipboard() },
                ),
            ),
        )
        content.addView(SettingsUi.cardView(this, card))

        val sensitive = SettingsUi.card(this)
        sensitive.addView(SettingsUi.heading(this, "敏感内容"))
        sensitive.addView(
            SettingsUi.switchRow(this, "验证码 / 密码不写入历史", preferences.skipSensitiveClipboard) {
                preferences.skipSensitiveClipboard = it
            },
        )
        content.addView(SettingsUi.cardView(this, sensitive))

        if (preferences.developerMode) {
            val stress = SettingsUi.card(this)
            stress.addView(SettingsUi.heading(this, "大文本自测（开发者）"))
            val out = SettingsUi.value(this, "100KB ~ 10MB 逐档：抓取 / 列表 / 搜索 / 全文 / 删除 / 系统剪贴板")
            stress.addView(out)
            // 阈值实测：256KB vs 512KB，分别跑一遍比较
            stress.addView(
                SettingsUi.buttonRow(
                    this,
                    listOf(
                        SettingsUi.button(this, "跑测试 · 内联阈值 256KB") { runClipboardStress(out, 256L * 1024L) },
                        SettingsUi.button(this, "跑测试 · 内联阈值 512KB") { runClipboardStress(out, 512L * 1024L) },
                    ),
                ),
            )
            content.addView(SettingsUi.cardView(this, stress))
        }

        lifecycleScope.launch {
            val total = withContext(Dispatchers.IO) {
                // 老版本把超长内容直接写在 content 列里；这里把能搬的搬进文件，
                // 之后「全文」也能稳定打开（列表本来就已经不读 content 了）
                runCatching { clipboardRepository.migrateLargeInlineRows() }
                runCatching { clipboardRepository.rebuildSearchIndex() }
                clipboardRepository.counts().total
            }
            counts.text = "共 $total 条"
        }
    }

    /** 「导入文本文件」：几十 MB 的纯文本也能进入 Board 自己的剪贴板系统 */
    private fun handleTextFileImport(uri: Uri) {
        lifecycleScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    val text = contentResolver.openInputStream(uri)?.use {
                        it.bufferedReader().readText()
                    } ?: throw IllegalStateException("无法读取文件")
                    clipboardRepository.importText(text)
                }
            }
            outcome.fold(
                onSuccess = { result ->
                    val message = when (result) {
                        com.board.ime.clipboard.ClipboardCaptureResult.INSERTED -> "已导入 Board 剪贴板"
                        com.board.ime.clipboard.ClipboardCaptureResult.UPDATED -> "这段内容已经在剪贴板里了"
                        com.board.ime.clipboard.ClipboardCaptureResult.SKIPPED_SENSITIVE -> "疑似敏感内容，未导入"
                        com.board.ime.clipboard.ClipboardCaptureResult.SKIPPED_EMPTY -> "文件里没有文本"
                    }
                    Toast.makeText(this@SettingsSectionActivity, message, Toast.LENGTH_SHORT).show()
                    render()
                },
                onFailure = { error ->
                    Toast.makeText(
                        this@SettingsSectionActivity,
                        "导入失败：${error.javaClass.simpleName}",
                        Toast.LENGTH_LONG,
                    ).show()
                },
            )
        }
    }

    /** 开发者模式：逐档自测剪贴板大文本（真抓取 / 真分流 / 真列表 / 真全文 / 真删除） */
    private fun runClipboardStress(out: TextView, inlineMaxBytes: Long) {
        out.text = "正在运行（10MB 档会比较慢）…"
        lifecycleScope.launch {
            val rows = withContext(Dispatchers.IO) {
                runCatching {
                    ClipboardStressTest.run(
                        boardDatabase,
                        getSystemService(android.content.ClipboardManager::class.java),
                        filesDir,
                        inlineMaxBytes,
                    )
                }.getOrElse { throwable ->
                    Log.w("BoardClipboard", "压力测试失败：${throwable.message}")
                    emptyList()
                }
            }
            if (rows.isEmpty()) {
                out.text = "压力测试失败（见日志）"
                return@launch
            }
            out.text = buildString {
                append("内联阈值 ${inlineMaxBytes / 1024}KB\n")
                rows.forEach { row ->
                    val verdict = when {
                        row.error != null -> "✗ ${row.error}"
                        row.boardOk -> "Board 全链路 ✓"
                        else -> "△ 部分环节未通过"
                    }
                    val clip = when {
                        row.clipboardOk -> "系统剪贴板 ✓"
                        else -> "系统限制：${row.clipboardError.orEmpty()}"
                    }
                    append(
                        "${row.label}（${row.bytes}B，${row.storage}）: " +
                            "哈希 ${row.hashMs}ms 抓取 ${row.captureMs}ms 存 ${row.storedChars} 字\n" +
                            "  列表 ${ok(row.listHit)} 搜索 ${ok(row.searchHit)} " +
                            "全文 ${ok(row.contentIntact)} 删除 ${ok(row.deletedOk)}\n" +
                            "  $verdict · $clip\n",
                    )
                }
            }
            Toast.makeText(this@SettingsSectionActivity, "压力测试完成", Toast.LENGTH_SHORT).show()
        }
    }

    private fun ok(value: Boolean): String = if (value) "✓" else "✗"

    /** 破坏性操作统一确认：标题 + 一句后果 + 取消 / 动词按钮（与既有确认框一致）。 */
    private fun confirmAction(
        title: String,
        message: String?,
        positive: String,
        action: () -> Unit,
    ) {
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .apply { if (message != null) setMessage(message) }
            .setNegativeButton("取消", null)
            .setPositiveButton(positive) { _, _ -> action() }
            .show()
    }

    private fun confirmClearClipboard() {
        confirmAction("清空全部历史？", "固定和收藏默认保留。", "清空") {
            lifecycleScope.launch {
                val removed = withContext(Dispatchers.IO) { clipboardRepository.clearHistory(false) }
                Toast.makeText(this@SettingsSectionActivity, "已清空 $removed 条", Toast.LENGTH_SHORT)
                    .show()
                render()
            }
        }
    }

    // ---------------------------------------------------------------- 词库

    private fun buildDictionary(content: LinearLayout) {
        val counts = SettingsUi.card(this)
        counts.addView(SettingsUi.heading(this, "我的词库"))
        val value = SettingsUi.value(this, "统计中…")
        counts.addView(value)
        counts.addView(
            SettingsUi.button(this, "管理我的词库") {
                startActivity(Intent(this, DictionaryActivity::class.java))
            },
        )
        content.addView(SettingsUi.cardView(this, counts))

        val io = SettingsUi.card(this)
        io.addView(SettingsUi.heading(this, "导入 / 导出"))
        io.addView(
            SettingsUi.buttonRow(
                this,
                listOf(
                    SettingsUi.button(this, "导入") { chooseImportFormat(importButton) }
                        .also { importButton = it },
                    SettingsUi.button(this, "导出") { chooseExportScope(exportButton) }
                        .also { exportButton = it },
                ),
            ),
        )
        content.addView(SettingsUi.cardView(this, io))

        val learned = SettingsUi.card(this)
        learned.addView(SettingsUi.heading(this, "学习词"))
        learned.addView(
            SettingsUi.button(this, "清空学习记录") { confirmClearLearned() },
        )
        content.addView(SettingsUi.cardView(this, learned))

        // 导入词库（大型文件）：条目 / 大小 / 是否已接入 Rime
        val sourcesCard = SettingsUi.card(this)
        sourcesCard.addView(SettingsUi.heading(this, "导入词库（大型文件）"))
        val sourcesValue = SettingsUi.value(this, "读取中…")
        sourcesCard.addView(sourcesValue)
        sourcesCard.addView(
            SettingsUi.button(this, "合并重复词库") {
                mergeDuplicateSources(sourcesValue)
            },
        )
        val deployButton = SettingsUi.button(this, "部署到 Rime") {
            deployImportedSources(sourcesValue)
        }
        sourcesCard.addView(
            SettingsUi.buttonRow(
                this,
                listOf(
                    SettingsUi.button(this, "清理云端孤儿目录") { sweepRemoteOrphans(sourcesValue) },
                    deployButton,
                ),
            ),
        )
        content.addView(SettingsUi.cardView(this, sourcesCard))

        lifecycleScope.launch {
            val data = withContext(Dispatchers.IO) {
                // 首次打开设置也顺手完成「历史大词库 → 数据源」迁移（幂等、不丢数据）
                runCatching { dictionaryRepository.migrateLegacyImportedEntries() }
                runCatching { dictionaryRepository.migrateToCompressedStore() }
                runCatching { dictionaryRepository.ensureSourceIds() }
                runCatching { dictionaryRepository.refreshLearnedFromRime() }
                listOf(
                    dictionaryRepository.countAll(),
                    dictionaryRepository.countByType(WordType.LEARNED),
                    dictionaryRepository.countByType(WordType.CUSTOM),
                    dictionaryRepository.countByType(WordType.PHRASE),
                    dictionaryRepository.countByType(WordType.PINNED),
                    dictionaryRepository.countByType(WordType.BLOCKED),
                    dictionaryRepository.sourceCount(),
                )
            }
            value.text = buildString {
                append("系统词库：未接入\n")
                append("导入词库：${data[6]} 个数据源（文件形式，不占用户词表）\n")
                append("我的词：自定义 ${data[2]} · 固定 ${data[4]}\n")
                append("学习词：${data[1]} · 屏蔽词：${data[5]} · 常用语：${data[3]}")
            }
            renderSources(sourcesValue, deployButton)
        }
    }

    /** 列出导入词库数据源：名字 / 条数 / 大小 / Rime 是否可用 */
    private fun renderSources(value: TextView, deployButton: android.widget.Button) {
        lifecycleScope.launch {
            val sources = withContext(Dispatchers.IO) { dictionaryRepository.importedSources() }
            if (sources.isEmpty()) {
                value.text = "暂无导入的大型词库。"
                deployButton.isEnabled = false
                return@launch
            }
            deployButton.isEnabled = true
            value.text = sources.joinToString("\n") { source ->
                val rime = if (source.ready) "已接入 Rime" else "未接入 Rime"
                "${source.name}\n  ${source.entryCount} 条 · ${source.sizeLabel} · v${source.version} · $rime"
            }
        }
    }

    /** 手动把导入词库部署到 Rime（大词库不自动部署，避免原生侧内存不可控） */
    private fun deployImportedSources(value: TextView) {
        value.text = "正在生成词典配置并部署…（大词库可能需要一会儿）"
        lifecycleScope.launch {
            val (ready, total) = withContext(Dispatchers.IO) {
try {
                    dictionaryRepository.deployImportedSources()
                } catch (throwable: Throwable) {
                    if (throwable is kotlinx.coroutines.CancellationException) throw throwable
                    0 to 0
                }
            }
            Toast.makeText(
                this@SettingsSectionActivity,
                if (total == 0) "没有可部署的导入词库" else "已接入 Rime：$ready / $total",
                Toast.LENGTH_LONG,
            ).show()
            render()
        }
    }

    private fun confirmClearLearned() {
        confirmAction("清空学习记录？", "将删除 librime 用户词典与本地镜像。", "清空") {
            lifecycleScope.launch {
                withContext(Dispatchers.IO) { dictionaryRepository.clearLearned() }
                Toast.makeText(this@SettingsSectionActivity, "学习记录已清空", Toast.LENGTH_SHORT).show()
                render()
            }
        }
    }

    private fun chooseImportFormat(anchor: View) {
        val formats = DictionaryFormat.entries
        SettingsUi.choiceMenu(
            anchor,
            formats.map { it.label },
            formats.indexOf(pendingImportFormat),
        ) { which ->
            pendingImportFormat = formats[which]
            importLauncher.launch(arrayOf("*/*"))
        }
    }

    private fun handleImport(uri: Uri) {
        lifecycleScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    val text = contentResolver.openInputStream(uri)?.use { it.readBytes().decodeToString() }
                        ?: throw DictionaryFormatException("无法读取文件")
                    // 大词库走「数据源文件」，小词表才进 Room（避免几十万行灌进数据库）
                    val result = dictionaryRepository.importIntoStore(
                        text,
                        pendingImportFormat,
                        WordType.CUSTOM,
                        sourceName = uri.lastPathSegment?.substringAfterLast('/')?.substringBeforeLast('.')
                            ?: "imported",
                    )
                    dictionaryRepository.syncCustomPhrasesToRime()
                    result
                }
            }
            outcome.fold(
                onSuccess = { result ->
                    // 先重建页面刷新词库计数 / 数据源列表，再弹结果（关掉弹窗也不会留旧计数）
                    render()
                    MaterialAlertDialogBuilder(this@SettingsSectionActivity)
                        .setTitle("导入结果")
                        .setMessage(result.summary)
                        .setPositiveButton("好", null)
                        .show()
                },
                onFailure = { error ->
                    Toast.makeText(
                        this@SettingsSectionActivity,
                        "导入失败：${error.message}",
                        Toast.LENGTH_SHORT,
                    ).show()
                },
            )
        }
    }

    private fun chooseExportScope(anchor: View) {
        val scopes = ExportScope.entries
        SettingsUi.choiceMenu(
            anchor,
            scopes.map { it.label },
            scopes.indexOf(pendingExportScope),
        ) { which ->
            pendingExportScope = scopes[which]
            chooseExportFormat(anchor)
        }
    }

    private fun chooseExportFormat(anchor: View) {
        val formats = DictionaryFormat.entries
        SettingsUi.choiceMenu(
            anchor,
            formats.map { it.label },
            formats.indexOf(pendingExportFormat),
        ) { which ->
            pendingExportFormat = formats[which]
            val name = "board_dictionary"
            when (pendingExportFormat) {
                DictionaryFormat.JSON -> exportJsonLauncher.launch(name)
                DictionaryFormat.CSV -> exportCsvLauncher.launch(name)
                else -> exportTextLauncher.launch(name)
            }
        }
    }

    private fun handleExport(uri: Uri) {
        lifecycleScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    val content = dictionaryRepository.export(pendingExportScope, pendingExportFormat)
                    val stream = contentResolver.openOutputStream(uri)
                        ?: throw IllegalStateException("无法打开导出文件")
                    stream.use { it.write(content.toByteArray()) }
                    dictionaryRepository.exportCount(pendingExportScope, pendingExportFormat)
                }
            }
            outcome.fold(
                onSuccess = { count ->
                    Toast.makeText(
                        this@SettingsSectionActivity,
                        "已导出 $count 条",
                        Toast.LENGTH_SHORT,
                    ).show()
                },
                onFailure = { error ->
                    Toast.makeText(
                        this@SettingsSectionActivity,
                        "导出失败：${error.message ?: error.javaClass.simpleName}",
                        Toast.LENGTH_LONG,
                    ).show()
                },
            )
        }
    }

    // ---------------------------------------------------------------- 账号

    private fun buildAccount(content: LinearLayout) {
        val engine = SyncEngineHolder.get(this)
        val config = engine.loadConfig()
        val configured = config.isConfigured
        val avatarStore = com.board.ime.profile.AvatarStore

        val card = SettingsUi.card(this)
        card.addView(SettingsUi.heading(this, "账号"))
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4f), 0, dp(6f))
        }
        val avatar = com.board.ime.ui.AvatarView(this).apply {
            setAvatar(avatarStore.loadBitmap(this@SettingsSectionActivity))
            isClickable = true
            isFocusable = true
            contentDescription = "设置头像"
            setOnClickListener { requestAvatarPick(configured) }
        }
        row.addView(avatar, LinearLayout.LayoutParams(dp(72f), dp(72f)))
        val info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f), 0, 0, 0)
        }
        info.addView(
            TextView(this).apply {
                text = if (configured) "WebDAV 已登录" else "未登录"
                setTextSize(
                    android.util.TypedValue.COMPLEX_UNIT_PX,
                    resources.getDimensionPixelSize(R.dimen.app_text_body).toFloat(),
                )
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(themeColor(com.google.android.material.R.attr.colorOnSurface))
            },
        )
        info.addView(
            TextView(this).apply {
                text = if (configured) {
                    config.username.ifBlank { "已连接" }
                } else {
                    "未登录"
                }
                setTextSize(
                    android.util.TypedValue.COMPLEX_UNIT_PX,
                    resources.getDimensionPixelSize(R.dimen.app_text_caption).toFloat(),
                )
                setTextColor(themeColor(com.google.android.material.R.attr.colorOnSurfaceVariant))
                setPadding(0, dp(2f), 0, 0)
            },
        )
        row.addView(info, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(row)
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        fun addAction(button: MaterialButton) {
            button.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10f) }
            actions.addView(button)
        }
        if (avatarStore.hasAvatar(this)) {
            addAction(
                SettingsUi.button(this, "清除头像") {
                    confirmAction("清除头像？", "本机与云端头像都将被清除。", "清除") {
                        avatarStore.clear(this)
                        Toast.makeText(this, "已清除头像", Toast.LENGTH_SHORT).show()
                        render()
                        lifecycleScope.launch {
                            withContext(Dispatchers.IO) {
                                runCatching {
                                    SyncEngineHolder.get(this@SettingsSectionActivity).syncProfileOnly()
                                }
                            }
                        }
                    }
                },
            )
        }
        card.addView(actions)
        content.addView(SettingsUi.cardView(this, card))

        // 登录与同步设置：服务器、同步开关、同步内容全部收在这一页
        buildSync(content, profileSyncOnSave = true)
    }

    private fun requestAvatarPick(configured: Boolean) {
        if (!configured) {
            Toast.makeText(this, "请先在下方填写并保存 WebDAV 配置", Toast.LENGTH_SHORT).show()
            return
        }
        avatarPickLauncher.launch("image/*")
    }

    // ---------------------------------------------------------------- 同步

    private fun buildSync(content: LinearLayout, profileSyncOnSave: Boolean = false) {
        val engine = SyncEngineHolder.get(this)
        val config = engine.loadConfig()
        val status = engine.status.value

        // 状态：已连接就**不显示**账号 / 服务器 / 路径
        val statusCard = SettingsUi.card(this)
        statusCard.addView(SettingsUi.heading(this, "同步状态"))
        val overallRow = SettingsUi.statusRow(
            this,
            "WebDAV",
            when (status.kind) {
                SyncStatusKind.NOT_CONFIGURED -> "未配置"
                SyncStatusKind.CONNECTED -> "已连接"
                SyncStatusKind.SYNCING ->
                    if (syncTimedOut) "同步超时（后台继续）" else "同步中…"

                SyncStatusKind.SUCCESS -> "刚刚同步"
                SyncStatusKind.FAILED -> "同步失败"
            },
            status.kind == SyncStatusKind.CONNECTED || status.kind == SyncStatusKind.SUCCESS,
        )
        // 「剪贴板」和「词库」各自独立显示：大型词库下载不会再让整页只显示「同步中」
        val clipboardRow = SettingsUi.statusRow(
            this,
            "剪贴板",
            clipboardStateText(status),
            status.clipboard.ok,
        )
        val dictionaryRow = SettingsUi.statusRow(
            this,
            "词库",
            status.dictionary.label,
            status.dictionary.ok,
        )
        statusCard.addView(overallRow)
        statusCard.addView(clipboardRow)
        statusCard.addView(dictionaryRow)

        val overallValue = overallRow.getChildAt(2) as TextView
        val clipboardValue = clipboardRow.getChildAt(2) as TextView
        val dictionaryValue = dictionaryRow.getChildAt(2) as TextView
        statusJob?.cancel()
        statusJob = lifecycleScope.launch {
            SyncEngineHolder.get(this@SettingsSectionActivity).status.collect { live ->
                overallValue.text = when (live.kind) {
                    SyncStatusKind.NOT_CONFIGURED -> "未配置"
                    SyncStatusKind.CONNECTED -> "已连接"
                    SyncStatusKind.SYNCING -> if (syncTimedOut) "同步超时（后台继续）" else "同步中…"
                    SyncStatusKind.SUCCESS -> "刚刚同步"
                    SyncStatusKind.FAILED -> "同步失败"
                }
                clipboardValue.text = clipboardStateText(live)
                dictionaryValue.text = partText(live.dictionary)
            }
        }
        val last = status.lastSyncAt?.let { timeFormat.format(Date(it)) } ?: "—"
        statusCard.addView(SettingsUi.value(this, "最近同步：$last"))
        status.lastSummary?.takeIf { it.isNotBlank() }?.let { statusCard.addView(SettingsUi.value(this, it)) }
        status.lastError?.takeIf { it.isNotBlank() }?.let { statusCard.addView(SettingsUi.value(this, it)) }
        content.addView(SettingsUi.cardView(this, statusCard))

        // 服务器配置：只有「未配置」或「正在编辑」时才展开
        val configured = config.isConfigured
        val configCard = SettingsUi.card(this)
        configCard.addView(SettingsUi.heading(this, if (configured) "服务器（已配置）" else "服务器"))
        val (urlLayout, urlEdit) = SettingsUi.textField(this, "WebDAV 地址", config.baseUrl)
        val (userLayout, userEdit) = SettingsUi.textField(this, "用户名", config.username)
        val (passLayout, passEdit) = SettingsUi.textField(this, "密码", config.password, password = true)
        val (dirLayout, dirEdit) = SettingsUi.textField(this, "同步目录", config.syncDir)
        registerDraftField(DRAFT_WEBDAV_URL, urlEdit, config.baseUrl, R.id.settings_field_webdav_url)
        registerDraftField(DRAFT_WEBDAV_USER, userEdit, config.username, R.id.settings_field_webdav_user)
        registerDraftField(
            DRAFT_WEBDAV_PASSWORD, passEdit, config.password,
            R.id.settings_field_webdav_password,
        )
        registerDraftField(DRAFT_WEBDAV_DIR, dirEdit, config.syncDir, R.id.settings_field_webdav_dir)
        listOf(urlLayout, userLayout, passLayout, dirLayout).forEach { configCard.addView(it) }
        configCard.addView(
            SettingsUi.buttonRow(
                this,
                listOf(
                    SettingsUi.button(this, "测试连接") { testSync(urlEdit, userEdit, passEdit, dirEdit) },
                    SettingsUi.button(this, if (profileSyncOnSave) "保存并登录" else "保存配置") {
                        saveSync(urlEdit, userEdit, passEdit, dirEdit, syncProfile = profileSyncOnSave)
                    },
                ),
            ),
        )
        configCard.addView(
            SettingsUi.button(this, "立即同步") { runSyncNow(urlEdit, userEdit, passEdit, dirEdit) },
        )
        configCard.addView(
            SettingsUi.switchRow(this, "自动同步（周期检查，非实时推送）", config.autoSync) { checked ->
                if (checked) {
                    saveSync(urlEdit, userEdit, passEdit, dirEdit, autoSync = true, toast = false)
                } else {
                    SyncEngineHolder.get(this).setAutoSync(false)
                    SyncScheduler.applyAutoSync(this, false)
                }
            },
        )
        configCard.addView(
            SettingsUi.switchRow(
                this,
                "允许未加密的 HTTP（仅限可信局域网）",
                config.allowCleartextHttp,
            ) { checked ->
                saveSync(
                    urlEdit,
                    userEdit,
                    passEdit,
                    dirEdit,
                    allowCleartextHttp = checked,
                    toast = false,
                )
            },
        )
        configCard.addView(
            SettingsUi.hint(
                this,
                "HTTP 未加密，仅建议用于可信局域网；公网 HTTP 地址会被直接拒绝。",
            ),
        )
        content.addView(SettingsUi.cardView(this, configCard))

        // 同步内容：用户单独勾选
        val contentCard = SettingsUi.card(this)
        contentCard.addView(SettingsUi.heading(this, "同步内容"))
        SyncContent.entries.forEach { item ->
            contentCard.addView(
                SettingsUi.switchRow(
                    this,
                    item.label,
                    preferences.isEnabled(item),
                    // 如实标注每个开关实际控制的范围；主题 / 键盘设置尚未接入同步，
                    // 开关暂不生效，不能让用户以为打开了就会同步
                    subtitle = when (item) {
                        com.board.ime.sync.SyncContent.USER_DICTIONARY ->
                            "固定词 + 屏蔽词（自定义词由「自定义词」开关单独控制）"
                        com.board.ime.sync.SyncContent.CUSTOM_WORD -> "仅自定义词"
                        com.board.ime.sync.SyncContent.THEME,
                        com.board.ime.sync.SyncContent.KEYBOARD_SETTINGS ->
                            "尚未接入同步，此开关暂不生效"
                        else -> null
                    },
                ) { checked ->
                    preferences.setEnabled(item, checked)
                    SyncEngineHolder.get(this).saveConfig(SyncEngineHolder.get(this).loadConfig())
                },
            )
        }
        content.addView(SettingsUi.cardView(this, contentCard))
    }

    // ---------------------------------------------------------------- 语音

    private fun buildVoice(content: LinearLayout) {
        val modelManager = com.board.ime.voice.VoiceModelManager(this)

        val card = SettingsUi.card(this)
        card.addView(SettingsUi.heading(this, "离线语音模型"))
        card.addView(
            SettingsUi.value(
                this,
                when {
                    modelManager.isLocalReady() ->
                        "状态：已就绪 · 本地模型 · ${modelManager.sizeBytes() / 1024 / 1024} MB"
                    modelManager.isBundled() ->
                        "状态：已就绪 · 内置模型（随 APK 打包，无需下载）"
                    else -> "状态：不可用"
                },
            ),
        )
        if (modelManager.isLocalReady()) {
            card.addView(
                SettingsUi.button(this, "删除本地模型") {
                    confirmAction("删除本地模型？", "将改用内置模型。", "删除") {
                        modelManager.delete()
                        Toast.makeText(this, "已删除，将改用内置模型", Toast.LENGTH_SHORT).show()
                        render()
                    }
                },
            )
        }
        content.addView(SettingsUi.cardView(this, card))

        val usage = SettingsUi.card(this)
        usage.addView(SettingsUi.heading(this, "语音"))
        usage.addView(
            SettingsUi.sliderRow(
                this,
                "长按触发语音时长",
                value = preferences.voiceLongPressDelayMs.toFloat(),
                min = VoiceLongPressDelay.MIN_MS.toFloat(),
                max = VoiceLongPressDelay.MAX_MS.toFloat(),
                unit = "ms",
                // 只停在 350 / 400 / 450 / 500 四档：显示值即落盘值，拖动即写入
                step = VoiceLongPressDelay.STEP_MS.toFloat(),
            ) { value ->
                preferences.voiceLongPressDelayMs = value.roundToInt()
            },
        )
        content.addView(SettingsUi.cardView(this, usage))

    }

    // ---------------------------------------------------------------- 翻译

    private fun buildTranslation(content: LinearLayout) {
        val store = com.board.ime.translation.TranslationCredentialStore(this)
        val current = store.load()

        val card = SettingsUi.card(this)
        card.addView(SettingsUi.heading(this, "翻译服务"))
        card.addView(
            SettingsUi.value(
                this,
                "13 种目标语言：中文、English、日本語、한국어、Français、Deutsch、" +
                    "Español、Русский、Português、Italiano、العربية、ไทย、Tiếng Việt",
            ),
        )
        card.addView(
            SettingsUi.toggleGroup(
                this,
                listOf("百度翻译", "OpenAI 格式接口"),
                if (current.kind == com.board.ime.translation.TranslationProviderKind.BAIDU) 0 else 1,
            ) { index ->
                val kind = if (index == 0) {
                    com.board.ime.translation.TranslationProviderKind.BAIDU
                } else {
                    com.board.ime.translation.TranslationProviderKind.OPENAI
                }
                if (kind != store.load().kind) {
                    store.saveProviderKind(kind)
                    render()
                }
            },
        )

        if (current.kind == com.board.ime.translation.TranslationProviderKind.BAIDU) {
            val (appIdLayout, appIdEdit) = SettingsUi.textField(this, "APPID（数字）", current.appId)
            val (secretLayout, secretEdit) = SettingsUi.textField(this, "密钥", current.secret, password = true)
            registerDraftField(
                DRAFT_BAIDU_APP_ID, appIdEdit, current.appId,
                R.id.settings_field_baidu_app_id,
            )
            registerDraftField(
                DRAFT_BAIDU_SECRET, secretEdit, current.secret,
                R.id.settings_field_baidu_secret,
            )
            card.addView(appIdLayout)
            card.addView(secretLayout)
            card.addView(
                SettingsUi.hint(
                    this,
                    "在「百度翻译开放平台 → 开发者信息」查看 APPID（数字）与密钥；" +
                        "还需开通通用文本翻译服务，否则报 52003。",
                ),
            )
            card.addView(
                SettingsUi.button(this, "保存百度凭据") {
                    val appId = appIdEdit.text?.toString().orEmpty().trim()
                    store.save(
                        store.load().copy(
                            appId = appId,
                            secret = secretEdit.text?.toString().orEmpty(),
                        ),
                    )
                    // APPID 在百度翻译开放平台是一串数字；填成名称/密钥时几乎必然是填错了
                    if (appId.isNotEmpty() && appId.any { !it.isDigit() }) {
                        Toast.makeText(
                            this,
                            "已保存。但 APPID 通常是一串数字 —— 请确认这里填的是 APPID，不是密钥名称或 API Key",
                            Toast.LENGTH_LONG,
                        ).show()
                    } else {
                        Toast.makeText(this, "已保存", Toast.LENGTH_SHORT).show()
                    }
                    render()
                },
            )
        } else {
            val (baseLayout, baseEdit) = SettingsUi.textField(
                this,
                "接口地址（…/v1）",
                current.baseUrl,
            )
            val (keyLayout, keyEdit) = SettingsUi.textField(
                this,
                "API Key（本地 Ollama 可留空）",
                current.apiKey,
                password = true,
            )
            val (modelLayout, modelEdit) = SettingsUi.textField(this, "模型名", current.model)
            registerDraftField(
                DRAFT_OPENAI_BASE_URL, baseEdit, current.baseUrl,
                R.id.settings_field_openai_base_url,
            )
            registerDraftField(
                DRAFT_OPENAI_API_KEY, keyEdit, current.apiKey,
                R.id.settings_field_openai_api_key,
            )
            registerDraftField(
                DRAFT_OPENAI_MODEL, modelEdit, current.model,
                R.id.settings_field_openai_model,
            )
            card.addView(baseLayout)
            card.addView(keyLayout)
            card.addView(modelLayout)
            card.addView(
                SettingsUi.button(this, "保存接口配置") {
                    val baseUrl = baseEdit.text?.toString().orEmpty().trim()
                    val model = modelEdit.text?.toString().orEmpty().trim()
                    if (baseUrl.isNotEmpty() &&
                        com.board.ime.translation.OpenAiCompatibleProvider
                            .chatCompletionsUrl(baseUrl) == null
                    ) {
                        Toast.makeText(
                            this,
                            "接口地址需以 https:// 开头（本机 / 内网可用 http://）",
                            Toast.LENGTH_LONG,
                        ).show()
                        return@button
                    }
                    if (baseUrl.isNotEmpty() && model.isEmpty()) {
                        Toast.makeText(this, "请填写模型名", Toast.LENGTH_SHORT).show()
                        return@button
                    }
                    store.save(
                        store.load().copy(
                            baseUrl = baseUrl,
                            apiKey = keyEdit.text?.toString().orEmpty(),
                            model = model,
                        ),
                    )
                    Toast.makeText(this, "已保存", Toast.LENGTH_SHORT).show()
                    render()
                },
            )
        }

        card.addView(
            SettingsUi.button(this, "清空凭据") {
                confirmAction("清空凭据？", "已保存的翻译凭据将被删除。", "清空") {
                    store.clear()
                    // 两组字段的草稿一并丢弃，已删密钥不能被草稿复活
                    discardDrafts(
                        DRAFT_BAIDU_APP_ID, DRAFT_BAIDU_SECRET,
                        DRAFT_OPENAI_BASE_URL, DRAFT_OPENAI_API_KEY, DRAFT_OPENAI_MODEL,
                    )
                    Toast.makeText(this, "已清空", Toast.LENGTH_SHORT).show()
                    render()
                }
            },
        )
        card.addView(
            SettingsUi.value(
                this,
                if (current.isConfigured) "当前状态：已配置" else "当前状态：未配置",
            ),
        )
        if (!store.secureStorageAvailable) {
            card.addView(
                SettingsUi.hint(this, "注意：本机加密存储不可用，凭据只保留在本次会话内存中。"),
            )
        }
        content.addView(SettingsUi.cardView(this, card))

    }

    private fun readConfig(
        url: EditText,
        user: EditText,
        pass: EditText,
        dir: EditText,
        autoSync: Boolean = SyncEngineHolder.get(this).loadConfig().autoSync,
        allowCleartextHttp: Boolean = SyncEngineHolder.get(this).loadConfig().allowCleartextHttp,
    ): WebDavConfig = WebDavConfig(
        baseUrl = url.text?.toString().orEmpty().trim(),
        username = user.text?.toString().orEmpty().trim(),
        password = pass.text?.toString().orEmpty(),
        syncDir = dir.text?.toString().orEmpty().trim().ifBlank { WebDavConfig.DEFAULT_DIR },
        autoSync = autoSync,
        allowCleartextHttp = allowCleartextHttp,
    )

    private fun saveSync(
        url: EditText,
        user: EditText,
        pass: EditText,
        dir: EditText,
        autoSync: Boolean = SyncEngineHolder.get(this).loadConfig().autoSync,
        allowCleartextHttp: Boolean = SyncEngineHolder.get(this).loadConfig().allowCleartextHttp,
        toast: Boolean = true,
        syncProfile: Boolean = false,
    ) {
        val config = readConfig(url, user, pass, dir, autoSync, allowCleartextHttp)
        if (!config.isConfigured) {
            Toast.makeText(this, "请先填写 WebDAV 地址", Toast.LENGTH_SHORT).show()
            return
        }
        if (!config.hasValidScheme) {
            Toast.makeText(this, "地址要以 http:// 或 https:// 开头", Toast.LENGTH_LONG).show()
            return
        }
        val engine = SyncEngineHolder.get(this)
        engine.saveConfig(config)
        SyncScheduler.applyAutoSync(this, config.autoSync)
        if (toast) Toast.makeText(this, "配置已保存", Toast.LENGTH_SHORT).show()
        render()
        if (syncProfile) {
            // 登录后拉一次云端头像；失败不影响配置保存
            lifecycleScope.launch {
                withContext(Dispatchers.IO) {
                    runCatching { engine.syncProfileOnly() }
                }
                render()
            }
        }
    }

    private fun testSync(url: EditText, user: EditText, pass: EditText, dir: EditText) {
        val config = readConfig(url, user, pass, dir)
        if (!config.isConfigured) {
            Toast.makeText(this, "请先填写 WebDAV 地址", Toast.LENGTH_SHORT).show()
            return
        }
        val engine = SyncEngineHolder.get(this)
        engine.saveConfig(config)
        lifecycleScope.launch {
            Toast.makeText(this@SettingsSectionActivity, "正在测试连接…", Toast.LENGTH_SHORT).show()
            val response = withContext(Dispatchers.IO) { engine.testConnection(config) }
            Toast.makeText(
                this@SettingsSectionActivity,
                if (response.isOk) "连接成功" else "连接失败：${response.message ?: response.error.name}",
                Toast.LENGTH_SHORT,
            ).show()
            render()
        }
    }

    private fun runSyncNow(url: EditText, user: EditText, pass: EditText, dir: EditText) {
        val config = readConfig(url, user, pass, dir)
        if (!config.isConfigured) {
            Toast.makeText(this, "请先填写 WebDAV 地址", Toast.LENGTH_SHORT).show()
            return
        }
        val engine = SyncEngineHolder.get(this)
        engine.saveConfig(config)
        syncTimedOut = false
        lifecycleScope.launch {
            Toast.makeText(this@SettingsSectionActivity, "正在同步…", Toast.LENGTH_SHORT).show()
            // 后台任务放在子 job：UI 到点就结束「同步中」，但任务本身不取消
            val job = launch {
                withContext(Dispatchers.IO) { runCatching { engine.syncNow(SyncTrigger.MANUAL) } }
            }
            val finished = withTimeoutOrNull(SYNC_UI_TIMEOUT_MS) { job.join() } != null
            if (!finished) {
                syncTimedOut = true
                SyncLog.event(
                    SyncEvent.NETWORK_ERROR,
                    "同步超过 ${SYNC_UI_TIMEOUT_MS / 1000}s，UI 先结束等待（后台任务继续）",
                )
                Toast.makeText(
                    this@SettingsSectionActivity,
                    "同步超时：UI 已结束等待，后台仍会继续",
                    Toast.LENGTH_SHORT,
                ).show()
            }
            render()
        }
    }

    // ---------------------------------------------------------------- 高级：输入法状态

    private fun buildAbout(content: LinearLayout) {
        val card = SettingsUi.card(this)
        card.addView(SettingsUi.heading(this, "输入法状态"))
        val enabled = isImeEnabled()
        card.addView(SettingsUi.statusRow(this, "Board", if (enabled) "已启用" else "未启用", enabled))
        card.addView(
            SettingsUi.buttonRow(
                this,
                listOf(
                    SettingsUi.button(this, "启用 / 切换输入法") {
                        runCatching {
                            startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
                        }
                    },
                    SettingsUi.button(this, "切换输入法") {
                        runCatching {
                            getSystemService(InputMethodManager::class.java)?.showInputMethodPicker()
                        }
                    },
                ),
            ),
        )
        if (preferences.developerMode) {
            card.addView(
                SettingsUi.button(this, "日志详情") {
                    showLogs = true
                    render()
                },
            )
        }
        content.addView(SettingsUi.cardView(this, card))
    }

    // ---------------------------------------------------------------- 关于（介绍 / 更新）

    private fun buildAboutPage(content: LinearLayout) {
        val intro = SettingsUi.card(this)
        intro.addView(SettingsUi.heading(this, "项目介绍"))
        intro.addView(
            SettingsUi.value(
                this,
                "Board 是一款轻量的 Android 输入法：布局简洁、按键跟手，" +
                    "支持拼音、双拼与模糊音，提供多套可跟随系统深浅色的配色主题。\n" +
                    "输入内容与词库数据只保存在本机。",
            ),
        )
        intro.addView(SettingsUi.value(this, "版本 ${BuildConfig.VERSION_NAME}"))
        content.addView(SettingsUi.cardView(this, intro))

        val update = SettingsUi.card(this)
        update.addView(SettingsUi.heading(this, "更新"))
        val status = SettingsUi.value(this, "").apply { visibility = View.GONE }
        val download = SettingsUi.primaryButton(this, "立即下载") { }.apply {
            visibility = View.GONE
        }
        update.addView(
            SettingsUi.button(this, "检查更新") { checkForUpdate(status, download) },
        )
        update.addView(status)
        update.addView(download)
        content.addView(SettingsUi.cardView(this, update))
    }

    /** 检查更新；确认有新版才露出「立即下载」 */
    private fun checkForUpdate(status: TextView, download: MaterialButton) {
        updateCheckJob?.cancel()
        status.visibility = View.VISIBLE
        status.text = "正在检查…"
        download.visibility = View.GONE
        updateCheckJob = lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { UpdateChecker.check() }
            result.fold(
                onSuccess = { info ->
                    if (info == null) {
                        status.text = "已是最新版本（${BuildConfig.VERSION_NAME}）"
                    } else {
                        status.text = buildString {
                            append("发现新版本 ${info.versionLabel}")
                            if (info.sizeBytes > 0L) append(" · ${formatUpdateSize(info.sizeBytes)}")
                            if (info.notes.isNotBlank()) append("\n").append(info.notes.take(600))
                        }
                        download.visibility = View.VISIBLE
                        download.setOnClickListener {
                            val opened = UpdateChecker.openDownload(
                                this@SettingsSectionActivity,
                                info,
                            )
                            if (!opened) {
                                Toast.makeText(
                                    this@SettingsSectionActivity,
                                    "没有可用的浏览器",
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        }
                    }
                },
                onFailure = { error ->
                    status.text = "检查失败：${error.message ?: error.javaClass.simpleName}"
                },
            )
        }
    }

    private fun formatUpdateSize(bytes: Long): String = when {
        bytes >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1f GB", bytes / 1073741824.0)
        bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / 1048576.0)
        bytes >= 1024L -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    // ---------------------------------------------------------------- 日志（开发者模式）

    private fun buildLogs(content: LinearLayout) {
        // 候选调试快照：开发者模式下输入法每次组词落盘，排查候选排序用
        val debugCard = SettingsUi.card(this)
        debugCard.addView(SettingsUi.heading(this, "候选调试快照"))
        val snapshot = runCatching {
            java.io.File(filesDir, com.board.ime.ime.BoardInputMethodService.CANDIDATE_DEBUG_FILE)
                .takeIf { it.isFile }?.readText()
        }.getOrNull()
        debugCard.addView(
            TextView(this).apply {
                text = snapshot ?: "（暂无：开启开发者模式后打几个拼音再回来）"
                textSize = 11f
                typeface = android.graphics.Typeface.MONOSPACE
                setTextColor(secondaryColor())
            },
        )
        content.addView(SettingsUi.cardView(this, debugCard))

        val card = SettingsUi.card(this)
        card.addView(SettingsUi.heading(this, "最近同步日志"))
        val lines = SyncLog.recent()
        val body = TextView(this).apply {
            // 单条日志截断：异常栈 / 表结构 dump 可能几千字，原样渲染会把日志页撑爆
            text = if (lines.isEmpty()) "（暂无）" else {
                lines.joinToString("\n") { line ->
                    if (line.length <= 300) line else line.take(300) + "…（已截断）"
                }
            }
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(secondaryColor())
        }
        card.addView(body)
        content.addView(SettingsUi.cardView(this, card))

        val learned = SettingsUi.card(this)
        learned.addView(SettingsUi.heading(this, "学习词同步自检"))
        val info = SettingsUi.value(this, "点击下面的按钮，把 librime 学习记录导出成同步模型看看")
        learned.addView(info)
        val exportButton = SettingsUi.button(this, "导出学习词（同步模型）") {}
        exportButton.setOnClickListener {
            // 导出要等部署串行锁（大词库部署可达数分钟），绝不在主线程
            // 同步等，否则设置页冻死直至 ANR；异步导出 + 进度/结果回调
            exportButton.isEnabled = false
            info.text = "导出中…（若正在部署词库需排队等待）"
            lifecycleScope.launch {
                try {
                    val records = withContext(Dispatchers.IO) {
                        val text = exportLearnedText()
                            ?: throw IllegalStateException("导出无结果（Rime 未就绪或导出失败）")
                        LearnedWordBridge.parseUserDictText(text)
                    }
                    info.text = "共 ${records.size} 条（前 3 条：" +
                        records.take(3).joinToString { "${it.word}/${it.code.orEmpty()}×${it.frequency}" } + "）"
                } catch (throwable: Throwable) {
                    if (throwable is kotlinx.coroutines.CancellationException) throw throwable
                    // 解析/导出异常不崩设置页，按钮恢复可重试
                    info.text = "导出失败：${throwable.message ?: throwable.javaClass.simpleName}"
                } finally {
                    exportButton.isEnabled = true
                }
            }
        }
        learned.addView(exportButton)
        content.addView(SettingsUi.cardView(this, learned))
    }

    /** 导出文本；null 表示导出失败（与「真的 0 条」区分，不误报） */
    private fun exportLearnedText(): String? {
        val dir = RimeRuntime.userDataDir() ?: return null
        // 唯一临时名：Activity 重建后新旧两路导出并发不写同一文件互删
        val file = try {
            java.io.File.createTempFile("board_learned_debug_", ".txt", dir)
        } catch (throwable: Throwable) {
            if (throwable is kotlinx.coroutines.CancellationException) throw throwable
            return null
        }
        return try {
            val count = RimeRuntime.exportUserDict(file)
            when {
                count < 0 -> null
                count == 0 -> ""
                file.exists() -> file.readText()
                else -> null
            }
        } catch (throwable: Throwable) {
            if (throwable is kotlinx.coroutines.CancellationException) throw throwable
            null
        } finally {
            file.delete()
        }
    }

    // ---------------------------------------------------------------- 工具

    /** 一条通道的显示文案：进行中 / 失败时才补细节（例如「同步中 37% · names.dict」） */
    private fun partText(part: SyncPart): String {
        val detail = part.detail?.takeIf { it.isNotBlank() } ?: return part.label
        return when (part.state) {
            SyncPartState.SYNCING, SyncPartState.FAILED -> "${part.label} · $detail"
            else -> part.label
        }
    }

    private fun isImeEnabled(): Boolean = ImeStatus.isBoardEnabled(this)

    private fun background(): Int = themeColor(android.R.attr.colorBackground)

    private fun secondaryColor(): Int =
        themeColor(com.google.android.material.R.attr.colorOnSurfaceVariant)

    /** 统一从主题属性取色（设置页不写死黑白）。 */
    private fun themeColor(attr: Int): Int {
        val value = android.util.TypedValue()
        theme.resolveAttribute(attr, value, true)
        return if (value.resourceId != 0) {
            androidx.core.content.ContextCompat.getColor(this, value.resourceId)
        } else {
            value.data
        }
    }

    private fun dp(value: Float): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        /** 主题晕开待播放快照：跨夜间模式 Activity 重建传递，播完即清 */
        private var pendingThemeReveal: PendingThemeReveal? = null

        const val EXTRA_SECTION = "section"
        const val EXTRA_SHOW_LOGS = "show_logs"

        // 未保存输入草稿的字段 key（与 ids.xml 的稳定 id 一一对应）
        private const val DRAFT_WEBDAV_URL = "webdav_url"
        private const val DRAFT_WEBDAV_USER = "webdav_user"
        private const val DRAFT_WEBDAV_PASSWORD = "webdav_password"
        private const val DRAFT_WEBDAV_DIR = "webdav_dir"
        private const val DRAFT_BAIDU_APP_ID = "baidu_app_id"
        private const val DRAFT_BAIDU_SECRET = "baidu_secret"
        private const val DRAFT_OPENAI_BASE_URL = "openai_base_url"
        private const val DRAFT_OPENAI_API_KEY = "openai_api_key"
        private const val DRAFT_OPENAI_MODEL = "openai_model"

        // onSaveInstanceState 键
        private const val STATE_DRAFT_KEYS = "draft_keys"
        private const val STATE_DRAFT_TEXTS = "draft_texts"
        private const val STATE_DRAFT_SEL_START = "draft_sel_start"
        private const val STATE_DRAFT_SEL_END = "draft_sel_end"
        private const val STATE_SCROLL_Y = "scroll_y"
        private const val STATE_PALETTE_SCROLL_X = "palette_scroll_x"
        private const val STATE_GEOMETRY_SCOPE = "geometry_scope"
        private const val STATE_SHOW_LOGS = "show_logs_state"
        private const val STATE_IMPORT_FORMAT = "import_format"
        private const val STATE_EXPORT_SCOPE = "export_scope"
        private const val STATE_EXPORT_FORMAT = "export_format"
        private const val STATE_FOCUS_KEY = "focus_key"
        private const val STATE_COLOR_TARGET = "color_target"
        private const val STATE_COLOR_VALUE = "color_value"
        private const val STATE_HEX_TEXT = "hex_text"

        /** UI 等待同步的最长时间：到点就结束「同步中」，后台任务不取消 */
        private const val SYNC_UI_TIMEOUT_MS = 180_000L

        /** 自定义颜色的预设色板（默认项是 Board 现有的那点蓝） */
        private val COLOR_PRESETS = listOf(
            "默认蓝" to 0xFF2F6BFF.toInt(),
            "深蓝" to 0xFF1E4FD8.toInt(),
            "青" to 0xFF00A3A3.toInt(),
            "绿" to 0xFF2E9B57.toInt(),
            "橙" to 0xFFE07A20.toInt(),
            "红" to 0xFFD8453C.toInt(),
            "紫" to 0xFF7B4BD8.toInt(),
            "白" to 0xFFFFFFFF.toInt(),
            "浅灰" to 0xFFF2F3F5.toInt(),
            "中灰" to 0xFFD3D7DC.toInt(),
            "深灰" to 0xFF3C4248.toInt(),
            "近黑" to 0xFF14161A.toInt(),
        )
    }
}

private data class PendingThemeReveal(
    val snapshot: com.board.ime.ui.ThemeReveal.Snapshot?,
    val centerX: Float,
    val centerY: Float,
    val owner: Any,
    val sectionName: String,
    val capturedAtMs: Long,
)

/** 主题模式在当前系统明暗下的有效明暗（纯函数，便于单测） */
internal fun effectiveThemeDark(mode: ThemeMode, systemNight: Boolean): Boolean =
    when (mode) {
        ThemeMode.SYSTEM -> systemNight
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }

/**
 * 切到 [target] 是否会让 AppCompat 因 uiMode 变化重建 Activity：
 * 只看有效明暗是否变化。枚举变了但有效明暗不变（如系统浅色时
 * 跟随系统 → 浅色）不重建，快照应立即播放而不是留待新实例。
 */
internal fun themeWillRecreate(
    currentDark: Boolean,
    target: ThemeMode,
    systemNight: Boolean,
): Boolean = effectiveThemeDark(target, systemNight) != currentDark
