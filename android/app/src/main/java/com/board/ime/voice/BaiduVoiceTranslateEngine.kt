package com.board.ime.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Base64
import android.util.Log
import com.board.ime.translation.TranslationCredentials
import com.board.ime.translation.translateProviderMessage
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.max

/**
 * 语音翻译（百度**翻译开放平台** `/api/trans/v2/voicetrans`）。
 *
 * 这条路径**复用用户已有的翻译凭据**（APPID + 密钥），不需要另开智能云账号。
 *
 * 官方契约（语音翻译 API 接入文档）：
 * - `POST https://fanyi-api.baidu.com/api/trans/v2/voicetrans`，`Content-Type: application/json`
 * - 头：`X-Appid` / `X-Timestamp`(10 位) / `X-Sign`
 *   `X-Sign = base64(hmac_sha256(key=密钥, msg = appid + timestamp + voiceBase64))`
 * - body：`from` / `to` / `format`(pcm|wav|amr|m4a) / `voice`(音频 base64)
 * - 限制：**必须是完整录音，≤60 秒**；采样率 16000/8000、16bit、单声道；base64 前 ≤4MB；
 *   非中文语种只支持 pcm
 * - 返回：`{code, msg, data:{source(识别原文), target(译文), target_tts}}`，`code==0` 才算成功
 *
 * 因此它**没有 partial**（要等整段上传完），面板在识别期间显示"处理中"。
 *
 * 隐私：PCM 只存在于**内存** `ByteArrayOutputStream`，上传后立即丢弃；
 * 不写文件、不做 wav/pcm 缓存、不打印音频/原文/译文/凭据。
 */
