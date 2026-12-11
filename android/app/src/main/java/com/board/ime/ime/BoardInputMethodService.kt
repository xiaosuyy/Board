package com.board.ime.ime

import android.net.Uri
import android.provider.Settings
import android.view.inputmethod.InputConnection
import com.board.ime.voice.VoiceInputSession
import com.board.ime.voice.VoiceState

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.Toast
import com.board.ime.BuildConfig
import com.board.ime.clipboard.ClipboardCaptureResult
import com.board.ime.clipboard.ClipboardHasher
import com.board.ime.clipboard.ClipboardRepository
import com.board.ime.clipboard.ClipboardSummary
import com.board.ime.database.BoardDatabase
import com.board.ime.databinding.BoardKeyboardBinding
import com.board.ime.dictionary.DictionaryChangeNotifier
import com.board.ime.dictionary.DictionaryRepository
import com.board.ime.dictionary.LearnedWordDecay
import com.board.ime.emoji.EmojiRepository
import com.board.ime.engine.BasicEngine
import com.board.ime.engine.ChineseEnglishLexiconLoader
import com.board.ime.engine.EnglishLexiconLoader
import com.board.ime.engine.InputEngine
import com.board.ime.engine.InputMode
import com.board.ime.engine.RimeEngine
import com.board.ime.engine.withEnglishGloss
import com.board.ime.engine.rime.RimeRuntime
import com.board.ime.engine.rime.RimeSchemaOptions
import com.board.ime.keyboard.KeySpec
import com.board.ime.keyboard.KeyType
import com.board.ime.keyboard.KeyboardLayoutCalculator
import com.board.ime.keyboard.KeyboardLayoutMetrics
import com.board.ime.settings.BoardPreferences
import com.board.ime.settings.BoardSettingsActivity
import com.board.ime.sound.KeyboardSoundManager
import com.board.ime.settings.EngineKind
import com.board.ime.settings.CandidateTextSize
import com.board.ime.settings.KeyboardKind
import com.board.ime.settings.KeyboardScope
import com.board.ime.settings.SettingsRepository
import com.board.ime.settings.ThemeMode
import com.board.ime.sync.ClipboardSyncState
import com.board.ime.sync.SyncEngine
import com.board.ime.sync.SyncEngineHolder
import com.board.ime.sync.SyncScheduler
import com.board.ime.sync.SyncTrigger
import com.board.ime.sync.DeviceRepository
import com.board.ime.ui.KeyboardTheme
import com.board.ime.ui.KeyboardTrayDrawable
import com.board.ime.ui.KeyboardTrayOverlayDrawable
import com.board.ime.ui.panel.MorePanel
import com.board.ime.ui.panel.PanelLayoutMode
import com.board.ime.ui.panel.TopPanelController
import com.board.ime.ui.panel.TopPanelState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Board 输入法服务。
 *
 * 负责把三块东西接起来：
 * - [InputController] / [InputEngine]：输入逻辑（中文交给 librime）
 * - [KeyboardView]：只负责按键
 * - [TopPanelController]：顶部动态面板（Toolbar / Candidate / Clipboard）
 *
 * 面板状态由 `TopPanelController` 推导，这里只分发事件（工具栏动作、剪贴板插入等）。
 */
class BoardInputMethodService : InputMethodService(), com.board.ime.ui.KeyboardView.OnKeyboardActionListener {

    private lateinit var preferences: BoardPreferences

    /**
     * 外观 / 尺寸仓库。
     *
     * 用 `lazy` 而不是 `lateinit`：即使某个回调（例如主题刷新）在 onCreate 之外
     * 被触发，也不会因为「未初始化」把输入法整个弄挂。
     */
    private val settingsRepository: SettingsRepository by lazy { SettingsRepository(this) }

    private var engine: InputEngine = BasicEngine(InputMode.ENGLISH)

    // ---------------------------------------------------------------- 语音输入（v1.2 Phase 2）

    private var voiceSession: VoiceInputSession? = null

    /**
     * 语音识别凭据（百度智能云语音服务的 AppID + API Key）。
     * **与翻译凭据完全分开存**（官方两套服务不是同一套凭据，混用会鉴权失败）。
     *
     * 注：语音输入已切换为本地离线识别，此凭据仅为历史翻译/兼容保留，语音不再使用。
     */
    private val voiceCredentials by lazy {
        com.board.ime.voice.VoiceCredentialStore(this)
    }

    /** 离线语音模型管理（SenseVoiceSmall 已内置进 APK，也支持本地文件覆盖） */
    private val voiceModelManager by lazy {
        com.board.ime.voice.VoiceModelManager(this)
    }

    /**
     * 当前语音引擎：**本地离线语音识别（SenseVoiceSmall + sherpa-onnx）**。
     *
     * 所有音频在设备本地处理，不联网、不调用云端 API、不依赖第三方语音服务；
     * 模型已内置进 APK，开箱即用；模型不可用时上层给出明确提示，绝不回退到任何联网服务。
     */
    private val voiceEngine: com.board.ime.voice.VoiceRecognitionEngine by lazy {
        com.board.ime.voice.VoiceInputEngine(this, voiceModelManager)
    }

