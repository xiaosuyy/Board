package com.board.ime.sound

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import com.board.ime.keyboard.KeySpec
import com.board.ime.keyboard.KeyType
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin

/**
 * 拟物琴键的音高映射：白键自然音、黑键半音，像真钢琴布局。
 *
 * - 第一行 QWERTYUIOP（白圆键）：C5 起自然音阶上行
 * - 第二行 ASDFGHJKL（黑圆键）：C#5 起半音上行
 * - 第三行 ZXCVBNM（白圆键）：C4 起自然音阶
 * - 数字行（123 层白圆键）：C6 起自然音阶；符号行（黑圆键）：半音
 * - 功能键：低音区固定音（空格最低、回车/退格区分）
 */
object PianoNotes {
    private val NATURAL = intArrayOf(0, 2, 4, 5, 7, 9, 11)

    fun midiFor(key: KeySpec): Int {
        val text = key.text?.lowercase().orEmpty()
        return when (key.type) {
            KeyType.SPACE -> 48
            KeyType.ENTER, KeyType.ENTER_NEWLINE -> 55
            KeyType.BACKSPACE -> 50
            KeyType.SHIFT -> 53
            KeyType.LANGUAGE -> 57
            KeyType.TO_NUMBERS, KeyType.TO_LETTERS, KeyType.TO_SYMBOLS,
            KeyType.TO_MORE_SYMBOLS, KeyType.TO_EXTRA_SYMBOLS,
            KeyType.TO_MAIN_SYMBOLS -> 52
            else -> when {
                text.length == 1 && text[0] in 'a'..'z' -> letterMidi(text[0])
                text.length == 1 && text[0].isDigit() ->
                    naturalMidi(72, (text[0] - '1').mod(10))
                text.isNotEmpty() -> 61 + (text[0].code % 12)
                else -> 60
            }
        }
    }

    private fun letterMidi(ch: Char): Int {
        val row1 = "qwertyuiop".indexOf(ch)
        if (row1 >= 0) return naturalMidi(72, row1)
        val row2 = "asdfghjkl".indexOf(ch)
        if (row2 >= 0) return 73 + row2
        val row3 = "zxcvbnm".indexOf(ch)
        if (row3 >= 0) return naturalMidi(60, row3)
        return 60
    }

    private fun naturalMidi(base: Int, index: Int): Int =
        base + (index / 7) * 12 + NATURAL[index % 7]

    /** 显示屏音符纵向位置（0=低 1=高），按音高归一 */
    fun staffFraction(midi: Int): Float = ((midi - 48) / 36f).coerceIn(0f, 1f)
}

/**
 * 拟物琴键合成器：AudioTrack 静态缓冲合成正弦+谐波+指数包络。
 *
 * - 四个旋钮参数：TONE（谐波亮度）/ PITCH（移调半音）/ VOLUME（增益）/
 *   TEMPO（衰减时长，数值越大拖尾越长）；持久化到独立偏好文件。
 * - PCM 按 (midi, tone 档, tempo 档) 缓存，快速连打复用缓冲、
 *   轨道池上限 8 路轮转，不爆音不卡；不录音不联网。
 * - 是否出声/基础音量由 [KeyboardSoundManager] 的开关与音量统一控制，
 *   这里只叠加旋钮增益。
 */
object PianoSynth {
    enum class Param(val label: String, val min: Int, val max: Int, val default: Int) {
        TONE("TONE", 0, 100, 80),
        PITCH("PITCH", -12, 12, 0),
        VOLUME("VOLUME", 0, 100, 80),
        TEMPO("TEMPO", 40, 180, 88),
    }

    private const val SAMPLE_RATE = 44100
    private const val MAX_TRACKS = 8
    private const val PREFS = "board_piano"

    private val values = IntArray(Param.entries.size) { Param.entries[it].default }
    @Volatile private var loaded = false
    private var appContext: Context? = null

    private val pcmCache = HashMap<Long, ShortArray>()
    private val tracks = ArrayDeque<AudioTrack>()
    private val handler = Handler(Looper.getMainLooper())

    // 走带：● 录下弹过的音，▶ 回放，■ 停止
    @Volatile var recording = false
        private set
    private val recorded = ArrayList<Int>()
    private var playbackRunnable: Runnable? = null
    @Volatile var playing = false
        private set

    @Synchronized
    fun init(context: Context) {
        appContext = context.applicationContext
        if (loaded) return
        loaded = true
        val prefs = appContext!!.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        Param.entries.forEach { param ->
            values[param.ordinal] = prefs.getInt(param.name, param.default)
                .coerceIn(param.min, param.max)
        }
    }

