package com.board.ime.voice

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import java.io.ByteArrayOutputStream

/**
 * 本地离线语音识别引擎：SenseVoiceSmall(int8) + sherpa-onnx，全程不联网。
 *
 * 设计要点（对应语音需求与隐私要求）：
 * - 所有音频处理在设备本地完成，录音 PCM **只在内存**中短暂存在，绝不落盘、不进日志；
 * - 模型权重缓存在 [OfflineRecognizer] 单例里（懒加载，避免重复初始化），
 *   会话级别的 [com.k2fsa.sherpa.onnx.OfflineStream] 每次识别后立即释放；
 * - 录音采用「先开麦、后台加载模型」：模型首次加载约 1~3 秒，期间音频由
 *   AudioRecord 的大缓冲兜住，不丢开头、不阻塞主线程；
 * - 伪流式：对**累积音频**做离线识别回传 Partial 只更新预览，间隔随
 *   录音时长拉长（见 [VoicePartialSchedule]），且解码在独立线程单飞执行，
 *   不堵录音读取、更不碰主线程；松开后对完整音频做最终识别回传 Final；
 * - 任意时刻调用 [cancel] 都立即丢弃音频缓冲与结果，不提交。
 */
class VoiceInputEngine(
    private val context: Context,
    private val modelManager: VoiceModelManager,
) : VoiceRecognitionEngine {

    override val displayName: String = "本地离线语音识别"

    /** 模型已下载即为就绪（不需要网络 / 凭据） */
    override fun isConfigured(): Boolean = modelManager.isReady()

    override var onEvent: ((VoiceRecognitionEvent) -> Unit)? = null

    override var onVolume: ((Float) -> Unit)? = null

    private val sampleRate = 16000

    /** 模型权重缓存：懒加载单例，避免每次识别都重新初始化 */
    @Volatile
    private var recognizer: OfflineRecognizer? = null

    /**
     * 一次识别会话的全部可变状态。
     *
     * 旧实现把 recording/finalize/cancelled/audioRecord 放在引擎共享字段上：
     * 取消后立刻重开时，旧录音线程会因为共享布尔量被新会话改回 true 而
     * 继续跑，收尾时还会停掉新会话的 AudioRecord、把新会话误杀。
     * 现在每会话一份状态，旧线程只碰自己的 [Session]，事件也只经
     * 本会话捕获的回调发出，并以 [current] 身份校验是否仍是当前会话。
     */
    private class Session(
        val onEvent: ((VoiceRecognitionEvent) -> Unit)?,
        val onVolume: ((Float) -> Unit)?,
    ) {
        @Volatile
        var recording = true

        @Volatile
        var finalize = false

        /** 用户已取消 / 服务销毁：丢弃结果，异常也不回传（避免取消却弹「录音失败」） */
        @Volatile
        var cancelled = false

        @Volatile
        var audioRecord: AudioRecord? = null

        var worker: Thread? = null

        /** Partial 解码单飞：上一轮没解完就不叠加新一轮（长录音防 O(n²) 堆积） */
        val partialBusy = java.util.concurrent.atomic.AtomicBoolean(false)
    }

    /** 当前会话；旧会话与它身份不同即已作废，其事件一律丢弃 */
    @Volatile
    private var current: Session? = null

    /** 全部未退出的录音线程（release 时逐个等，避免触碰已释放的 recognizer） */
    private val workers = mutableSetOf<Thread>()

    /** recognizer 解码互斥：新旧会话短暂并存时不并发调用 native */
    private val recognizeLock = Any()

    @Volatile
    private var released = false

    /** 防止 [start] 被并发调用造成重复初始化（模型加载互斥） */
    private val startLock = Any()

    override fun start(language: VoiceLanguage) {
        synchronized(startLock) {
            if (released) return
            val previous = current
            if (previous != null && previous.recording && !previous.cancelled) return
            if (!modelManager.isReady()) {
                onEvent?.invoke(VoiceRecognitionEvent.Failed(VoiceFailure.ModelNotReady))
                return
            }
            val session = Session(onEvent, onVolume)
            current = session
            // 上一会话若是被取消的，它的麦克风可能还没释放完：
            // 新线程先等它退出再开麦，避免双开 AudioRecord 互相抢占。
            // 上一会话若在正常收尾（已停麦、在做最终识别），不必等。
            val waitFor = previous?.takeIf { it.cancelled }?.worker
            val thread = Thread({
                if (waitFor != null && waitFor !== Thread.currentThread()) {
                    runCatching { waitFor.join(WAIT_PREVIOUS_MS) }
                }
                if (!session.cancelled) runRecognitionLoop(session)
            }, "board-voice-input")
            session.worker = thread
            synchronized(workers) { workers += thread }
            thread.start()
        }
    }

    /** 用户松开：停止收音，做最终识别后回传 [VoiceRecognitionEvent.Final] */
    override fun stop() {
        val session = current ?: return
        if (session.cancelled) return
        session.finalize = true
        session.recording = false
    }

    /** 用户取消 / 手指移出：只作废当前会话，丢弃一切，不回传结果 */
    override fun cancel() {
        val session = current ?: return
        current = null
        session.cancelled = true
        session.finalize = false
        session.recording = false
        // 让阻塞在 AudioRecord.read 的录音线程尽快退出（只停本会话的麦克风）
        runCatching { session.audioRecord?.stop() }
    }

    /**
     * 释放全部资源（服务销毁时调用，多在主线程）。之后对象不再使用。
     *
     * 这里**绝不 join / 等解码锁**：长录音的最终解码可能要数秒，
     * 在主线程等它就是卡死销毁路径。只同步做「作废会话 + 停麦」，
     * 等线程退出与释放 recognizer 全部挪到后台清理线程；
     * [released] 已置位，后续解码入口都会直接放弃，不会再碰 native。
     */
    override fun release() {
        released = true
        val session = current
        current = null
        session?.let {
            it.cancelled = true
            it.finalize = false
            it.recording = false
            runCatching { it.audioRecord?.stop() }
        }
        val pending = synchronized(workers) { workers.toList() }
        Thread({
            // 等全部录音线程退出（每个最多 1.5s），避免其后续再触碰已释放的对象
            pending.forEach { thread ->
                runCatching { thread.join(1500) }
            }
            synchronized(recognizeLock) { releaseRecognizer() }
        }, "board-voice-release").apply { isDaemon = true }.start()
    }

    /** 本会话是否仍是当前会话且未取消（事件出口统一校验） */
    private fun isLive(session: Session): Boolean =
        !session.cancelled && current === session

    private fun emit(session: Session, event: VoiceRecognitionEvent) {
        if (isLive(session)) session.onEvent?.invoke(event)
    }

    // ------------------------------------------------------------ 录音 + 伪流式识别

    private fun runRecognitionLoop(session: Session) {
        try {
            // 1) 先开麦：无论模型加载多慢，都不丢用户开头说的话
            val ar = initAudioRecord()
            if (ar == null) {
                session.recording = false
                emit(session, VoiceRecognitionEvent.Failed(VoiceFailure.Audio))
                return
            }
            session.audioRecord = ar
            if (session.cancelled) return
            runCatching { ar.startRecording() }

            // 2) 再加载模型（首次约 1~3s，录音在硬件缓冲里继续累积）
            val rec = ensureRecognizer()
            if (rec == null) {
                session.recording = false
                emit(session, VoiceRecognitionEvent.Failed(VoiceFailure.ModelLoadFailed))
                return
            }
            // 加载期间被取消 / 已被新会话取代：直接退出，不发任何事件
            if (!isLive(session)) return

            // 3) 录音循环 + 伪流式识别
            val pcm = ByteArrayOutputStream()
            val buffer = ByteArray(sampleRate / 10 * 2) // 100ms 的 16bit PCM = 3200 字节
            var lastPartialAt = 0L

            while (session.recording && !session.finalize && !session.cancelled) {
                val n = ar.read(buffer, 0, buffer.size)
                if (n < 0) {
                    // 录音出错（麦克风被占用 / 系统打断）：上报后退出，finally 释放资源
                    emit(session, VoiceRecognitionEvent.Failed(VoiceFailure.Audio))
                    return
                }
                if (n > 0) {
                    pcm.write(buffer, 0, n)
                    // 时长上限：忘记结束也不能麦克风常开/缓冲无界增长，达上限自动收尾识别
                    if (pcm.size() >= MAX_PCM_BYTES) {
                        session.finalize = true
                        session.recording = false
                        break
                    }
                    // 实时音量：真实麦克风 RMS，归一化到 0..1，驱动声波动画
                    if (isLive(session)) session.onVolume?.invoke(computeVolume(buffer, n))
                }
                val now = System.currentTimeMillis()
                if (now - lastPartialAt >=
                    VoicePartialSchedule.intervalMs(pcm.size(), sampleRate) &&
                    isLive(session)
                ) {
                    lastPartialAt = now
                    // Partial 解码移出录音线程：长录音全量重解码要数秒，
                    // 在录音线程里解会停读 AudioRecord（缓冲溢出丢音、音量停跳）。
                    // 单飞：上一轮没解完就跳过本轮，预览晚一拍无妨。
                    if (session.partialBusy.compareAndSet(false, true)) {
                        val snapshot = pcm.toByteArray()
                        Thread({
                            try {
                                // 排队等解码锁期间已取消 / 已松开收尾：别再解，
                                // 让最终识别尽快拿到锁
                                if (isLive(session) && session.recording) {
                                    val text = recognize(rec, snapshot)
                                    // 解码期间用户已松开：不再发 Partial 把 UI 拉回录音态
                                    if (text.isNotBlank() && session.recording) {
                                        emit(session, VoiceRecognitionEvent.Partial(text))
                                    }
                                }
                            } finally {
                                session.partialBusy.set(false)
                            }
                        }, "board-voice-partial").apply { isDaemon = true }.start()
                    }
                }
            }

            // 4) 停止收音前先排空硬件缓冲：模型加载期间 / 松开瞬间已录下
            // 但还没被 read 到的尾音不能丢（否则短句会被判 TooShort）
            if (session.finalize && !session.cancelled) {
                drainBufferedAudio(ar, pcm)
            }
            stopAndReleaseAudioRecord(session)

            // 5) 最终识别（仅正常结束；取消或已被新会话取代都不发结果）
            if (session.finalize && isLive(session)) {
                val full = pcm.toByteArray()
                if (full.size < MIN_SPEECH_BYTES) {
                    emit(session, VoiceRecognitionEvent.Failed(VoiceFailure.TooShort))
                } else {
                    val text = recognize(rec, full)
                    if (text.isNotBlank()) {
                        emit(session, VoiceRecognitionEvent.Final(text))
                    } else {
                        emit(session, VoiceRecognitionEvent.Failed(VoiceFailure.NoSpeech))
                    }
                }
            }
            // 丢弃本次缓冲（pcm 随函数结束即可回收）
        } catch (e: Exception) {
            session.recording = false
            // 用户取消 / 释放导致的退出不回传错误，只有真正的硬件/识别异常才提示
            emit(session, VoiceRecognitionEvent.Failed(VoiceFailure.Audio))
        } finally {
            session.recording = false
            stopAndReleaseAudioRecord(session)
            // 本会话自然结束才清 current；已被新会话取代时绝不误杀新会话
            synchronized(startLock) {
                if (current === session) current = null
            }
            synchronized(workers) { workers -= Thread.currentThread() }
        }
    }

    /**
     * 计算 16bit PCM 的实时音量目标值（0..1），供声波动画使用。
     *
     * 关键：**不做线性 RMS 映射**。16bit 麦克风的正常说话 RMS 只有满幅的 0.005~0.08，
     * 直接归一化会让「说话」长期挤在 0.01~0.1 的低位，声波几乎不动。这里改成：
     *
     * 1. RMS → 分贝（20·log10），把人耳/电平表感知的动态范围压到合理区间；
     * 2. 噪声门限：低于 [NOISE_FLOOR_DB] 视为静音 → 0，避免背景底噪让声波一直跳；
     * 3. 非线性映射到 0..1：[CEIL_DB]（大声典型峰值）映射到 1，轻声也有可见反馈。
     *
     * 攻击/释放的平滑放在绘制端（KeyboardView）每帧处理，这里只输出「目标值」。
     * 纯内存计算，不碰磁盘、不写日志。
     */
    private fun computeVolume(pcm: ByteArray, len: Int): Float {
        val samples = len / 2
        if (samples == 0) return 0f
        var sum = 0L
        for (i in 0 until samples) {
            val lo = pcm[i * 2].toInt() and 0xFF
            val hi = pcm[i * 2 + 1].toInt()
            val s = (lo or (hi shl 8)).toShort().toInt()
            sum += s.toLong() * s
        }
        val rms = kotlin.math.sqrt(sum.toDouble() / samples) / 32768.0
        val db = 20.0 * kotlin.math.log10(maxOf(rms, MIN_RMS))
        return ((db - NOISE_FLOOR_DB) / (CEIL_DB - NOISE_FLOOR_DB))
            .toFloat().coerceIn(0f, 1f)
    }

    /** 识别一段 PCM（16kHz / 16bit / mono → 文本）。不碰磁盘、不写日志。 */
    private fun recognize(rec: OfflineRecognizer, pcm: ByteArray): String =
        synchronized(recognizeLock) {
            if (released) return@synchronized ""
            recognizeLocked(rec, pcm)
        }

    private fun recognizeLocked(rec: OfflineRecognizer, pcm: ByteArray): String {
        val samples = FloatArray(pcm.size / 2)
        for (i in samples.indices) {
            val lo = pcm[i * 2].toInt() and 0xFF
            val hi = pcm[i * 2 + 1].toInt()
            samples[i] = ((lo or (hi shl 8)).toShort()).toInt() / 32768f
        }
        val stream = rec.createStream()
        try {
            stream.acceptWaveform(samples, sampleRate)
            rec.decode(stream)
            return rec.getResult(stream).text
        } finally {
            stream.release()
        }
    }

    /** 懒加载 + 缓存 recognizer（模型权重）。加载失败返回 null。 */
    private fun ensureRecognizer(): OfflineRecognizer? = synchronized(recognizeLock) {
        if (released) return@synchronized null
        recognizer?.let { return@synchronized it }
        return runCatching {
            // 优先用本地下载的模型（filesDir，可能更新）；否则用内置进 APK 的模型，
            // 后者传 AssetManager，由 sherpa-onnx 直接从 assets 读取，无需复制到磁盘。
            val fromAssets = !modelManager.isLocalReady() && modelManager.isBundled()
            val assetManager = if (fromAssets) context.assets else null
            val modelPath =
                if (fromAssets) VoiceModelManager.ASSETS_MODEL else modelManager.modelFile.absolutePath
            val tokensPath =
                if (fromAssets) VoiceModelManager.ASSETS_TOKENS else modelManager.tokensFile.absolutePath
            val config = OfflineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = sampleRate, featureDim = 80),
                modelConfig = OfflineModelConfig(
                    senseVoice = OfflineSenseVoiceModelConfig(
                        model = modelPath,
                        language = "auto",
                        useInverseTextNormalization = true,
                    ),
                    tokens = tokensPath,
                    numThreads = NUM_THREADS,
                    debug = false,
                    provider = "cpu",
                ),
                decodingMethod = "greedy_search",
            )
            OfflineRecognizer(assetManager = assetManager, config = config).also { recognizer = it }
        }.getOrNull()
    }


    private fun initAudioRecord(): AudioRecord? = runCatching {
        val min = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        // 大缓冲（至少 4 秒）：模型加载期间硬件继续累积，不丢开头
        // 16bit 单声道每秒 sampleRate*2 字节；4 秒 = sampleRate*8
        val size = maxOf(min * 8, sampleRate * 8)
        AudioRecord(
            MediaRecorder.AudioSource.MIC,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            size,
        )
    }.getOrNull()?.also { record ->
        // 构造成功但未初始化（权限被收回 / 设备忙）：释放后按失败处理，
        // 不能把一个 read 永远报错的录音器当可用麦克风
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { record.release() }
        }
    }?.takeIf { it.state == AudioRecord.STATE_INITIALIZED }

    /** 非阻塞排空 AudioRecord 缓冲里已录下的音频（上限即录音总上限） */
    private fun drainBufferedAudio(ar: AudioRecord, pcm: ByteArrayOutputStream) {
        val buffer = ByteArray(sampleRate / 10 * 2)
        while (pcm.size() < MAX_PCM_BYTES) {
            val n = runCatching {
                ar.read(buffer, 0, buffer.size, AudioRecord.READ_NON_BLOCKING)
            }.getOrDefault(-1)
            if (n <= 0) break
            pcm.write(buffer, 0, minOf(n, MAX_PCM_BYTES - pcm.size()))
        }
    }

    private fun stopAndReleaseAudioRecord(session: Session) {
        val ar = session.audioRecord ?: return
        session.audioRecord = null
        runCatching { ar.stop() }
        runCatching { ar.release() }
    }

    private fun releaseRecognizer() {
        recognizer?.let { runCatching { it.release() } }
        recognizer = null
    }

    private companion object {

        /** 取消后重开：等旧录音线程释放麦克风的上限 */
        const val WAIT_PREVIOUS_MS = 3000L

        /** 最长录音 60 秒（16000Hz * 60s * 2 字节） */
        const val MAX_PCM_BYTES = 16000 * 60 * 2

        /** 低于 0.5 秒的音频视为没有有效语音（16000Hz * 0.5s * 2 字节） */
        const val MIN_SPEECH_BYTES = 16000

        /** SenseVoice 解码线程数：2 线程在移动端 CPU 上是速度/功耗的较好折中 */
        const val NUM_THREADS = 2

        /** dB 计算下限（约 -100dB），避免 log(0) 得到负无穷 */
        const val MIN_RMS = 1e-5

        /** 噪声门限：低于 -50dB（RMS≈0.003）视为静音，映射为 0，滤掉背景底噪 */
        const val NOISE_FLOOR_DB = -50.0

        /** 音量上界：-8dB（RMS≈0.4）起映射到 1，让「正常/大声说话」占据高位区间 */
        const val CEIL_DB = -8.0
    }
}
