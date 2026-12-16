package com.board.ime.translation

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 翻译面板的状态机（**不引入额外复杂状态**） */
enum class TranslationUiState {
    /** 已打开、还没发起翻译（可以显示原文 + [翻译] ） */
    IDLE,

    /** 请求中：只显示「翻译中…」，不阻塞键盘 */
    LOADING,

    /** 有译文：只显示结果，等用户点 [复制] / [替换] */
    RESULT,

    /** 出错：显示人话原因 */
    ERROR,

    /** 还没配置翻译服务：提示并给出去设置的入口 */
    NOT_CONFIGURED,
}

/**
 * 翻译会话：**原文与译文只存在于这里的内存字段**。
 *
 * 生命周期（与隐私基线一致）：
 * - 打开：读取当前输入框文本（一次性，只放内存）→ 短暂停顿后**自动翻译一次**
 *   （邮箱 / 网址 / 验证码框由宿主传 autoTranslate=false：只显示原文，
 *   用户点 [翻译] 才外发，切语言也不自动重翻）；
 * - 翻译：除打开时的自动翻译外，只有用户点 [翻译] / [重试] 才会再发请求；请求可被取消；
 * - 退出 / 替换 / 失败 / IME 销毁：立即清空 `sourceText`、`resultText`；
 * - **没有历史、没有缓存、没有最近翻译**，也不写任何本地存储与日志。
 *
 * 只持久化**语言选择**（`saveSourceLanguage` / `saveTargetLanguage`），不保存正文。
 */
