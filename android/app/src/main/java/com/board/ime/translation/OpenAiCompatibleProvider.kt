package com.board.ime.translation

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URI
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

/**
 * OpenAI 格式的自定义翻译接口（`POST {baseUrl}/chat/completions`）。
 *
 * 兼容 DeepSeek、通义千问（DashScope 兼容模式）、Ollama 等：
 * - 请求体走标准 `messages` / `model`；
 * - 系统提示要求「只输出译文」，不解释、不加引号、不加 Markdown；
 * - 解析 `choices[0].message.content`。
 *
 * 安全约束：
 * - 远程地址**必须 HTTPS**；仅本机 / 内网地址（Ollama）允许 HTTP；
 * - API Key 只放在 `Authorization` 头里，日志绝不输出 Key、也不输出请求体；
 * - 日志只记录服务名、HTTP 状态、字符数、耗时；失败时额外记录服务端原始错误说明
 *   （不含原文）。
 */
class OpenAiCompatibleProvider(
    private val settingsProvider: () -> TranslationSettings,
    private val client: OkHttpClient = defaultClient(),
) : TranslationProvider {

    override val displayName: String = "OpenAI 格式接口"

    override fun isConfigured(): Boolean = settingsProvider().openAiReady

    override suspend fun translate(request: TranslationRequest): TranslationOutcome =
        withContext(Dispatchers.IO) {
            val text = request.text
            if (text.isBlank()) {
                return@withContext TranslationOutcome.Failure(TranslationFailure.EmptyText)
            }
            if (text.length > MAX_QUERY_CHARS) {
                return@withContext TranslationOutcome.Failure(TranslationFailure.TooLong)
            }
            val settings = settingsProvider().normalized()
            if (!settings.openAiReady) {
                return@withContext TranslationOutcome.Failure(TranslationFailure.NotConfigured)
            }
            val endpoint = chatCompletionsUrl(settings.baseUrl)
                ?: return@withContext TranslationOutcome.Failure(
                    TranslationFailure.Unexpected("接口地址需为 HTTPS（本机 / 内网可用 HTTP）"),
                )

            val payload = buildPayload(settings.model, request, text)
            val requestBuilder = Request.Builder()
                .url(endpoint)
                .header("Content-Type", JSON_MEDIA_TYPE.toString())
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            if (settings.apiKey.isNotBlank()) {
                requestBuilder.header("Authorization", "Bearer ${settings.apiKey}")
            }
            val call = client.newCall(requestBuilder.build())
            Log.d(TAG, "translate start provider=$displayName endpoint=${endpointHost(endpoint)}")

            val job: Job? = coroutineContext[Job]
            val cancellation = job?.invokeOnCompletion { if (job.isCancelled) call.cancel() }

            val startedAt = System.currentTimeMillis()
            try {
                call.execute().use { response ->
                    val raw = readBodyBounded(response.body, MAX_RESPONSE_BYTES)
                        ?: return@withContext TranslationOutcome.Failure(
                            TranslationFailure.Unexpected("响应过大"),
                        )
                    val elapsed = System.currentTimeMillis() - startedAt
                    if (!response.isSuccessful) {
                        // 不记录服务端错误体：它可能回显原文 / Key，只记状态码
                        Log.w(
                            TAG,
                            "translate failed provider=$displayName http=${response.code} " +
                                "chars=${text.length} elapsedMs=$elapsed",
                        )
                        return@withContext TranslationOutcome.Failure(
                            TranslationFailure.Http(response.code),
                        )
                    }
                    val outcome = parse(raw, request)
                    when (outcome) {
                        is TranslationOutcome.Success -> Log.i(
                            TAG,
                            "translate success provider=$displayName chars=${text.length} elapsedMs=$elapsed",
                        )

                        is TranslationOutcome.Failure -> Log.w(
                            TAG,
                            "translate failed provider=$displayName reason=parse " +
                                "chars=${text.length} elapsedMs=$elapsed",
                        )
                    }
                    outcome
                }
            } catch (ssl: SSLException) {
                Log.w(TAG, "translate failed provider=$displayName reason=tls")
                TranslationOutcome.Failure(TranslationFailure.Tls)
            } catch (io: IOException) {
                // 只记异常类型：message 可能带完整 URL（含路径里的令牌）
                Log.w(TAG, "translate failed provider=$displayName reason=io kind=${io.javaClass.simpleName}")
                if (job?.isCancelled == true) {
                    TranslationOutcome.Failure(TranslationFailure.Cancelled)
                } else {
                    TranslationOutcome.Failure(TranslationFailure.Network)
                }
            } catch (throwable: Throwable) {
                Log.w(TAG, "translate failed provider=$displayName reason=${throwable.javaClass.simpleName}")
                TranslationOutcome.Failure(TranslationFailure.Unexpected(throwable.javaClass.simpleName))
            } finally {
                cancellation?.dispose()
            }
        }

    private fun buildPayload(
        model: String,
        request: TranslationRequest,
        text: String,
    ): String {
        val messages = JSONArray()
            .put(
                JSONObject()
                    .put("role", "system")
                    .put("content", systemPrompt(request, text)),
            )
            .put(JSONObject().put("role", "user").put("content", text))
        return JSONObject()
            .put("model", model)
            .put("temperature", 0.2)
            .put("stream", false)
            .put("messages", messages)
            .toString()
    }

    private fun systemPrompt(request: TranslationRequest, text: String): String {
        val from = request.source.promptName
        return buildString {
            append("You are a professional translation engine. ")
            append("Translate the user's text from $from into ${request.target.promptName}. ")
            append("Output only the translation itself: no explanations, no notes, no quotes, ")
            append("no Markdown fences, and no repetition of the source text. ")
            if (text.contains('\n')) {
                append("Keep the original line breaks and formatting. ")
            }
        }
    }

    private fun parse(raw: String, request: TranslationRequest): TranslationOutcome {
        val json = runCatching { JSONObject(raw) }.getOrNull()
            ?: return TranslationOutcome.Failure(TranslationFailure.Unexpected("响应解析"))
        val choices = json.optJSONArray("choices")
        val content = choices?.optJSONObject(0)
            ?.optJSONObject("message")
            ?.optString("content")
            ?.trim()
            .orEmpty()
        if (content.isEmpty()) {
            return TranslationOutcome.Failure(TranslationFailure.Unexpected("空结果"))
        }
        return TranslationOutcome.Success(
            TranslationResult(
                translatedText = content,
                source = if (request.source == TranslationLanguage.AUTO) {
                    TranslationLanguage.AUTO
                } else {
                    request.source
                },
                target = request.target,
            ),
        )
    }

    /** 只记录主机与端口，不记录路径 / 查询串（可能含访问令牌） */
    private fun endpointHost(endpoint: String): String = runCatching {
        val uri = URI(endpoint)
        "${uri.scheme}://${uri.host}:${uri.port}"
    }.getOrDefault("-")

    companion object {
        private const val TAG = "BoardTranslate"

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        /** 按行翻译的文本远小于此；超过就本地拒绝，不发请求 */
        const val MAX_QUERY_CHARS = 4000

        /** 响应体上限：译文 JSON 很小，超限视为异常响应 */
        const val MAX_RESPONSE_BYTES = 1024L * 1024

        /**
         * 拼接 `chat/completions` 路径；地址不安全时返回 null。
         *
         * - HTTPS：任意主机；
         * - HTTP：只允许本机 / 内网（Ollama、局域网网关），避免公网明文传输。
         */
        internal fun chatCompletionsUrl(baseUrl: String): String? {
            val trimmed = baseUrl.trim().trimEnd('/')
            if (trimmed.isEmpty()) return null
            val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
            val scheme = uri.scheme?.lowercase() ?: return null
            val host = uri.host ?: return null
            // URL 里内嵌凭据 / 查询串 / 片段一律拒绝：凭据会落进明文配置与日志，
            // 查询串后拼路径还会把令牌带进请求路径
            if (uri.userInfo != null || uri.query != null || uri.fragment != null) return null
            val secure = scheme == "https" || (scheme == "http" && isLocalHost(host))
            if (!secure) return null
            return if (trimmed.endsWith("/chat/completions")) {
                trimmed
            } else {
                "$trimmed/chat/completions"
            }
        }

        private fun isLocalHost(host: String): Boolean {
            val normalized = host.lowercase()
            if (normalized == "localhost" || normalized == "[::1]" || normalized == "::1") return true
            if (normalized.endsWith(".local")) return true
            val parts = normalized.split('.').mapNotNull { it.toIntOrNull() }
            if (parts.size != 4 || parts.any { it !in 0..255 }) return false
            return when (parts[0]) {
                10, 127 -> true
                192 -> parts[1] == 168
                172 -> parts[1] in 16..31
                169 -> parts[1] == 254
                else -> false
            }
        }

        /** LLM 通常比词典翻译慢：读超时放宽，但仍然有上限 */
        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(75, TimeUnit.SECONDS)
            // 原文与 Key 不跟随 https→http 降级重定向
            .followSslRedirects(false)
            .build()
    }
}
