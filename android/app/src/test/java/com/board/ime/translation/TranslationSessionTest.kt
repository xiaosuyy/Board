package com.board.ime.translation

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 翻译状态机 / 隐私生命周期的验证（**全部离线，不联网**）。
 *
 * 这里验证的是：只有用户点 [翻译] 才调用 provider、复制/替换由用户触发、
 * 退出与失败都会清空内存中的原文译文，且语言选择是唯一被"记住"的东西。
 *
 * **真实百度 API 不在这里验证**（没有凭据），报告中写 NOT VERIFIED。
 */
class TranslationSessionTest {

    private class FakeHost : TranslationSession.Host {
        var inputText: String? = null
        var incomplete = false
        var shown = false
        var hidden = false
        var replaced: String? = null
        var replaceOutcome: TranslationReplaceOutcome = TranslationReplaceOutcome.Success
        var lastPartialPrefix: String? = null
        var copied: String? = null
        var copySucceeds = true
        val notifications = mutableListOf<String>()
        val renders = mutableListOf<Render>()

        data class Render(
            val state: TranslationUiState,
            val sourceText: String,
            val resultText: String,
            val message: String,
        )

        override fun showTranslationPanel() {
            shown = true
        }

        override fun hideTranslationPanel() {
            hidden = true
        }

        override fun renderTranslation(
            state: TranslationUiState,
            sourceText: String,
            resultText: String,
            source: TranslationLanguage,
            target: TranslationLanguage,
            message: String,
        ) {
            renders += Render(state, sourceText, resultText, message)
        }

        override fun currentInputAnchor(): TranslationAnchor? = inputText?.let {
            TranslationAnchor(
                sourceText = it,
                selected = false,
                beforeText = it,
                afterText = "",
                incomplete = incomplete,
            )
        }

        override fun replaceCurrentInput(
            anchor: TranslationAnchor,
            text: String,
            partialPrefix: String?,
        ): TranslationReplaceOutcome {
            lastPartialPrefix = partialPrefix
            if (replaceOutcome is TranslationReplaceOutcome.Success) replaced = text
            return replaceOutcome
        }

        override fun copyToClipboard(text: String): Boolean {
            if (copySucceeds) copied = text
            return copySucceeds
        }

        override fun notify(message: String) {
            notifications += message
        }

        val last: Render get() = renders.last()
    }

    private class CountingProvider(private val outcome: TranslationOutcome) : TranslationProvider {
        var calls = 0
        override val displayName: String = "测试服务"
        override fun isConfigured(): Boolean = true
        override suspend fun translate(request: TranslationRequest): TranslationOutcome {
            calls++
            return outcome
        }
    }

    private fun session(
        host: FakeHost,
        provider: TranslationProvider?,
        saved: MutableList<String> = mutableListOf(),
    ): TranslationSession = TranslationSession(
        host = host,
        provider = { provider },
        scope = CoroutineScope(Dispatchers.Unconfined),
        loadSourceLanguage = { TranslationLanguage.AUTO },
        saveSourceLanguage = { saved += it.code },
        loadTargetLanguage = { TranslationLanguage.ENGLISH },
        saveTargetLanguage = { saved += it.code },
    )

    @Test
    fun openReadsInputButNeverCallsProvider() {
        val host = FakeHost().apply { inputText = "你好" }
        val provider = CountingProvider(TranslationOutcome.Success(
            TranslationResult("[en] 你好", TranslationLanguage.CHINESE, TranslationLanguage.ENGLISH),
        ))
        val subject = session(host, provider)

        subject.open()

        assertTrue(host.shown)
        // 打开后停顿自动翻译：已进入 LOADING，但延迟未到、尚未调用 provider
        assertEquals(TranslationUiState.LOADING, subject.state)
        assertEquals("你好", host.last.sourceText)
        assertEquals("延迟未到不得发起网络请求", 0, provider.calls)
    }

    @Test
    fun translateOnlyOnUserActionAndCopyWritesClipboard() {
        val host = FakeHost().apply { inputText = "你好" }
        val provider = MockTranslationProvider()
        val subject = session(host, provider)

        subject.open()
        subject.translate()

        assertEquals(TranslationUiState.RESULT, subject.state)
        assertEquals("[English] 你好", host.last.resultText)
        assertTrue(subject.hasResult())

        // 复制之前，剪贴板不得被写过；编辑框也不得被写过
        assertNull(host.copied)
        assertNull(host.replaced)

        subject.copyResult()
        assertEquals("[English] 你好", host.copied)
        assertNull("复制不允许自动替换输入框", host.replaced)
    }