class TranslationSession(
    private val host: Host,
    private val provider: () -> TranslationProvider?,
    private val scope: CoroutineScope,
    private val loadSourceLanguage: () -> TranslationLanguage,
    private val saveSourceLanguage: (TranslationLanguage) -> Unit,
    private val loadTargetLanguage: () -> TranslationLanguage,
    private val saveTargetLanguage: (TranslationLanguage) -> Unit,
) {

    interface Host {
        fun showTranslationPanel()
        fun hideTranslationPanel()
        fun renderTranslation(
            state: TranslationUiState,
            sourceText: String,
            resultText: String,
            source: TranslationLanguage,
            target: TranslationLanguage,
            message: String,
        )

        /**
         * 捕获当前输入框锚点：已上屏原文（选区或整框，不含未提交拼音）
         * 及其上下文；取不到返回 null。读取不完整时锚点标记 incomplete。
         */
        fun currentInputAnchor(): TranslationAnchor?

        /**
         * 用译文替换锚点原文。实现方必须先校验现状与 [anchor] 一致
         * （不一致什么都不删，返回 AnchorChanged），再丢弃组词、
         * 分块提交；[partialPrefix] 是上次失败已上屏的译文前缀。
         */
        fun replaceCurrentInput(
            anchor: TranslationAnchor,
            text: String,
            partialPrefix: String?,
        ): TranslationReplaceOutcome

        /** 只在用户点 [复制] 时调用；返回是否真的写进了剪贴板 */
        fun copyToClipboard(text: String): Boolean

        /** 替换 / 复制失败等需要用户知道、但面板状态不变时的提示 */
        fun notify(message: String) {}
    }

    var state: TranslationUiState = TranslationUiState.IDLE
        private set

    var sourceLanguage: TranslationLanguage = loadSourceLanguage()
        private set

    var targetLanguage: TranslationLanguage = loadTargetLanguage()
        private set

    // ---- 以下字段就是"翻译数据"的全部：只在内存、退出即清 ----
    private var sourceText: String = ""
    private var resultText: String = ""

    /** 打开面板时捕获的原文锚点：替换前据此校验，不盲删 */
    private var anchor: TranslationAnchor? = null

    /** 上次替换失败已上屏的译文前缀（null = 还没删过原文），重试时作新锚点 */
    private var partialPrefix: String? = null

    private var job: Job? = null

    /** 本次打开是否允许自动外发（打开自动翻 + 切语言自动重翻）；手动点翻译不受限 */
    private var autoTranslateEnabled: Boolean = true

    /**
     * 请求代次：关闭 / 重开 / 切语言后，旧请求即使吞掉取消异常
     * 迟到返回，也不会把旧译文写进新会话。
     */
    private var generation = 0L

    /**
     * 打开面板：读一次当前输入框文本（只放内存）；停顿一下自动翻译一次。
     * [autoTranslate]=false 时不自动外发（邮箱 / 网址 / 验证码框），
     * 等用户点 [翻译]。
     */
    fun open(autoTranslate: Boolean = true) {
        autoTranslateEnabled = autoTranslate
        cancelJob()
        generation++
        anchor = host.currentInputAnchor()
        sourceText = anchor?.sourceText.orEmpty()
        resultText = ""
        partialPrefix = null
        host.showTranslationPanel()
        if (anchor?.incomplete == true && sourceText.isNotBlank()) {
            // 原文读取不完整（超长截断等）：不拿截断文本去翻译，
            // 更不允许之后整段替换残留头尾；请用户选中一段再翻。
            state = TranslationUiState.ERROR
            render(INCOMPLETE_MESSAGE)
            return
        }
        state = if (isProviderReady()) TranslationUiState.IDLE else TranslationUiState.NOT_CONFIGURED
        render()
        if (autoTranslateEnabled && state == TranslationUiState.IDLE &&
            sourceText.isNotBlank()
        ) {
            startTranslation(AUTO_TRANSLATE_DELAY_MS)
        }
    }

    /** 用户点 [翻译] / [重试]：发起一次请求（可被新的请求或关闭取消） */
    fun translate() {
        startTranslation(0L)
    }

    private fun startTranslation(delayMs: Long) {
        if (anchor?.incomplete == true && sourceText.isNotBlank()) {
            state = TranslationUiState.ERROR
            render(INCOMPLETE_MESSAGE)
            return
        }
        val text = sourceText.trim()
        if (text.isEmpty()) {
            state = TranslationUiState.ERROR
            render(TranslationFailure.EmptyText.message)
            return
        }
        val active = provider()
        if (active == null || !active.isConfigured()) {
            state = TranslationUiState.NOT_CONFIGURED
            render()
            return
        }
        cancelJob()
        val gen = ++generation
        state = TranslationUiState.LOADING
        resultText = ""
        partialPrefix = null
        render()
        // 语言在发起时就固定：请求途中切换语言不会把结果标错
        val source = sourceLanguage
        val target = targetLanguage
        job = scope.launch {
            if (delayMs > 0L) delay(delayMs)
            val outcome = active.translate(TranslationRequest(text, source, target))
            // 已关闭 / 重开 / 切语言：迟到结果丢弃，不串进新会话
            if (gen != generation) return@launch
            when (outcome) {
                is TranslationOutcome.Success -> {
                    resultText = outcome.result.translatedText
                    state = TranslationUiState.RESULT
                    render()
                }

                is TranslationOutcome.Failure -> {
                    if (outcome.failure is TranslationFailure.Cancelled) {
                        // 用户已经离开：不覆盖面板状态
                        return@launch
                    }
                    state = TranslationUiState.ERROR
                    resultText = ""
                    render(outcome.failure.message)
                }
            }
        }
    }

    /** 切换源语言（只记住语言选择，不保存正文） */
    fun cycleSourceLanguage() {
        sourceLanguage = nextOf(TranslationLanguage.SOURCE_OPTIONS, sourceLanguage)
        saveSourceLanguage(sourceLanguage)
        render()
        refreshAfterLanguageChange()
    }

    fun cycleTargetLanguage() {
        targetLanguage = nextOf(TranslationLanguage.TARGET_OPTIONS, targetLanguage)
        saveTargetLanguage(targetLanguage)
        render()
        refreshAfterLanguageChange()
    }

    /** 语言变了旧译文就作废：稍等一下再翻，连续切换只发最后一次（禁自动外发时不翻） */
    private fun refreshAfterLanguageChange() {
        if (!autoTranslateEnabled) return
        if (state == TranslationUiState.NOT_CONFIGURED) return
        if (sourceText.isBlank()) return
        startTranslation(LANGUAGE_SWITCH_DELAY_MS)
    }

    /** 用户点 [复制]：写系统剪贴板（不自动做，也不自动写编辑框） */
    fun copyResult() {
        val text = resultText
        if (text.isEmpty()) return
        if (!host.copyToClipboard(text)) {
            // 复制失败译文仍留在面板里，不假装已复制
            host.notify("复制失败，译文仍在面板中")
        }
    }

    /**
     * 用户点 [替换]：校验锚点后用译文替换原文，成功才结束会话并清空内存。
     *
     * 锚点已变化（原文 / 选区被改）或提交失败时**不丢译文**：
     * 面板留在 RESULT，译文可复制；提交失败还可再次点 [替换] 重试
     * （以已上屏前缀为新锚点，不会重复上屏）。
     */
    fun replaceInput() {
        val text = resultText
        val currentAnchor = anchor
        if (text.isEmpty() || currentAnchor == null) return
        when (val outcome = host.replaceCurrentInput(currentAnchor, text, partialPrefix)) {
            TranslationReplaceOutcome.Success -> close()

            TranslationReplaceOutcome.AnchorChanged -> {
                host.notify("原文已变化，未替换；译文已保留，可复制")
                render()
            }

            is TranslationReplaceOutcome.CommitFailed -> {
                partialPrefix = text.take(outcome.committedChars.coerceIn(0, text.length))
                host.notify("替换未完成，译文已保留，可再次点替换重试或复制")
                render()
            }
        }
    }

    /** 用户返回 / 离开翻译面板：取消请求 + 清空翻译数据 */
    fun close() {
        cancelJob()
        generation++
        clearTranslationData()
        state = TranslationUiState.IDLE
        host.hideTranslationPanel()
    }

    /** IME 销毁：取消协程 + 清空 */
    fun release() {
        cancelJob()
        generation++
        clearTranslationData()
        state = TranslationUiState.IDLE
    }

    /** 供 UI 显示：当前是否已经有可复制/可替换的译文 */
    fun hasResult(): Boolean = resultText.isNotEmpty()

    private fun isProviderReady(): Boolean = provider()?.isConfigured() == true

    private fun clearTranslationData() {
        sourceText = ""
        resultText = ""
        anchor = null
        partialPrefix = null
    }

    private fun cancelJob() {
        job?.cancel()
        job = null
    }

    private fun render(message: String = "") {
        host.renderTranslation(
            state = state,
            sourceText = sourceText,
            resultText = resultText,
            source = sourceLanguage,
            target = targetLanguage,
            message = message,
        )
    }

    private fun nextOf(
        options: List<TranslationLanguage>,
        current: TranslationLanguage,
    ): TranslationLanguage {
        val index = options.indexOf(current)
        return options[(index + 1).mod(options.size)]
    }

    private companion object {
        /** 打开面板后的停顿：太短会在用户挑语言时白翻，太长又不像「停一下就翻」 */
        const val AUTO_TRANSLATE_DELAY_MS = 350L

        /** 切语言合并窗口：快速连点几个语言只请求最后停留的那个 */
        const val LANGUAGE_SWITCH_DELAY_MS = 250L

        const val INCOMPLETE_MESSAGE = "文本过长或读取不完整，请选中一段文字再翻译"
    }
}
