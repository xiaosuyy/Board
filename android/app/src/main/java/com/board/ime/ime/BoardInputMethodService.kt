package com.board.ime.ime

import android.net.Uri
import android.provider.Settings
import android.view.inputmethod.InputConnection
import com.board.ime.commit.commitTextChunked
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
import android.os.SystemClock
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
import com.board.ime.engine.rime.RimeDeployCoordinator
import com.board.ime.engine.rime.RimeRuntime
import com.board.ime.engine.rime.RimeSchemaOptions
import com.board.ime.keyboard.KeySpec
import com.board.ime.keyboard.KeyType
import com.board.ime.keyboard.KeyboardLayoutCalculator
import com.board.ime.keyboard.KeyboardLayoutMetrics
import com.board.ime.settings.AppTheme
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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

        override fun commitExternalText(text: String): Boolean {
            // 数字 / 电话 / 日期时间 / 验证码框：语音结果只保留数字与号码符号，
            // 非数字语音不直上污染号码；过滤后为空明确提示并丢弃（不假装上屏）
            val info = currentInputEditorInfo
            val filtered = if (EditorClassification.isNumberLike(info) ||
                EditorClassification.isOtp(info)
            ) {
                EditorClassification.filterVoiceTextForNumberEditor(text)
            } else {
                text
            }
            if (filtered.isEmpty()) {
                notify("数字输入框只接受数字语音，已忽略")
                return true
            }
            if (filtered != text) notify("已过滤语音中的非数字内容")
            // 统一过门：排队按键先重放，语音文本按点击顺序上屏不反转
            val generation = editorGeneration
            val queued = queueIfSchemaPending(SchemaGateQueue.Priority.HIGH) {
                if (generation == editorGeneration) {
                    controller.discardComposition()
                    controller.commitText(filtered)
                }
            }
            if (queued) return true
            controller.discardComposition()
            return controller.commitText(filtered)
        }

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

    /** 语音入口敏感门：密码 / 验证码框禁用（说密码等于外放，识别文本还会落面板） */
    private fun voiceEntryBlocked(): Boolean {
        if (!EditorClassification.voiceBlocked(currentInputEditorInfo)) return false
        showHint("密码 / 验证码输入框不使用语音输入")
        return true
    }

    /** 语音工具入口：点一次开始；识别中再点一次 = 结束收音（结果照常上屏） */
    private fun onVoiceTool() {
        // 识别中再点是结束收音，不拦；新开录音才过敏感门
        val active = voiceSession?.currentState == VoiceState.LISTENING ||
            voiceSession?.currentState == VoiceState.PROCESSING ||
            voiceSession?.currentState == VoiceState.RESULT
        if (!active && voiceEntryBlocked()) return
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

    /**
     * 常用语写串行锁：serviceScope 是 IO 多线程，删除/排序都是读-改-写，
     * 不串行连拖两次（或删+拖）会交错读到旧顺序、后写覆盖先写而乱序。
     * 所有本机删除/排序（及失败恢复重读）都过这把锁，按发起顺序执行。
     */
    private val phraseWriteMutex = Mutex()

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
            // 与删除/排序共用串行锁：恢复重读不与在途写交错出旧快照；
            // DB 锁等异常只记日志、保留现有列表，不崩输入法
            phraseWriteMutex.withLock {
                try {
                    val list = repository.all()
                        .filter { it.deletedAt == null }
                        .sortedWith(compareBy({ it.sortOrder }, { it.updatedAt }, { it.phraseId }))
                    phrases = list
                    mainHandler.post { panelController?.updatePhrases(list) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "常用语重读失败，保留现有列表：${e.message}")
                }
            }
        }
    }

    /**
     * 点击常用语：**直接上屏**。
     *
     * 先 `discardComposition()`（不残留未提交拼音），再按当前光标位置 commitText。
     * **全程不写系统剪贴板**，因此不会触发 Clipboard Capture。
     */
    private fun usePhrase(entry: com.board.ime.database.entity.PhraseEntry) {
        val connection = currentInputConnection
        if (connection == null) {
            Toast.makeText(this, "上屏失败，请重试", Toast.LENGTH_SHORT).show()
            return
        }
        // 组词行为与剪贴板统一：先按原样结束组词，不丢弃
        if (controller.hasComposition) controller.commitCompositionAsIs()
        // 直连 commitText 必须分块并检查返回值，超长常用语不整段撞 IPC
        val result = connection.commitTextChunked(entry.text)
        if (!result.success) {
            Toast.makeText(this, "上屏未完成，请重试", Toast.LENGTH_SHORT).show()
            return
        }
        // 只记长度，绝不打正文
        Log.i(TAG, "phrase inserted chars=${entry.text.length}")
    }

    /**
     * 表情面板点选 / 搜索回车：先丢弃组词，再上屏表情。
     * [recordRecent] 由 TopPanelController 隐私门下发（宿主已接
     * emojiRecentRecordingAllowedProvider + onEmojiInsertWithRecordFlag）；
     * 这里再按当前编辑器复核一道，密码 / 敏感 / 邮箱 / 网址框绝不记最近。
     */
    private fun insertEmoji(emoji: String, recordRecent: Boolean = true) {
        if (emoji.isEmpty()) return
        if (controller.hasComposition) controller.commitCompositionAsIs()
        controller.commitText(emoji)
        if (recordRecent && !sensitiveEditor && !emailOrUrlEditor) {
            emojiRepository?.recordRecent(emoji)
        }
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
            // 串行化读-改-写；DB 锁等异常走恢复（乐观隐藏立即恢复 + 重读真值），不崩输入法
            phraseWriteMutex.withLock {
                try {
                    if (phraseRepository?.delete(entry.phraseId) == true) {
                        Log.i(TAG, "phrase deleted")
                        syncEngine?.requestPhraseSync()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "常用语删除失败，恢复条目：${e.message}")
                    mainHandler.post { panelController?.onPhrasesDeleteFailed(entry) }
                    refreshPhrasesFromDatabase()
                }
            }
        }
    }

    private fun reorderPhrases(order: List<String>) {
        serviceScope.launch {
            // 串行化读-改-写：连拖两次按发起顺序落库，不交错乱序；
            // DB 锁等异常走恢复（乐观顺序立即回滚 + 重读真值），不崩输入法
            phraseWriteMutex.withLock {
                try {
                    // 只有顺序真的变了才触发同步（拖动中间帧不会走到这里）
                    if (phraseRepository?.reorder(order) == true) {
                        syncEngine?.requestPhraseSync()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "常用语排序失败，回滚顺序：${e.message}")
                    mainHandler.post { panelController?.onPhrasesReorderFailed(order) }
                    refreshPhrasesFromDatabase()
                }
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

    /** 删除滑轨上次预览字数（字数变化才给反馈，避免连续震动） */
    private var lastDeleteSlideCount = 0

    /** 当前编辑器是密码 / NO_SUGGESTIONS / 禁止个性化学习：翻译永不读取或外发其中文本 */
    private var sensitiveEditor = false

    /**
     * 当前编辑器是邮箱 / 网址类：译模式不可开启、不可外发当前行，
     * emoji 最近不记账（注入候选 / 学习词 / 最近符号的同门在控制器内）。
     * 与 [sensitiveEditor] 分开：用户显式打开的翻译面板仍可由用户决定，
     * 自动外发的译模式则一律关闭。
     */
    private var emailOrUrlEditor = false

    /**
     * 当前编辑器是验证码框（含 OTP-by-hint）：与控制器共用
     * [EditorClassification] 同一判定，翻译不自动外发、语音禁用。
     */
    private var otpEditor = false

    // 类别判定与控制器共用 EditorClassification 一份口径，不再各写一套
    private fun isEmailOrUrlEditor(info: EditorInfo?): Boolean =
        EditorClassification.isEmailOrUrl(info)

    private fun isSensitiveEditor(info: EditorInfo?): Boolean =
        EditorClassification.isSensitive(info)
    private var liveTranslateJob: Job? = null
    private var lastLiveSource: LiveSource? = null
    private var liveHintShownFor: String? = null

    /**
     * 刚上屏的译文最后一行：当前行若正是它，跳过翻译（旧译文不自译）。
     * 回车上屏与点译文候选上屏都覆盖（注入译文时就记住，点候选
     * 绕过服务的回车路径也能识别）；原文变成别的内容后自动失效，
     * 用户改完再打回同一句仍可正常翻译。
     */
    private var committedLiveLine: String? = null

    /** 当前行过长提示只弹一次（内容恢复正常 / 关译模式后重置） */
    private var liveTooLongHintShown = false

    /** 译模式请求代次：关模式 / 切编辑器 / 新请求后旧结果不注入 */
    private var liveGeneration = 0L

    /** 本次译文覆盖的原文：已上屏部分是替换时要删掉的字符数 */
    private data class LiveSource(val text: String, val committedChars: Int)

    /** 注入译文候选时不触发「重新排一次翻译」，否则会自己调度自己 */
    private var injectingLiveTranslation = false

    /** 面板替换执行中：中间状态不触发译模式调度，避免把原文又翻一遍 */
    private var applyingTranslationReplace = false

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

        override fun currentInputAnchor(): com.board.ime.translation.TranslationAnchor? =
            captureTranslationAnchor()

        override fun replaceCurrentInput(
            anchor: com.board.ime.translation.TranslationAnchor,
            text: String,
            partialPrefix: String?,
        ): com.board.ime.translation.TranslationReplaceOutcome {
            // 统一过门保序：排队时先报成功，锚点在重放时复核，失效提示
            val generation = editorGeneration
            val queued = queueIfSchemaPending(SchemaGateQueue.Priority.HIGH) {
                if (generation == editorGeneration) {
                    val outcome = applyTextReplace(anchor, text, partialPrefix)
                    if (outcome !is com.board.ime.translation.TranslationReplaceOutcome.Success) {
                        showHint("原文已变化，译文未替换")
                    }
                }
            }
            return if (queued) {
                com.board.ime.translation.TranslationReplaceOutcome.Success
            } else {
                applyTextReplace(anchor, text, partialPrefix)
            }
        }

        override fun notify(message: String) {
            Toast.makeText(this@BoardInputMethodService, message, Toast.LENGTH_SHORT).show()
        }

        /**
         * 只有用户点 [复制] 才写系统剪贴板。
         *
         * 同时**抑制 Board 自己的剪贴板历史**：否则译文会被剪贴板监听抓进 Room，
         * 那就等于把翻译结果落盘了（隐私基线禁止）。
         */
        override fun copyToClipboard(text: String): Boolean {
            val manager = clipboardManager ?: return false
            clipboardRepository?.suppressCapture(ClipboardHasher.hash(text))
            return runCatching {
                manager.setPrimaryClip(ClipData.newPlainText(CLIPBOARD_LABEL, text))
                true
            }.onFailure {
                Log.w(TAG, "翻译复制失败（后台限制）：${it.message}")
            }.getOrDefault(false)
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
        // OTP-by-hint / 邮箱 / 网址框：打开只显示原文，不自动外发，
        // 用户点「翻译」才发送（敏感判定与控制器共用 EditorClassification）
        val autoSendBlocked =
            EditorClassification.translationAutoSendBlocked(currentInputEditorInfo)
        if (autoSendBlocked) {
            showHint("当前输入框需手动点「翻译」才会发送原文")
        }
        translationSession().open(autoTranslate = !autoSendBlocked)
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
     * 捕获翻译面板的原文锚点：选区或整框**已上屏**文本（不含未提交组词）
     * 加两侧上下文。读完只存在于翻译会话内存，不落存储、不进日志。
     *
     * 多读 1 字探截断：任一侧超过 [translateReadChars]、编辑器不支持
     * 读取、或组词与光标前文本对不齐时标记 incomplete——会话会拒绝
     * 翻译与替换，避免拿截断文本翻译、替换后残留头尾或误删无关内容。
     */
    private fun captureTranslationAnchor(): com.board.ime.translation.TranslationAnchor? {
        if (sensitiveEditor) return null
        val connection = currentInputConnection ?: return null
        val probe = translateReadChars + 1
        val selected = runCatching { connection.getSelectedText(0) }.getOrNull()
        val beforeRaw = runCatching { connection.getTextBeforeCursor(probe, 0) }
            .getOrNull()?.toString()
        val afterRaw = runCatching { connection.getTextAfterCursor(probe, 0) }
            .getOrNull()?.toString()
        // 编辑器不支持读上下文：锚点不可校验，按不完整处理（不盲删）
        if (beforeRaw == null || afterRaw == null) {
            return com.board.ime.translation.TranslationAnchor(
                sourceText = selected?.toString().orEmpty(),
                selected = !selected.isNullOrEmpty(),
                beforeText = "",
                afterText = "",
                incomplete = true,
            )
        }
        var incomplete = beforeRaw.length > translateReadChars ||
            afterRaw.length > translateReadChars
        var before = beforeRaw.takeLast(translateReadChars)
        val after = afterRaw.take(translateReadChars)

        // 未提交的组词不算原文：从光标前文本尾部剥掉；
        // 剥不掉说明组词状态与编辑器不一致，锚点不可信。
        val composing = controller.composing.toString()
        if (composing.isNotEmpty()) {
            if (before.endsWith(composing)) {
                before = before.dropLast(composing.length)
            } else {
                incomplete = true
            }
        }

        if (!selected.isNullOrEmpty()) {
            val source = selected.toString()
            if (source.length > translateReadChars) incomplete = true
            return com.board.ime.translation.TranslationAnchor(
                sourceText = source.take(translateReadChars),
                selected = true,
                beforeText = before,
                afterText = after,
                incomplete = incomplete,
            )
        }
        return com.board.ime.translation.TranslationAnchor(
            sourceText = before + after,
            selected = false,
            beforeText = before,
            afterText = after,
            incomplete = incomplete,
        )
    }

    /**
     * 用译文替换锚点原文。
     *
     * 先校验现状与打开面板时的锚点逐字一致（原文 / 选区 / 上下文
     * 任一变化都什么都不删）；校验通过才丢弃组词、复核一次，
     * 然后在 batch edit 里删原文并分块提交译文。
     * 提交失败返回已上屏前缀长度，会话保留译文并可重试。
     */
    private fun applyTextReplace(
        anchor: com.board.ime.translation.TranslationAnchor,
        text: String,
        partialPrefix: String?,
    ): com.board.ime.translation.TranslationReplaceOutcome {
        val connection = currentInputConnection
            ?: return com.board.ime.translation.TranslationReplaceOutcome.CommitFailed(0)
        if (sensitiveEditor) {
            return com.board.ime.translation.TranslationReplaceOutcome.AnchorChanged
        }
        val current = captureTranslationAnchor()
            ?: return com.board.ime.translation.TranslationReplaceOutcome.AnchorChanged
        com.board.ime.translation.decideTranslationReplace(anchor, current, partialPrefix)
            ?: return com.board.ime.translation.TranslationReplaceOutcome.AnchorChanged

        applyingTranslationReplace = true
        try {
            // 校验通过才动组词；丢弃后复核，防组词丢弃改变了已上屏文本
            controller.discardComposition()
            val afterDiscard = captureTranslationAnchor()
                ?: return com.board.ime.translation.TranslationReplaceOutcome.AnchorChanged
            val decision = com.board.ime.translation.decideTranslationReplace(
                anchor,
                afterDiscard,
                partialPrefix,
            ) ?: return com.board.ime.translation.TranslationReplaceOutcome.AnchorChanged

            val batching = runCatching { connection.beginBatchEdit() }.getOrDefault(false)
            try {
                if (decision is com.board.ime.translation.TranslationReplaceDecision.DeleteAndCommit &&
                    (decision.deleteBefore > 0 || decision.deleteAfter > 0)
                ) {
                    val deleted = runCatching {
                        connection.deleteSurroundingText(
                            decision.deleteBefore,
                            decision.deleteAfter,
                        )
                    }.getOrDefault(false)
                    if (!deleted) {
                        // 删除未执行：原文还在，译文保留可重试
                        return com.board.ime.translation.TranslationReplaceOutcome
                            .CommitFailed(partialPrefix?.length ?: 0)
                    }
                }
                val result = connection.commitTextChunked(text)
                return if (result.success) {
                    // 面板译文上屏后译模式不自译这一行
                    committedLiveLine = text.substringAfterLast('\n').trim()
                    lastLiveSource = null
                    liveGeneration++
                    liveTranslateJob?.cancel()
                    injectLiveTranslation(null)
                    com.board.ime.translation.TranslationReplaceOutcome.Success
                } else {
                    com.board.ime.translation.TranslationReplaceOutcome
                        .CommitFailed(result.committedChars)
                }
            } finally {
                if (batching) runCatching { connection.endBatchEdit() }
            }
        } finally {
            applyingTranslationReplace = false
        }
    }

    // ---------------------------------------------------------------- 译模式

    /**
     * 长按 Shift：开 / 关译模式。
     *
     * 与面板互译的区别：译模式**不挡键盘**，照常打中文；
     * 停顿约 0.45 秒后把当前行自动翻译，译文作为候选显示，回车 / 点它替换原文。
     */
    private fun toggleTranslateMode() {
        if (!translateMode && (sensitiveEditor || emailOrUrlEditor || otpEditor)) {
            Toast.makeText(
                this,
                if ((emailOrUrlEditor || otpEditor) && !sensitiveEditor) {
                    "邮箱 / 网址 / 验证码输入框不开启译模式"
                } else {
                    "密码 / 敏感输入框不进行翻译"
                },
                Toast.LENGTH_SHORT,
            ).show()
            return
        }
        translateMode = !translateMode
        lastLiveSource = null
        liveHintShownFor = null
        committedLiveLine = null
        liveTooLongHintShown = false
        liveGeneration++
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
        if (!translateMode || sensitiveEditor || emailOrUrlEditor || otpEditor ||
            applyingTranslationReplace
        ) return
        val snapshot = when (val result = liveTranslationSource()) {
            is com.board.ime.translation.LiveSourceResult.Source ->
                LiveSource(result.text, result.committedChars)

            com.board.ime.translation.LiveSourceResult.None -> {
                liveGeneration++
                liveTranslateJob?.cancel()
                lastLiveSource = null
                injectLiveTranslation(null)
                return
            }

            com.board.ime.translation.LiveSourceResult.LineTooLong -> {
                // 当前行超过回看上限：不静默截断翻译尾巴，明确提示一次
                liveGeneration++
                liveTranslateJob?.cancel()
                lastLiveSource = null
                injectLiveTranslation(null)
                if (!liveTooLongHintShown) {
                    liveTooLongHintShown = true
                    showHint(
                        "当前行超过 $LIVE_TRANSLATE_READ_CHARS 字，译模式不翻译；" +
                            "请选中一段用翻译面板",
                    )
                }
                return
            }
        }
        liveTooLongHintShown = false
        // 旧译文不自译：当前行正是刚上屏的译文且没有待上屏译文时跳过。
        // 点译文候选上屏也走这里（注入时已记住译文行）。
        if (snapshot.text == committedLiveLine && controller.liveTranslation == null) {
            liveGeneration++
            liveTranslateJob?.cancel()
            lastLiveSource = snapshot
            injectLiveTranslation(null)
            return
        }
        if (snapshot.text != committedLiveLine && controller.liveTranslation == null) {
            // 用户已改到别的内容：旧译文标记失效，之后打回同一句可再翻
            committedLiveLine = null
        }
        if (snapshot == lastLiveSource) return
        // 原文不变、只是组词刚上屏（committedChars 变了）：译文仍有效，
        // 只更新覆盖字符数，不重新请求、更不能留旧 committedChars 删字
        val existing = controller.liveTranslation
        if (existing != null && !existing.retryAfterDelete &&
            existing.source == snapshot.text &&
            existing.committedChars != snapshot.committedChars
        ) {
            lastLiveSource = snapshot
            injectLiveTranslation(existing.copy(committedChars = snapshot.committedChars))
            return
        }
        // 原文已经变了：旧译文立即作废，避免回车把过期译文上屏
        injectLiveTranslation(null)
        liveTranslateJob?.cancel()
        val provider = translationProvider()
        if (!provider.isConfigured()) return
        // 发起前就记下原文：失败也不在每次状态变化时重复调接口，
        // 原文变化后自然重试。
        lastLiveSource = snapshot
        val generation = ++liveGeneration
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
            // 已关模式 / 切编辑器 / 发起新请求：迟到结果不注入
            if (generation != liveGeneration) return@launch
            when (outcome) {
                is com.board.ime.translation.TranslationOutcome.Success -> {
                    // 等待期间原文又变了：这个结果已经过期，不显示
                    val now = liveTranslationSource()
                    if (now !is com.board.ime.translation.LiveSourceResult.Source ||
                        !now.matches(snapshot.text, snapshot.committedChars)
                    ) {
                        // 等待期间原文 / 已上屏覆盖变了：按新口径重排一次
                        scheduleLiveTranslation()
                        return@launch
                    }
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
     * 译模式要翻译的原文：**当前行**已上屏文字 + 组词预计上屏文本。
     *
     * 取对象判定（拆解取整串、邮箱不取域名、表达式 / 选区不翻、
     * 超长不截断）在 [com.board.ime.translation.buildLiveTranslationSource]；
     * 这里只负责把输入框 / 控制器状态喂进去。回看上限
     * [LIVE_TRANSLATE_READ_CHARS]，多读 1 字探截断。
     */
    private fun liveTranslationSource(): com.board.ime.translation.LiveSourceResult {
        if (sensitiveEditor || emailOrUrlEditor || otpEditor) {
            return com.board.ime.translation.LiveSourceResult.None
        }
        // 取源口径只在控制器一份（自定义首位 / 拆解整串 / 长行 / 邮箱判定），
        // 服务不再自己拼，避免调度时与上屏时算出两份原文互相判过期
        return controller.liveTranslationSource()
    }

    /** 回车 / 点译文：原文没变才允许上屏，防止把过期译文替换掉刚改的内容 */
    private fun commitLiveTranslationIfFresh(): Boolean {
        // 邮箱 / 网址 / 验证码 / 敏感框里残留的译文不许回车上屏（控制器内另有同门）
        if (sensitiveEditor || emailOrUrlEditor || otpEditor) {
            injectLiveTranslation(null)
            lastLiveSource = null
            return false
        }
        val translation = controller.liveTranslation ?: return false
        if (translation.retryAfterDelete) return controller.commitLiveTranslation()
        val now = liveTranslationSource()
        if (now !is com.board.ime.translation.LiveSourceResult.Source ||
            !now.matches(translation.source, translation.committedChars)
        ) {
            injectLiveTranslation(null)
            lastLiveSource = null
            scheduleLiveTranslation()
            return false
        }
        // 刚上屏的译文就是当前行：之后的状态变化跳过翻译，不自译
        committedLiveLine = translation.commit.substringAfterLast('\n').trim()
        return controller.commitLiveTranslation()
    }

    private fun injectLiveTranslation(value: InputController.LiveTranslation?) {
        if (value != null) {
            // 记住待上屏译文的最后一行：点候选上屏后据此识别「旧译文不自译」
            committedLiveLine = value.commit.substringAfterLast('\n').trim()
        }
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
        refreshCustomPhraseWords()
    }

    private var binding: BoardKeyboardBinding? = null
    private var panelController: TopPanelController? = null

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var rimePrepareStarted = false

    /**
     * 键盘种类切换的方案切换串行锁 + 代际：方案切换全部在后台执行
     * （主线程同步 select_schema 会等 RimeRuntime 锁/加载词典，
     * 键盘像退出、过一阵才换好）。连切多次只认最后一次，
     * 过期任务在拿到锁后直接跳过，不把方案切回旧种类。
     */
    // 串行锁在 RimeDeployCoordinator 内，与设置页手动部署 / 词库导入 /
    // 自定义短语 / 关会话操作共用同一把
    @Volatile
    private var schemaSwitchGeneration = 0L

    /**
     * 方案就绪门控：布局先换、方案后台切的窗口里，按键若直接喂引擎，
     * 候选是旧方案的，方案切完 librime 重置会话又把组词清掉。
     * 门控期间按键/选词排队，方案就绪后按原序分帧重喂，组词不丢。
     *
     * 引用计数 + token：每个部署任务 acquire 一个 token、finally release，
     * 异常 / 取消 / 超时都兜底放行，门不会永关。depth 可任意线程增减
     * （外部部署路径经 RimeDeployCoordinator 监听同步关门），
     * 队列与重放只在主线程。
     */
    @Volatile
    private var schemaGateDepth = 0
    private val schemaGatePending: Boolean get() = schemaGateDepth > 0
    private val gateTokens = mutableSetOf<Long>()
    private var nextGateToken = 0L
    /** 外部部署 token（协调器身份）→ 本服务门控 token，按身份配对不猜 FIFO */
    private val externalGateTokens = mutableMapOf<Long, Long>()
    /** token → 超时截止（单调时钟）；部署心跳续期，只兜底真挂死 */
    private val gateDeadlines = mutableMapOf<Long, Long>()
    private val gateStartedAt = mutableMapOf<Long, Long>()
    /** token → 退避来源：超时记账分清方案切换与外部部署，互不清零 */
    private val gateTokenSources = mutableMapOf<Long, SchemaRetryBackoff.Source>()
    private var gateLongPressHintShown = false
    @Volatile private var inputViewVisible = false
    /** 等部署锁的内部切换 token：等待期不超时（最新代际保持排队），拿到锁才起算 */
    private val gateWaitingTokens = mutableSetOf<Long>()
    /** Rime 首次初始化失败过：打开键盘 / 切换 / 首键按退避重试 */
    @Volatile private var rimeInitFailed = false
    /** 剪贴板插入完成屏障：内容读完上屏前，后续按键排队保序 */
    private var clipboardInsertBarrier = 0
    private val pendingClipboardInsertIds = mutableSetOf<Long>()
    private var clipboardInsertWaitingCommit: (() -> Unit)? = null
    /** 剪贴板写串行：toggle/删除/清空按发起顺序，不交错 */
    private val clipboardWriteMutex = Mutex()
    private val queuedKeyActions = SchemaGateQueue()
    private var replayScheduled = false
    private var inReplayAction = false
    private var queueDroppedCount = 0

    /** 方案切换失败退避：冷却期内不逐键重试、不反复弹提示 */
    private val schemaRetryBackoff = SchemaRetryBackoff()

    /** 方案曾经成功就绪过（区分首次初始化的 lastKnownSchema=null 与失败后的 null） */
    @Volatile
    private var schemaEverReady = false

    /** 最近确认的当前方案（后台切换/初始化完成后回填），null=未知 */
    @Volatile
    private var lastKnownSchema: String? = null

    /**
     * 本服务内部写 keyboard_kind / input_mode 时抑制偏好监听重入：
     * SharedPreferences 监听在 apply() 调用线程同步回调，旧顺序下
     * 写偏好先触发 setLetterMode（按旧布局提交组词+刷新），
     * 再 applyKeyboardKind，等于切换路径跑两遍状态机。
     */
    @Volatile
    private var suppressKindPreferenceListener = false

    /** 编辑器代际：切输入框/结束输入即递增，异步上屏前校验防串到别的编辑器 */
    @Volatile
    private var editorGeneration = 0L

    /** 换行自定义词的匹配表：Rime 的 custom_phrase 放不下，由 Board 候选层直接上屏 */
    @Volatile
    private var multilineCustomWords: com.board.ime.dictionary.CustomWordIndex? = null

    /**
     * `custom_phrase` 全表缓存：隐私门内识别自定义词候选降序用。
     * 引擎重建（切引擎种类）时回填新引擎，不等下次进入输入框刷新，
     * 免得邮箱框里门短暂失效。
     */
    @Volatile
    private var customPhraseWordsCache: List<com.board.ime.dictionary.CustomWord> = emptyList()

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
        SharedPreferences.OnSharedPreferenceChangeListener { _, key -> applyPreferences(key) }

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

    /** 外部部署门控监听：token 身份配对，心跳续期，成功清退避 */
    private val deployGateListener = object : RimeDeployCoordinator.GateListener {
        override fun onGateClosed(token: Long) {
            synchronized(externalGateTokens) {
                if (token in externalGateTokens) return // 重放/重复关门不重复 acquire
            }
            // 部署重置会话前先提交现有组词（握手等主线程提交完再放部署走）
            commitCompositionBeforeDeploy()
            val serviceToken = acquireSchemaGate(SchemaRetryBackoff.Source.EXTERNAL)
            synchronized(externalGateTokens) {
                // 并发重复关门时只保留先到的一枚，后到的立即放行不泄漏
                val existing = externalGateTokens.putIfAbsent(token, serviceToken)
                if (existing != null) releaseSchemaGate(serviceToken)
            }
        }

        override fun onGateOpened(token: Long, success: Boolean, cancelled: Boolean) {
            val serviceToken = synchronized(externalGateTokens) {
                externalGateTokens.remove(token)
            } ?: return
            if (cancelled) {
                // 取消不是失败：不记退避也不清冷却
            } else if (success) {
                // 外部部署成功只清外部账，不清方案切换失败的冷却
                schemaRetryBackoff.recordSuccess(SchemaRetryBackoff.Source.EXTERNAL)
            } else {
                schemaRetryBackoff.recordFailure(
                    monoNow(), incidentId = serviceToken,
                    source = SchemaRetryBackoff.Source.EXTERNAL,
                )
            }
            releaseSchemaGate(serviceToken)
            serviceScope.launch {
                val actual = runCatching { RimeRuntime.currentSchema() }
                    .getOrDefault("").ifEmpty { null }
                mainHandler.post {
                    // 期间又有部署关门时 actual 可能已是中间态，
                    // 不回填过期方案（下一次开门会回填最新），防自愈误触发
                    if (actual != null && !schemaGatePending) {
                        lastKnownSchema = actual
                        schemaEverReady = true
                    }
                    refreshInputView()
                }
            }
        }

        override fun onGateHeartbeat(token: Long, external: Boolean) =
            renewSchemaGateDeadline(token, external)
    }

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

        // 外部部署（设置页手动部署 / 词库导入 / 自定义短语 / 关会话操作）
        // 统一过门控：部署真正开始（持锁后）同步关门排队按键，
        // 结束按 token 身份开门并回填真实方案
        RimeDeployCoordinator.registerGateListener(this, deployGateListener)
        preferences.registerListener(preferenceListener)
        settingsRepository.registerListener(uiSettingsListener)
        bootstrapDatabase()
        prepareRimeIfNeeded()
        // 设置页 / 同步改完自定义词后，立即刷新当前会话的 Board 侧映射（不必重进输入框）
        DictionaryChangeNotifier.register(dictionaryChangeListener)
        // 预热 custom_phrase 识别表：首次直接进邮箱 / 网址框时隐私门已生效，
        // 不等 onStartInputView 的异步刷新（竞态窗口内自定义词会短暂首位）
        refreshCustomPhraseWords()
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
            keyboardSwitchBar = binding.keyboardSwitchBar,
        )
        panel.onCandidateSelected = { index -> pickCandidateGated(index) }
        panel.onSegmentTap = { index ->
            // 捕获组词：排队期间前面按键改了分段时旧下标作废，不选错段
            val captured = controller.composing.toString()
            if (!queueIfSchemaPending {
                    if (controller.composing.toString() == captured) {
                        controller.onSegmentTap(index)
                    }
                }
            ) {
                controller.onSegmentTap(index)
            }
        }
        panel.onSegmentMergeToggle = { index ->
            val captured = controller.composing.toString()
            if (!queueIfSchemaPending {
                    if (controller.composing.toString() == captured) {
                        controller.onSegmentMergeToggle(index)
                    }
                }
            ) {
                controller.onSegmentMergeToggle(index)
            }
        }
        panel.onExpandedBackspace = {
            if (!queueCountIfSchemaPending(mergeKey = "expanded-backspace") { count ->
                    repeat(count) { controller.expandedBackspace() }
                }
            ) {
                controller.expandedBackspace()
            }
        }
        panel.onClearComposition = {
            if (!queueIfSchemaPending { controller.clearExpandedComposition() }) {
                controller.clearExpandedComposition()
            }
        }
        panel.onCandidatesCollapsed = {
            if (!queueIfSchemaPending { controller.exitSegmentSelectionOnCollapse() }) {
                controller.exitSegmentSelectionOnCollapse()
            }
        }
        panel.onComposingClicked = {
            if (!queueIfSchemaPending(SchemaGateQueue.Priority.HIGH) {
                    controller.commitCompositionAsIs()
                }
            ) {
                controller.commitCompositionAsIs()
            }
        }
        panel.onMoreAction = { action -> onMoreAction(action) }
        panel.onToolboxSymbols = {
            if (!queueIfSchemaPending { controller.showSymbols() }) controller.showSymbols()
        }
        panel.onClipboardInsert = { item -> insertClipboardItem(item) }
        panel.onClipboardTogglePin = { item -> toggleClipboardPinned(item) }
        panel.onClipboardToggleFavorite = { item -> toggleClipboardFavorite(item) }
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
        panel.keyboardKindProvider = { controller.keyboardKind }
        panel.onKeyboardKindSelected = { kind -> switchKeyboardKind(kind) }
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
        panel.onSearchStarted = { controller.beginSearchKeyboard() }
        panel.onSearchEnded = { controller.endSearchKeyboard() }
        panel.onEmojiBackspace = {
            if (!queueIfSchemaPending { controller.onBackspace() }) controller.onBackspace()
        }
        panel.onPhrasesClose = { panelController?.closePhrases() }
        panel.onPhrasesAdd = { addPhrase() }
        panel.onPhrasesUse = { entry -> if (!queueIfSchemaPending(SchemaGateQueue.Priority.HIGH) { usePhrase(entry) }) usePhrase(entry) }
        panel.onPhrasesEdit = { entry -> editPhrase(entry) }
        panel.onPhrasesDelete = { entry -> deletePhrase(entry) }
        panel.onPhrasesReorder = { order -> reorderPhrases(order) }
        // 表情隐私门接线：密码 / NO_SUGGESTIONS / 禁止个性化学习（sensitiveEditor）
        // 与邮箱 / 网址框只上屏不记最近；provider 每次点选时读当前编辑器状态
        panel.emojiRecentRecordingAllowedProvider = {
            !sensitiveEditor && !emailOrUrlEditor
        }
        panel.onEmojiInsertWithRecordFlag = { emoji, recordRecent ->
            if (!queueIfSchemaPending(SchemaGateQueue.Priority.HIGH) {
                    insertEmoji(emoji, recordRecent)
                }
            ) {
                insertEmoji(emoji, recordRecent)
            }
        }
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

    /** 切编辑器丢弃排队按键时明确提示数量，不静默 */
    private fun discardQueuedKeysForEditorSwitch() {
        val count = queuedKeyActions.size
        queuedKeyActions.clear()
        queueDroppedCount = 0
        replayScheduled = false
        clipboardInsertWaitingCommit = null
        clipboardInsertBarrier = 0
        pendingClipboardInsertIds.clear()
        if (count > 0) {
            showHint("切换输入框，方案切换中排队的 $count 个按键已丢弃")
        }
    }

    private fun cancelThemeRevealOverlay() {
        binding?.keyboardRoot?.let { com.board.ime.ui.ThemeReveal.cancel(it) }
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        inputViewVisible = true
        cancelThemeRevealOverlay()
        if (!restarting) { editorGeneration++; discardQueuedKeysForEditorSwitch() }
        // 新的一次输入一定不是「收起键盘」造成的中断，清掉标记，避免残留
        hidingForCollapse = false
        sensitiveEditor = isSensitiveEditor(info)
        emailOrUrlEditor = isEmailOrUrlEditor(info)
        otpEditor = EditorClassification.isOtp(info)
        if (!restarting || sensitiveEditor || emailOrUrlEditor || otpEditor) {
            // 新输入（或敏感 / 邮箱 / 网址框）：译模式不跨输入框保留，防自动读取/发送
            translateMode = false
            liveGeneration++
            liveTranslateJob?.cancel()
            lastLiveSource = null
            committedLiveLine = null
            liveTooLongHintShown = false
            injectLiveTranslation(null)
            // 语音待提交文本 / 翻译原文译文不跨编辑器保留，
            // 防旧结果上屏到新输入框（尤其敏感框）
            voiceSession?.cancel()
            translation?.close()
        }
        if (restarting) {
            // 旋转/重连同一编辑器：保留组词与面板，只换连接/隐私门
            controller.onRestartInput(currentInputConnection, info)
        } else {
            controller.onStartInput(currentInputConnection, info, keepLayer = false)
        }
        // 同方案的配置变化（模糊音 / 繁体 / 双拼）部署失败后也要自愈：
        // syncRimeOptionsIfChanged 按 desired vs applied 判定，触发了部署就
        // 不再叠加方案自愈（部署本身会切到当前种类方案）
        val optionsDeploying = syncRimeOptionsIfChanged()
        // 布局与方案不一致（上次切换/部署失败，含 lastKnownSchema=null）时
        // 打开键盘即重试自愈；失败退避冷却期内不重试，避免逐次打开都卡
        if (!optionsDeploying && preferences.engineKind == EngineKind.RIME) {
            when {
                !rimePrepareStarted && rimeInitFailed -> prepareRimeIfNeeded()
                !schemaGatePending && rimePrepareStarted &&
                    lastKnownSchema != schemaFor(controller.keyboardKind) -> {
                    if (schemaRetryBackoff.canRetry(monoNow())) {
                        switchRimeSchemaAsync(controller.keyboardKind)
                    } else {
                        scheduleSchemaRetryAfterCooldown()
                    }
                }
            }
        }
        if (!restarting) panelController?.resetToIdle()
        // 隐藏期间暂停的重放：回来且门已开则续放
        if (!queuedKeyActions.isEmpty() && !schemaGatePending) {
            mainHandler.post { replayQueuedKeys() }
        }
        stopClipboardObservation()
        refreshBlockedWords()
        refreshNumericCustomPhrases()
        refreshMultilineCustomWords()
        refreshCustomPhraseWords()
        sweepLearnedDecay()
        applyTheme()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        // 「收起键盘」是用户主动隐藏，不算结束输入：保留组词与面板状态，
        // 这样键盘再出来时还能接着刚才的输入（不清空 composing）。
        val collapseOnly = hidingForCollapse
        hidingForCollapse = false
        inputViewVisible = false
        cancelThemeRevealOverlay()
        // 收起只暂停重放（队列保留）；真正切框才丢弃并提示
        if (!collapseOnly) { editorGeneration++; discardQueuedKeysForEditorSwitch() }
        Log.d(TAG, "onFinishInputView finishing=$finishingInput collapse=$collapseOnly")
        // 键盘隐藏时删除滑轨预览先恢复，一字不删、预览不残留
        // （视图取消会经监听通知控制器，这里再兜底一次，幂等）
        binding?.keyboardView?.cancelActiveTouch()
        controller.cancelSlideDelete()
        // 键盘收起 / 结束输入时，若语音正在录音，立即取消并释放录音资源（不提交）
        voiceSession?.pressCancel()
        if (!collapseOnly) {
            controller.onFinishInput()
            panelController?.resetToIdle()
            // 联想/英文个人词防抖落盘在结束输入时同步刷盘
            controller.associationStore?.flush()
            com.board.ime.engine.EnglishLexicon.flushPersonal()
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
        controller.onSelectionChanged(candidatesStart, candidatesEnd, newSelStart, newSelEnd)
        // 光标移走后译模式按新位置重算原文（旧译文由调度逻辑作废 / 更新）
        if (translateMode) scheduleLiveTranslation()
    }

    /** 旋转屏幕 / 分屏：重新算尺寸，不改动输入状态 */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        cancelThemeRevealOverlay()
        applyTheme()
    }

    override fun onDestroy() {
        if (active === this) active = null
        // 只注销自己的监听：旧实例销毁不抹新实例刚注册的
        RimeDeployCoordinator.unregisterGateListener(this)
        synchronized(gateTokens) {
            gateTokens.clear()
            gateDeadlines.clear()
            gateStartedAt.clear()
            gateTokenSources.clear()
            gateWaitingTokens.clear()
            schemaGateDepth = 0
        }
        synchronized(externalGateTokens) { externalGateTokens.clear() }
        if (!queuedKeyActions.isEmpty()) {
            // 排队动作闭包绑旧实例控制器，不能迁移到新实例重放；
            // 明确提示丢弃，不无声消失
            Log.w(TAG, "实例销毁丢弃排队按键 ${queuedKeyActions.size} 条")
            runCatching {
                android.widget.Toast.makeText(
                    this, "方案切换中排队的按键已丢弃", android.widget.Toast.LENGTH_SHORT,
                ).show()
            }
        }
        queuedKeyActions.clear()
        replayScheduled = false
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
        controller.associationStore?.flush()
        com.board.ime.engine.EnglishLexicon.flushPersonal()
        // 部署正持锁时不 finalize：部署线程还在用会话，强关会竞态崩；
        // 运行时保留给下一实例复用，部署完成自行开门
        if (!RimeDeployCoordinator.isDeployActive()) {
            RimeRuntime.close()
        } else {
            Log.w(TAG, "销毁时部署进行中，跳过 Rime finalize")
        }
        binding = null
        panelController = null
        super.onDestroy()
    }

    /** 键盘不需要全屏编辑模式 */
    override fun onEvaluateFullscreenMode(): Boolean = false

    override fun onEvaluateInputViewShown(): Boolean = true

    // ------------------------------------------------------------ 键盘回调

    /**
     * 键盘切换条打字让位：切换条是瞬时选择，一开始打字就收起，
     * 让位给候选栏（有组词 / 候选时）或工具栏（英文直输、数字、符号等
     * 无组词输入时）。面板自身的让位只认组词非空，英文 / 数字直输时
     * 组词为空、切换条会一直占着工具栏，所以在按键入口先收；
     * 随后的状态刷新会按新组词 / 候选把面板落到候选栏或工具栏。
     */
    private fun yieldKeyboardSwitchBarForTyping() {
        val panel = panelController ?: return
        if (panel.currentState == TopPanelState.KEYBOARD_SWITCH) {
            panel.yieldKeyboardSwitchForTyping()
        }
    }

    // ------------------------------------------------------------ 方案门控

    /** 单调时钟：退避 / 门控超时不受系统时间回拨影响 */
    private fun monoNow(): Long = SystemClock.elapsedRealtime()

    /**
     * 关门：返回 token，部署任务 finally 里 [releaseSchemaGate] 放行。
     * 超时只兜底真挂死：部署心跳（协调器周期心跳 / 轮询主动心跳）
     * 持续续期，大词库部署数分钟不会中途开门；但有绝对上限，
     * 心跳在、部署却永远不结束时最终仍放行，键盘不锁死。
     * 可任意线程调用（外部部署路径经协调器监听同步关门）。
     */
    private fun acquireSchemaGate(
        source: SchemaRetryBackoff.Source = SchemaRetryBackoff.Source.SCHEMA,
        waitingForDeployLock: Boolean = false,
    ): Long {
        val token: Long
        synchronized(gateTokens) {
            token = ++nextGateToken
            gateTokens.add(token)
            val now = monoNow()
            gateStartedAt[token] = now
            gateTokenSources[token] = source
            gateDeadlines[token] = now + GATE_TIMEOUT_MS
            if (waitingForDeployLock) gateWaitingTokens.add(token)
            schemaGateDepth = gateTokens.size
        }
        mainHandler.postDelayed({ checkSchemaGateTimeout(token) }, GATE_TIMEOUT_MS)
        return token
    }

    /**
     * 内部切换真正拿到部署锁：等待期结束，超时/绝对上限从此刻起算，
     * 之后靠心跳续期。等待期间不超时，最新代际一直排队不先放行。
     */
    private fun markGateDeployStarted(token: Long) {
        synchronized(gateTokens) {
            if (token !in gateTokens) return
            gateWaitingTokens.remove(token)
            val now = monoNow()
            gateStartedAt[token] = now
            gateDeadlines[token] = now + GATE_TIMEOUT_MS
        }
        mainHandler.postDelayed({ checkSchemaGateTimeout(token) }, GATE_TIMEOUT_MS)
    }

    /** 新代际取代旧的等待中切换：旧 token 立即放行（新 token 仍关门），不叠深度 */
    private fun releaseSupersededWaitingGates(exceptToken: Long) {
        val stale = synchronized(gateTokens) {
            gateWaitingTokens.filter { it != exceptToken }
        }
        stale.forEach { releaseSchemaGate(it) }
    }

    /**
     * 部署/自愈前提交组词握手：主线程直接提交；后台部署线程 post 到
     * 主线程并等提交完成（上限 2s，超时不堵死部署），防会话重置吞组词。
     */
    private fun commitCompositionBeforeDeploy() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runCatching { controller.commitCompositionForDeploy() }
            return
        }
        val latch = java.util.concurrent.CountDownLatch(1)
        mainHandler.post {
            runCatching { controller.commitCompositionForDeploy() }
            latch.countDown()
        }
        runCatching { latch.await(2, java.util.concurrent.TimeUnit.SECONDS) }
    }

    /**
     * 部署心跳：只续持有者自己那扇门。外部部署按协调器 token 查映射，
     * 内部切换传自有 token；等锁的部署不发心跳，不能掩盖持锁者挂死。
     */
    private fun renewSchemaGateDeadline(token: Long, external: Boolean) {
        val serviceToken = if (external) {
            synchronized(externalGateTokens) { externalGateTokens[token] } ?: return
        } else {
            token
        }
        val now = monoNow()
        synchronized(gateTokens) {
            if (serviceToken !in gateTokens || serviceToken in gateWaitingTokens) return
            val started = gateStartedAt[serviceToken] ?: now
            gateDeadlines[serviceToken] =
                minOf(now + GATE_TIMEOUT_MS, started + GATE_MAX_LIFETIME_MS)
        }
    }

    private fun checkSchemaGateTimeout(token: Long) {
        val remaining: Long
        synchronized(gateTokens) {
            if (token !in gateTokens) return
            if (token in gateWaitingTokens) {
                // 等部署锁：最新代际保持排队不超时，拿到锁后 markGateDeployStarted 起算
                mainHandler.postDelayed({ checkSchemaGateTimeout(token) }, GATE_TIMEOUT_MS)
                return
            }
            remaining = (gateDeadlines[token] ?: 0L) - monoNow()
        }
        if (remaining > 0) {
            // 心跳续过期：到新截止再查
            mainHandler.postDelayed({ checkSchemaGateTimeout(token) }, remaining)
            return
        }
        releaseSchemaGate(token, timedOut = true)
    }

    /** 开门：token 幂等，深度归零后分帧重放排队动作 */
    private fun releaseSchemaGate(token: Long, timedOut: Boolean = false) {
        val drained: Boolean
        val source: SchemaRetryBackoff.Source
        synchronized(gateTokens) {
            if (!gateTokens.remove(token)) return
            gateDeadlines.remove(token)
            gateStartedAt.remove(token)
            gateWaitingTokens.remove(token)
            source = gateTokenSources.remove(token) ?: SchemaRetryBackoff.Source.SCHEMA
            schemaGateDepth = gateTokens.size
            drained = gateTokens.isEmpty()
        }
        // 超时/提前放行也要清外部映射，不等部署真正结束才移除（防泄漏）
        synchronized(externalGateTokens) {
            externalGateTokens.entries.removeAll { it.value == token }
        }
        if (timedOut) {
            Log.w(TAG, "方案门控超时自动放行 drained=$drained")
            mainHandler.post {
                // 与任务完成失败同 incident 去重，不叠退避档位
                schemaRetryBackoff.recordFailure(monoNow(), incidentId = token, source = source)
                if (schemaRetryBackoff.shouldHint(monoNow(), source)) {
                    showHint(
                        if (drained) {
                            "键盘方案切换超时，已恢复输入"
                        } else {
                            "键盘方案切换较慢，仍在处理中"
                        },
                    )
                }
            }
        }
        if (drained) {
            gateLongPressHintShown = false
            mainHandler.post { replayQueuedKeys() }
        }
    }

    /**
     * 门控中（或正在重放）则排队返回 true；布局与方案不一致
     * （上次切换失败，含 lastKnownSchema=null）时先自愈再排队，
     * 退避冷却期内不重试、本键直接放行喂旧方案，不逐键卡顿。
     */
    private fun queueCountIfSchemaPending(
        priority: SchemaGateQueue.Priority = SchemaGateQueue.Priority.NORMAL,
        mergeKey: String? = null,
        action: (Int) -> Unit,
    ): Boolean {
        if (inReplayAction) return false
        if (!schemaGatePending && !replayScheduled && clipboardInsertBarrier == 0) {
            if (preferences.engineKind == EngineKind.RIME && !rimePrepareStarted &&
                rimeInitFailed
            ) {
                // 首键触发初始化重试（退避内不重试、本键放行不卡死）
                if (!schemaRetryBackoff.canRetry(monoNow())) return false
                prepareRimeIfNeeded()
                if (!schemaGatePending) return false
            } else if (preferences.engineKind == EngineKind.RIME && rimePrepareStarted &&
                lastKnownSchema != schemaFor(controller.keyboardKind)
            ) {
                // 布局与方案不一致：冷却内也保持排队并排期重试，
                // 不把按键喂给旧方案（冷却后自动自愈，队列保序重放）
                if (schemaRetryBackoff.canRetry(monoNow())) {
                    switchRimeSchemaAsync(controller.keyboardKind)
                } else if (!schemaGatePending) {
                    // 冷却内保持排队：等待 token 关门，冷却到期先发起自愈
                    // （新 token 关门）再释放等待 token，队列不提前放行
                    val token = acquireSchemaGate(waitingForDeployLock = true)
                    mainHandler.postDelayed({
                        if (preferences.engineKind == EngineKind.RIME &&
                            rimePrepareStarted &&
                            lastKnownSchema != schemaFor(controller.keyboardKind)
                        ) {
                            switchRimeSchemaAsync(controller.keyboardKind)
                        }
                        releaseSchemaGate(token)
                    }, schemaRetryBackoff.cooldownRemainingMs(monoNow()) + 50L)
                }
            } else {
                return false
            }
        }
        val dropped = queuedKeyActions.offer(
            SchemaGateQueue.Entry(editorGeneration, priority, mergeKey, action),
        )
        if (dropped) {
            queueDroppedCount++
            if (queueDroppedCount == 1 || queueDroppedCount % 20 == 0) {
                showHint("方案切换中队列已满，已丢弃 $queueDroppedCount 个按键")
            }
        }
        return true
    }

    /** 无参动作的便捷重载 */
    private fun queueIfSchemaPending(
        priority: SchemaGateQueue.Priority = SchemaGateQueue.Priority.NORMAL,
        mergeKey: String? = null,
        action: () -> Unit,
    ): Boolean = queueCountIfSchemaPending(priority, mergeKey) { action() }

    private var schemaRetryScheduled = false

    /** 冷却到期自动自愈（只排一个） */
    private fun scheduleSchemaRetryAfterCooldown() {
        if (schemaRetryScheduled) return
        schemaRetryScheduled = true
        val delay = schemaRetryBackoff.cooldownRemainingMs(monoNow()) + 50L
        mainHandler.postDelayed({
            schemaRetryScheduled = false
            if (preferences.engineKind != EngineKind.RIME) return@postDelayed
            if (!rimePrepareStarted && rimeInitFailed) {
                prepareRimeIfNeeded()
            } else if (rimePrepareStarted &&
                lastKnownSchema != schemaFor(controller.keyboardKind) &&
                !schemaGatePending
            ) {
                switchRimeSchemaAsync(controller.keyboardKind)
            }
        }, delay)
    }

    /** 切换重试耗尽：布局回退到真实方案对应的种类，不让布局与方案长期不一致 */
    private fun fallbackLayoutToKnownSchema() {
        val known = lastKnownSchema ?: return
        val kind = when (known) {
            RimeRuntime.T9_SCHEMA -> KeyboardKind.T9
            RimeRuntime.JP_SCHEMA -> KeyboardKind.JAPANESE
            else -> KeyboardKind.QWERTY
        }
        if (kind == controller.keyboardKind) return
        controller.applyKeyboardKind(kind)
        suppressKindPreferenceListener = true
        try {
            preferences.keyboardKind = kind
            persistLetterMode()
        } finally {
            suppressKindPreferenceListener = false
        }
        refreshInputView()
        showHint("键盘方案切换失败，已恢复原键盘")
    }

    /**
     * 选词过门：捕获点击时的候选文本与组词，重放时校验仍一致才选，
     * 候选已变（排队按键先重放改了组词）则丢弃，不按过期下标选错词。
     */
    private fun pickCandidateGated(index: Int) {
        val capturedText = controller.candidates.getOrNull(index)?.text
        val capturedComposing = controller.composing.toString()
        val queued = queueIfSchemaPending(SchemaGateQueue.Priority.HIGH) {
            if (controller.composing.toString() != capturedComposing) return@queueIfSchemaPending
            val current = controller.candidates
            val target = when {
                current.getOrNull(index)?.text == capturedText -> index
                capturedText != null -> current.indexOfFirst { it.text == capturedText }
                else -> -1
            }
            if (target >= 0) controller.pickCandidate(target)
        }
        if (!queued) controller.pickCandidate(index)
    }

    /**
     * 分帧重放：每帧最多一小批，不把积压动作同步全量堵主线程；
     * 重放期间新按键继续排队保序；新门控关上则暂停，等再次放行。
     */
    private fun replayQueuedKeys() {
        if (inReplayAction) return
        if (!inputViewVisible) {
            // 键盘隐藏：暂停重放，队列保留，回来续放不串框
            replayScheduled = !queuedKeyActions.isEmpty()
            return
        }
        if (schemaGatePending) {
            // 新门控关上：暂停重放，队列保留，等再次放行续放
            replayScheduled = !queuedKeyActions.isEmpty()
            return
        }
        if (queuedKeyActions.isEmpty()) {
            replayScheduled = false
            queueDroppedCount = 0
            return
        }
        if (clipboardInsertWaitingCommit != null) {
            replayScheduled = true
            return
        }
        replayScheduled = true
        val deadline = monoNow() + REPLAY_FRAME_BUDGET_MS
        var executed = 0
        while (!schemaGatePending && executed < REPLAY_FRAME_MAX_ACTIONS &&
            monoNow() < deadline
        ) {
            queuedKeyActions.discardStale(editorGeneration)
            val entry = queuedKeyActions.poll() ?: break
            if (entry.editorGeneration != editorGeneration) continue
            val count = entry.repeatCount.coerceAtMost(REPLAY_FRAME_MAX_ACTIONS)
            if (entry.repeatCount > count) {
                entry.repeatCount -= count
                queuedKeyActions.addFirst(entry)
            }
            inReplayAction = true
            try {
                runCatching { entry.action(count) }
                    .onFailure { Log.w(TAG, "重放排队按键失败：${it.message}") }
            } finally {
                inReplayAction = false
            }
            executed += count
            if (clipboardInsertWaitingCommit != null) break
        }
        if (!queuedKeyActions.isEmpty() && !schemaGatePending) {
            mainHandler.post { replayQueuedKeys() }
        } else if (queuedKeyActions.isEmpty()) {
            replayScheduled = false
            queueDroppedCount = 0
        }
    }

    private var lastVoiceTypingHintAt = 0L

    /**
     * 语音录音 / 待上屏结果期间打字：禁止盲打（语音结果上屏会 discardComposition，
     * 刚打的组词会被丢掉）。提示并消费按键；语音异常提示态则关面板放行打字。
     */
    private fun voiceTypingBlocked(): Boolean {
        val session = voiceSession ?: return false
        return when (session.currentState) {
            VoiceState.LISTENING, VoiceState.PROCESSING, VoiceState.RESULT -> {
                val now = SystemClock.uptimeMillis()
                if (now - lastVoiceTypingHintAt > 2_000L) {
                    lastVoiceTypingHintAt = now
                    showHint("语音输入中，先结束或取消语音再打字")
                }
                true
            }
            VoiceState.ERROR -> {
                session.cancel()
                false
            }
            VoiceState.IDLE -> false
        }
    }

    override fun onKey(key: KeySpec) {
        // 剪贴板搜索不经引擎，门控期也直通，不被方案切换拖住
        // 表情搜索与剪贴板搜索同理直通搜索框，不入队串到编辑器
        val searching = panelController?.isSearching == true ||
            panelController?.isEmojiSearching == true
        if (!searching) {
            val priority = if (key.type == KeyType.SPACE || key.type == KeyType.ENTER) {
                SchemaGateQueue.Priority.HIGH
            } else {
                SchemaGateQueue.Priority.NORMAL
            }
            if (queueIfSchemaPending(priority) { onKey(key) }) return
        }
        // 剪贴板搜索：按键先给搜索框，不打断、也不污染正在编辑的输入框
        val panel = panelController
        if (panel != null && panel.handleSearchKey(key)) {
            playKeyFeedback(key)
            return
        }
        playKeyFeedback(key)
        if (isTypingKeyType(key.type)) {
            // 语音录音中打字会丢组词：禁止并提示；更多 / 工具箱打开时打字自动收起
            if (voiceTypingBlocked()) return
            panel?.yieldMoreOrToolboxForTyping()
            yieldKeyboardSwitchBarForTyping()
        }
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
        // 搜索态长按不串编辑器：句号进搜索词（剪贴板），其余消费
        if (panelController?.isSearching == true || panelController?.isEmojiSearching == true) {
            if (key.type == KeyType.PUNCTUATION) {
                panelController?.handleSearchKey(
                    KeySpec(KeyType.PERIOD, text = "。"),
                )
            }
            return
        }
        // 门控期：文本类长按（句号 / 换行）排队；语音 / 译模式 / 系统选择器
        // 是瞬时手势，排队重放会错位，直接拦截不执行
        if (!inReplayAction && (schemaGatePending || replayScheduled)) {
            when (key.type) {
                KeyType.PUNCTUATION, KeyType.ENTER ->
                    if (queueIfSchemaPending(SchemaGateQueue.Priority.HIGH) {
                            onKeyLongPress(key)
                        }
                    ) {
                        return
                    }
                else -> {
                    // 瞬时手势门控期丢弃要让用户知道原因，不静默无反应
                    if (!gateLongPressHintShown) {
                        gateLongPressHintShown = true
                        showHint("方案切换中，稍后再试")
                    }
                    return
                }
            }
        }
        if (key.type == KeyType.LANGUAGE) {
            getSystemService(InputMethodManager::class.java)?.showInputMethodPicker()
        } else if (key.type == KeyType.PUNCTUATION) {
            if (voiceTypingBlocked()) return
            panelController?.yieldMoreOrToolboxForTyping()
            yieldKeyboardSwitchBarForTyping()
            controller.onPunctuationPeriod()
        } else if (key.type == KeyType.ENTER) {
            if (voiceTypingBlocked()) return
            panelController?.yieldMoreOrToolboxForTyping()
            yieldKeyboardSwitchBarForTyping()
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
        // repeat 合并计数入队：长按退格几百个事件只占一条，不填满队列；
        // 重放时按合并次数逐个执行（分帧截断在重放层）
        if (panelController?.isSearching != true &&
            panelController?.isEmojiSearching != true &&
            queueCountIfSchemaPending(
                SchemaGateQueue.Priority.LOW,
                mergeKey = "repeat:${key.type}:${key.text.orEmpty()}",
            ) { count -> repeat(count) { onKeyRepeat(key) } }
        ) {
            return
        }
        playKeyFeedback(key)
        // 搜索态长按退格连发先给面板搜索框，不删编辑器正文
        val panel = panelController
        if (panel != null && panel.handleSearchKey(key)) return
        if (isTypingKeyType(key.type)) {
            if (voiceTypingBlocked()) return
            panel?.yieldMoreOrToolboxForTyping()
            yieldKeyboardSwitchBarForTyping()
        }
        controller.onKeyRepeat(key)
    }

    override fun onKeySwipeDown(key: KeySpec) {
        if (queueIfSchemaPending { onKeySwipeDown(key) }) return
        playKeyFeedback(key)
        if (voiceTypingBlocked()) return
        panelController?.yieldMoreOrToolboxForTyping()
        yieldKeyboardSwitchBarForTyping()
        controller.onLetterSwipeDown(key.text.orEmpty())
    }

    /** 按住上滑：逗号键→句号；第一行字母键→右上角数字（q→1 … p→0） */
    override fun onKeySwipeUp(key: KeySpec) {
        if (queueIfSchemaPending { onKeySwipeUp(key) }) return
        if (voiceTypingBlocked()) return
        panelController?.yieldMoreOrToolboxForTyping()
        when (key.type) {
            KeyType.PUNCTUATION -> {
                playKeyFeedback(key)
                yieldKeyboardSwitchBarForTyping()
                controller.onPunctuationPeriod()
            }

            KeyType.CHARACTER -> {
                val sub = key.subLabel?.singleOrNull() ?: return
                when {
                    sub.isDigit() -> {
                        playKeyFeedback(key)
                        yieldKeyboardSwitchBarForTyping()
                        controller.onLetterSwipeUpDigit(sub.toString())
                    }

                    com.board.ime.keyboard.KeyboardLayouts.HALF_WIDTH_PUNCT.containsKey(sub) -> {
                        playKeyFeedback(key)
                        yieldKeyboardSwitchBarForTyping()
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
        // 语音期间移光标会提交组词、结果落点也变：同打字一并禁止
        if (voiceTypingBlocked()) return
        if (queueCountIfSchemaPending(mergeKey = "cursor:$direction:$steps") { count ->
                controller.moveCursor(direction, steps * count)
            }
        ) {
            return
        }
        controller.moveCursor(direction, steps)
    }

    /**
     * 长按删除键开启删除滑轨。以下情形不启用、回落原长按连删：
     * 搜索态（删除应作用于搜索框）、语音录制中、译模式（预览会改动
     * 原文触发重译）、方案门控期（瞬时手势不排队重放）。
     * 密码 / OTP / 数字敏感框由控制器判定。
     */
    override fun onDeleteSlideBegin(): Int {
        if (panelController?.isSearching == true ||
            panelController?.isEmojiSearching == true
        ) {
            return -1
        }
        if (translateMode || schemaGatePending || replayScheduled) return -1
        if (voiceTypingBlocked()) return -1
        panelController?.yieldMoreOrToolboxForTyping()
        yieldKeyboardSwitchBarForTyping()
        lastDeleteSlideCount = 0
        return controller.beginSlideDelete()
    }

    /** 滑块移动：更新待删预览；字数变化给一记删除反馈（音 / 震动随设置） */
    override fun onDeleteSlideUpdate(count: Int) {
        val applied = controller.updateSlideDelete(count)
        if (applied != lastDeleteSlideCount) {
            lastDeleteSlideCount = applied
            playKeyFeedback(KeySpec(KeyType.BACKSPACE))
        }
    }

    /** 滑块松手：真正删除预览字数 */
    override fun onDeleteSlideCommit(count: Int) {
        lastDeleteSlideCount = 0
        controller.commitSlideDelete(count)
    }

    /** 滑删取消：恢复预览，一字不删 */
    override fun onDeleteSlideCancel() {
        lastDeleteSlideCount = 0
        controller.cancelSlideDelete()
    }

    /**
     * 删除键上滑菜单开启询问：搜索态（删除作用于搜索框）/ 译模式 /
     * 方案门控 / 语音中 / 敏感框（控制器判定）一律禁用。
     */
    override fun onDeleteMenuBegin(): Boolean {
        if (panelController?.isSearching == true ||
            panelController?.isEmojiSearching == true
        ) {
            return false
        }
        if (translateMode || schemaGatePending || replayScheduled) return false
        if (voiceTypingBlocked()) return false
        if (!controller.canClearAroundCursor()) return false
        panelController?.yieldMoreOrToolboxForTyping()
        yieldKeyboardSwitchBarForTyping()
        return true
    }

    /** 上滑菜单命中执行：清空光标前 / 后 / 全部 + 删除反馈 */
    override fun onDeleteMenuAction(action: com.board.ime.ui.DeleteMenuAction) {
        playKeyFeedback(KeySpec(KeyType.BACKSPACE))
        controller.clearAroundCursor(action)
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
        if (voiceEntryBlocked()) return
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
                // 圆形晕开：先截旧主题快照，换色后从点击点扩散覆盖（同帧完成，无闪烁）
                // 多指/长按 repeat 先取消，不绕覆盖层继续输入
                binding?.keyboardView?.cancelActiveTouch()
                val root = binding?.keyboardRoot
                val snapshot = root?.let { com.board.ime.ui.ThemeReveal.capture(it) }
                val tapX = (root as? com.board.ime.ui.TouchPointFrameLayout)?.lastDownX ?: -1f
                val tapY = (root as? com.board.ime.ui.TouchPointFrameLayout)?.lastDownY ?: -1f
                preferences.themeMode = if (darkNow) {
                    com.board.ime.settings.ThemeMode.LIGHT
                } else {
                    com.board.ime.settings.ThemeMode.DARK
                }
                // 同步 AppCompat 夜间模式：只写偏好时设置页仍按旧模式渲染，
                // 主题开关选中项与页面明暗对不上、点已选项像点不动（幂等）
                AppTheme.apply(preferences.themeMode)
                if (root != null) {
                    com.board.ime.ui.ThemeReveal.play(root, snapshot, tapX, tapY)
                } else {
                    snapshot?.recycle()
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
        //    allowRestoreDeleted=false：补抓不是重新复制，当前系统条若刚被删/刚清空，
        //    重开面板绝不能把它复活回来（真实重新复制走 listener，仍可复活）
        captureClipboard(pushToCloud = false, allowRestoreDeleted = false)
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
        // 串行去重：同一条正在插入时连点不重复上屏
        if (!pendingClipboardInsertIds.add(item.id)) return
        val generation = editorGeneration
        val editorInfo = currentInputEditorInfo
        var loadedContent: String? = null
        var loadFinished = false
        var markerReached = false
        clipboardInsertBarrier++
        fun commitLoaded() {
            pendingClipboardInsertIds.remove(item.id)
            clipboardInsertBarrier = (clipboardInsertBarrier - 1).coerceAtLeast(0)
            if (generation != editorGeneration ||
                currentInputEditorInfo?.packageName != editorInfo?.packageName ||
                currentInputEditorInfo?.fieldId != editorInfo?.fieldId ||
                currentInputConnection == null
            ) {
                mainHandler.post { replayQueuedKeys() }
                return
            }
            val content = loadedContent
            if (content.isNullOrEmpty()) {
                // 先读后提交：读失败不先提交组词，组词原样保留
                Toast.makeText(
                    this@BoardInputMethodService,
                    "这条内容已不可读（文件可能已被清理）",
                    Toast.LENGTH_SHORT,
                ).show()
                mainHandler.post { replayQueuedKeys() }
                return
            }
            // 内容读好才结束组词（原样），顺序冻结在标记位置
            if (controller.hasComposition) controller.commitCompositionAsIs()
            if (!controller.pasteText(content)) {
                Toast.makeText(
                    this@BoardInputMethodService,
                    "上屏失败，内容仍在剪贴板历史中",
                    Toast.LENGTH_SHORT,
                ).show()
            } else {
                serviceScope.launch {
                    clipboardWriteMutex.withLock {
                        clipboardRepository?.markUsed(item.id)
                        clipboardRepository?.markRead(item.id)
                    }
                }
            }
            mainHandler.post { replayQueuedKeys() }
        }
        // 顺序标记入队：标记前按键先重放，标记后按键在屏障后排队，
        // 内容异步读完也不会被后续按键超车（顺序不反转）
        val dropped = queuedKeyActions.offer(
            SchemaGateQueue.Entry(generation, SchemaGateQueue.Priority.HIGH, null) {
                markerReached = true
                if (loadFinished) {
                    commitLoaded()
                } else {
                    // 暂停重放等内容读完，读完回调直接提交并续放
                    clipboardInsertWaitingCommit = { commitLoaded() }
                }
            },
        )
        if (dropped) {
            pendingClipboardInsertIds.remove(item.id)
            clipboardInsertBarrier = (clipboardInsertBarrier - 1).coerceAtLeast(0)
            showHint("方案切换中队列已满，剪贴板插入已丢弃")
            return
        }
        replayScheduled = true
        serviceScope.launch {
            loadedContent = clipboardRepository?.loadContent(item.id)
            mainHandler.post {
                loadFinished = true
                val waiting = clipboardInsertWaitingCommit
                if (markerReached && waiting != null) {
                    clipboardInsertWaitingCommit = null
                    waiting()
                } else if (!schemaGatePending) {
                    replayQueuedKeys()
                }
            }
        }
        // 门开着就立即重放（标记在队首附近时直接提交/等待）
        if (!schemaGatePending) mainHandler.post { replayQueuedKeys() }
        // 读内容超时兜底：10s 未完成按不可读处理，屏障不永堵
        mainHandler.postDelayed({
            if (!loadFinished) {
                loadFinished = true
                loadedContent = null
                val waiting = clipboardInsertWaitingCommit
                if (markerReached && waiting != null) {
                    clipboardInsertWaitingCommit = null
                    waiting()
                } else if (!schemaGatePending) {
                    replayQueuedKeys()
                }
            }
        }, 10_000L)
    }

    /** 用户查看了某条内容（点按 / 长按 / 预览）→ 取消未读保护，恢复正常 1 小时生命周期 */
    private fun markClipboardSeen(id: Long) {
        serviceScope.launch {
            clipboardWriteMutex.withLock { clipboardRepository?.markRead(id) }
        }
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

    private fun toggleClipboardPinned(item: ClipboardSummary) {
        // 原子翻转（SQL 内 NOT），连点两次 = 翻两次，不读旧快照
        serviceScope.launch {
            clipboardWriteMutex.withLock { clipboardRepository?.togglePinned(item.id) }
        }
    }

    private fun toggleClipboardFavorite(item: ClipboardSummary) {
        serviceScope.launch {
            clipboardWriteMutex.withLock { clipboardRepository?.toggleFavorite(item.id) }
        }
    }

    private fun deleteClipboardItem(item: ClipboardSummary) {
        serviceScope.launch {
            clipboardWriteMutex.withLock { clipboardRepository?.remove(item.id) }
        }
    }

    /** 清空历史；默认保留固定 / 收藏，只有勾选后才一起删 */
    private fun clearClipboardHistory(includeProtected: Boolean) {
        serviceScope.launch {
            val removed = clipboardWriteMutex.withLock {
                clipboardRepository?.clearHistory(includeProtected) ?: 0
            }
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
    /**
     * @param pushToCloud 打开面板时的补抓要传 false：只入库，不产生上传
     * @param allowRestoreDeleted 打开面板时的补抓要传 false：命中已删条目不复活；
     *        系统监听回调（真实重新复制）保持默认 true
     */
    private fun captureClipboard(
        pushToCloud: Boolean = true,
        allowRestoreDeleted: Boolean = true,
    ) {
        val manager = clipboardManager ?: return
        val clip = runCatching { manager.primaryClip }.getOrNull() ?: return
        if (clip.itemCount == 0) return

        val systemSensitive = Build.VERSION.SDK_INT >= 33 &&
            clip.description?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true
        // Phase 1-E：图片**优先按 MIME 判定**，绝不把图片 URI 当普通文本处理
        val imageUri = clipImageUri(clip)
        if (imageUri != null) {
            captureClipboardImage(imageUri, pushToCloud && !systemSensitive, allowRestoreDeleted)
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
                allowRestoreDeleted = allowRestoreDeleted,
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
    private fun captureClipboardImage(
        uri: Uri,
        pushToCloud: Boolean,
        allowRestoreDeleted: Boolean = true,
    ) {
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
                allowRestoreDeleted = allowRestoreDeleted,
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
        // 拟物琴键多两行（显示屏+旋钮/走带），内容区同步补齐，总高度不跳
        val keyboardHeight = (metrics?.keyboardHeightPx(binding.keyboardView.keyboardLayout.rowCount) ?: 0) +
            binding.keyboardView.pianoExtraHeightPx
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

    /**
     * 系统返回键：面板逐级关闭（更多 / 常用语 / 翻译 / 语音 / 剪贴板 /
     * 表情 / 工具箱 / 切换条 / 候选展开），不收起整个键盘；
     * 翻译关闭清会话数据，语音返回取消识别。无面板时才交给系统。
     */
    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent?): Boolean {
        if (keyCode == android.view.KeyEvent.KEYCODE_BACK) {
            if (voicePrivacyCard != null) {
                dismissVoicePrivacyCard()
                return true
            }
            val panel = panelController
            val action = panel?.let {
                com.board.ime.ui.panel.PanelBackLogic.actionFor(it.currentState)
            }
            if (panel != null && action != null &&
                action != com.board.ime.ui.panel.PanelBackLogic.Action.NONE
            ) {
                when (action) {
                    com.board.ime.ui.panel.PanelBackLogic.Action.CLIPBOARD_BACK ->
                        panel.handleClipboardBack()
                    com.board.ime.ui.panel.PanelBackLogic.Action.COLLAPSE_CANDIDATES ->
                        panel.collapseCandidates()
                    com.board.ime.ui.panel.PanelBackLogic.Action.EMOJI_BACK ->
                        panel.handleEmojiBack()
                    com.board.ime.ui.panel.PanelBackLogic.Action.CLOSE_TOOLBOX ->
                        panel.closeToolbox()
                    com.board.ime.ui.panel.PanelBackLogic.Action.CLOSE_KEYBOARD_SWITCH ->
                        panel.closeKeyboardSwitch()
                    com.board.ime.ui.panel.PanelBackLogic.Action.CLOSE_MORE ->
                        panel.closeMore()
                    com.board.ime.ui.panel.PanelBackLogic.Action.CLOSE_PHRASES ->
                        panel.closePhrases()
                    com.board.ime.ui.panel.PanelBackLogic.Action.CLOSE_TRANSLATION ->
                        translationSession().close()
                    com.board.ime.ui.panel.PanelBackLogic.Action.CANCEL_VOICE ->
                        voiceSession?.cancel() ?: panel.closeVoice()
                    com.board.ime.ui.panel.PanelBackLogic.Action.NONE -> Unit
                }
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
            EngineKind.RIME -> RimeEngine(englishPersonalFile = java.io.File(filesDir, "english_personal.tsv"))
            EngineKind.BASIC -> BasicEngine(letterMode, java.io.File(filesDir, "english_personal.tsv"))
        }
        rimeEngine = newEngine as? RimeEngine
        // 新引擎回填 custom_phrase 识别表缓存：隐私门不因切引擎短暂失效
        rimeEngine?.setCustomPhraseWords(customPhraseWordsCache)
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
        // 换引擎种类重建控制器前捕获旧层，建好后恢复：
        // 否则 onStartInput(keepLayer=true) 保留的是新控制器默认字母层，
        // 停在 123 / 符号页（含页码）会全丢
        val oldMode = controller.mode
        val oldSymbolPage = controller.currentSymbolPage
        val oldLetterMode = controller.letterMode
        buildController(desired, initialLetterMode())
        controller.restoreLayer(oldMode, oldSymbolPage, oldLetterMode)
        // 新控制器 / 引擎默认是「联想开启」：立刻按当前编辑器重接隐私门，
        // 不能等下次进入输入框才关（密码 / 禁止个性化学习框会漏学习）
        val info = currentInputEditorInfo
        sensitiveEditor = isSensitiveEditor(info)
        emailOrUrlEditor = isEmailOrUrlEditor(info)
        otpEditor = EditorClassification.isOtp(info)
        if (sensitiveEditor || emailOrUrlEditor || otpEditor) {
            translateMode = false
            liveGeneration++
            liveTranslateJob?.cancel()
            lastLiveSource = null
            committedLiveLine = null
            injectLiveTranslation(null)
        }
        if (info != null) {
            controller.onStartInput(currentInputConnection, info, keepLayer = true)
        }
        if (desired == EngineKind.RIME) {
            prepareRimeIfNeeded()
        }
    }

    private fun prepareRimeIfNeeded() {
        if (rimePrepareStarted || preferences.engineKind != EngineKind.RIME) return
        // 失败重试走退避：冷却内不重复初始化（打开键盘/切换/首键都会再触发）
        if (rimeInitFailed && !schemaRetryBackoff.canRetry(monoNow())) {
            scheduleSchemaRetryAfterCooldown()
            return
        }
        rimePrepareStarted = true
        // 重试时关门排队按键（首次初始化用户还没打字，不关门）；
        // 等部署锁期间不超时，拿到锁后心跳续期
        val gateToken = if (rimeInitFailed) {
            commitCompositionBeforeDeploy()
            acquireSchemaGate(waitingForDeployLock = true).also {
                releaseSupersededWaitingGates(it)
            }
        } else {
            0L
        }
        val job = serviceScope.launch {
            var opened = false
            var actualSchema: String? = null
            try {
                val result = RimeDeployCoordinator.withDeploy(
                    gate = false,
                    heartbeatToken = gateToken,
                ) {
                    if (gateToken != 0L) markGateDeployStarted(gateToken)
                    val installed = RimeRuntime.initialize(
                        this@BoardInputMethodService,
                        BuildConfig.VERSION_NAME,
                    )
                    runCatching { dictionaryRepository.syncRimeSchemaConfig() }
                    val deployed = installed &&
                        RimeRuntime.deploy(fullCheck = RimeRuntime.dataWasReinstalled)
                    val openedInner = deployed &&
                        RimeRuntime.openSession(schemaFor(preferences.keyboardKind))
                    if (openedInner) {
                        appliedRimeOptions = dictionaryRepository.currentSchemaOptions()
                    }
                    openedInner to if (openedInner) RimeRuntime.currentSchema() else null
                }
                opened = result.first
                actualSchema = result.second
            } catch (throwable: Throwable) {
                if (throwable is CancellationException) throw throwable
                Log.e(TAG, "Rime 初始化异常：${throwable.message}", throwable)
            } finally {
                if (!opened) {
                    // 初始化失败不锁死：记退避，下次打开键盘/切换/首键重试
                    rimePrepareStarted = false
                    rimeInitFailed = true
                    schemaRetryBackoff.recordFailure(
                        monoNow(), incidentId = gateToken,
                    )
                } else {
                    rimeInitFailed = false
                }
                mainHandler.post {
                    if (actualSchema != null) {
                        lastKnownSchema = actualSchema
                        schemaEverReady = true
                        schemaRetryBackoff.recordSuccess()
                    }
                    if (opened) {
                        Log.i(TAG, "Rime 就绪：schema=$actualSchema")
                    } else {
                        Log.w(TAG, "Rime 未就绪：${RimeRuntime.lastError}")
                        if (schemaRetryBackoff.shouldHint(monoNow())) {
                            showHint("中文引擎初始化失败，稍后自动重试")
                        }
                    }
                    refreshInputView()
                    if (gateToken != 0L) releaseSchemaGate(gateToken)
                    if (opened && actualSchema != schemaFor(controller.keyboardKind) &&
                        !schemaGatePending
                    ) {
                        switchRimeSchemaAsync(controller.keyboardKind)
                    }
                }
            }
        }
        job.invokeOnCompletion { cause ->
            if (cause != null) {
                rimePrepareStarted = false
                if (gateToken != 0L) releaseSchemaGate(gateToken)
            }
        }
    }

    private fun persistLetterMode() {
        if (preferences.mode != controller.letterMode) {
            preferences.mode = controller.letterMode
        }
    }

    /**
     * 切换条点选键盘种类：先切布局并立即刷新（键盘窗口不退出、新布局
     * 当帧可见），再持久化，Rime 方案切换全部丢后台。
     * 组词在 applyKeyboardKind 内安全清理（提交首选/混合串上屏）。
     *
     * 旧顺序是写偏好（监听同步重入 setLetterMode）→ 切种类 →
     * 主线程同步 select_schema → 最后才 refreshInputView：
     * select_schema 要等 RimeRuntime 锁（后台部署/同步持锁时更久）
     * 并加载目标方案词典，主线程被堵住，新布局迟迟不画，
     * 真机表现为键盘退出、过一阵才换好。
     */
    private fun switchKeyboardKind(next: KeyboardKind) {
        // 不以 preferences 提前返回：设置里改过种类时 controller 可能还没同步，
        // applyKeyboardKind 内部对同种类有守卫，重复设置偏好无害
        controller.applyKeyboardKind(next)
        refreshInputView()
        suppressKindPreferenceListener = true
        try {
            preferences.keyboardKind = next
            // 同步语言偏好：日语键盘记「日」、九键记「中」、全键盘保留用户上次的语言
            persistLetterMode()
        } finally {
            suppressKindPreferenceListener = false
        }
        switchRimeSchemaAsync(next)
    }

    /**
     * 键盘种类变化后在后台切换 Rime 方案（快速 select 与慢速部署都不占主线程）。
     * 串行 + 代际：连切多次只执行最后一次的目标方案。
     */
    private fun switchRimeSchemaAsync(kind: KeyboardKind) {
        if (preferences.engineKind != EngineKind.RIME) return
        if (!rimePrepareStarted) {
            // 首次初始化失败：切换触发重试，初始化按当前种类方案开会话
            prepareRimeIfNeeded()
            return
        }
        // 自愈/切换前提交现有组词，防会话重置吞掉（种类切换已在
        // applyKeyboardKind 提交过，这里无组词即无操作）
        commitCompositionBeforeDeploy()
        val gateToken = acquireSchemaGate(waitingForDeployLock = true)
        releaseSupersededWaitingGates(gateToken)
        val generation = ++schemaSwitchGeneration
        launchSchemaSwitch(kind, gateToken, generation, attempt = 1)
    }

    private fun launchSchemaSwitch(
        kind: KeyboardKind,
        gateToken: Long,
        generation: Long,
        attempt: Int,
    ) {
        val schema = schemaFor(kind)
        val job = serviceScope.launch {
            var ok = false
            var actual: String? = null
            try {
                RimeDeployCoordinator.withDeploy(gate = false, heartbeatToken = gateToken) {
                    // 拿到部署锁才起算门控超时；等待期最新代际保持排队
                    markGateDeployStarted(gateToken)
                    if (generation != schemaSwitchGeneration) return@withDeploy
                    ok = runCatching { RimeRuntime.currentSchema() }.getOrDefault("") == schema
                    var innerAttempt = 0
                    while (!ok && innerAttempt < 2) {
                        innerAttempt++
                        ok = if (RimeRuntime.isReady && RimeRuntime.selectSchema(schema)) {
                            Log.i(TAG, "切换键盘方案 $schema（快速）")
                            true
                        } else {
                            runCatching { dictionaryRepository.syncRimeSchemaConfig() }
                            if (generation != schemaSwitchGeneration) return@withDeploy
                            if (!RimeRuntime.isReady) {
                                false
                            } else {
                                val switched = RimeRuntime.applySchemaChange(schema)
                                Log.i(TAG, "切换键盘方案 $schema（部署 attempt=$innerAttempt） = $switched")
                                switched &&
                                    runCatching { RimeRuntime.currentSchema() }
                                        .getOrDefault("") == schema
                            }
                        }
                    }
                    actual = runCatching { RimeRuntime.currentSchema() }
                        .getOrDefault("").ifEmpty { null }
                }
            } catch (throwable: Throwable) {
                if (throwable is CancellationException) throw throwable
                Log.e(TAG, "切换键盘方案异常：${throwable.message}", throwable)
            } finally {
                mainHandler.post {
                    if (generation != schemaSwitchGeneration) {
                        releaseSchemaGate(gateToken)
                        return@post
                    }
                    lastKnownSchema = actual
                    if (ok) {
                        schemaEverReady = true
                        schemaRetryBackoff.recordSuccess()
                        refreshInputView()
                        releaseSchemaGate(gateToken)
                        syncRimeOptionsIfChanged()
                    } else if (attempt < MAX_SCHEMA_SWITCH_ATTEMPTS) {
                        // 失败保持排队：门不放行，冷却后同 token/代际重试，
                        // 按键不喂旧方案；重试耗尽才布局回退并放行
                        schemaRetryBackoff.recordFailure(
                            monoNow(), incidentId = gateToken + attempt,
                        )
                        if (schemaRetryBackoff.shouldHint(monoNow())) {
                            showHint("键盘方案切换失败，正在重试")
                        }
                        synchronized(gateTokens) { gateWaitingTokens.add(gateToken) }
                        mainHandler.postDelayed({
                            if (generation == schemaSwitchGeneration) {
                                launchSchemaSwitch(kind, gateToken, generation, attempt + 1)
                            } else {
                                releaseSchemaGate(gateToken)
                            }
                        }, schemaRetryBackoff.cooldownRemainingMs(monoNow()) + 50L)
                    } else {
                        schemaRetryBackoff.recordFailure(
                            monoNow(), incidentId = gateToken + attempt,
                        )
                        fallbackLayoutToKnownSchema()
                        refreshInputView()
                        releaseSchemaGate(gateToken)
                    }
                }
            }
        }
        job.invokeOnCompletion { cause ->
            if (cause != null) releaseSchemaGate(gateToken)
        }
    }

    // ------------------------------------------------------------ 视图刷新

    private fun refreshInputView() {
        val binding = binding ?: return
        binding.keyboardView.keyboardLayout = controller.currentLayout
        binding.keyboardView.keyboardMode = controller.mode
        binding.keyboardView.letterLanguage = controller.effectiveLetterMode
        binding.keyboardView.languageIsJapanese = controller.keyboardKind == KeyboardKind.JAPANESE
        binding.keyboardView.languageLocked = controller.languageLocked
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
        // 整窗模糊必须无条件先清：binding 未就绪时下面会提前 return，
        // 若把清除放在 binding 检查之后，旧版本/旧皮肤留下的整窗模糊
        // 在视图建成前永远清不掉。磨砂只给圆钮/候选栏等模块自身
        // 半透材质，不给整个背景，宿主内容保持清晰透出。
        clearWindowBlur()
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
        // 顶栏高度随皮肤：悬浮模块 48dp（圆钮与主条 38dp 等高），其它 56dp
        binding.panelHost.layoutParams = binding.panelHost.layoutParams?.apply {
            height = resolved.topPanelHeight
        }
        binding.keyboardView.applyTheme(resolved)
        binding.keyboardView.minimalMode = preferences.minimalMode
        panelController?.minimalMode = preferences.minimalMode
        panelController?.applyTheme(resolved)

        applyLayoutMetrics(resolved, scope)
        refreshInputView()
    }

    /**
     * 清除整窗模糊：`FLAG_BLUR_BEHIND` 会把键盘窗口背后**整个**
     * 背景都模糊掉，磨砂感应只落在更多圆钮、候选栏及它们融合后
     * 的胶囊上，靠模块自身半透材质实现；背景保持清晰。
     * 每次套主题都清一遍，旧版本/旧皮肤留下的模糊状态不残留。
     */
    private fun clearWindowBlur() {
        val targetWindow = window?.window ?: return
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S) return
        // 两步拆开各自兜底：半径清零失败（个别 ROM 不支持）不能连带
        // 跳过清 FLAG，反之亦然；任一步成功都比整窗模糊残留好。
        runCatching {
            targetWindow.setBackgroundBlurRadius(0)
        }.onFailure { throwable ->
            Log.w(TAG, "清除整窗模糊半径失败：${throwable.message}")
        }
        runCatching {
            targetWindow.clearFlags(
                android.view.WindowManager.LayoutParams.FLAG_BLUR_BEHIND,
            )
        }.onFailure { throwable ->
            Log.w(TAG, "清除整窗模糊 FLAG 失败：${throwable.message}")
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
        // 圆角优先级：外观显式 > 几何显式（已在 metrics 内）> 配色皮肤自带 > 设计默认
        val paletteRadius = theme.paletteKeyCornerRadiusPx
            ?.takeIf { !settingsRepository.geometry(scope).hasCustomRadius }
        val themedMetrics = when {
            keyRadiusOverride != null -> resolved.copy(cornerRadiusPx = keyRadiusOverride)
            paletteRadius != null -> resolved.copy(cornerRadiusPx = paletteRadius)
            else -> resolved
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
            binding.keyboardFloat.background = floatingCard(theme, theme.trayRadiusPx)
            binding.keyboardFloat.foreground = trayOverlay(theme, theme.trayRadiusPx, docked = false)
            // outline 跟随背景板形状（粉白胶囊方角 / 其它主题圆角），
            // 并清掉停靠模式残留的顶角 outline，避免旧圆角裁掉悬浮卡四角
            // 悬浮模块顶栏透明：不能按托盘 outline 裁剪（会裁掉悬浮模块），
            // 阴影只在模块本身，不给整卡 elevation
            binding.keyboardFloat.clipToOutline = !theme.floatingModule
            binding.keyboardFloat.outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
            binding.keyboardFloat.invalidateOutline()
            // 悬浮键盘是独立玻璃卡片：给一层真实阴影与底板区分（停靠模式保持无阴影）
            binding.keyboardFloat.elevation = if (theme.floatingModule) {
                0f
            } else {
                24f * resources.displayMetrics.density
            }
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
        val radius = theme.trayRadiusPx
        view.background = KeyboardTrayDrawable(
            surfaceColor = theme.keyboardBackground,
            isDark = theme.isDark,
            radiusPx = radius,
            density = resources.displayMetrics.density,
            docked = true,
            topInsetPx = trayTopInset(theme),
        )
        view.foreground = trayOverlay(theme, radius, docked = true)
        // 悬浮模块顶栏透明只悬浮模块：按托盘裁剪会裁掉模块，关裁剪
        view.clipToOutline = !theme.floatingModule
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

    /** 悬浮模块：键盘背景只到按键区，工具栏/候选栏区透明透出宿主 */
    private fun trayTopInset(theme: KeyboardTheme): Float =
        if (theme.floatingModule) theme.topPanelHeight.toFloat() else 0f

    private fun floatingCard(theme: KeyboardTheme, radius: Float) = KeyboardTrayDrawable(
        surfaceColor = theme.keyboardBackground,
        isDark = theme.isDark,
        radiusPx = radius,
        density = resources.displayMetrics.density,
        docked = false,
        topInsetPx = trayTopInset(theme),
    )

    private fun trayOverlay(theme: KeyboardTheme, radius: Float, docked: Boolean) =
        KeyboardTrayOverlayDrawable(
            surfaceColor = theme.keyboardBackground,
            isDark = theme.isDark,
            radiusPx = radius,
            density = resources.displayMetrics.density,
            docked = docked,
            topInsetPx = trayTopInset(theme),
        )

    /**
     * 偏好变化按 key 分发，只做受影响的那一小块。
     *
     * 旧实现任何 key 都全量 applyTheme（几何 / 主题 / 布局 / 候选刷新）+
     * 同步 Rime 方案判定：服务自己写的 recent_symbols（每点一个符号）、
     * input_mode（每次切中英）、toolbar_tools 等都会触发一整轮刷新。
     * 现在：无关 key 直接返回，音效只配音效，方案类只同步方案，
     * 外观类才 applyTheme。key 为 null（clear）时全量兜底。
     * （BoardPreferences 的 key 常量是 private companion，这里用落盘字面量，
     * 与 BoardPreferences 里的定义一一对应，改名时两处同步。）
     */
    private fun applyPreferences(key: String? = null) {
        when (key) {
            null -> {
                ensureEngineKind()
                controller.setLetterMode(letterModeFor(preferences.keyboardKind, preferences.mode))
                applyTheme()
                syncRimeOptionsIfChanged()
                configureSound()
            }
            "engine_kind" -> {
                ensureEngineKind()
                refreshInputView()
            }
            "input_mode", "keyboard_kind" -> {
                // 本服务 switchKeyboardKind 内部写入：布局/语言已先行切换，
                // 这里再 setLetterMode 会按旧状态重跑一遍提交与刷新
                if (suppressKindPreferenceListener) return
                if (key == "keyboard_kind" &&
                    preferences.keyboardKind != controller.keyboardKind
                ) {
                    // 外部（设置页/同步）改种类：真切换布局+方案，不只改语言
                    switchKeyboardKind(preferences.keyboardKind)
                    return
                }
                val target = letterModeFor(preferences.keyboardKind, preferences.mode)
                if (controller.letterMode != target) {
                    controller.setLetterMode(target)
                    refreshInputView()
                }
            }
            "theme_mode",
            "candidate_text_size",
            "minimal_mode",
            // 与配色/外观同一防抖时序，键盘可见时不连跳
            -> scheduleThemeRefresh()
            "sound_enabled",
            "sound_volume",
            "sound_style",
            -> configureSound()
            "traditional_output" -> {
                refreshToolActiveStates()
                syncRimeOptionsIfChanged()
            }
            "shuangpin_scheme",
            "fuzzy_enabled",
            "rime_fuzzy_groups",
            -> syncRimeOptionsIfChanged()
            "voice_long_press_ms" ->
                binding?.keyboardView?.longPressDelayMs =
                    preferences.voiceLongPressDelayMs.toLong()
            "candidate_english_gloss_enabled",
            "association_enabled",
            -> refreshInputView()
            // 其余（自动空格 / 双击空格 / 自动大写 / 符号回弹 / 震动 / 翻译语言 /
            // 工具栏布局 / 最近符号表情 / 头像等）都是按键时现读偏好，
            // 或由写入方自己刷新了 UI，这里不做任何全量刷新
            else -> Unit
        }
    }

    private fun configureSound() {
        KeyboardSoundManager.configure(preferences.soundEnabled, preferences.soundVolume)
        KeyboardSoundManager.setStyle(KeyboardSoundManager.SoundStyle.fromName(preferences.soundStyle))
    }

    /**
     * 模糊音 / 繁体 / 双拼变更：重写方案文件 → 重新部署 → 切换方案。
     *
     * 只在 Rime 已经启动过、且配置真的变化时才做；部署在后台线程，不阻塞按键。
     */
    /**
     * @return 是否触发了部署（调用方据此避免叠加方案自愈）
     */
    private fun syncRimeOptionsIfChanged(): Boolean {
        if (preferences.engineKind != EngineKind.RIME) return false
        if (!rimePrepareStarted) {
            if (rimeInitFailed) prepareRimeIfNeeded()
            return rimeInitFailed
        }
        val desired = dictionaryRepository.currentSchemaOptions()
        if (desired == appliedRimeOptions) return false
        commitCompositionBeforeDeploy()
        val gateToken = acquireSchemaGate(waitingForDeployLock = true)
        releaseSupersededWaitingGates(gateToken)
        val generation = ++schemaSwitchGeneration
        launchSyncRimeOptions(desired, gateToken, generation, attempt = 1)
        return true
    }

    private fun launchSyncRimeOptions(
        desired: RimeSchemaOptions,
        gateToken: Long,
        generation: Long,
        attempt: Int,
    ) {
        val job = serviceScope.launch {
            var switched = false
            var actual: String? = null
            try {
                RimeDeployCoordinator.withDeploy(gate = false, heartbeatToken = gateToken) {
                    markGateDeployStarted(gateToken)
                    if (generation != schemaSwitchGeneration) return@withDeploy
                    Log.i(
                        TAG,
                        "Rime 设置变化：双拼=${desired.shuangpin.label} 繁体=${desired.traditional} " +
                            "分组=${desired.fuzzyGroups.size}",
                    )
                    runCatching { dictionaryRepository.syncRimeSchemaConfig() }
                    if (generation != schemaSwitchGeneration) return@withDeploy
                    if (!RimeRuntime.isReady) return@withDeploy
                    val schema = schemaFor(preferences.keyboardKind)
                    switched = RimeRuntime.applySchemaChange(schema)
                    Log.i(TAG, "Rime 方案切换 $schema = $switched")
                    actual = runCatching { RimeRuntime.currentSchema() }
                        .getOrDefault("").ifEmpty { null }
                }
            } catch (throwable: Throwable) {
                if (throwable is CancellationException) throw throwable
                Log.e(TAG, "Rime 设置部署异常：${throwable.message}", throwable)
            } finally {
                mainHandler.post {
                    if (generation != schemaSwitchGeneration) {
                        releaseSchemaGate(gateToken)
                        return@post
                    }
                    lastKnownSchema = actual
                    if (switched) {
                        appliedRimeOptions = desired
                        schemaEverReady = true
                        schemaRetryBackoff.recordSuccess()
                        refreshInputView()
                        releaseSchemaGate(gateToken)
                    } else if (attempt < MAX_SCHEMA_SWITCH_ATTEMPTS) {
                        schemaRetryBackoff.recordFailure(
                            monoNow(), incidentId = gateToken + attempt,
                        )
                        synchronized(gateTokens) { gateWaitingTokens.add(gateToken) }
                        mainHandler.postDelayed({
                            if (generation == schemaSwitchGeneration) {
                                launchSyncRimeOptions(desired, gateToken, generation, attempt + 1)
                            } else {
                                releaseSchemaGate(gateToken)
                            }
                        }, schemaRetryBackoff.cooldownRemainingMs(monoNow()) + 50L)
                    } else {
                        schemaRetryBackoff.recordFailure(
                            monoNow(), incidentId = gateToken + attempt,
                        )
                        if (schemaRetryBackoff.shouldHint(monoNow())) {
                            showHint("键盘方案部署失败，稍后自动重试")
                        }
                        refreshInputView()
                        releaseSchemaGate(gateToken)
                    }
                }
            }
        }
        job.invokeOnCompletion { cause ->
            if (cause != null) releaseSchemaGate(gateToken)
        }
    }

    private fun playKeyFeedback(key: KeySpec) {
        // 语音录制期间不播放按键点击音效（长按空格录音时键盘按键不应出声）
        val voiceState = voiceSession?.currentState
        val recording = voiceState == VoiceState.LISTENING || voiceState == VoiceState.PROCESSING
        if (recording) return
        if (settingsRepository.pianoKeys) {
            // 拟物琴键：按键发合成器音（不同键不同音高），替代普通按键音
            KeyboardSoundManager.playPianoNote(
                com.board.ime.sound.PianoNotes.midiFor(key),
            )
        } else {
            KeyboardSoundManager.play(soundTypeFor(key))
        }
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

    /**
     * `custom_phrase` 全表：进入输入框 / 词库变化时刷新，注入引擎供
     * 隐私门（邮箱 / 网址 / NO_SUGGESTIONS / 禁止个性化学习）内把
     * 自定义词候选降序 / 过滤。按键路径只查引擎内存表，不查库。
     */
    private fun refreshCustomPhraseWords() {
        serviceScope.launch {
            val words = runCatching { dictionaryRepository.customPhraseWords() }
                .getOrDefault(emptyList())
            mainHandler.post {
                customPhraseWordsCache = words
                rimeEngine?.setCustomPhraseWords(words)
            }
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

        /** 方案门控超时自动放行（部署挂死时键盘不锁死） */
        private const val GATE_TIMEOUT_MS = 30_000L
        private const val MAX_SCHEMA_SWITCH_ATTEMPTS = 3

        /** 门控绝对上限：心跳续期也超不过，挂死最终放行 */
        private const val GATE_MAX_LIFETIME_MS = 600_000L

        /** 排队按键分帧重放：每帧动作数与时间预算 */
        private const val REPLAY_FRAME_MAX_ACTIONS = 16
        private const val REPLAY_FRAME_BUDGET_MS = 8L

        /** 外观 / 尺寸变更的合并窗口：60ms 内多次拖动只重绘一次 */
        private const val THEME_REFRESH_DELAY_MS = 60L

        /** 译模式「停一下」的判定：最后一次输入后 450ms 没有新输入才发请求 */
        private const val LIVE_TRANSLATE_DELAY_MS = 450L

        /** 换行自定义词在候选栏的显示长度（完整内容仍会完整上屏） */
        private const val CUSTOM_WORD_DISPLAY_MAX = 10

        /** 计入「学习词使用时间」的汉字词最大长度（更长的整句不算） */
        private const val LEARNED_WORD_MAX_LENGTH = 12

        /** 学习词淡出的临时文件（导出 / 墓碑导入），放在 Rime 用户目录，用完即删 */
        private const val DECAY_EXPORT_FILE = "board_decay_export.txt"
        private const val DECAY_TOMBSTONE_FILE = "board_decay_tombstone.txt"

        /**
         * 译模式只翻译当前行：最多回看这么多字符（多读 1 字探截断）。
         * 当前行超过上限时不翻译并提示，绝不只翻尾巴残留行首。
         */
        private const val LIVE_TRANSLATE_READ_CHARS =
            com.board.ime.translation.LIVE_TRANSLATE_READ_CHARS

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

/**
 * 邮箱 / 网址类输入框判定（纯函数，便于单测；口径在 [EditorClassification]，
 * 控制器与服务共用同一份）。
 */
internal fun isEmailOrUrlInputType(inputType: Int): Boolean =
    EditorClassification.isEmailOrUrlInputType(inputType)

/**
 * 是否「打字」键：按下即应让键盘切换条让位给候选栏 / 工具栏。
 * 含英文 / 数字直输（CHARACTER）、九键、符号、标点、空格、回车、退格；
 * 切层 / 切语言 / Shift / 语音等不算打字，切换条保持。
 */
internal fun isTypingKeyType(type: KeyType): Boolean = when (type) {
    KeyType.CHARACTER, KeyType.T9_DIGIT, KeyType.SYMBOL,
    KeyType.COMMA, KeyType.PERIOD, KeyType.PUNCTUATION,
    KeyType.SPACE, KeyType.ENTER, KeyType.ENTER_NEWLINE,
    KeyType.BACKSPACE,
    -> true

    KeyType.SHIFT, KeyType.LANGUAGE, KeyType.TO_NUMBERS, KeyType.TO_LETTERS,
    KeyType.TO_SYMBOLS, KeyType.TO_MORE_SYMBOLS, KeyType.TO_EXTRA_SYMBOLS,
    KeyType.TO_MAIN_SYMBOLS, KeyType.VOICE, KeyType.RESET,
    KeyType.NOT_IMPLEMENTED,
    -> false
}