    /**
     * 语音流程与输入法之间的桥。只暴露最小接口，
     * 不把 SpeechRecognizer 细节泄漏进服务，也不碰 Rime / Clipboard / 存储。
     */
    private val voiceHost = object : VoiceInputSession.Host {
        override val isChineseMode: Boolean
            get() = controller.letterMode == InputMode.CHINESE

        override val inputConnection: InputConnection?
            get() = currentInputConnection

        override fun discardComposition() = controller.discardComposition()

        override fun showVoicePanel() {
            panelController?.showVoice()
        }

        override fun hideVoicePanel() {
            panelController?.closeVoice()
            // 面板关闭时务必复位空格键声波，避免键盘收起/取消后声波残留
            binding?.keyboardView?.voiceActive = false
        }

        override fun updateVoicePanel(state: VoiceState, text: String) {
            panelController?.updateVoice(state, text)
            // 空格键语音动画：识别中显示声波，结束/出错恢复为普通空格
            val listening = state == VoiceState.LISTENING || state == VoiceState.PROCESSING
            binding?.keyboardView?.voiceActive = listening
        }

        override fun updateVoiceVolume(volume: Float) {
            panelController?.updateVoiceVolume(volume)
            binding?.keyboardView?.voiceVolume = volume
        }

        override fun onVoiceRecordingStarted() {
            // 轻微触觉反馈，明确「录音已开始」（按住的手感）
            runCatching {
                binding?.keyboardView?.performHapticFeedback(
                    android.view.HapticFeedbackConstants.LONG_PRESS,
                )
            }
        }

        /** 权限被拒：弹系统授权框（输入法没有弹权限的能力，交给透明 Activity 代劳） */
        override fun requestMicPermission() {
            runCatching {
                startActivity(
                    Intent(this@BoardInputMethodService, MicPermissionActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }.onFailure {
                Log.w(TAG, "申请麦克风权限失败：${it.message}")
                // 兜底：至少把用户带到应用详情页，能手动打开
                runCatching {
                    startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                            .setData(Uri.fromParts("package", packageName, null))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }.onFailure { inner -> Log.w(TAG, "打开系统设置失败：${inner.message}") }
            }
        }

        override fun notify(message: String) {
            Toast.makeText(this@BoardInputMethodService, message, Toast.LENGTH_SHORT).show()
        }

        /** 是否已确认过语音隐私说明（只存一个布尔，不存任何语音内容） */
        override val voicePrivacyAcknowledged: Boolean
            get() = preferences.voicePrivacyAcknowledged

        /** 第一次点语音：先把"这是系统语音识别（可能联网）"讲清楚，点继续才真正开始 */
        override fun requestVoicePrivacyConsent() {
            showVoicePrivacyCard(consent = true)
        }

        /** 面板底部说明的入口：看完整说明，不影响当前识别 */
        override fun showVoicePrivacyInfo() {
            showVoicePrivacyCard(consent = false)
        }
    }

    /** 语音工具入口：点一次开始；识别中再点一次 = 结束收音（结果照常上屏） */
    private fun onVoiceTool() {
        val session = voiceSession
            ?: VoiceInputSession(this, voiceHost, voiceEngine).also { voiceSession = it }
        session.toggle()
    }

    // ---------------------------------------------------------------- 语音隐私说明

    /** 隐私说明卡片：直接盖在输入法自己的窗口上，不依赖弹窗权限、不依赖 Toast */
    private var voicePrivacyCard: com.board.ime.ui.panel.VoicePrivacyCard? = null

    private fun showVoicePrivacyCard(consent: Boolean) {
        if (voicePrivacyCard != null) return
        val root = window?.window?.decorView as? android.view.ViewGroup ?: return
        val card = com.board.ime.ui.panel.VoicePrivacyCard(this)
        card.bind(
            KeyboardTheme.from(
                this,
                preferences.themeMode,
                preferences.candidateTextSize,
                palette = settingsRepository.palette,
            ),
            "本地离线语音识别",
            consent,
            title = "使用本地离线语音识别",
            body = "语音识别完全在设备本地完成，录音与识别文字不会离开您的手机，不上传、不保存、不写入日志。" +
                "离线语音模型已内置进应用，无需网络即可使用。",
        )
        if (consent) {
            card.onAccept = {
                // 用户明确点「继续」才写入确认标志，然后才真正开始识别
                preferences.voicePrivacyAcknowledged = true
                dismissVoicePrivacyCard()
                voiceSession?.onPrivacyAccepted()
            }
        }
        card.onDismiss = { dismissVoicePrivacyCard() }
        root.addView(
            card,
            android.view.ViewGroup.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        voicePrivacyCard = card
    }

    /** 通用：只告知、不确认的说明卡片（翻译隐私说明用） */
    private fun showPrivacyCard(title: String, body: String, serviceLabel: String?) {
        if (voicePrivacyCard != null) return
        val root = window?.window?.decorView as? android.view.ViewGroup ?: return
        val card = com.board.ime.ui.panel.VoicePrivacyCard(this)
        card.bindInfo(
            KeyboardTheme.from(
                this,
                preferences.themeMode,
                preferences.candidateTextSize,
                palette = settingsRepository.palette,
            ),
            title,
            body,
            serviceLabel,
        )
        card.onDismiss = { dismissVoicePrivacyCard() }
        root.addView(
            card,
            android.view.ViewGroup.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        voicePrivacyCard = card
    }

    private fun dismissVoicePrivacyCard() {
        voicePrivacyCard?.let { card -> (card.parent as? android.view.ViewGroup)?.removeView(card) }
        voicePrivacyCard = null
    }

    /**
     * 尝试取「系统语音识别」对应的应用名。
     *
     * 取不到（不少 ROM 都取不到）就返回 `null` —— **不猜名字**，UI 直接不显示这一行。
     */
    private fun resolveVoiceServiceLabel(): String? {
        // 用了百度实时语音识别时，服务方是确定的，直接如实标注
        if (voiceEngine.isConfigured()) return voiceEngine.displayName
        return runCatching {
        val component = android.provider.Settings.Secure.getString(
            contentResolver,
            "voice_recognition_service",
        )
        val servicePackage = component?.substringBefore('/')?.takeIf { it.isNotBlank() }
        if (servicePackage == null) return null
        val info = packageManager.getApplicationInfo(servicePackage, 0)
        packageManager.getApplicationLabel(info).toString().takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    // ---------------------------------------------------------------- 常用语（v1.2 Phase 4）

    private var phraseRepository: com.board.ime.phrase.PhraseRepository? = null
    private var phraseCollector: kotlinx.coroutines.Job? = null

    /** 当前常用语列表（面板创建时立即渲染，避免闪空） */
    private var phrases: List<com.board.ime.database.entity.PhraseEntry> = emptyList()

    /** 只在一行数据真正变化时刷新面板（不是每次按键） */
    private fun startPhraseObservation() {
        if (phraseCollector != null) return
        val repository = phraseRepository ?: return
        phraseCollector = serviceScope.launch {
            repository.observe().collect { list ->
                phrases = list
                mainHandler.post { panelController?.updatePhrases(list) }
            }
        }
    }

    /** 打开常用语面板：① 立刻显示本地快照 ② 发起一次 Pull ③ Pull 完成后再刷新一次 */
    private fun openPhrases() {
        panelController?.showPhrases()
        panelController?.updatePhrases(phrases)
        syncEngine?.requestPhraseSync()
    }

    /**
     * Pull + merge 之后**显式**重读数据库并刷新面板。
     *
     * 不再"假设 Room Flow 一定会刷新"：面板可能是刚打开、collector 刚启动，
     * 或者 Flow 的首个快照早于 merge —— 都会造成"第一次进入看不到最新内容，退出再进才有"。
     */
    private fun refreshPhrasesFromDatabase() {
        val repository = phraseRepository ?: return
        serviceScope.launch {
            val list = repository.all()
                .filter { it.deletedAt == null }
                .sortedWith(compareBy({ it.sortOrder }, { it.updatedAt }, { it.phraseId }))
            phrases = list
            mainHandler.post { panelController?.updatePhrases(list) }
        }
    }

    /**
     * 点击常用语：**直接上屏**。
     *
     * 先 `discardComposition()`（不残留未提交拼音），再按当前光标位置 commitText。
     * **全程不写系统剪贴板**，因此不会触发 Clipboard Capture。
     */
    private fun usePhrase(entry: com.board.ime.database.entity.PhraseEntry) {
        controller.discardComposition()
        currentInputConnection?.commitText(entry.text, 1)
        // 只记长度，绝不打正文
        Log.i(TAG, "phrase inserted chars=${entry.text.length}")
    }

    /** 表情面板点选 / 搜索回车：先丢弃组词，再上屏表情并记入「最近使用」 */
    private fun insertEmoji(emoji: String) {
        if (emoji.isEmpty()) return
        controller.discardComposition()
        controller.commitText(emoji)
        emojiRepository?.recordRecent(emoji)
    }

    private fun editPhrase(entry: com.board.ime.database.entity.PhraseEntry) {
        runCatching {
            startActivity(
                com.board.ime.phrase.PhraseEditActivity
                    .editIntent(this, entry.phraseId, entry.text)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.onFailure { Log.w(TAG, "打开常用语编辑失败：${it.message}") }
    }

    private fun addPhrase() {
        runCatching {
            startActivity(
                com.board.ime.phrase.PhraseEditActivity
                    .addIntent(this)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.onFailure { Log.w(TAG, "打开常用语新增失败：${it.message}") }
    }

    /** 软删除：只留墓碑，删除才能同步传播，不会被别的设备复活 */
    private fun deletePhrase(entry: com.board.ime.database.entity.PhraseEntry) {
        serviceScope.launch {
            if (phraseRepository?.delete(entry.phraseId) == true) {
                Log.i(TAG, "phrase deleted")
                syncEngine?.requestPhraseSync()
            }
        }
    }

    private fun reorderPhrases(order: List<String>) {
        serviceScope.launch {
            // 只有顺序真的变了才触发同步（拖动中间帧不会走到这里）
            if (phraseRepository?.reorder(order) == true) {
                syncEngine?.requestPhraseSync()
            }
        }
    }

    // ---------------------------------------------------------------- 翻译（v1.2 Phase 3）

    /** 翻译协程作用域：跟随 IME 生命周期，onDestroy 一并取消（不留后台请求） */
    private val translationScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var translation: com.board.ime.translation.TranslationSession? = null

    /** 读取输入框内容的上限：足够覆盖正常使用，同时避免超长文本把 IPC 撑爆 */
    private val translateReadChars = 10_000

    private val translationCredentials by lazy {
        com.board.ime.translation.TranslationCredentialStore(this)
    }

    private var cachedProvider: com.board.ime.translation.TranslationProvider? = null
    private var cachedProviderKey: com.board.ime.translation.TranslationSettings? = null

    /** 按当前配置构造服务商；配置变化时自动换新（同配置复用，避免每次停顿都新建 HTTP 客户端） */
    private fun translationProvider(): com.board.ime.translation.TranslationProvider {
        val settings = translationCredentials.load()
        cachedProvider?.let { if (cachedProviderKey == settings) return it }
        val provider: com.board.ime.translation.TranslationProvider =
            when (settings.kind) {
                com.board.ime.translation.TranslationProviderKind.BAIDU ->
                    com.board.ime.translation.BaiduTranslationProvider(
                        settingsProvider = { translationCredentials.load() },
                    )

                com.board.ime.translation.TranslationProviderKind.OPENAI ->
                    com.board.ime.translation.OpenAiCompatibleProvider(
                        settingsProvider = { translationCredentials.load() },
                    )
            }
        cachedProvider = provider
        cachedProviderKey = settings
        return provider
    }

    // ---- 译模式：照常打中文，停顿后自动翻译；回车 / 点译文替换原文 ----

    private var translateMode = false

    /** 当前编辑器是密码 / NO_SUGGESTIONS：翻译永不自动读取或发送其中文本 */
    private var sensitiveEditor = false

    private fun isSensitiveEditor(info: EditorInfo?): Boolean {
        if (info == null) return false
        if (info.inputType and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS != 0) return true
        val variation = info.inputType and InputType.TYPE_MASK_VARIATION
        return when (info.inputType and InputType.TYPE_MASK_CLASS) {
            InputType.TYPE_CLASS_TEXT -> variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
            InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }
    }
    private var liveTranslateJob: Job? = null
    private var lastLiveSource: String? = null
    private var liveHintShownFor: String? = null

    /** 刚上屏的译文：下一次输入变化若是它，就跳过翻译（避免回车后连环调接口） */
    private var skipLiveSource: String? = null

    /** 本次译文覆盖的原文：已上屏部分是替换时要删掉的字符数 */
    private data class LiveSource(val text: String, val committedChars: Int)

    /** 注入译文候选时不触发「重新排一次翻译」，否则会自己调度自己 */
    private var injectingLiveTranslation = false

    private val translationHost = object : com.board.ime.translation.TranslationSession.Host {
        override fun showTranslationPanel() {
            panelController?.setTranslationServiceName(translationProvider().displayName)
            panelController?.showTranslation()
        }

        override fun hideTranslationPanel() {
            panelController?.closeTranslation()
        }

        override fun renderTranslation(
            state: com.board.ime.translation.TranslationUiState,
            sourceText: String,
            resultText: String,
            source: com.board.ime.translation.TranslationLanguage,
            target: com.board.ime.translation.TranslationLanguage,
            message: String,
        ) {
            panelController?.updateTranslation(state, sourceText, resultText, source, target, message)
        }

        override fun currentInputText(): String? = currentCommittedText()

        override fun replaceCurrentInput(text: String) = applyTextReplace(text)

        /**
         * 只有用户点 [复制] 才写系统剪贴板。
         *
         * 同时**抑制 Board 自己的剪贴板历史**：否则译文会被剪贴板监听抓进 Room，
         * 那就等于把翻译结果落盘了（隐私基线禁止）。
         */
        override fun copyToClipboard(text: String) {
            val manager = clipboardManager ?: return
            clipboardRepository?.suppressCapture(ClipboardHasher.hash(text))
            runCatching {
                manager.setPrimaryClip(ClipData.newPlainText(CLIPBOARD_LABEL, text))
            }.onFailure { Log.w(TAG, "翻译复制失败（后台限制）：${it.message}") }
        }
    }

    private fun translationSession(): com.board.ime.translation.TranslationSession =
        translation ?: com.board.ime.translation.TranslationSession(
            host = translationHost,
            provider = { translationProvider() },
            scope = translationScope,
            loadSourceLanguage = {
                com.board.ime.translation.TranslationLanguage.fromCode(
                    preferences.translationSourceLanguage,
                ) ?: com.board.ime.translation.TranslationLanguage.AUTO
            },
            saveSourceLanguage = { preferences.translationSourceLanguage = it.code },
            loadTargetLanguage = {
                com.board.ime.translation.TranslationLanguage.fromCode(
                    preferences.translationTargetLanguage,
                ) ?: com.board.ime.translation.TranslationLanguage.ENGLISH
            },
            saveTargetLanguage = { preferences.translationTargetLanguage = it.code },
        ).also { translation = it }

    private fun openTranslation() {
        if (sensitiveEditor) {
            Toast.makeText(this, "密码 / 敏感输入框不进行翻译", Toast.LENGTH_SHORT).show()
            return
        }
        translationSession().open()
    }

    /** 翻译隐私说明（服务商透明 + 数据去向），与语音用同一套卡片 */
    private fun showTranslationInfoCard() {
        showPrivacyCard(
            title = "翻译隐私说明",
            body = buildString {
                append("翻译需要联网，原文会发送给当前的翻译服务商处理。")
                append("Board 不在本地保存原文或译文，也不建立翻译历史与缓存。")
                append("服务商的数据处理与留存以其服务协议和隐私政策为准。")
            },
            serviceLabel = translationProvider().displayName,
        )
    }

    /**
     * 读取当前输入框里**已上屏**的文本（不含尚未提交的 Rime 组词）。
     *
     * 只有用户点「翻译」时才交给网络；读完只存在于翻译会话的内存里，
     * 不写任何本地存储、不进日志。
     */
    private fun currentCommittedText(): String? {
        if (sensitiveEditor) return null
        val connection = currentInputConnection ?: return null
        val selected = runCatching { connection.getSelectedText(0) }.getOrNull()
        if (!selected.isNullOrEmpty()) return selected.toString()
        val before = runCatching { connection.getTextBeforeCursor(translateReadChars, 0) }
            .getOrNull()?.toString().orEmpty()
        val after = runCatching { connection.getTextAfterCursor(translateReadChars, 0) }
            .getOrNull()?.toString().orEmpty()
        // 未提交的拼音不算「可翻译文本」，也不去动它
        var head = before
        val composing = controller.composing
        if (composing.isNotEmpty() && head.endsWith(composing)) {
            head = head.dropLast(composing.length)
        }
        return (head + after).takeIf { it.isNotBlank() }
    }

    /**
     * 用译文替换输入框内容。
     *
     * 先 `discardComposition()`（只用引擎公开 API，不销毁 Rime 会话），
     * 避免出现「未提交拼音 + 译文」的混合状态；再按当前光标位置整体替换。
     */
    private fun applyTextReplace(text: String) {
        val connection = currentInputConnection ?: return
        controller.discardComposition()
        val selected = runCatching { connection.getSelectedText(0) }.getOrNull()
        if (!selected.isNullOrEmpty()) {
            connection.commitText(text, 1)
            return
        }
        val before = runCatching { connection.getTextBeforeCursor(translateReadChars, 0) }
            .getOrNull()?.length ?: 0
        val after = runCatching { connection.getTextAfterCursor(translateReadChars, 0) }
            .getOrNull()?.length ?: 0
        if (before > 0 || after > 0) connection.deleteSurroundingText(before, after)
        connection.commitText(text, 1)
    }

    // ---------------------------------------------------------------- 译模式

    /**
     * 长按 Shift：开 / 关译模式。
     *
     * 与面板互译的区别：译模式**不挡键盘**，照常打中文；
     * 停顿约 0.45 秒后把当前行自动翻译，译文作为候选显示，回车 / 点它替换原文。
     */
    private fun toggleTranslateMode() {
        if (!translateMode && sensitiveEditor) {
            Toast.makeText(this, "密码 / 敏感输入框不进行翻译", Toast.LENGTH_SHORT).show()
            return
        }
        translateMode = !translateMode
        lastLiveSource = null
        liveHintShownFor = null
        liveTranslateJob?.cancel()
        injectLiveTranslation(null)
        if (!translateMode) {
            Toast.makeText(this, "译模式已关闭", Toast.LENGTH_SHORT).show()
            return
        }
        val ready = translationProvider().isConfigured()
        Toast.makeText(
            this,
            if (ready) {
                "译模式：停顿后自动翻译，回车换用译文（长按 Shift 关闭）"
            } else {
                "译模式：请先在设置里配置翻译服务（长按 Shift 关闭）"
            },
            Toast.LENGTH_LONG,
        ).show()
        scheduleLiveTranslation()
    }

    /** 组词 / 已上屏内容变化后调用：计算原文，停顿一下再自动翻译 */
    private fun scheduleLiveTranslation() {
        if (!translateMode || sensitiveEditor) return
        val snapshot = liveTranslationSource()
        if (snapshot == null) {
            liveTranslateJob?.cancel()
            lastLiveSource = null
            injectLiveTranslation(null)
            return
        }
        if (snapshot.text == lastLiveSource) return
        if (snapshot.text == skipLiveSource) {
            skipLiveSource = null
            liveTranslateJob?.cancel()
            lastLiveSource = snapshot.text
            injectLiveTranslation(null)
            return
        }
        // 原文已经变了：旧译文立即作废，避免回车把过期译文上屏
        injectLiveTranslation(null)
        liveTranslateJob?.cancel()
        val provider = translationProvider()
        if (!provider.isConfigured()) return
        val source = com.board.ime.translation.TranslationLanguage.fromCode(
            preferences.translationSourceLanguage,
        ) ?: com.board.ime.translation.TranslationLanguage.AUTO
        val target = com.board.ime.translation.TranslationLanguage.fromCode(
            preferences.translationTargetLanguage,
        ) ?: com.board.ime.translation.TranslationLanguage.ENGLISH
        liveTranslateJob = translationScope.launch {
            delay(LIVE_TRANSLATE_DELAY_MS)
            val outcome = provider.translate(
                com.board.ime.translation.TranslationRequest(snapshot.text, source, target),
            )
            when (outcome) {
                is com.board.ime.translation.TranslationOutcome.Success -> {
                    // 等待期间原文又变了：这个结果已经过期，不显示
                    if (liveTranslationSource()?.text != snapshot.text) return@launch
                    lastLiveSource = snapshot.text
                    injectLiveTranslation(
                        InputController.LiveTranslation(
                            source = snapshot.text,
                            display = liveDisplay(outcome.result.translatedText),
                            commit = outcome.result.translatedText,
                            committedChars = snapshot.committedChars,
                        ),
                    )
                }

                is com.board.ime.translation.TranslationOutcome.Failure -> {
                    if (outcome.failure is com.board.ime.translation.TranslationFailure.Cancelled) {
                        return@launch
                    }
                    Log.w(
                        TAG,
                        "live translate failed reason=${outcome.failure.javaClass.simpleName}",
                    )
                    if (liveHintShownFor != snapshot.text) {
                        liveHintShownFor = snapshot.text
                        showHint("翻译失败：${outcome.failure.message}")
                    }
                }
            }
        }
    }

    /**
     * 译模式要翻译的原文：**当前行**已上屏文字 +（有组词时的）首选中文。
     *
     * 只读光标前有限字符并截到最近一个换行，避免每次停顿都去翻译整篇文档。
     */
    private fun liveTranslationSource(): LiveSource? {
        if (sensitiveEditor) return null
        val connection = currentInputConnection ?: return null
        val before = runCatching { connection.getTextBeforeCursor(LIVE_TRANSLATE_READ_CHARS, 0) }
            .getOrNull()?.toString().orEmpty()
        var head = before
        val composing = controller.composing
        if (composing.isNotEmpty() && head.endsWith(composing)) {
            head = head.dropLast(composing.length)
        }
        val committedLine = head.substring(head.lastIndexOf('\n') + 1)
        val composingText = if (controller.hasComposition) {
            controller.candidates.firstOrNull()?.text.orEmpty()
        } else {
            ""
        }
        val text = (committedLine + composingText).trim()
        if (text.isEmpty()) return null
        return LiveSource(text = text, committedChars = committedLine.length)
    }

    /** 回车 / 点译文：原文没变才允许上屏，防止把过期译文替换掉刚改的内容 */
    private fun commitLiveTranslationIfFresh(): Boolean {
        val translation = controller.liveTranslation ?: return false
        if (liveTranslationSource()?.text != translation.source) {
            injectLiveTranslation(null)
            scheduleLiveTranslation()
            return false
        }
        // 刚上屏的译文就是当前原文：通知状态变化时跳过这一轮，不必再翻一遍
        skipLiveSource = translation.commit.substringAfterLast('\n').trim()
        val committed = controller.commitLiveTranslation()
        return committed
    }

    private fun injectLiveTranslation(value: InputController.LiveTranslation?) {
        if (controller.liveTranslation == value) return
        injectingLiveTranslation = true
        controller.setLiveTranslation(value)
        injectingLiveTranslation = false
    }

    /** 候选栏里只显示一行、限长，完整译文由「替换 / 回车」上屏 */
    private fun liveDisplay(translated: String): String {
        val flat = translated.replace('\n', ' ').trim()
        val shown = if (flat.length > LIVE_DISPLAY_MAX_CHARS) {
            flat.take(LIVE_DISPLAY_MAX_CHARS) + "…"
        } else {
            flat
        }
        return "译 $shown"
    }
    private var rimeEngine: RimeEngine? = null
    private var controller = InputController(engine).apply {
        onHint = { message -> showHint(message) }
        clipboardText = { readClipboardText() }
    }
    private var appliedEngineKind: EngineKind? = null

    private lateinit var dictionaryRepository: DictionaryRepository

    /**
     * 自定义词数据变化（`custom_phrase` 已同步）时的刷新回调。
     *
     * 固定成字段是为了 [DictionaryChangeNotifier.unregister] 能拿到同一实例；
     * 服务在 `onCreate` 注册、`onDestroy` 注销，随服务生命周期存在，不持有 Activity，不泄漏。
     */
    private val dictionaryChangeListener: () -> Unit = {
        refreshNumericCustomPhrases()
        refreshMultilineCustomWords()
    }

    private var binding: BoardKeyboardBinding? = null
    private var panelController: TopPanelController? = null

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var rimePrepareStarted = false

    /** 编辑器代际：切输入框/结束输入即递增，异步上屏前校验防串到别的编辑器 */
    @Volatile
    private var editorGeneration = 0L

    /** 换行自定义词的匹配表：Rime 的 custom_phrase 放不下，由 Board 候选层直接上屏 */
    @Volatile
    private var multilineCustomWords: com.board.ime.dictionary.CustomWordIndex? = null

    /** 学习词的最后使用时间与 30 天淡出（纯本地，见 LearnedWordDecay） */
    private val learnedDecay by lazy { LearnedWordDecay(this) }

    /** 最近一次应用到 Rime 的方案配置（模糊音 / 繁体 / 双拼），用于识别设置变更 */
    @Volatile
    private var appliedRimeOptions: RimeSchemaOptions? = null
    private var metrics: KeyboardLayoutMetrics? = null

    /** 本次 onFinishInputView 是否由「收起键盘」触发（触发时保留组词状态） */
    private var hidingForCollapse = false

    private var clipboardRepository: ClipboardRepository? = null
    private var clipboardManager: ClipboardManager? = null
    private var clipboardObserver: Job? = null
    private var syncEngine: SyncEngine? = null

    /** 表情 / 符号检索（纯本地 assets，后台预热） */
    private var emojiRepository: EmojiRepository? = null

    /** 网络恢复回调：Push 失败后自动补一次剪贴板同步（不必用户进设置页） */
    private var networkCallback: android.net.ConnectivityManager.NetworkCallback? = null

    private val preferenceListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> applyPreferences() }

    /**
     * 外观 / 尺寸参数（独立存储）的变更监听。
     *
     * 拖动 SeekBar 时事件很密，这里做 60ms 合并：**只重绘真正受影响的 View**
     * （键盘 + 面板 + 尺寸），不重启输入法、不重新部署 Rime、不动数据库。
     */
    private val uiSettingsListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> scheduleThemeRefresh() }

    private val themeRefresh = Runnable { applyTheme() }

    private fun scheduleThemeRefresh() {
        mainHandler.removeCallbacks(themeRefresh)
        mainHandler.postDelayed(themeRefresh, THEME_REFRESH_DELAY_MS)
    }

    /** 当前该用哪一套键盘尺寸参数（竖屏 / 横屏 / 悬浮各一套） */
    private fun currentKeyboardScope(): KeyboardScope {
        // 键盘布局固定自动：竖屏铺满，横屏 / 大屏悬浮
        val floating = KeyboardLayoutCalculator.prefersFloatingLayout(this)
        return when {
            floating -> KeyboardScope.FLOATING
            resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE ->
                KeyboardScope.LANDSCAPE

            else -> KeyboardScope.PORTRAIT
        }
    }

    private val clipboardListener = ClipboardManager.OnPrimaryClipChangedListener {
        captureClipboard()
    }

    // ------------------------------------------------------------ 生命周期

    override fun onCreate() {
        super.onCreate()
        active = this
        preferences = BoardPreferences(this)
        // 音效：进程级单例，SoundPool 懒初始化并预加载四段音效
        KeyboardSoundManager.init(this)
        KeyboardSoundManager.configure(preferences.soundEnabled, preferences.soundVolume)
        KeyboardSoundManager.setStyle(KeyboardSoundManager.SoundStyle.fromName(preferences.soundStyle))
        binding?.keyboardView?.longPressDelayMs = preferences.voiceLongPressDelayMs.toLong()
        // P3：本地中英释义表（纯本地 assets 小文件，同步读一次；loadOnce 幂等，
        // 读取失败也只按“无释义”处理，不影响输入、不联网、不访问数据库）。
        ChineseEnglishLexiconLoader.loadOnce(this)
        // 英文词频表（纯本地 assets 小文件，同步读一次；loadOnce 幂等，
        // 失败时保留内置兜底词表，不影响输入、不联网）。
        EnglishLexiconLoader.loadOnce(this)
        emojiRepository = EmojiRepository(this, preferences)
        // 表情数据只在第一次真正用到时解析；先在后台预热，点开面板不卡
        serviceScope.launch { runCatching { emojiRepository?.preload() } }
        dictionaryRepository = DictionaryRepository(BoardDatabase.get(this).dictionaryDao(), this)
        buildController(preferences.engineKind, initialLetterMode())

        // B1（D1）：必须与 SyncEngine/SyncEngineHolder 使用**同一个** repository 实例。
        // 之前这里自己 new 了一个，导致「本机新增历史」回调挂在不被使用的实例上
        // （真机已复现：Android 端永远不产生 clipboard_log_seq）。
        clipboardRepository = com.board.ime.sync.SyncEngineHolder.clipboardRepository(this)
        phraseRepository = com.board.ime.phrase.PhraseRepository(
            BoardDatabase.get(this).phraseDao(),
        )
        startPhraseObservation()
        registerClipboardListener()
        startSync()
        // Phase 1-F：启动时做一次历史维护（过期清理）
        maintainClipboardHistory()
        // 常用语同步：把仓库接给 SyncEngine（独立通道，不经过剪贴板）
        phraseRepository?.let { repository ->
            syncEngine?.attachPhraseRepository(repository)
            // Pull 完成 → 显式刷新面板（解决"第一次进入不刷新"）
            syncEngine?.onPhrasesApplied = { refreshPhrasesFromDatabase() }
        }

        preferences.registerListener(preferenceListener)
        settingsRepository.registerListener(uiSettingsListener)
        bootstrapDatabase()
        prepareRimeIfNeeded()
        // 设置页 / 同步改完自定义词后，立即刷新当前会话的 Board 侧映射（不必重进输入框）
        DictionaryChangeNotifier.register(dictionaryChangeListener)
    }

    override fun onCreateInputView(): View {
        val binding = BoardKeyboardBinding.inflate(layoutInflater)
        this.binding = binding

        binding.keyboardView.listener = this
        // 长按触发语音的阈值从设置读取（默认 400ms，可配置）
        binding.keyboardView.longPressDelayMs = preferences.voiceLongPressDelayMs.toLong()

        val panel = TopPanelController(
            toolbar = binding.toolbarView,
            candidateBar = binding.candidateBar,
            morePanel = binding.morePanel,
            toolboxView = binding.toolboxView,
            clipboardHeader = binding.clipboardHeader,
            clipboardPanel = binding.clipboardPanel,
            voiceHeader = binding.voiceHeader,
            translationHeader = binding.translationHeader,
            translationPanel = binding.translationPanel,
            phrasesHeader = binding.phrasesHeader,
            phrasesPanel = binding.phrasesPanel,
            emojiHeader = binding.emojiHeader,
            emojiPanel = binding.emojiPanel,
            candidateGridPanel = binding.candidateGridPanel,
        )
        panel.onCandidateSelected = { index -> controller.pickCandidate(index) }
        panel.onSegmentTap = { controller.onSegmentTap(it) }
        panel.onSegmentMergeToggle = { controller.onSegmentMergeToggle(it) }
        panel.onExpandedBackspace = { controller.expandedBackspace() }
        panel.onClearComposition = { controller.clearExpandedComposition() }
        panel.onComposingClicked = { controller.commitCompositionAsIs() }
        panel.onMoreAction = { action -> onMoreAction(action) }
        panel.onToolboxSymbols = { controller.showSymbols() }
        panel.onClipboardInsert = { item -> insertClipboardItem(item) }
        panel.onClipboardTogglePin = { item -> setClipboardPinned(item, !item.isPinned) }
        panel.onClipboardToggleFavorite = { item -> setClipboardFavorite(item, !item.isFavorite) }
        panel.onClipboardDelete = { item -> deleteClipboardItem(item) }
        panel.onClipboardClearHistory = { includeProtected -> clearClipboardHistory(includeProtected) }
        panel.onClipboardLoadContent = { id, onLoaded -> loadClipboardContent(id, onLoaded) }
        panel.onClipboardLoadThumbnail = { item, maxPx, onLoaded ->
            loadClipboardThumbnail(item, maxPx, onLoaded)
        }
        panel.onClipboardItemSeen = { id -> markClipboardSeen(id) }
        panel.onClipboardSaveImage = { item -> saveClipboardImageToGallery(item) }
        panel.onPanelLayoutChanged = { mode -> applyPanelLayout(mode) }
        panel.onClipboardOpened = { onClipboardOpened() }
        panel.onSearchQueryChanged = { query -> observeClipboard(query, panel.isRemoteOnly) }
        panel.onClipboardFilterChanged = { remoteOnly ->
            observeClipboard(panel.searchQuery, remoteOnly)
        }
        panel.onCollapseKeyboard = { collapseKeyboard() }
        panel.onSwitchKeyboard = { onSwitchKeyboard() }
        panel.onVoiceCancel = { voiceSession?.cancel() }
        panel.onVoiceStop = { voiceSession?.toggle() }
        panel.onTranslationClose = { translationSession().close() }
        panel.onTranslationRun = { translationSession().translate() }
        panel.onTranslationCopy = { translationSession().copyResult() }
        panel.onTranslationReplace = { translationSession().replaceInput() }
        panel.onTranslationCycleSource = { translationSession().cycleSourceLanguage() }
        panel.onTranslationCycleTarget = { translationSession().cycleTargetLanguage() }
        panel.onTranslationOpenSettings = { openSettings() }

        // 剪贴板面板的云朵图标 -> 直接打开云端资料库（最小导航，不新增导航层）
        panel.onOpenLibrary = {
            runCatching {
                startActivity(
                    Intent(this, com.board.ime.settings.SettingsSectionActivity::class.java)
                        .putExtra(
                            com.board.ime.settings.SettingsSectionActivity.EXTRA_SECTION,
                            com.board.ime.settings.SettingsSection.LIBRARY.name,
                        )
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }
        panel.onTranslationInfo = { showTranslationInfoCard() }
        panel.onPhrasesClose = { panelController?.closePhrases() }
        panel.onPhrasesAdd = { addPhrase() }
        panel.onPhrasesUse = { entry -> usePhrase(entry) }
        panel.onPhrasesEdit = { entry -> editPhrase(entry) }
        panel.onPhrasesDelete = { entry -> deletePhrase(entry) }
        panel.onPhrasesReorder = { order -> reorderPhrases(order) }
        panel.onEmojiInsert = { emoji -> insertEmoji(emoji) }
        panel.onEmojiSearch = { query -> emojiRepository?.search(query).orEmpty() }
        panel.onEmojiAll = { emojiRepository?.all().orEmpty() }
        panel.onEmojiRecent = { emojiRepository?.recent().orEmpty() }
        panel.onToolLayoutChanged = { layout ->
            // 复用现有 SharedPreferences（不新增数据库 / 表）
            preferences.toolbarTools = layout.encodeToolbar()
            preferences.moreTools = layout.encodeMore()
        }
        panel.onToolbarFull = {
            Toast.makeText(this, "工具栏已满（最多 6 个）", Toast.LENGTH_SHORT).show()
        }
        // 一次性迁移：默认工具栏外面只留剪贴板，其余进工具箱
        if (!preferences.toolbarDefaultV2) {
            preferences.toolbarDefaultV2 = true
            preferences.toolbarTools = com.board.ime.ui.panel.ToolLayout.DEFAULT.encodeToolbar()
            preferences.moreTools = com.board.ime.ui.panel.ToolLayout.DEFAULT.encodeMore()
        }
        panel.toolLayout = com.board.ime.ui.panel.ToolLayout.parse(
            preferences.toolbarTools,
            preferences.moreTools,
        )
        panelController = panel
        // 面板刚建好：立刻把当前常用语渲染进去
        panel.updatePhrases(phrases)

        // 主题 / 尺寸只影响外观：即使失败也必须把键盘交出去
        runCatching { applyTheme() }.onFailure { throwable ->
            Log.e(TAG, "应用外观失败，键盘继续使用默认外观：${throwable.message}", throwable)
        }
        refreshInputView()
        return binding.root
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        if (!restarting) editorGeneration++
        // 新的一次输入一定不是「收起键盘」造成的中断，清掉标记，避免残留
        hidingForCollapse = false
        sensitiveEditor = isSensitiveEditor(info)
        if (!restarting || sensitiveEditor) {
            // 新输入（或敏感框）：译模式不跨输入框保留，防自动读取/发送
            translateMode = false
            liveTranslateJob?.cancel()
            lastLiveSource = null
            injectLiveTranslation(null)
        }
        controller.onStartInput(currentInputConnection, info, keepLayer = restarting)
        panelController?.resetToIdle()
        stopClipboardObservation()
        refreshBlockedWords()
        refreshNumericCustomPhrases()
        refreshMultilineCustomWords()
        sweepLearnedDecay()
        applyTheme()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        // 「收起键盘」是用户主动隐藏，不算结束输入：保留组词与面板状态，
        // 这样键盘再出来时还能接着刚才的输入（不清空 composing）。
        val collapseOnly = hidingForCollapse
        hidingForCollapse = false
        if (!collapseOnly) editorGeneration++
        Log.d(TAG, "onFinishInputView finishing=$finishingInput collapse=$collapseOnly")
        // 键盘收起 / 结束输入时，若语音正在录音，立即取消并释放录音资源（不提交）
        voiceSession?.pressCancel()
        if (!collapseOnly) {
            controller.onFinishInput()
            panelController?.resetToIdle()
        }
        stopClipboardObservation()
        super.onFinishInputView(finishingInput)
    }

    override fun onUpdateSelection(
        oldSelStart: Int,
        oldSelEnd: Int,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int,
    ) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        controller.onSelectionChanged(candidatesStart, candidatesEnd)
    }

    /** 旋转屏幕 / 分屏：重新算尺寸，不改动输入状态 */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyTheme()
    }

    override fun onDestroy() {
        if (active === this) active = null
        DictionaryChangeNotifier.unregister(dictionaryChangeListener)
        networkCallback?.let { cb ->
            runCatching {
                getSystemService(android.net.ConnectivityManager::class.java)
                    ?.unregisterNetworkCallback(cb)
            }
        }
        networkCallback = null
        runCatching {
            preferences.unregisterListener(preferenceListener)
            settingsRepository.unregisterListener(uiSettingsListener)
        }.onFailure { Log.w(TAG, "注销监听失败：${it.message}") }
        clipboardManager?.removePrimaryClipChangedListener(clipboardListener)
        stopClipboardObservation()
        serviceScope.cancel()
        // 语音识别必须先于其它资源释放：停止收音 → destroy → 置空（避免麦克风/监听器泄漏）
        dismissVoicePrivacyCard()
        voiceSession?.release()
        voiceSession = null
        translation?.release()
        translation = null
        translationScope.cancel()
        phraseCollector?.cancel()
        phraseCollector = null
        RimeRuntime.close()
        binding = null
        panelController = null
        super.onDestroy()
    }

    /** 键盘不需要全屏编辑模式 */
    override fun onEvaluateFullscreenMode(): Boolean = false

    override fun onEvaluateInputViewShown(): Boolean = true

    // ------------------------------------------------------------ 键盘回调

    override fun onKey(key: KeySpec) {
        // 剪贴板搜索：按键先给搜索框，不打断、也不污染正在编辑的输入框
        val panel = panelController
        if (panel != null && panel.handleSearchKey(key)) {
            playKeyFeedback(key)
            return
        }
        playKeyFeedback(key)
        // 译模式：回车换用译文（没有新鲜译文时仍按普通回车处理）
        if (key.type == KeyType.ENTER && translateMode && commitLiveTranslationIfFresh()) {
            return
        }
        controller.onKey(key)
        if (key.type == KeyType.LANGUAGE) {
            persistLetterMode()
        }
    }

    override fun onKeyLongPress(key: KeySpec) {
        if (key.type == KeyType.LANGUAGE) {
            getSystemService(InputMethodManager::class.java)?.showInputMethodPicker()
        } else if (key.type == KeyType.PUNCTUATION) {
            controller.onPunctuationPeriod()
        } else if (key.type == KeyType.ENTER) {
            controller.onEnterNewline()
        } else if (key.type == KeyType.SHIFT) {
            // 长按 Shift：开 / 关「译」模式
            toggleTranslateMode()
        } else if (key.type == KeyType.SPACE) {
            // 长按空格：启动离线语音输入（按住录音，松开提交，移出取消）
            onSpaceVoicePress()
        }
    }

    /** 未实现的按键功能：弹一条轻提示 */
    private fun showHint(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    override fun onKeyRepeat(key: KeySpec) {
        playKeyFeedback(key)
        controller.onKeyRepeat(key)
    }

    override fun onKeySwipeDown(key: KeySpec) {
        playKeyFeedback(key)
        controller.onLetterSwipeDown(key.text.orEmpty())
    }

    /** 按住上滑：逗号键→句号；第一行字母键→右上角数字（q→1 … p→0） */
    override fun onKeySwipeUp(key: KeySpec) {
        when (key.type) {
            KeyType.PUNCTUATION -> {
                playKeyFeedback(key)
                controller.onPunctuationPeriod()
            }

            KeyType.CHARACTER -> {
                val sub = key.subLabel?.singleOrNull() ?: return
                when {
                    sub.isDigit() -> {
                        playKeyFeedback(key)
                        controller.onLetterSwipeUpDigit(sub.toString())
                    }

                    com.board.ime.keyboard.KeyboardLayouts.HALF_WIDTH_PUNCT.containsKey(sub) -> {
                        playKeyFeedback(key)
                        controller.onLetterSwipeUpPunctuation(sub.toString())
                    }

                    else -> return
                }
            }

            else -> return
        }
    }

    /**
     * 空格键横向滑动 → 移动光标（对齐微信输入法）。
     *
     * 不做按键音 / 震动：微信这个手势也没有任何反馈，光标移动本身就是反馈。
     */
    override fun onCursorMove(direction: Int, steps: Int) {
        controller.moveCursor(direction, steps)
    }

    /** 长按空格后手指移出空格键：取消语音，不提交 */
    override fun onSpaceVoiceCancel() {
        voiceSession?.pressCancel()
    }

    /** 长按空格后松开：停止录音并提交 */
    override fun onSpaceVoiceRelease() {
        voiceSession?.pressStop()
    }

    /** 长按空格触发：启动离线语音输入（按住录音） */
    private fun onSpaceVoicePress() {
        val session = voiceSession
            ?: VoiceInputSession(this, voiceHost, voiceEngine).also { voiceSession = it }
        session.pressStart()
    }

    // ------------------------------------------------------------ 顶部面板

    private fun onMoreAction(action: MorePanel.Action) {
        when (action) {
            // 「主题」直接在浅色 / 深色之间切换，不再跳设置页；
            // 当前是「跟随系统」时按当前实际明暗反向切，并固定为手动模式
            MorePanel.Action.THEME -> {
                val darkNow = when (preferences.themeMode) {
                    com.board.ime.settings.ThemeMode.DARK -> true
                    com.board.ime.settings.ThemeMode.LIGHT -> false
                    com.board.ime.settings.ThemeMode.SYSTEM ->
                        com.board.ime.ui.KeyboardTheme.isSystemNight(this)
                }
                preferences.themeMode = if (darkNow) {
                    com.board.ime.settings.ThemeMode.LIGHT
                } else {
                    com.board.ime.settings.ThemeMode.DARK
                }
                showHint(if (darkNow) "已切换到浅色模式" else "已切换到深色模式")
            }
            MorePanel.Action.SETTINGS -> openSettings()
            // 尚未开发的功能：明确告知，不伪装成可用
            MorePanel.Action.TRANSLATE -> openTranslation()
            MorePanel.Action.VOICE -> onVoiceTool()
            MorePanel.Action.PHRASES -> openPhrases()
            MorePanel.Action.EMOJI -> panelController?.showEmoji()
            MorePanel.Action.TOGGLE_SCRIPT -> {
                preferences.traditionalOutput = !preferences.traditionalOutput
                showHint(if (preferences.traditionalOutput) "已切换到繁体字" else "已切换到简体字")
                refreshToolActiveStates()
            }
            MorePanel.Action.TOGGLE_MINIMAL -> {
                preferences.minimalMode = !preferences.minimalMode
                showHint(if (preferences.minimalMode) "简洁模式已开启" else "简洁模式已关闭")
                refreshToolActiveStates()
            }
            // CLOSE / CLIPBOARD / SWITCH_KEYBOARD 由 TopPanelController 内部处理
            MorePanel.Action.CLOSE, MorePanel.Action.CLIPBOARD, MorePanel.Action.SWITCH_KEYBOARD -> Unit
        }
    }

    /** 工具栏 / 更多里开关型工具（简繁、简洁）的开启态高亮 */
    private fun refreshToolActiveStates() {
        panelController?.toolActiveStates = mapOf(
            com.board.ime.ui.panel.ToolId.SCRIPT to preferences.traditionalOutput,
            com.board.ime.ui.panel.ToolId.MINIMAL to preferences.minimalMode,
        )
    }

    private fun notifyNotImplemented(name: String) {
        Toast.makeText(this, "$name 功能尚未开发", Toast.LENGTH_SHORT).show()
    }

    /** 打开剪贴板：同步一次系统剪贴板并开始观察 Room 数据 */
    private fun onClipboardOpened() {
        // 0) 打开面板时做一次轻量历史维护（过期清理），不阻塞列表显示
        maintainClipboardHistory()
        // 1) 立即抓一次系统剪贴板（listener 之前不在时也能补抓）
        //    pushToCloud=false：补抓只入库，**不能**因此上传，否则会把云端覆盖成自己的内容
        captureClipboard(pushToCloud = false)
        // 2) 后台自动 Pull 当前云端内容（不阻塞本地列表显示）
        syncEngine?.requestClipboardSync()
        observeClipboard(panelController?.searchQuery.orEmpty(), panelController?.isRemoteOnly == true)
    }

    /**
     * 收起键盘。
     *
     * 用 InputMethodService 自己的隐藏能力（`requestHideSelf`），
     * **不模拟返回键、不 finish Activity**：输入法与输入框的连接保持原样，
     * 组词内容不会被清掉，下次点回输入框仍然正常使用 Board。
     */
    private fun collapseKeyboard() {
        hidingForCollapse = true
        requestHideSelf(0)
    }

    private fun insertClipboardItem(item: ClipboardSummary) {
        // 组词中的话先按原样结束组词，插入内容不会覆盖拼音
        if (controller.hasComposition) {
            controller.commitCompositionAsIs()
        }
        // 完整内容可能在几十 MB 的文件里：后台读，读完回主线程上屏
        val generation = editorGeneration
        val editorInfo = currentInputEditorInfo
        serviceScope.launch {
            val content = clipboardRepository?.loadContent(item.id)
            mainHandler.post {
                // 读内容期间切了 App/输入框：绝不把内容上屏到错误编辑器
                if (generation != editorGeneration ||
                    currentInputEditorInfo?.packageName != editorInfo?.packageName ||
                    currentInputEditorInfo?.fieldId != editorInfo?.fieldId ||
                    currentInputConnection == null
                ) {
                    return@post
                }
                if (content.isNullOrEmpty()) {
                    Toast.makeText(
                        this@BoardInputMethodService,
                        "这条内容已不可读（文件可能已被清理）",
                        Toast.LENGTH_SHORT,
                    ).show()
                } else {
                    controller.commitText(content)
                }
            }
            clipboardRepository?.markUsed(item.id)
            // 用户点开/使用了这条 → 取消「未读」保护（Phase 1-F）
            clipboardRepository?.markRead(item.id)
        }
    }

    /** 用户查看了某条内容（点按 / 长按 / 预览）→ 取消未读保护，恢复正常 1 小时生命周期 */
    private fun markClipboardSeen(id: Long) {
        serviceScope.launch { clipboardRepository?.markRead(id) }
    }

    /**
     * 剪贴板历史维护（Phase 1-F）：删除超过 1 小时、非固定、非未读的普通条目。
     *
     * 触发时机：输入法启动 / 打开剪贴板面板 / 新条目插入后 / 后台周期任务。
     * 轻量：一条 SQL 判定，不做逐条扫描。
     */
    private fun maintainClipboardHistory() {
        serviceScope.launch {
            runCatching { clipboardRepository?.expireHistory(currentClipboardImageHash()) }
        }
    }

    /**
     * 用户**主动点击**预览里的下载图标 → 把当前 PNG 写入系统相册（`Pictures/Board`）。
     *
     * 这是用户明确发起的持久化行为；不点击时绝不写公共存储。
     */
    private fun saveClipboardImageToGallery(item: ClipboardSummary) {
        serviceScope.launch {
            val store = ClipboardRepository.imageStoreFor(this@BoardInputMethodService)
            val file = store.fileFor(item.contentHash)
            val saved = com.board.ime.clipboard.ClipboardImageExporter
                .saveToGallery(this@BoardInputMethodService, file, item.contentHash)
            mainHandler.post {
                // 面板**底部**瞬时提示（浮层，不改面板高度）；**只有真正写入成功才提示成功**
                panelController?.showClipboardMessage(
                    if (saved) "✓ 已下载到相册" else "× 下载失败",
                )
            }
        }
    }

    /** 「全文」按 id 取内容：IO 线程读，回主线程回调 */
    private fun loadClipboardContent(id: Long, onLoaded: (String?) -> Unit) {
        serviceScope.launch {
            val content = clipboardRepository?.loadContent(id)
            mainHandler.post { onLoaded(content) }
        }
    }

    /**
     * 图片缩略图：**从当前受控图片文件**按目标像素**降采样**解码（IO 线程），回主线程回调。
     *
     * - 不加载原图全尺寸 Bitmap；
     * - **不写任何磁盘缓存**（不生成缩略图文件）；
     * - 返回的 Bitmap 由面板负责回收（条目替换 / 面板离开窗口时）。
     */
    private fun loadClipboardThumbnail(
        item: ClipboardSummary,
        maxPx: Int,
        onLoaded: (android.graphics.Bitmap?) -> Unit,
    ) {
        serviceScope.launch {
            val bitmap = runCatching {
                // 按 contain 采样：超长图不会被整份解码（避免 OOM），尺寸与显示量级一致
                com.board.ime.clipboard.ClipboardImagePreviewDecoder
                    .decodeWithin(item.contentFilePath, maxPx, maxPx)
            }.getOrNull()
            mainHandler.post { onLoaded(bitmap) }
        }
    }

    private fun setClipboardPinned(item: ClipboardSummary, pinned: Boolean) {
        serviceScope.launch { clipboardRepository?.setPinned(item.id, pinned) }
    }

    private fun setClipboardFavorite(item: ClipboardSummary, favorite: Boolean) {
        serviceScope.launch { clipboardRepository?.setFavorite(item.id, favorite) }
    }

    private fun deleteClipboardItem(item: ClipboardSummary) {
        serviceScope.launch { clipboardRepository?.remove(item.id) }
    }

    /** 清空历史；默认保留固定 / 收藏，只有勾选后才一起删 */
    private fun clearClipboardHistory(includeProtected: Boolean) {
        serviceScope.launch {
            val removed = clipboardRepository?.clearHistory(includeProtected) ?: 0
            val message = if (includeProtected) {
                "已清空全部剪贴板历史（含固定 / 收藏）"
            } else {
                "已清空 $removed 条普通历史，固定 / 收藏保留"
            }
            mainHandler.post { Toast.makeText(this@BoardInputMethodService, message, Toast.LENGTH_SHORT).show() }
        }
    }

    private fun observeClipboard(query: String = "", remoteOnly: Boolean = false) {
        val repository = clipboardRepository ?: return
        clipboardObserver?.cancel()
        clipboardObserver = serviceScope.launch {
            repository.search(query, CLIPBOARD_LIMIT, remoteOnly).collect { items ->
                val counts = repository.counts()
                mainHandler.post { panelController?.submitClipboard(items, counts) }
            }
        }
    }

    private fun stopClipboardObservation() {
        clipboardObserver?.cancel()
        clipboardObserver = null
    }

    private fun registerClipboardListener() {
        val manager = getSystemService(ClipboardManager::class.java) ?: return
        clipboardManager = manager
        manager.addPrimaryClipChangedListener(clipboardListener)
    }

    /** 系统剪贴板里的文本（按住 v 下滑粘贴用）；没有文本时返回 null */
    private fun readClipboardText(): CharSequence? {
        val clip = runCatching { clipboardManager?.primaryClip }.getOrNull() ?: return null
        if (clip.itemCount == 0) return null
        return runCatching { clip.getItemAt(0).coerceToText(this) }.getOrNull()
    }

    /** 把系统剪贴板里的文本记录到 Room（按内容哈希去重、敏感内容不入库） */
    /** @param pushToCloud 打开面板时的补抓要传 false：只入库，不产生上传 */
    private fun captureClipboard(pushToCloud: Boolean = true) {
        val manager = clipboardManager ?: return
        val clip = runCatching { manager.primaryClip }.getOrNull() ?: return
        if (clip.itemCount == 0) return

        val systemSensitive = Build.VERSION.SDK_INT >= 33 &&
            clip.description?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true
        // Phase 1-E：图片**优先按 MIME 判定**，绝不把图片 URI 当普通文本处理
        val imageUri = clipImageUri(clip)
        if (imageUri != null) {
            captureClipboardImage(imageUri, pushToCloud && !systemSensitive)
            return
        }

        // ⚠️ **不 trim**：hash 必须与协议 / `applyRemote` 对齐（Board 自己写回的是**原样正文**）。
        // 这里一旦 trim，回调算出的 hash 就与 CLOUD 行不一致 → 找不到原条目 → 多一条 LOCAL。
        val text = runCatching { clip.getItemAt(0).coerceToText(this)?.toString() }
            .getOrNull()
            .orEmpty()
        if (text.isBlank()) return
        serviceScope.launch {
            val result = clipboardRepository?.capture(
                text,
                enqueuePush = pushToCloud,
                forceLocalOnly = systemSensitive,
            )
            if (result == ClipboardCaptureResult.SKIPPED_SENSITIVE) {
                mainHandler.post {
                    Toast.makeText(
                        this@BoardInputMethodService,
                        "疑似验证码 / 密码，按策略不写入剪贴板历史",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            } else if (result == ClipboardCaptureResult.INSERTED) {
                requestAutoSync()
                // 新条目插入后顺手做一次轻量过期维护
                maintainClipboardHistory()
            }
        }
    }

    // ------------------------------------------------------------ 图片剪贴板（Phase 1-E）

    /** autoSync=OFF 即「暂停」语义（不新增 paused 状态；只作用于图片路径） */
    private fun isAutoSyncOn(): Boolean =
        runCatching { syncEngine?.loadConfig()?.autoSync == true }.getOrDefault(false)

    /**
     * 剪贴板里若是图片，返回它的 URI。
     *
     * 判定顺序：`ClipDescription` 的 MIME 优先（`image` 开头），其次看各 item 的 URI MIME。
     */
    private fun clipImageUri(clip: ClipData): Uri? {
        val description = clip.description
        if (description != null) {
            for (i in 0 until description.mimeTypeCount) {
                if (com.board.ime.clipboard.ClipboardImageCodec.isImageMime(description.getMimeType(i))) {
                    return (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }.firstOrNull()
                }
            }
        }
        for (i in 0 until clip.itemCount) {
            val uri = clip.getItemAt(i).uri ?: continue
            val type = runCatching { contentResolver.getType(uri) }.getOrNull()
            if (com.board.ime.clipboard.ClipboardImageCodec.isImageMime(type)) return uri
        }
        return null
    }

    /**
     * 系统剪贴板图片 → 与 `ACTION_SEND` 分享入口**完全同一条**链路
     * （`ClipboardRepository.captureImageFromUri`），不存在第二套图片上传代码。
     *
     * autoSync=OFF 时作为暂停：**不 Capture、不上传**。
     */
    private fun captureClipboardImage(uri: Uri, pushToCloud: Boolean) {
        if (!isAutoSyncOn()) {
            com.board.ime.sync.SyncLog.event(
                com.board.ime.sync.SyncEvent.IGNORED_TYPE,
                "autoSync=OFF（暂停），不抓取剪贴板图片",
            )
            return
        }
        serviceScope.launch {
            val result = clipboardRepository?.captureImageFromUri(
                contentResolver,
                uri,
                enqueuePush = pushToCloud,
            )
            if (result == ClipboardCaptureResult.INSERTED) requestAutoSync()
        }
    }

    /**
     * 远端图片写进系统剪贴板。
     *
     * **先按本端重新编码算出本端 hash 并登记抑制**，再写剪贴板 ——
     * 否则系统回调会把它当本机复制再上传（回环）。跨平台 PNG 编码不同，所以不用远端 hash。
     */
    private fun applyRemoteImageToClipboard(hash: String) {
        if (!isAutoSyncOn()) {
            Log.w(TAG, "autoSync=OFF（暂停），不写图片剪贴板")
            return
        }
        val manager = clipboardManager ?: return
        serviceScope.launch {
            val store = ClipboardRepository.imageStoreFor(this@BoardInputMethodService)
            val file = store.fileFor(hash)
            if (!file.isFile) return@launch
            val processed = com.board.ime.clipboard.ClipboardImageCodec
                .processRaw(file.readBytes()) ?: return@launch
            clipboardRepository?.suppressCapture(processed.hash)
            val uri = runCatching {
                androidx.core.content.FileProvider.getUriForFile(
                    this@BoardInputMethodService,
                    "$packageName.fileprovider",
                    file,
                )
            }.getOrNull()
            if (uri == null) {
                Log.w(TAG, "图片 FileProvider URI 生成失败（authority / paths 配置？）")
                return@launch
            }
            // 关键：**显式声明 image/png**，不依赖 FileProvider 的 getType 一定返回非空。
            // 若 ClipDescription 没有 MIME，支持图片粘贴的 App 会用 hasMimeType("image/*")
            // 判定“剪贴板里没有图片”，于是长按粘贴什么都不出。
            val mime = contentResolver.getType(uri) ?: "image/png"
            val clip = ClipData(
                ClipDescription(CLIPBOARD_LABEL, arrayOf(mime)),
                ClipData.Item(uri),
            )
            val set = runCatching { manager.setPrimaryClip(clip) }
            if (set.isFailure) {
                // Android 10+ 后台写剪贴板可能被忽略；本地历史里仍然有这条
                Log.w(TAG, "写入图片剪贴板被拒绝（后台限制）：${set.exceptionOrNull()?.message}")
                return@launch
            }
            // 回读确认系统真的接受了这个 clip（只记元数据，绝不记图片内容）
            val back = runCatching { manager.primaryClip }.getOrNull()
            val backMime = back?.description?.let { d ->
                if (d.mimeTypeCount > 0) d.getMimeType(0) else null
            }
            Log.i(
                TAG,
                "图片剪贴板已写入 mime=$mime items=${back?.itemCount ?: 0} readbackMime=$backMime",
            )
        }
    }

    /** **当前系统剪贴板正在引用**的图片 hash（清理想保护它，避免用户稍后粘贴失败） */
    private fun currentClipboardImageHash(): String? {
        val clip = runCatching { clipboardManager?.primaryClip }.getOrNull() ?: return null
        for (i in 0 until clip.itemCount) {
            val path = clip.getItemAt(i).uri?.path ?: continue
            val name = path.substringAfterLast('/')
            if (name.endsWith(com.board.ime.clipboard.ClipboardImageStore.PNG_SUFFIX)) {
                return name.removeSuffix(com.board.ime.clipboard.ClipboardImageStore.PNG_SUFFIX)
            }
        }
        return null
    }

    // ------------------------------------------------------------ 同步

    /**
     * 起同步：注册「远端内容 → 系统剪贴板」的落点，并按需触发一次同步。
     *
     * 明确一点：这里的自动同步是**启动检查 + 复制后去抖上传 + WorkManager 周期兜底**，
     * 不是实时推送（实时留给后续的局域网方案）。
     */
    private fun startSync() {
        val engine: SyncEngine = SyncEngineHolder.get(this)
        syncEngine = engine
        val config = engine.loadConfig()
        SyncScheduler.applyAutoSync(this, config.autoSync)

        // 网络恢复 → 若上次剪贴板同步失败，自动重试（WorkManager 只是兜底，不做实时触发源）
        runCatching {
            if (networkCallback != null) return@runCatching
            val callback = object : android.net.ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) {
                    val engine = syncEngine ?: return
                    if (engine.status.value.clipboardState == ClipboardSyncState.FAILED) {
                        com.board.ime.sync.SyncLog.event(com.board.ime.sync.SyncEvent.RETRY, "网络恢复，自动重试剪贴板同步 retry=true")
                        engine.requestClipboardSync()
                    }
                }
            }
            networkCallback = callback
            getSystemService(android.net.ConnectivityManager::class.java)
                ?.registerDefaultNetworkCallback(callback)
        }.onFailure { Log.w(TAG, "注册网络回调失败：${it.message}") }

        serviceScope.launch {
            engine.applied.collect { content -> mainHandler.post { applyRemoteToClipboard(content) } }
        }

        // 图片落点：独立通道（不触碰文字链路）
        serviceScope.launch {
            engine.appliedImage.collect { hash -> mainHandler.post { applyRemoteImageToClipboard(hash) } }
        }
        // 图片生命周期：清理无引用且已过期的旧文件；**当前剪贴板引用的那张不删**
        serviceScope.launch {
            runCatching { clipboardRepository?.pruneImages(currentClipboardImageHash()) }
        }

        if (config.isConfigured && config.autoSync) {
            // 输入法启动时补一次剪贴板同步（trailing-edge 合并，绝不会丢）
            engine.requestClipboardSync()
        }
    }

    /** 复制了新内容后，去抖地推一次（配置了才会真的动网络） */
    private fun requestAutoSync() {
        val engine = syncEngine ?: return
        val config = engine.loadConfig()
        if (!config.isConfigured || !config.autoSync) return
        // 复制后：只走剪贴板独立通道，不等词库 / 学习词
        engine.requestClipboardSync()
    }

    /**
     * 远端拉下来的内容写进系统剪贴板。
     *
     * **先登记抑制窗口**，否则系统会回调 `OnPrimaryClipChangedListener`，
     * 又被当成「本机复制」上传一次 → WebDAV → 本地 → 回调 → 上传 的无限回环。
     */
    private fun applyRemoteToClipboard(content: String) {
        val manager = clipboardManager ?: return
        clipboardRepository?.suppressCapture(ClipboardHasher.hash(content))
        runCatching {
            manager.setPrimaryClip(ClipData.newPlainText(CLIPBOARD_LABEL, content))
        }.onFailure {
            // Android 10+ 后台写剪贴板可能被忽略；本地历史里仍然有这条，用户可以从面板插入
            Log.w(TAG, "写入系统剪贴板被拒绝（后台限制）：${it.message}")
        }
    }

    private fun openSettings() {
        runCatching {
            startActivity(
                Intent(this, BoardSettingsActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    /**
     * TopPanel 下面的区域怎么摆。TopPanel 自己永远是 56dp，不参与这里的变化：
     * - 只有键盘：工具栏 / 候选 / 更多
     * - 只有内容区：普通剪贴板（内容区高度 = 键盘高度，所以总高度不变）
     * - 内容区 + 键盘：剪贴板 / 表情搜索（内容区有高度上限，键盘照常在下面，可以打字）
     */
    private fun applyPanelLayout(mode: PanelLayoutMode) {
        val binding = binding ?: return
        val keyboardHeight = metrics?.keyboardHeightPx(binding.keyboardView.keyboardLayout.rowCount) ?: 0
        val theme = KeyboardTheme.from(
            this,
            preferences.themeMode,
            preferences.candidateTextSize,
            settingsRepository.geometry(currentKeyboardScope()),
            settingsRepository.appearance(),
            settingsRepository.palette,
        )

        // 分隔线始终保留：面板与下方内容（键盘 / 剪贴板）的分界在四种状态下一致
        binding.panelDivider.visibility = View.VISIBLE

        when (mode) {
            PanelLayoutMode.KEYBOARD_ONLY -> {
                binding.keyboardView.visibility = View.VISIBLE
                binding.clipboardPanel.visibility = View.GONE
                binding.translationPanel.visibility = View.GONE
                binding.phrasesPanel.visibility = View.GONE
                binding.emojiPanel.visibility = View.GONE
                binding.candidateGridPanel.visibility = View.GONE
                binding.clipboardPanel.layoutParams = binding.clipboardPanel.layoutParams.apply {
                    height = keyboardHeight
                }
            }

            PanelLayoutMode.CLIPBOARD_ONLY -> {
                binding.keyboardView.visibility = View.GONE
                binding.translationPanel.visibility = View.GONE
                binding.phrasesPanel.visibility = View.GONE
                binding.emojiPanel.visibility = View.GONE
                binding.candidateGridPanel.visibility = View.GONE
                binding.clipboardPanel.visibility = View.VISIBLE
                binding.clipboardPanel.layoutParams = binding.clipboardPanel.layoutParams.apply {
                    height = keyboardHeight
                }
            }

            PanelLayoutMode.CLIPBOARD_WITH_KEYBOARD -> {
                binding.keyboardView.visibility = View.VISIBLE
                binding.translationPanel.visibility = View.GONE
                binding.phrasesPanel.visibility = View.GONE
                binding.emojiPanel.visibility = View.GONE
                binding.candidateGridPanel.visibility = View.GONE
                binding.clipboardPanel.visibility = View.VISIBLE
                binding.clipboardPanel.layoutParams = binding.clipboardPanel.layoutParams.apply {
                    height = theme.clipboardSearchMaxHeight
                }
            }

            PanelLayoutMode.TRANSLATION_ONLY -> {
                // 内容区占键盘的位置：总高度与其它状态完全一致，键盘不会跳
                binding.keyboardView.visibility = View.GONE
                binding.clipboardPanel.visibility = View.GONE
                binding.phrasesPanel.visibility = View.GONE
                binding.emojiPanel.visibility = View.GONE
                binding.candidateGridPanel.visibility = View.GONE
                binding.translationPanel.visibility = View.VISIBLE
                binding.translationPanel.layoutParams = binding.translationPanel.layoutParams.apply {
                    height = keyboardHeight
                }
            }

            PanelLayoutMode.PHRASES_ONLY -> {
                binding.keyboardView.visibility = View.GONE
                binding.clipboardPanel.visibility = View.GONE
                binding.translationPanel.visibility = View.GONE
                binding.emojiPanel.visibility = View.GONE
                binding.candidateGridPanel.visibility = View.GONE
                binding.phrasesPanel.visibility = View.VISIBLE
                binding.phrasesPanel.layoutParams = binding.phrasesPanel.layoutParams.apply {
                    height = keyboardHeight
                }
            }

            PanelLayoutMode.EMOJI_ONLY -> {
                // 表情面板占键盘位置：与剪贴板 / 常用语一样，总高度不变
                binding.keyboardView.visibility = View.GONE
                binding.clipboardPanel.visibility = View.GONE
                binding.translationPanel.visibility = View.GONE
                binding.phrasesPanel.visibility = View.GONE
                binding.candidateGridPanel.visibility = View.GONE
                binding.emojiPanel.visibility = View.VISIBLE
                binding.emojiPanel.layoutParams = binding.emojiPanel.layoutParams.apply {
                    height = keyboardHeight
                }
            }

            PanelLayoutMode.EMOJI_WITH_KEYBOARD -> {
                // 表情搜索：结果区在上（有高度上限），键盘留在下面可以打拼音 / 英文
                binding.keyboardView.visibility = View.VISIBLE
                binding.clipboardPanel.visibility = View.GONE
                binding.translationPanel.visibility = View.GONE
                binding.phrasesPanel.visibility = View.GONE
                binding.candidateGridPanel.visibility = View.GONE
                binding.emojiPanel.visibility = View.VISIBLE
                binding.emojiPanel.layoutParams = binding.emojiPanel.layoutParams.apply {
                    height = theme.clipboardSearchMaxHeight
                }
            }

            PanelLayoutMode.CANDIDATES_ONLY -> {
                // 候选全部展开：网格占键盘位置，总高度与其它状态完全一致
                binding.keyboardView.visibility = View.GONE
                binding.clipboardPanel.visibility = View.GONE
                binding.translationPanel.visibility = View.GONE
                binding.phrasesPanel.visibility = View.GONE
                binding.emojiPanel.visibility = View.GONE
                binding.candidateGridPanel.visibility = View.VISIBLE
                binding.candidateGridPanel.layoutParams = binding.candidateGridPanel.layoutParams.apply {
                    height = keyboardHeight
                }
            }
        }
    }

    /** 剪贴板里的返回键：先退临时视图 / 搜索，最后才交给系统关输入法 */
    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent?): Boolean {
        if (keyCode == android.view.KeyEvent.KEYCODE_BACK) {
            val panel = panelController
            if (panel != null && panel.currentState == TopPanelState.CLIPBOARD) {
                panel.handleClipboardBack()
                return true
            }
            // 候选展开态：返回键先收起，不关闭键盘
            if (panel != null && panel.currentState == TopPanelState.CANDIDATES_EXPANDED) {
                panel.collapseCandidates()
                return true
            }
            // 表情面板：搜索中先退出搜索，再关闭面板
            if (panel != null && panel.currentState == TopPanelState.EMOJI) {
                panel.handleEmojiBack()
                return true
            }
            // v + 空格 快捷面板：返回键只收起面板
            if (panel != null && panel.currentState == TopPanelState.TOOLBOX) {
                panel.closeToolbox()
                return true
            }
        }
        // 回车 = 上屏译文：翻译面板打开时替换输入框；译模式下替换当前行
        if (keyCode == android.view.KeyEvent.KEYCODE_ENTER || keyCode == android.view.KeyEvent.KEYCODE_NUMPAD_ENTER) {
            val panel = panelController
            if (panel != null && panel.currentState == TopPanelState.TRANSLATION) {
                val session = translationSession()
                if (session.hasResult()) {
                    session.replaceInput()
                    return true
                }
            } else if (translateMode && commitLiveTranslationIfFresh()) {
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    // ------------------------------------------------------------ 引擎

    private fun buildController(kind: EngineKind, letterMode: InputMode) {
        val newEngine: InputEngine = when (kind) {
            EngineKind.RIME -> RimeEngine()
            EngineKind.BASIC -> BasicEngine(letterMode)
        }
        rimeEngine = newEngine as? RimeEngine
        // 开发者模式：候选调试快照落盘，设置→日志详情可看（只记当前组词候选）
        rimeEngine?.onCandidateDebug = { snapshot ->
            if (preferences.developerMode) {
                runCatching {
                    java.io.File(filesDir, CANDIDATE_DEBUG_FILE).writeText(snapshot)
                }
            }
        }
        controller.onStateChanged = null
        engine = newEngine
        controller = InputController(newEngine, letterMode, preferences.keyboardKind).also {
            it.onStateChanged = {
                refreshInputView()
                // 注入译文本身也会触发状态变化：不在注入过程中再排一次翻译
                if (!injectingLiveTranslation) scheduleLiveTranslation()
            }
            it.onHint = { message -> showHint(message) }
            it.clipboardText = { readClipboardText() }
            it.emojiSuggest = { text ->
                emojiRepository?.recommend(text, 1)?.firstOrNull()?.let { suggestion ->
                    InputController.EmojiCandidate(
                        emoji = suggestion.emoji,
                        display = suggestion.display,
                        commit = suggestion.commit,
                    )
                }
            }
            it.onEmojiCommitted = { emoji -> emojiRepository?.recordRecent(emoji) }
            // 只打一个 v 再按空格：打开快捷面板
            it.onVSpaceToolbox = { panelController?.showToolbox() }
            // 九键底部行的语音键：与工具栏「语音」走同一条入口
            it.onVoice = { onVoiceTool() }
            // 中英文自动空格（默认关闭，字母 / 数字分别开关）
            it.autoSpace = {
                AutoSpaceConfig(
                    letters = preferences.autoSpaceLetters,
                    digits = preferences.autoSpaceDigits,
                )
            }
            // iOS 式英文习惯：双击空格 = 句号（默认开）/ 句首自动大写（默认开）/ 符号输完回字母层（默认关）
            it.doubleSpacePeriod = { preferences.doubleSpacePeriod }
            it.autoCapitalize = { preferences.autoCapitalizeSentences }
            it.symbolAutoReturn = { preferences.symbolAutoReturn }
            // 日期 / 时间 / 星期 + v 表达式（计算器 / 大写金额），纯本地计算
            it.smartSuggest = { raw ->
                (SmartInput.suggestions(raw) + SmartInput.expression(raw)).map { suggestion ->
                    InputController.SmartCandidate(suggestion.display, suggestion.commit)
                }
            }
            // 含换行的自定义词（长句 / 多行地址）：Rime 词表放不下，这里直接给候选
            it.customSuggest = { raw ->
                multilineCustomWords?.match(raw).orEmpty().map { word ->
                    InputController.SmartCandidate(
                        display = customWordDisplay(word.word),
                        commit = word.word,
                    )
                }
            }
            // 学习词使用时间：每次上屏记一次，供 60 天清理扫描
            it.onWordCommitted = { text -> if (isLearnedWordText(text)) learnedDecay.record(text) }
            // 联想词：内置搭配种子（assets）+ 本地个人词频（filesDir 的 TSV），全程离线
            it.associationEnabled = { preferences.associationEnabled }
            it.segmentSelectionSupported = {
                preferences.shuangpin == com.board.ime.engine.rime.ShuangpinScheme.OFF
            }
            it.associationStore = AssociationStore(
                java.io.File(filesDir, "association_personal.tsv"),
                AssociationStore.parseSeeds(
                    runCatching {
                        assets.open("association_seeds.tsv").bufferedReader().readText()
                    }.getOrDefault(""),
                ),
            )
            // 符号键盘「最近使用」：点过的符号置顶到符号页第一行
            it.onSymbolCommitted = { symbol -> preferences.recordRecentSymbol(symbol) }
            it.recentSymbolsProvider = { preferences.recentSymbols }
        }
        appliedEngineKind = kind
    }

    /**
     * 当前键盘种类对应的字母层默认语言：
     * 日语键盘 → 日语；九键 → 中文；全键盘 → 用户偏好（中 / 英）。
     */
    private fun initialLetterMode(): InputMode =
        letterModeFor(preferences.keyboardKind, preferences.mode)

    /** 把「保存的语言」归一化到「当前键盘种类允许的语言」。 */
    private fun letterModeFor(kind: KeyboardKind, saved: InputMode): InputMode = when (kind) {
        KeyboardKind.JAPANESE ->
            if (saved == InputMode.ENGLISH) InputMode.ENGLISH else InputMode.JAPANESE

        KeyboardKind.T9 ->
            if (saved == InputMode.ENGLISH) InputMode.ENGLISH else InputMode.CHINESE

        KeyboardKind.QWERTY ->
            if (saved == InputMode.JAPANESE) InputMode.CHINESE else saved
    }

    /** 当前键盘种类对应的 Rime 方案 id */
    private fun schemaFor(kind: KeyboardKind): String = when (kind) {
        KeyboardKind.QWERTY -> preferences.shuangpin.schemaId
        KeyboardKind.T9 -> RimeRuntime.T9_SCHEMA
        KeyboardKind.JAPANESE -> RimeRuntime.JP_SCHEMA
    }

    private fun ensureEngineKind() {
        val desired = preferences.engineKind
        if (appliedEngineKind == desired) return
        buildController(desired, initialLetterMode())
        if (desired == EngineKind.RIME) {
            prepareRimeIfNeeded()
        }
    }

    private fun prepareRimeIfNeeded() {
        if (rimePrepareStarted || preferences.engineKind != EngineKind.RIME) return
        rimePrepareStarted = true
        serviceScope.launch {
            val installed = RimeRuntime.initialize(
                this@BoardInputMethodService,
                BuildConfig.VERSION_NAME,
            )
            // 先按设置生成方案文件（影子 schema / 模糊音 / 双拼 / 繁体），再部署
            runCatching { dictionaryRepository.syncRimeSchemaConfig() }
            appliedRimeOptions = dictionaryRepository.currentSchemaOptions()
            val deployed = installed && RimeRuntime.deploy(fullCheck = RimeRuntime.dataWasReinstalled)
            val opened = deployed && RimeRuntime.openSession(schemaFor(preferences.keyboardKind))
            if (!opened) {
                // 初始化失败不锁死：下次打开键盘可重试
                rimePrepareStarted = false
            }
            mainHandler.post {
                if (opened) {
                    Log.i(
                        TAG,
                        "Rime 就绪：librime=${RimeRuntime.librimeVersion} schema=${RimeRuntime.currentSchema()}",
                    )
                } else {
                    Log.w(TAG, "Rime 未就绪：${RimeRuntime.lastError}")
                }
                refreshInputView()
            }
        }.invokeOnCompletion { cause ->
            if (cause != null) rimePrepareStarted = false
        }
    }

    private fun persistLetterMode() {
        if (preferences.mode != controller.letterMode) {
            preferences.mode = controller.letterMode
        }
    }

    /** 工具栏「切换键盘」：全键盘 → 九键 → 日语 循环，持久化并切换 Rime 方案 */
    private fun onSwitchKeyboard() {
        val next = preferences.keyboardKind.next()
        preferences.keyboardKind = next
        controller.applyKeyboardKind(next)
        // 同步语言偏好：日语键盘记「日」、九键记「中」、全键盘保留用户上次的语言
        persistLetterMode()
        switchRimeSchemaIfReady(next)
        refreshInputView()
    }

    /** 键盘种类变化后，Rime 已就绪时切换方案 */
    private fun switchRimeSchemaIfReady(kind: KeyboardKind) {
        if (!rimePrepareStarted || preferences.engineKind != EngineKind.RIME) return
        val schema = schemaFor(kind)
        if (RimeRuntime.currentSchema() == schema) return

        // 快速路径：board_t9 / board_jp 首次部署时已编译，直接在当前会话里 select_schema，
        // 毫秒级、同步完成 —— 保证「切到九键后立刻按键」也走九键方案，而不是旧的全拼方案
        // 把数字当普通字符上屏。
        if (RimeRuntime.isReady && RimeRuntime.selectSchema(schema)) {
            Log.i(TAG, "切换键盘方案 $schema（快速）")
            return
        }

        // 慢速兜底：方案尚未部署（例如首次切换到该键盘）时，后台重新部署 + 重开会话
        serviceScope.launch {
            runCatching { dictionaryRepository.syncRimeSchemaConfig() }
            if (!RimeRuntime.isReady) return@launch
            val switched = RimeRuntime.applySchemaChange(schema)
            Log.i(TAG, "切换键盘方案 $schema（部署） = $switched")
            mainHandler.post { refreshInputView() }
        }
    }

    // ------------------------------------------------------------ 视图刷新

    private fun refreshInputView() {
        val binding = binding ?: return
        binding.keyboardView.keyboardLayout = controller.currentLayout
        binding.keyboardView.keyboardMode = controller.mode
        binding.keyboardView.letterLanguage = controller.letterMode
        binding.keyboardView.languageIsJapanese = controller.keyboardKind == KeyboardKind.JAPANESE
        binding.keyboardView.setShiftState(active = controller.shiftActive, locked = controller.capsLock)
        // 回车键按 EditorInfo 显示动作标签（发送 / 搜索 / 前往…），有标签时画强调色胶囊（iOS 行为）
        binding.keyboardView.enterLabel = controller.editorInfo?.let { info ->
            InputController.enterActionLabel(info.imeOptions, info.actionLabel)
        }

        // P3 Stage 1：候选进入 UI 前按开关附加本地英文释义。
        // 纯内存 Map 查询、不联网、不访问数据库；不改顺序 / 下标 / 上屏。
        val candidates = if (preferences.candidateEnglishGlossEnabled) {
            controller.candidates.withEnglishGloss()
        } else {
            controller.candidates
        }
        panelController?.updateInput(
            candidates = candidates,
            mode = controller.mode,
            composing = controller.composing,
            statusText = rimeStatusText(),
            segmentChips = controller.segmentChips,
        )
    }

    /** 面板本身不再显示输入状态，这里只把「引擎暂时不可用」这类真实状态传下去 */
    private fun rimeStatusText(): String? {
        if (controller.mode != InputMode.CHINESE && controller.mode != InputMode.JAPANESE) return null
        if (appliedEngineKind != EngineKind.RIME) return null
        return RimeRuntime.statusText()
    }

    private fun applyTheme() {
        refreshToolActiveStates()
        val scope = currentKeyboardScope()
        // 关键防线：外观 / 尺寸出任何问题都只能影响「好不好看」，
        // **绝不允许影响「键盘能不能出来」**。所以这里整体兜底并回退默认外观。
        val resolved = runCatching {
            val geometry = settingsRepository.geometry(scope)
            val appearance = settingsRepository.appearance()
            Log.i(
                TAG,
                "外观/尺寸应用 scope=$scope height=${geometry.heightFactor} " +
                    "gap=${geometry.keyGapDp} keyRadius=${geometry.keyCornerRadiusDp} " +
                    "fn=${geometry.functionKeyWidthRatio} colors=${appearance.colors.size} " +
                    "radii=${appearance.radii.size} binding=${binding != null}",
            )
            KeyboardTheme.from(
                this,
                preferences.themeMode,
                preferences.candidateTextSize,
                geometry,
                appearance,
                settingsRepository.palette,
            )
        }.getOrElse { throwable ->
            Log.e(TAG, "外观/尺寸参数有问题，已回退到默认外观：${throwable.message}", throwable)
            runCatching {
                KeyboardTheme.from(this, preferences.themeMode, preferences.candidateTextSize)
            }.getOrElse { inner ->
                Log.e(TAG, "默认外观也解析失败，回退浅色标准外观：${inner.message}", inner)
                KeyboardTheme.from(this, ThemeMode.LIGHT, CandidateTextSize.STANDARD)
            }
        }
        val binding = binding ?: return

        // 键盘背景 / 工具栏背景 / 候选栏背景已合并为整体，彻底去掉面板与键盘之间的分界线
        binding.panelDivider.setBackgroundColor(Color.TRANSPARENT)
        binding.panelDivider.layoutParams = binding.panelDivider.layoutParams?.apply {
            height = 0
        }
        binding.keyboardView.applyTheme(resolved)
        panelController?.minimalMode = preferences.minimalMode
        panelController?.applyTheme(resolved)

        // 毛玻璃：把「键盘背景不透明度 + 模糊强度」同步到输入法窗口
        applyWindowBlur(settingsRepository.appearance())

        applyLayoutMetrics(resolved, scope)
        refreshInputView()
    }

    /**
     * 把「毛玻璃」参数应用到输入法窗口。
     *
     * 输入法窗口本身是 translucent 的（Theme.Board.Ime），键盘外框的半透明背景
     * 已经能透出背后的 App；这里再用 Android 12+ 的 `FLAG_BLUR_BEHIND` 把背后内容
     * 模糊掉，形成真正的毛玻璃。低版本没有窗口模糊能力，退化为纯半透明。
     */
    private fun applyWindowBlur(appearance: com.board.ime.settings.AppearanceConfig) {
        val targetWindow = window?.window ?: return
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S) return

        val density = resources.displayMetrics.density
        val maxRadius = (MAX_BLUR_RADIUS_DP * density).toInt()
        val radius = (appearance.effectiveBlurStrength * maxRadius).toInt()
        runCatching {
            targetWindow.setBackgroundBlurRadius(radius)
            if (radius > 0) {
                targetWindow.addFlags(android.view.WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
            } else {
                targetWindow.clearFlags(android.view.WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
            }
        }.onFailure { throwable ->
            Log.w(TAG, "应用毛玻璃失败（可能是不支持的窗口类型）：${throwable.message}")
        }
    }

    /**
     * 竖屏铺满宽度；横屏 / 大屏使用悬浮布局。
     * 尺寸全部由 [KeyboardLayoutCalculator] 算出来，View 与布局里没有硬编码尺寸。
     */
    private fun applyLayoutMetrics(theme: KeyboardTheme, scope: KeyboardScope) {
        val binding = binding ?: return
        val floating = scope == KeyboardScope.FLOATING ||
            scope == KeyboardScope.LANDSCAPE
        val config = KeyboardLayoutCalculator.configFor(
            context = this,
            floating = floating,
            geometry = settingsRepository.geometry(scope),
            keyboardLift = true,
        )
        val display = resources.displayMetrics

        val resolved = KeyboardLayoutCalculator.metrics(
            config = config,
            screenWidthPx = display.widthPixels,
            screenHeightPx = display.heightPixels,
            density = display.density,
            rowCount = binding.keyboardView.keyboardLayout.rowCount,
        )
        // 外观页的「按键圆角」是全局覆盖；没设置时沿用键盘页按作用域算出的值
        val appearanceRadii = settingsRepository.appearance().radii
        val keyRadiusOverride = appearanceRadii[
            com.board.ime.settings.AppearanceRadius.KEY
        ]?.let { raw ->
            raw.coerceIn(
                com.board.ime.settings.AppearanceRadius.KEY.minDp,
                com.board.ime.settings.AppearanceRadius.KEY.maxDp,
            ) * display.density
        }
        val themedMetrics = if (keyRadiusOverride != null) {
            resolved.copy(cornerRadiusPx = keyRadiusOverride)
        } else {
            resolved
        }
        metrics = themedMetrics
        binding.keyboardView.applyMetrics(themedMetrics)

        val floatParams = binding.keyboardFloat.layoutParams as FrameLayout.LayoutParams
        if (resolved.floating) {
            floatParams.width = resolved.widthPx
            floatParams.height = FrameLayout.LayoutParams.WRAP_CONTENT
            floatParams.gravity = Gravity.BOTTOM or
                if (resolved.alignEnd) Gravity.END else Gravity.CENTER_HORIZONTAL
            val margin = resolved.edgeMarginPx
            floatParams.setMargins(margin, margin, margin, margin)
            binding.keyboardFloat.background = floatingCard(theme, theme.radiusLarge)
            binding.keyboardFloat.foreground = trayOverlay(theme, theme.radiusLarge, docked = false)
            // 悬浮键盘是独立玻璃卡片：给一层真实阴影与底板区分（停靠模式保持无阴影）
            binding.keyboardFloat.elevation = 24f * resources.displayMetrics.density
            binding.keyboardRoot.setBackgroundColor(Color.TRANSPARENT)
            window?.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        } else {
            floatParams.width = FrameLayout.LayoutParams.MATCH_PARENT
            floatParams.height = FrameLayout.LayoutParams.WRAP_CONTENT
            floatParams.gravity = Gravity.NO_GRAVITY
            floatParams.setMargins(0, 0, 0, 0)
            binding.keyboardFloat.elevation = 0f
            // 铺满屏底：只圆上面两个角（「键盘圆角」），下面贴边保持直角
            applyDockedCard(binding.keyboardFloat, theme)
            binding.keyboardRoot.setBackgroundColor(Color.TRANSPARENT)
        }
        binding.keyboardFloat.layoutParams = floatParams
        // 重新算尺寸后，按当前面板状态重排「键盘 / 剪贴板内容区」
        panelController?.let { applyPanelLayout(currentPanelLayoutMode(it)) }
    }

    /**
     * 停靠键盘的圆角外框。
     *
     * 子 View（工具栏 / 候选栏 / 键盘）都是不透明矩形，必须用裁剪
     * 才能让外圈圆角露出来；[GradientDrawable] 的 outline 只支持四角相同，
     * 所以这里用凸路径 outline 只圆上面两角。
     */
    private fun applyDockedCard(view: View, theme: KeyboardTheme) {
        // 停靠顶角用苹果连续圆角（TrayOutline）：名义半径沿用 radiusLarge，
        // 曲线从距角点 1.6r 处离开直边、曲率渐变，不再是普通圆弧的突跳拐点
        val radius = theme.radiusLarge
        view.background = KeyboardTrayDrawable(
            surfaceColor = theme.keyboardBackground,
            isDark = theme.isDark,
            radiusPx = radius,
            density = resources.displayMetrics.density,
            docked = true,
        )
        view.foreground = trayOverlay(theme, radius, docked = true)
        view.clipToOutline = true
        view.outlineProvider = object : android.view.ViewOutlineProvider() {
            private val path = android.graphics.Path()
            override fun getOutline(v: View, outline: android.graphics.Outline) {
                path.reset()
                com.board.ime.ui.TrayOutline.addTrayPath(
                    path, 0f, 0f, v.width.toFloat(), v.height.toFloat(), radius, docked = true,
                )
                outline.setConvexPath(path)
            }
        }
        view.invalidateOutline()
    }

    /** 当前面板状态对应的「键盘 / 内容区」布局（[applyPanelLayout] 与尺寸重算共用同一处判断） */
    private fun currentPanelLayoutMode(panel: TopPanelController): PanelLayoutMode = when {
        panel.currentState == TopPanelState.TRANSLATION -> PanelLayoutMode.TRANSLATION_ONLY
        panel.currentState == TopPanelState.PHRASES -> PanelLayoutMode.PHRASES_ONLY
        panel.currentState == TopPanelState.EMOJI ->
            if (panel.isEmojiSearching) PanelLayoutMode.EMOJI_WITH_KEYBOARD else PanelLayoutMode.EMOJI_ONLY
        panel.currentState == TopPanelState.CANDIDATES_EXPANDED -> PanelLayoutMode.CANDIDATES_ONLY
        panel.currentState != TopPanelState.CLIPBOARD -> PanelLayoutMode.KEYBOARD_ONLY
        panel.isSearching -> PanelLayoutMode.CLIPBOARD_WITH_KEYBOARD
        else -> PanelLayoutMode.CLIPBOARD_ONLY
    }

    private fun floatingCard(theme: KeyboardTheme, radius: Float) = KeyboardTrayDrawable(
        surfaceColor = theme.keyboardBackground,
        isDark = theme.isDark,
        radiusPx = radius,
        density = resources.displayMetrics.density,
        docked = false,
    )

    private fun trayOverlay(theme: KeyboardTheme, radius: Float, docked: Boolean) =
        KeyboardTrayOverlayDrawable(
            surfaceColor = theme.keyboardBackground,
            isDark = theme.isDark,
            radiusPx = radius,
            density = resources.displayMetrics.density,
            docked = docked,
        )

    private fun applyPreferences() {
        ensureEngineKind()
        controller.setLetterMode(letterModeFor(preferences.keyboardKind, preferences.mode))
        applyTheme()
        syncRimeOptionsIfChanged()
        // 音效开关 / 音量 / 风格变化立即生效（不必重启输入法）
        KeyboardSoundManager.configure(preferences.soundEnabled, preferences.soundVolume)
        KeyboardSoundManager.setStyle(KeyboardSoundManager.SoundStyle.fromName(preferences.soundStyle))
    }

    /**
     * 模糊音 / 繁体 / 双拼变更：重写方案文件 → 重新部署 → 切换方案。
     *
     * 只在 Rime 已经启动过、且配置真的变化时才做；部署在后台线程，不阻塞按键。
     */
    private fun syncRimeOptionsIfChanged() {
        if (!rimePrepareStarted) return
        val desired = dictionaryRepository.currentSchemaOptions()
        if (desired == appliedRimeOptions) return
        appliedRimeOptions = desired
        serviceScope.launch {
            Log.i(
                TAG,
                "Rime 设置变化：双拼=${desired.shuangpin.label} 繁体=${desired.traditional} " +
                    "分组=${desired.fuzzyGroups.size}",
            )
            runCatching { dictionaryRepository.syncRimeSchemaConfig() }
            if (!RimeRuntime.isReady) return@launch
            // 按「当前键盘种类」重新选中方案：改双拼只影响全键盘，日语 / 九键仍各用各的方案
            val schema = schemaFor(preferences.keyboardKind)
            val switched = RimeRuntime.applySchemaChange(schema)
            Log.i(TAG, "Rime 方案切换 $schema = $switched")
            mainHandler.post { refreshInputView() }
        }
    }

    private fun playKeyFeedback(key: KeySpec) {
        // 语音录制期间不播放按键点击音效（长按空格录音时键盘按键不应出声）
        val voiceState = voiceSession?.currentState
        val recording = voiceState == VoiceState.LISTENING || voiceState == VoiceState.PROCESSING
        if (recording) return
        KeyboardSoundManager.play(soundTypeFor(key))
        if (preferences.vibrateEnabled) {
            binding?.keyboardView?.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        }
    }

    /** 按键类型 → 音效类别（普通键 / 空格 / 删除 / 回车略有区别） */
    private fun soundTypeFor(key: KeySpec): KeyboardSoundManager.SoundType = when (key.type) {
        KeyType.SPACE -> KeyboardSoundManager.SoundType.SPACE
        KeyType.BACKSPACE -> KeyboardSoundManager.SoundType.DELETE
        KeyType.ENTER, KeyType.ENTER_NEWLINE -> KeyboardSoundManager.SoundType.ENTER
        else -> KeyboardSoundManager.SoundType.KEY
    }

    /** 首次启动清理旧的英文种子词，并登记本机设备 */
    private fun bootstrapDatabase() {
        serviceScope.launch {
            runCatching {
                val database = BoardDatabase.get(this@BoardInputMethodService)
                dictionaryRepository.removeLegacySeededWords()
                // 历史遗留：把「大词库逐条进 Room」的旧数据搬成词库数据源（幂等）
                runCatching { dictionaryRepository.migrateLegacyImportedEntries() }
                    .getOrNull()
                    ?.let { report ->
                        Log.i(
                            TAG,
                            "词库迁移：${report.movedEntries} 行 → ${report.fileName} " +
                                "（${report.rowsBefore} → ${report.rowsAfter} 行）",
                        )
                    }
                // 旧版长期保留 .dict.yaml / 裸 .dict.txt → 迁移成 <sha256>.dict.yaml.gz（校验通过才删原文件）
                runCatching { dictionaryRepository.migrateToCompressedStore() }
                    .getOrNull()
                    ?.let { report ->
                        Log.i(
                            TAG,
                            "词库压缩迁移：迁移 ${report.migrated}，已压缩 ${report.alreadyCompressed}，" +
                                "失败 ${report.failed}，清理旧文件 ${report.removedLegacyFiles}",
                        )
                    }
                val merged = clipboardRepository?.dedupeExisting() ?: 0
                if (merged > 0) {
                    Log.i(TAG, "剪贴板历史去重：处理 $merged 条")
                }
                DeviceRepository(database.deviceDao()).registerCurrentDevice(this@BoardInputMethodService)
            }
        }
    }

    /** 屏蔽词由 Board 在候选层过滤，每次进入输入框时同步一次 */
    private fun refreshBlockedWords() {
        serviceScope.launch {
            val blocked = runCatching { dictionaryRepository.blockedWords() }.getOrDefault(emptySet())
            mainHandler.post { rimeEngine?.blockedWords = blocked }
        }
    }

    /**
     * 纯数字自定义编码：与 [refreshBlockedWords] 同一时机刷新一次，注入内存映射。
     *
     * 按键路径只查这份内存映射，不访问数据库；前缀 / 部分匹配不会命中。
     */
    private fun refreshNumericCustomPhrases() {
        serviceScope.launch {
            val phrases = runCatching { dictionaryRepository.numericCustomPhrases() }
                .getOrDefault(emptyMap())
            mainHandler.post { rimeEngine?.setNumericCustomPhrases(phrases) }
        }
    }

    /** 换行自定义词：进入输入框 / 词库变化时重建匹配表（不查库、不联网） */
    private fun refreshMultilineCustomWords() {
        serviceScope.launch {
            val words = runCatching { dictionaryRepository.multilineCustomWords() }
                .getOrDefault(emptyList())
            val index = com.board.ime.dictionary.CustomWordIndex(words)
            mainHandler.post { multilineCustomWords = index }
        }
    }

    /** 候选栏只放一行：换行词条显示首行，完整内容由上屏提交 */
    private fun customWordDisplay(word: String): String {
        val first = word.lineSequence().first().trim()
        return if (first.length > CUSTOM_WORD_DISPLAY_MAX) {
            first.take(CUSTOM_WORD_DISPLAY_MAX) + "…"
        } else {
            first
        }
    }

    /** 学习词只记汉字词；整句、标点、英文不进入使用时间表 */
    private fun isLearnedWordText(text: String): Boolean =
        text.length in 1..LEARNED_WORD_MAX_LENGTH && text.all { it in '\u4e00'..'\u9fff' }

    /**
     * 学习词淡出：每天最多扫一次。
     *
     * 60 天没用的词从 librime 用户词典删除（负数 = 墓碑），学习加成随之消失；
     * 候选排序不再做 Board 层二次降级，衰减交给 librime 动态权重。
     * 词库本身的词还在，重新选一次会重新学习。Rime 没就绪时这次不扫，下次输入框再试。
     */
    private fun sweepLearnedDecay() {
        if (!rimePrepareStarted || preferences.engineKind != EngineKind.RIME) return
        serviceScope.launch {
            val now = System.currentTimeMillis()
            if (!learnedDecay.isSweepDue(now)) return@launch
            val expired = learnedDecay.expiredWords(now)
            if (expired.isEmpty()) {
                learnedDecay.markSwept(now)
                return@launch
            }
            val dir = com.board.ime.engine.rime.RimeRuntime.userDataDir() ?: return@launch
            val export = java.io.File(dir, DECAY_EXPORT_FILE)
            val exported = runCatching {
                com.board.ime.engine.rime.RimeRuntime.exportUserDict(export)
            }.getOrDefault(-1)
            if (exported < 0) {
                export.delete()
                return@launch
            }
            val text = runCatching { export.readText() }.getOrDefault("")
            export.delete()
            val lines = text.lineSequence()
                .map { it.split('\t') }
                .filter { it.size >= 2 && it[0].trim().isNotEmpty() }
                .toList()
            val removable = lines.filter { it[0].trim() in expired }
            if (removable.isEmpty()) {
                // 用户词典里已经没有这些词：只丢掉过期的使用时间
                learnedDecay.forget(expired)
                learnedDecay.markSwept(now)
                return@launch
            }
            val tombstone = java.io.File(dir, DECAY_TOMBSTONE_FILE)
            tombstone.writeText(
                removable.joinToString(separator = "\n", postfix = "\n") { columns ->
                    "${columns[0].trim()}\t${columns[1].trim()}\t-1"
                },
            )
            val imported = runCatching {
                com.board.ime.engine.rime.RimeRuntime.importUserDict(tombstone)
            }.getOrDefault(-1)
            tombstone.delete()
            if (imported < 0) return@launch
            learnedDecay.forget(removable.map { it[0].trim() })
            learnedDecay.markSwept(now)
            Log.i(TAG, "学习词淡出：${removable.size} 个词 ${LearnedWordDecay.FORGET_AFTER_DAYS} 天未用，已移除学习加成")
            dictionaryRepository.refreshLearnedFromRime()
        }
    }

    /**
     * 调试 / 自测入口（只给开发者模式用）。
     *
     * 剪贴板与「上屏」的容量测试必须走 Board 自己真实的
     * `InputConnection`，而 adb 没有办法触发这条路径，所以留一个进程内的钩子：
     * 设置页在开发者模式下调用 [debugCommitText]。
     */
    fun debugCommitText(text: String): Boolean = controller.commitText(text)

    fun debugHasConnection(): Boolean = controller.inputConnection != null

    companion object {
        const val TAG = "BoardIME"
        const val CLIPBOARD_LIMIT = 60
        /** 开发者模式候选调试快照文件名（filesDir 下，日志详情页读取） */
        const val CANDIDATE_DEBUG_FILE = "candidate_debug.txt"
        /** 写系统剪贴板时的标签（只在系统的剪贴板浮层里显示） */
        const val CLIPBOARD_LABEL = "Board"

        /** 外观 / 尺寸变更的合并窗口：60ms 内多次拖动只重绘一次 */
        private const val THEME_REFRESH_DELAY_MS = 60L

        /** 毛玻璃最大模糊半径（dp），随强度 0～1 线性映射 */
        private const val MAX_BLUR_RADIUS_DP = 25f

        /** 译模式「停一下」的判定：最后一次输入后 450ms 没有新输入才发请求 */
        private const val LIVE_TRANSLATE_DELAY_MS = 450L

        /** 换行自定义词在候选栏的显示长度（完整内容仍会完整上屏） */
        private const val CUSTOM_WORD_DISPLAY_MAX = 10

        /** 计入「学习词使用时间」的汉字词最大长度（更长的整句不算） */
        private const val LEARNED_WORD_MAX_LENGTH = 12

        /** 学习词淡出的临时文件（导出 / 墓碑导入），放在 Rime 用户目录，用完即删 */
        private const val DECAY_EXPORT_FILE = "board_decay_export.txt"
        private const val DECAY_TOMBSTONE_FILE = "board_decay_tombstone.txt"

        /** 译模式只翻译当前行：最多回看这么多字符，并在最近一个换行处截断 */
        private const val LIVE_TRANSLATE_READ_CHARS = 240

        /** 候选栏里的译文最多显示多少字（完整译文在替换 / 回车时上屏） */
        private const val LIVE_DISPLAY_MAX_CHARS = 18

        /**
         * 当前活着的输入法服务。
         *
         * 只给**开发者模式的自测**用（adb 无法触发 Board 自己的上屏路径），
         * 业务代码不应依赖它。
         */
        @Volatile
        var active: BoardInputMethodService? = null
    }
}