    @Test
    fun replaceHandsTextToHostAndClearsMemory() {
        val host = FakeHost().apply { inputText = "你好" }
        val subject = session(host, MockTranslationProvider())

        subject.open()
        subject.translate()
        subject.replaceInput()

        assertEquals("[English] 你好", host.replaced)
        assertTrue("替换后必须关闭面板", host.hidden)
        assertFalse("替换后内存里不得再留有译文", subject.hasResult())
    }

    @Test
    fun closeClearsTranslationData() {
        val host = FakeHost().apply { inputText = "你好" }
        val subject = session(host, MockTranslationProvider())

        subject.open()
        subject.translate()
        assertTrue(subject.hasResult())

        subject.close()

        assertTrue(host.hidden)
        assertFalse(subject.hasResult())
        // 再次打开时不得残留上一次的原文 / 译文
        host.inputText = "世界"
        subject.open()
        assertEquals("世界", host.last.sourceText)
        assertEquals("", host.last.resultText)
    }

    @Test
    fun openWithoutAutoTranslateWaitsForManualTranslate() {
        // B2：邮箱 / 网址 / 验证码框打开面板不自动外发，用户点翻译才发送；
        // 切语言也不自动重翻
        val host = FakeHost().apply { inputText = "user@example.com" }
        val provider = CountingProvider(TranslationOutcome.Success(
            TranslationResult("[en] x", TranslationLanguage.CHINESE, TranslationLanguage.ENGLISH),
        ))
        val subject = session(host, provider)

        subject.open(autoTranslate = false)
        assertEquals(TranslationUiState.IDLE, subject.state)
        assertEquals(0, provider.calls)

        subject.cycleTargetLanguage()
        assertEquals("切语言不得自动外发", 0, provider.calls)

        subject.translate()
        assertEquals(1, provider.calls)
        assertEquals(TranslationUiState.RESULT, subject.state)
    }

    @Test
    fun emptyTextIsRejectedWithoutCallingProvider() {
        val host = FakeHost().apply { inputText = "   " }
        val provider = CountingProvider(
            TranslationOutcome.Success(
                TranslationResult("x", TranslationLanguage.AUTO, TranslationLanguage.ENGLISH),
            ),
        )
        val subject = session(host, provider)

        subject.open()
        subject.translate()

        assertEquals(TranslationUiState.ERROR, subject.state)
        assertEquals(TranslationFailure.EmptyText.message, host.last.message)
        assertEquals("空文本不得联网", 0, provider.calls)
    }

    @Test
    fun missingCredentialsAsksUserToConfigure() {
        val host = FakeHost().apply { inputText = "你好" }
        val subject = session(host, provider = null)

        subject.open()

        assertEquals(TranslationUiState.NOT_CONFIGURED, subject.state)
        // 具体文案由面板负责显示（TranslationPanel 会把 NOT_CONFIGURED 显示成「请先配置翻译服务」）
    }

    @Test
    fun failureShowsHumanMessageAndClearsResult() {
        val host = FakeHost().apply { inputText = "你好" }
        val provider = CountingProvider(TranslationOutcome.Failure(TranslationFailure.Network))
        val subject = session(host, provider)

        subject.open()
        subject.translate()

        assertEquals(1, provider.calls)
        assertEquals(TranslationUiState.ERROR, subject.state)
        assertEquals(TranslationFailure.Network.message, host.last.message)
        assertFalse(subject.hasResult())
    }

    @Test
    fun onlyLanguageChoiceIsPersisted() {
        val host = FakeHost().apply { inputText = "你好" }
        val saved = mutableListOf<String>()
        val subject = session(host, MockTranslationProvider(), saved)

        subject.open()
        subject.translate()
        subject.cycleTargetLanguage()
        subject.cycleSourceLanguage()

        // 保存下来的只有语言 code，永远不含正文
        // 目标：en → jp；源：auto → zh
        assertEquals(listOf("jp", "zh"), saved)
    }

    @Test
    fun closeCancelsInFlightRequest() {
        val host = FakeHost().apply { inputText = "你好" }
        val provider = MockTranslationProvider(delayMillis = 5_000)
        val subject = session(host, provider)

        subject.open()
        subject.translate()
        assertEquals(TranslationUiState.LOADING, subject.state)

        subject.close()

        assertEquals(TranslationUiState.IDLE, subject.state)
        assertTrue(host.hidden)
        assertFalse("取消后不得留下已完成的译文", subject.hasResult())
    }