    fun value(param: Param): Int = values[param.ordinal]

    @Synchronized
    fun setValue(param: Param, raw: Int) {
        val clamped = raw.coerceIn(param.min, param.max)
        if (values[param.ordinal] == clamped) return
        values[param.ordinal] = clamped
        appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            ?.edit()?.putInt(param.name, clamped)?.apply()
    }

    /**
     * 弹一个音。[masterVolume] 是按键音设置音量 0..1，
     * 调用方已确认按键音开关开启；为 0 时静默。
     */
    @Synchronized
    fun play(midi: Int, masterVolume: Float) {
        if (masterVolume <= 0f) return
        if (recording && recorded.size < 256) recorded += midi
        playInternal(midi, masterVolume)
    }

    private fun playInternal(midi: Int, masterVolume: Float) {
        val shifted = (midi + values[Param.PITCH.ordinal]).coerceIn(24, 108)
        val toneBucket = values[Param.TONE.ordinal] / 10
        val tempoBucket = values[Param.TEMPO.ordinal] / 20
        val cacheKey = (shifted.toLong() shl 16) or (toneBucket.toLong() shl 8) or tempoBucket.toLong()
        val pcm = pcmCache.getOrPut(cacheKey) {
            if (pcmCache.size > 96) pcmCache.clear()
            renderPcm(shifted, toneBucket * 10, 40 + tempoBucket * 20)
        }
        val gain = masterVolume * (values[Param.VOLUME.ordinal] / 100f)
        runCatching {
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(pcm.size * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            track.write(pcm, 0, pcm.size)
            track.setVolume(gain.coerceIn(0f, 1f))
            track.play()
            tracks.addLast(track)
            while (tracks.size > MAX_TRACKS) {
                tracks.removeFirst().runCatching { stop(); release() }
            }
            // 播完回收：按缓冲时长延迟释放，不占轨道池
            val durationMs = pcm.size * 1000L / SAMPLE_RATE + 80
            handler.postDelayed({
                synchronized(this) {
                    if (tracks.remove(track)) track.runCatching { stop(); release() }
                }
            }, durationMs)
        }
    }

    /** 正弦基频 + 随 TONE 增强的二/三次谐波，指数衰减包络，无咔哒声 */
    private fun renderPcm(midi: Int, tone: Int, tempo: Int): ShortArray {
        val freq = 440.0 * 2.0.pow((midi - 69) / 12.0)
        // TEMPO 越大拖尾越长：40→0.35s，180→1.1s
        val seconds = 0.35 + (tempo - 40) / 140.0 * 0.75
        val count = (SAMPLE_RATE * seconds).toInt()
        val brightness = tone / 100.0
        val out = ShortArray(count)
        for (i in 0 until count) {
            val t = i.toDouble() / SAMPLE_RATE
            val attack = minOf(1.0, t / 0.004)
            val envelope = attack * exp(-3.2 * t / seconds)
            val phase = 2.0 * PI * freq * t
            val sample = sin(phase) +
                brightness * 0.45 * sin(2 * phase) +
                brightness * brightness * 0.22 * sin(3 * phase)
            out[i] = (sample * envelope * 0.55 * Short.MAX_VALUE)
                .toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return out
    }

    // ------------------------------------------------------------ 走带

    @Synchronized
    fun toggleRecording(): Boolean {
        recording = !recording
        if (recording) recorded.clear()
        return recording
    }

    fun hasRecording(): Boolean = recorded.isNotEmpty()

    /** ▶ 回放录下的音；没录过则弹一段上行音阶示范 */
    @Synchronized
    fun playSequence(masterVolume: Float) {
        stopSequence()
        if (masterVolume <= 0f) return
        val notes = if (recorded.isNotEmpty()) recorded.toList()
        else listOf(60, 64, 67, 72, 76, 79, 84)
        playing = true
        var index = 0
        val stepMs = (60000 / values[Param.TEMPO.ordinal].coerceAtLeast(1) / 2)
            .toLong().coerceIn(120, 600)
        val runnable = object : Runnable {
            override fun run() {
                if (!playing || index >= notes.size) {
                    playing = false
                    return
                }
                synchronized(this@PianoSynth) { playInternal(notes[index], masterVolume) }
                index++
                handler.postDelayed(this, stepMs)
            }
        }
        playbackRunnable = runnable
        handler.post(runnable)
    }

    @Synchronized
    fun stopSequence() {
        playing = false
        playbackRunnable?.let { handler.removeCallbacks(it) }
        playbackRunnable = null
    }
}