class BaiduVoiceTranslateEngine(
    private val credentialsProvider: () -> TranslationCredentials,
    private val client: OkHttpClient = defaultClient(),
) : VoiceRecognitionEngine {

    override val displayName: String = "百度翻译 · 语音翻译"

    override var onEvent: ((VoiceRecognitionEvent) -> Unit)? = null

    override var onVolume: ((Float) -> Unit)? = null

    private val lock = Any()
    private var recorder: AudioRecord? = null
    private var recordingThread: Thread? = null

    /**
     * 会话代次 + 每会话独立 PCM：取消后上传线程迟到的结果不复活，
     * 重开新会话也不会被旧线程写进共享缓冲 / 误停录音。
     * 音频**只在内存**，上传后立刻丢弃。
     */
    @Volatile
    private var generation = 0L

    @Volatile
    private var recording = false

    /** 在飞的上传请求：取消 / 重开时真中断，不让已取消的音频继续上云 */
    @Volatile
    private var uploadCall: okhttp3.Call? = null

    private var startedAt = 0L

    private fun isCurrent(gen: Long): Boolean = gen == generation

    override fun isConfigured(): Boolean = credentialsProvider().isComplete

    @SuppressLint("MissingPermission")
    override fun start(language: VoiceLanguage) {
        val gen = synchronized(lock) { ++generation }
        if (!isConfigured()) {
            emit(gen, VoiceRecognitionEvent.Failed(VoiceFailure.NotConfigured))
            return
        }
        teardown()
        runCatching { uploadCall?.cancel() }
        uploadCall = null
        // 说哪种语言 → 译到另一种（中文模式：zh→en；英文模式：en→zh）
        val fromCode = if (language == VoiceLanguage.CHINESE) "zh" else "en"
        val toCode = if (language == VoiceLanguage.CHINESE) "en" else "zh"
        startedAt = System.currentTimeMillis()
        val pcm = ByteArrayOutputStream()
        sessionPcm = pcm
        sessionFrom = fromCode
        sessionTo = toCode
        if (!startRecording(gen, pcm)) return
        Log.i(TAG, "voice start provider=$displayName")
        // 这条路径没有 partial（要整段上传），先给一个占位提示，避免用户以为没反应
        emit(gen, VoiceRecognitionEvent.Partial("正在录音…再次点击语音结束"))
    }

    /** 当前会话的 PCM 与语言方向（stop 时按代次取走） */
    @Volatile
    private var sessionPcm: ByteArrayOutputStream? = null
    private var sessionFrom = "zh"
    private var sessionTo = "en"


    /** 结束录音 → 上传整段音频 → 得到译文 */
    override fun stop() {
        // 原子认领收尾：双击 / 60 秒到点与手动停止并发时只上传一次
        val gen = synchronized(lock) {
            if (!recording) return
            recording = false
            generation
        }
        stopRecording()
        val pcm = sessionPcm
        val audio = if (pcm == null) {
            ByteArray(0)
        } else {
            synchronized(pcm) {
                val bytes = pcm.toByteArray()
                pcm.reset()
                bytes
            }
        }
        if (audio.isEmpty()) {
            emit(gen, VoiceRecognitionEvent.Failed(VoiceFailure.NoSpeech))
            return
        }
        val credentials = credentialsProvider()
        val fromCode = sessionFrom
        val toCode = sessionTo
        Thread(
            { upload(gen, credentials, audio, fromCode, toCode) },
            "board-voice-upload",
        ).start()
    }

    override fun cancel() {
        // 先作废代次：上传线程迟到的结果不复活，也不串进新会话
        synchronized(lock) { generation++ }
        recording = false
        runCatching { uploadCall?.cancel() }
        uploadCall = null
        stopRecording()
        sessionPcm?.let { pcm -> synchronized(pcm) { pcm.reset() } }
        sessionPcm = null
    }

    override fun release() {
        onEvent = null
        cancel()
    }

    // ---------------------------------------------------------------- 录音

    @SuppressLint("MissingPermission")
    private fun startRecording(gen: Long, pcm: ByteArrayOutputStream): Boolean {
        val minBuffer = runCatching {
            AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL, ENCODING)
        }.getOrDefault(-1)
        if (minBuffer <= 0) {
            emit(gen, VoiceRecognitionEvent.Failed(VoiceFailure.Audio))
            return false
        }
        val record = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                CHANNEL,
                ENCODING,
                max(minBuffer, CHUNK_BYTES * 4),
            )
        }.getOrNull()
        if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { record?.release() }
            emit(gen, VoiceRecognitionEvent.Failed(VoiceFailure.Audio))
            return false
        }
        if (!runCatching { record.startRecording() }.isSuccess) {
            runCatching { record.release() }
            emit(gen, VoiceRecognitionEvent.Failed(VoiceFailure.Audio))
            return false
        }
        if (!isCurrent(gen)) {
            runCatching { record.stop() }
            runCatching { record.release() }
            return false
        }
        synchronized(lock) { recorder = record }
        recording = true
        val maxBytes = MAX_SECONDS * SAMPLE_RATE * 2
        val thread = Thread({
            val buffer = ByteArray(CHUNK_BYTES)
            while (recording && isCurrent(gen)) {
                val read = runCatching { record.read(buffer, 0, buffer.size) }.getOrDefault(-1)
                if (read <= 0) {
                    // 用户停止会先把 recording 置 false；仍为 true 说明麦克风故障，
                    // 必须上报并释放，不能让会话假活着占麦
                    if (recording && isCurrent(gen)) {
                        synchronized(lock) { if (isCurrent(gen)) recording = false }
                        stopRecording()
                        emit(gen, VoiceRecognitionEvent.Failed(VoiceFailure.Audio))
                    }
                    break
                }
                synchronized(pcm) {
                    if (pcm.size() + read > maxBytes) {
                        // 官方限制：完整录音 ≤60 秒，到点自动收尾上传
                        // （只置 recording=false 而不走 stop 会让麦克风常开、UI 卡死）
                        pcm.write(buffer, 0, max(0, maxBytes - pcm.size()))
                    } else {
                        pcm.write(buffer, 0, read)
                    }
                }
                if (pcm.size() >= maxBytes) {
                    if (isCurrent(gen)) Thread({ stop() }, "board-voice-autostop").start()
                    break
                }
            }
        }, "board-voice-record")
        synchronized(lock) { recordingThread = thread }
        thread.start()
        return true
    }

    private fun stopRecording() {
        val record = synchronized(lock) {
            val current = recorder
            recorder = null
            current
        }
        if (record != null) {
            runCatching { record.stop() }
            runCatching { record.release() }
        }
        val thread = synchronized(lock) {
            val current = recordingThread
            recordingThread = null
            current
        }
        if (thread != null) runCatching { thread.join(AUDIO_JOIN_MS) }
    }

    private fun teardown() = stopRecording()

    // ---------------------------------------------------------------- 上传

    private fun upload(
        gen: Long,
        credentials: TranslationCredentials,
        audio: ByteArray,
        fromCode: String,
        toCode: String,
    ) {
        val started = System.currentTimeMillis()
        var myCall: okhttp3.Call? = null
        val outcome: VoiceRecognitionEvent = try {
            val voice = Base64.encodeToString(audio, Base64.NO_WRAP)
            audio.fill(0) // 原始 PCM 编码完立即清零，不留在堆里等 GC
            val timestamp = (System.currentTimeMillis() / 1000).toString()
            val sign = sign(credentials.appId.trim(), timestamp, voice, credentials.secret.trim())
            val body = JSONObject()
                .put("from", fromCode)
                .put("to", toCode)
                .put("format", "pcm")
                .put("voice", voice)
                .toString()
            val request = Request.Builder()
                .url(ENDPOINT)
                .header("Content-Type", "application/json")
                .header("X-Appid", credentials.appId.trim())
                .header("X-Timestamp", timestamp)
                .header("X-Sign", sign)
                .post(body.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            val call = client.newCall(request)
            myCall = call
            uploadCall = call
            call.execute().use { response ->
                // 响应有界读：target_tts 等字段可能很大，无界 string() 能撑爆内存
                val raw = com.board.ime.translation.readBodyBounded(response.body, MAX_RESPONSE_BYTES)
                    ?: return@use VoiceRecognitionEvent.Failed(VoiceFailure.Service(null))
                if (!response.isSuccessful) {
                    Log.w(TAG, "voice error http=${response.code}")
                    VoiceRecognitionEvent.Failed(VoiceFailure.Service("HTTP ${response.code}"))
                } else {
                    val json = runCatching { JSONObject(raw) }.getOrNull()
                    if (json == null) {
                        VoiceRecognitionEvent.Failed(VoiceFailure.Service(null))
                    } else {
                        val code = json.optInt("code", -1)
                        if (code != 0) {
                            // 只记错误码，不打原始 JSON、不打音频
                            Log.w(TAG, "voice error code=$code")
                            VoiceRecognitionEvent.Failed(VoiceFailure.Service(code.toString()))
                        } else {
                            val data = json.optJSONObject("data")
                            val source = data?.optString("source").orEmpty()
                            val target = data?.optString("target").orEmpty()
                            if (target.isBlank()) {
                                VoiceRecognitionEvent.Failed(VoiceFailure.NoSpeech)
                            } else {
                                val elapsed = System.currentTimeMillis() - started
                                Log.i(
                                    TAG,
                                    "voice translate ok sourceChars=${source.length} " +
                                        "targetChars=${target.length} elapsedMs=$elapsed",
                                )
                                VoiceRecognitionEvent.Final(target)
                            }
                        }
                    }
                }
            }
        } catch (tls: javax.net.ssl.SSLException) {
            VoiceRecognitionEvent.Failed(VoiceFailure.Network)
        } catch (io: java.io.IOException) {
            VoiceRecognitionEvent.Failed(VoiceFailure.Network)
        } catch (t: Throwable) {
            Log.w(TAG, "voice error kind=${t.javaClass.simpleName}")
            VoiceRecognitionEvent.Failed(VoiceFailure.Service(null))
        } finally {
            if (uploadCall === myCall) uploadCall = null
            Log.i(TAG, "voice upload done elapsedMs=${System.currentTimeMillis() - started}")
        }
        // 取消 / 重开后迟到的上传结果直接丢弃
        emit(gen, outcome)
    }

    /** `X-Sign = base64(hmac_sha256(密钥, appid + timestamp + voiceBase64))` */
    private fun sign(appId: String, timestamp: String, voice: String, secret: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val raw = mac.doFinal("$appId$timestamp$voice".toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(raw, Base64.NO_WRAP)
    }

    private fun emit(gen: Long, event: VoiceRecognitionEvent) {
        if (isCurrent(gen)) onEvent?.invoke(event)
    }

    private companion object {
        const val TAG = "BoardVoice"

        /** 主机取自官方平台域名 fanyi-api.baidu.com + 文档路径 */
        const val ENDPOINT = "https://fanyi-api.baidu.com/api/trans/v2/voicetrans"

        const val SAMPLE_RATE = 16000
        const val CHANNEL = AudioFormat.CHANNEL_IN_MONO
        const val ENCODING = AudioFormat.ENCODING_PCM_16BIT

        /** 官方限制：完整录音不超过 60 秒 */
        const val MAX_SECONDS = 60
        const val CHUNK_BYTES = 3200
        const val AUDIO_JOIN_MS = 500L

        /** 上传响应上限（译文 + TTS base64，4 MiB 足够） */
        const val MAX_RESPONSE_BYTES = 4L * 1024 * 1024

        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            // 凭据与音频不跟随 https→http 降级重定向
            .followSslRedirects(false)
            .build()
    }
}

/** 便于排查：只给长度用的辅助（不参与日志输出内容） */
internal fun String.charCountForLog(): Int = length

/** 复用文本翻译的错误码中文说明（同一平台的 code 体系） */
internal fun voiceCodeMessage(code: String?): String = translateProviderMessage(code)