    @Test
    fun providerErrorCodesUseSourcedMessages() {
        assertTrue(translateProviderMessage("52003").contains("未授权用户"))
        assertTrue(translateProviderMessage("52003").contains("52003"))
        assertTrue(translateProviderMessage("54001").contains("签名错误"))
        assertTrue(translateProviderMessage("54004").contains("余额"))
        // 官方表里没有的码不猜含义，保留原始码方便排查
        assertEquals("翻译服务返回错误（99999）", translateProviderMessage("99999"))
        assertEquals("翻译服务返回了错误", translateProviderMessage(null))
    }

    @Test
    fun replaceAnchorChangedKeepsResult() {
        val host = FakeHost().apply { inputText = "你好" }
        val subject = session(host, MockTranslationProvider())
        subject.open()
        subject.translate()
        host.replaceOutcome = TranslationReplaceOutcome.AnchorChanged

        subject.replaceInput()

        // 原文已变化：不关面板、不丢译文，可复制
        assertFalse(host.hidden)
        assertTrue(subject.hasResult())
        assertEquals(TranslationUiState.RESULT, subject.state)
        assertTrue(host.notifications.isNotEmpty())
        subject.copyResult()
        assertEquals("[English] 你好", host.copied)
    }

    @Test
    fun replaceCommitFailedKeepsResultAndRetriesWithPartialPrefix() {
        val host = FakeHost().apply { inputText = "你好" }
        val subject = session(host, MockTranslationProvider())
        subject.open()
        subject.translate()
        host.replaceOutcome = TranslationReplaceOutcome.CommitFailed(3)

        subject.replaceInput()

        assertFalse(host.hidden)
        assertTrue("提交失败不得丢译文", subject.hasResult())
        assertNull(host.replaced)

        // 重试：把已上屏前缀交给宿主作新锚点，成功后才关闭
        host.replaceOutcome = TranslationReplaceOutcome.Success
        subject.replaceInput()
        assertEquals("[En", host.lastPartialPrefix)
        assertEquals("[English] 你好", host.replaced)
        assertTrue(host.hidden)
        assertFalse(subject.hasResult())
    }

    @Test
    fun copyFailureKeepsResultAndNotifies() {
        val host = FakeHost().apply {
            inputText = "你好"
            copySucceeds = false
        }
        val subject = session(host, MockTranslationProvider())
        subject.open()
        subject.translate()

        subject.copyResult()

        assertNull(host.copied)
        assertTrue(subject.hasResult())
        assertTrue(host.notifications.isNotEmpty())
    }

    @Test
    fun incompleteAnchorIsNotTranslated() {
        val host = FakeHost().apply {
            inputText = "很长的文本"
            incomplete = true
        }
        val provider = CountingProvider(
            TranslationOutcome.Success(
                TranslationResult("x", TranslationLanguage.AUTO, TranslationLanguage.ENGLISH),
            ),
        )
        val subject = session(host, provider)

        subject.open()
        subject.translate()

        assertEquals(TranslationUiState.ERROR, subject.state)
        assertEquals("截断原文不得拿去翻译", 0, provider.calls)
        assertFalse(subject.hasResult())
    }

    @Test
    fun staleResultAfterCloseAndReopenIsDropped() {
        val host = FakeHost().apply { inputText = "你好" }
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val slowProvider = object : TranslationProvider {
            override val displayName: String = "慢服务"
            override fun isConfigured(): Boolean = true
            override suspend fun translate(request: TranslationRequest): TranslationOutcome {
                // 模拟吞掉取消异常的 provider：取消后仍迟到返回
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    gate.await()
                }
                return TranslationOutcome.Success(
                    TranslationResult("旧译文", TranslationLanguage.AUTO, TranslationLanguage.ENGLISH),
                )
            }
        }
        val subject = session(host, slowProvider)
        subject.open()
        subject.translate()
        assertEquals(TranslationUiState.LOADING, subject.state)

        subject.close()
        host.inputText = "世界"
        subject.open()
        gate.complete(Unit)

        assertFalse("旧会话译文不得串进新会话", subject.hasResult())
        assertEquals("世界", host.last.sourceText)
    }

    @Test
    fun releaseClearsEverything() {
        val host = FakeHost().apply { inputText = "你好" }
        val subject = session(host, MockTranslationProvider())

        subject.open()
        subject.translate()
        subject.release()

        assertFalse(subject.hasResult())
        assertEquals(TranslationUiState.IDLE, subject.state)
    }
}
