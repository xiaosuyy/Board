package com.board.ime.ui

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.board.ime.engine.InputMode
import com.board.ime.keyboard.DeleteSlideMath
import com.board.ime.keyboard.KeyRow
import com.board.ime.keyboard.KeySpec
import com.board.ime.keyboard.KeyType
import com.board.ime.keyboard.KeyboardLayout
import com.board.ime.keyboard.KeyboardLayoutMetrics
import com.board.ime.keyboard.KeyboardLayouts
import com.board.ime.keyboard.SpaceCursorDrag
import com.board.ime.keyboard.SwipeDownGesture
import kotlin.math.min
import kotlin.math.sin

/**
 * Board 自绘键盘。
 *
 * 只做三件事：按布局算矩形、画按键、处理触摸。
 * 具体“按键按下后做什么”由 [OnKeyboardActionListener] 交给 `InputController`，
 * 因此键盘 UI 与输入逻辑完全解耦。
 *
 * 布局宽度全部由单位换算，天然自适应任意屏幕宽度。
 */
class KeyboardView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    /** 按键回调，只在键盘内部做“手势 → 语义按键”的转换 */
    interface OnKeyboardActionListener {
        /** 正常按下并抬起 */
        fun onKey(key: KeySpec)

        /** 长按（语言键打开输入法选择器 / 标点键出句号 / 回车键换行） */
        fun onKeyLongPress(key: KeySpec)

        /** 连续触发（目前用于退格的连续删除） */
        fun onKeyRepeat(key: KeySpec)

        /** 字母键按住下滑（z / x / c / v）：全选 / 剪切 / 复制 / 粘贴 */
        fun onKeySwipeDown(key: KeySpec)

        /** 标点键按住上滑：输入句号（中文「。」/ 英文「.」） */
        fun onKeySwipeUp(key: KeySpec)

        /**
         * 空格键左右滑动移动光标。
         *
         * @param direction -1 = 左，+1 = 右
         * @param steps 本次要移动的字符数（≥1）
         */
        fun onCursorMove(direction: Int, steps: Int)

        /** 长按空格后手指移出空格键：取消本次语音输入（不提交） */
        fun onSpaceVoiceCancel()

        /** 长按空格后松开：停止录音并提交识别结果 */
        fun onSpaceVoiceRelease()

        /**
         * 长按删除键开启删除滑轨。
         *
         * @return 拖满滑轨可删的字数；-1 = 当前不启用滑删
         *   （密码 / OTP / 数字框、搜索态等），视图回落原长按连删
         */
        fun onDeleteSlideBegin(): Int = -1

        /** 滑块移动：待删字数预览更新（右滑回即减少） */
        fun onDeleteSlideUpdate(count: Int) {}

        /** 滑块松手：真正删除预览的 [count] 个字（0 = 不删） */
        fun onDeleteSlideCommit(count: Int) {}

        /** 滑删取消（手势取消 / 切层 / 键盘隐藏）：恢复预览，一字不删 */
        fun onDeleteSlideCancel() {}

        /**
         * 删除键上滑菜单开启询问：敏感框（密码 / OTP / 数字）/ 搜索态等
         * 返回 false 禁用菜单（手势回落普通按键行为，一字不删）。
         */
        fun onDeleteMenuBegin(): Boolean = false

        /** 上滑菜单松手命中项：执行对应清空（取消区松手不回调） */
        fun onDeleteMenuAction(action: DeleteMenuAction) {}
    }

    var listener: OnKeyboardActionListener? = null

    /**
     * 是否响应触摸。设置页里的键盘预览置为 false，让触摸事件交给外层
     * ScrollView 滚动，而不是被键盘吃掉（预览本身不参与真实输入）。
     */
    var touchEnabled: Boolean = true

    var keyboardLayout: KeyboardLayout = KeyboardLayouts.letters
        set(value) {
            if (field === value) return
            // 切层时滑删预览先恢复（回弹阶段已提交，只收视觉不打断）。
            // 数字 / 符号层布局每次刷新都重建新实例：同构布局不算切层，
            // 否则状态刷新会把进行中的滑轨误取消
            if ((deleteSlidePhase == DeleteSlidePhase.ARMED ||
                    deleteSlidePhase == DeleteSlidePhase.SLIDING) &&
                !sameLayoutShape(field, value)
            ) {
                cancelDeleteSlide()
                deleteSlideTouchDone = true
            }
            if (deleteMenuOpen && !sameLayoutShape(field, value)) {
                cancelDeleteMenu()
                deleteSlideTouchDone = true
            }
            field = value
            clearKeyPressAnims()
            requestLayout()
            rebuildKeyBounds()
        }

    var keyboardMode: InputMode = InputMode.ENGLISH
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    /**
     * 当前字母层语言，决定「语言键」哪半高亮：
     * [InputMode.CHINESE] / [InputMode.JAPANESE] 高亮左半，[InputMode.ENGLISH] 高亮右半。
     */
    var letterLanguage: InputMode = InputMode.CHINESE
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    /** 语言键左半标签是否为「日」（false = 「中」）。由键盘种类（日语 / 其它）决定 */
    var languageIsJapanese: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    /**
     * 语言键被编辑器锁定英文（密码 / 邮箱 / 网址 / 验证码）：
     * 只显示置灰的「EN」，不画中/EN 暗示可切。
     */
    var languageLocked: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    var shiftActive: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    var capsLock: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    /**
     * 回车键的动作标签（发送 / 搜索 / 前往 / 完成…），由宿主按 EditorInfo 注入。
     * 非 null 时回车键画成强调色胶囊 + 文字（iOS 行为）；null 时画普通回车字形。
     */
    var enterLabel: String? = null
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    /**
     * 简洁模式：隐藏键面右上角小符号（第一行数字 / 第二行标点副标签、
     * 标点键上方句号提示），键面只留主字符；上滑输出符号功能不受影响。
     */
    var minimalMode: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    private var theme: KeyboardTheme = KeyboardTheme.from(context, com.board.ime.settings.ThemeMode.SYSTEM)

    /**
     * 键盘尺寸。由 `KeyboardLayoutCalculator` 按屏幕尺寸算好后注入，
     * View 自己不做任何屏幕判断，也不写死像素。
     */
    private var metrics: KeyboardLayoutMetrics? = null

    private val keys = ArrayList<KeySpec>()
    private val bounds = ArrayList<RectF>()
    /** 每键所在行（拟物琴键黑/白键判定用） */
    private val keyRows = ArrayList<Int>()
    /** 拟物琴键网格格子（与 keys 同序，面板分隔线用） */
    private val pianoCells = ArrayList<RectF>()

    /** 合并块的外接矩形：stackId → 整块范围（数字盘左侧 - * # / 九键左侧 ，。？ 连成一块） */
    private val stackRects = HashMap<Int, RectF>()

    /**
     * 实际可点击区域。
     *
     * 视觉键帽之间留有 6dp/8dp 间隙，如果按视觉矩形做命中判定，手指落在间隙里就会
     * 「点了没反应」（真机上手感就是「要按得很准、很用力」）。这里把命中矩形向四周
     * 各扩半个间隙，间隙被完全覆盖、键盘没有死区，**视觉尺寸一点不变**。
     */
    private val hitBounds = ArrayList<RectF>()

    private var pressedIndex = -1
    /** 按下时绑定的键：布局中途变化下标错位时仍提交按下键 */
    private var pressedKey: KeySpec? = null
    private var longPressFired = false

    // ---- 删除滑轨 ----
    /**
     * 删除滑轨阶段：
     * - ARMED：长按删除键已触发、滑轨已出现、滑块在原位，宽限期内
     *   左拖进滑删；宽限期满仍未拖则取消会话、回落长按连删；
     * - SLIDING：已越过拖动阈值，滑块跟手、待删预览实时更新；
     * - REBOUND：松手后滑块回弹到原位，随后整行恢复。
     */
    private enum class DeleteSlidePhase { NONE, ARMED, SLIDING, REBOUND }

    private var deleteSlidePhase = DeleteSlidePhase.NONE
    /** 滑轨所在行（删除键所在行整行变形） */
    private var deleteSlideRow = -1
    private var deleteSlideKeyIndex = -1
    /** 拖满滑轨可删字数（宿主按可删文本封顶后回传） */
    private var deleteSlideMaxCount = 0
    private var deleteSlideCount = 0
    /** 本次是否真的拖过（拖回原点松手 = 不删；从未拖过松手 = 删一字） */
    private var deleteSlideDragged = false
    /** 滑块中心 x（跟手位置，已夹在滑轨行程内） */
    private var deleteSlideSliderCenterX = 0f
    /** 拖动原点 x（按下点左移一个阈值，滑块激活时不跳位） */
    private var deleteSlideDragOriginX = 0f
    /** 滑块原位中心 x（删除键中心）与可走行程 */
    private var deleteSlideHomeCenterX = 0f
    private var deleteSlideTravelPx = 0f
    /** 滑轨出现动画进度 0..1（淡入 + 滑块轻微放大） */
    private var deleteSlideAppear = 0f
    private var deleteSlideAppearStartMs = 0L
    /** 回弹动画起点（松手时滑块中心）与开始时间 */
    private var deleteSlideReboundFromX = 0f
    private var deleteSlideReboundStartMs = 0L
    private var deleteSlideFramePosted = false
    /**
     * 滑删已提交 / 取消后闩锁整段触摸（rollover 剩下的手指抬起前
     * 不换键、不提交），与 [spaceVoiceCancelled] 同套路。
     */
    private var deleteSlideTouchDone = false
    private val deleteSlideTrackRect = RectF()
    private val deleteSlideSliderRect = RectF()
    private val deleteSlideClipPath = Path()

    /** 宽限期满未拖：取消滑轨会话、回落长按连删 */
    private val deleteSlideGraceRunnable = Runnable {
        if (deleteSlidePhase != DeleteSlidePhase.ARMED) return@Runnable
        val index = deleteSlideKeyIndex
        val key = keys.getOrNull(index)
        endDeleteSlideVisual()
        listener?.onDeleteSlideCancel()
        if (key != null && key.type == KeyType.BACKSPACE && pressedIndex == index) {
            startBackspaceRepeat(key)
        }
        invalidate()
    }

    private val deleteSlideFrame = Runnable {
        deleteSlideFramePosted = false
        stepDeleteSlideAnim()
    }

    /**
     * 粉白胶囊皮肤的按键动画：按下 70ms 缩到 0.96 + 粉色过渡，松手 150ms
     * 回弹（轻微过冲到约 1.01）。amount 0=静止 1=全按下，回弹过冲时为负。
     * 多键可同时动画（快速连打时上一键回弹与下一键按下并行），帧循环只在
     * 有动画时跑、只 invalidate 动画键的脏区，不拖首帧。其它主题不启用，
     * 保持原有瞬时 1.05 放大手感。
     */
    private class KeyPressAnim(
        var amount: Float,
        var from: Float,
        var to: Float,
        var startMs: Long,
        var durationMs: Long,
        var releasing: Boolean,
    )

    private val keyPressAnims = HashMap<Int, KeyPressAnim>()
    private var keyAnimFramePosted = false
    private val keyAnimFrame = Runnable {
        keyAnimFramePosted = false
        stepKeyPressAnims()
    }

    /** 胶囊皮肤判定：带底行专属色的皮肤（粉白胶囊） */
    private val capsuleSkin: Boolean get() = theme.toolbarCapsuleBackground != null && !theme.pianoKeys

    // ---- 拟物琴键 ----
    /** 拟物顶部两行（显示屏+旋钮 / 走带行）额外高度，面板内容区需同步补齐防跳高 */
    val pianoExtraHeightPx: Int
        get() = if (theme.pianoKeys) dp(PIANO_HEADER_DP + PIANO_TRANSPORT_DP).toInt() else 0

    private var pianoContentOverride: Int? = null
    private val pianoNotes = ArrayDeque<Pair<Int, Long>>()
    private var pianoParamShown: com.board.ime.sound.PianoSynth.Param? = null
    private var pianoParamShownAt = 0L
    private var pianoKnobIndex = -1
    private var pianoKnobStartY = 0f
    private var pianoKnobStartValue = 0
    private var pianoTransportPressed = -1
    private var speakerPoints: FloatArray? = null
    private var speakerPointsKey = 0L
    private val pianoPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val pianoStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val pianoRect = RectF()
    private val pianoRect2 = RectF()

    private fun startKeyPressAnim(index: Int, pressed: Boolean) {
        if (!capsuleSkin || index < 0) return
        val now = android.os.SystemClock.uptimeMillis()
        val existing = keyPressAnims[index]
        val current = existing?.let { animAmountAt(it, now) } ?: 0f
        keyPressAnims[index] = KeyPressAnim(
            amount = current,
            from = current,
            to = if (pressed) 1f else 0f,
            startMs = now,
            durationMs = if (pressed) PRESS_IN_MS else PRESS_RELEASE_MS,
            releasing = !pressed,
        )
        if (!keyAnimFramePosted) {
            keyAnimFramePosted = true
            postOnAnimation(keyAnimFrame)
        }
    }

    /** 主题/布局/触摸取消时清动画，避免下标错位或残留缩放粉色 */
    private fun clearKeyPressAnims() {
        if (keyPressAnims.isEmpty() && !keyAnimFramePosted) return
        keyPressAnims.clear()
        removeCallbacks(keyAnimFrame)
        keyAnimFramePosted = false
    }

    private fun animAmountAt(anim: KeyPressAnim, nowMs: Long): Float {
        val t = ((nowMs - anim.startMs).toFloat() / anim.durationMs).coerceIn(0f, 1f)
        val eased = if (anim.releasing) {
            // Overshoot：回弹越过静止点一点再落回
            val u = t - 1f
            1f + u * u * ((RELEASE_OVERSHOOT + 1f) * u + RELEASE_OVERSHOOT)
        } else {
            1f - (1f - t) * (1f - t)
        }
        return anim.from + (anim.to - anim.from) * eased
    }

    private fun stepKeyPressAnims() {
        if (keyPressAnims.isEmpty()) return
        val now = android.os.SystemClock.uptimeMillis()
        val iterator = keyPressAnims.entries.iterator()
        var dirty: android.graphics.Rect? = null
        while (iterator.hasNext()) {
            val (index, anim) = iterator.next()
            anim.amount = animAmountAt(anim, now)
            bounds.getOrNull(index)?.let { rect ->
                val r = android.graphics.Rect(
                    (rect.left - rect.width() * 0.08f).toInt(),
                    (rect.top - rect.height() * 0.12f).toInt(),
                    (rect.right + rect.width() * 0.08f).toInt(),
                    (rect.bottom + rect.height() * 0.20f).toInt(),
                )
                if (dirty == null) dirty = r else dirty.union(r)
            }
            if (now - anim.startMs >= anim.durationMs) iterator.remove()
        }
        dirty?.let { invalidate(it) } ?: invalidate()
        if (keyPressAnims.isNotEmpty() && !keyAnimFramePosted) {
            keyAnimFramePosted = true
            postOnAnimation(keyAnimFrame)
        }
    }

    /** 当前主触摸点 id（多点触控 rollover 用）；-1 = 无 */
    private var activePointerId = MotionEvent.INVALID_POINTER_ID

    /** 空格键长按语音是否已激活（激活后：移出取消、松开提交） */
    private var spaceVoiceActive = false

    /**
     * 本次触摸的语音已因滑出空格被取消（闩锁，直到所有手指抬起）。
     *
     * 取消后若只清 [spaceVoiceActive]，后续 MOVE 会落回空格横滑分支，
     * 用旧原点的位移误触发光标移动；闩锁期间整段触摸作废：
     * 不移光标、不换键、抬手不提交任何键。
     */
    private var spaceVoiceCancelled = false

    /**
     * 当前手势原点：所有滑动手势（空格移光标 / 字母上下滑 / 标点上滑）
     * 的位移都相对它计算。按下、rollover 换主指、以及滑动换键时重置到
     * 当前手指位置——否则从别的键滑到 z / 第一行 / 空格时，旧原点的
     * 累计位移会在新键上误触发全选 / 数字 / 光标跳动。
     */
    private var downX = 0f
    private var downY = 0f
    private val touchSlop = android.view.ViewConfiguration.get(context).scaledTouchSlop

    /**
     * **空格长按语音**触发阈值（毫秒），默认 400ms。
     *
     * 只影响空格语音：退格连发 / 语言键 / 标点键 / Shift / 回车等其它长按
     * 恒用 [DEFAULT_LONG_PRESS_DELAY_MS]，改语音时长不会连带改变它们的手感。
     * 宿主注入初始值；之后设置页改动由本 View 监听偏好即时刷新（见
     * [voiceDelayListener]），不必等输入视图重建。
     */
    var longPressDelayMs: Long = DEFAULT_LONG_PRESS_DELAY_MS

    private val preferences by lazy {
        com.board.ime.settings.BoardPreferences(context.applicationContext)
    }

    /** 设置页改「长按触发语音时长」后立即生效（与 ToolbarView 头像监听同一套路） */
    private val voiceDelayListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == preferences.voiceLongPressKey) {
                longPressDelayMs = preferences.voiceLongPressDelayMs.toLong()
            }
        }

    /** 按下 [index] 键时安排长按：只有空格（语音）用可配置阈值 */
    private fun scheduleLongPress(index: Int) {
        val delay = if (keys.getOrNull(index)?.type == KeyType.SPACE) {
            longPressDelayMs
        } else {
            DEFAULT_LONG_PRESS_DELAY_MS
        }
        handler.postDelayed(longPressRunnable, delay)
    }

    /**
     * 空格键横向滑动 → 移动光标。
     *
     * 参考微信输入法实测（死区 50dp / 每 33dp 一字符），但实测手感偏钝：
     * 要滑很长一段才开始移动。Board 收紧为死区 24dp / 每 20dp 一字符，
     * 激活更快、每个字符需要的位移更短。
     */
    private val spaceCursorDrag = SpaceCursorDrag(
        deadZonePx = dp(SPACE_CURSOR_DEAD_ZONE_DP),
        stepPx = dp(SPACE_CURSOR_STEP_DP),
    )

    /**
     * 字母键「按住下滑」手势：z 全选、x 剪切、c 复制、v 粘贴。
     * 判定成立后锁定当前键，不再换键、不再长按，抬手也不输入字母。
     */
    private val letterSwipeDown = SwipeDownGesture(triggerPx = dp(SWIPE_DOWN_TRIGGER_DP))

    /** 第一行字母键「按住上滑」：输入右上角数字副标签（q→1 … p→0） */
    private val letterSwipeUp = SwipeDownGesture(
        triggerPx = dp(SWIPE_UP_TRIGGER_DP),
        upward = true,
    )

    /** 标点键「按住上滑」：输入句号 */
    private val punctuationSwipeUp = SwipeDownGesture(
        triggerPx = dp(SWIPE_UP_TRIGGER_DP),
        upward = true,
    )

    private val handler = Handler(Looper.getMainLooper())
    private var repeatRunnable: Runnable? = null

    /** 空格键语音动画的帧循环（约 30fps），只在语音激活时驱动重绘 */
    private val voiceWaveTick = object : Runnable {
        override fun run() {
            if (!voiceActive) return
            updateDisplayVolume()
            invalidate()
            handler.postDelayed(this, VOICE_WAVE_FRAME_MS)
        }
    }

    /**
     * 语音激活状态（长按空格进入语音时由宿主设置）。
     * 激活期间空格键绘制声波频谱，替代「空格 / 输入法名」文字。
     */
    var voiceActive: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            handler.removeCallbacks(voiceWaveTick)
            if (value) {
                displayVolume = 0f
                breathPhase = 0f
                handler.post(voiceWaveTick)
            }
            invalidate()
        }

    /** 实时音量目标值（0..1，来自引擎的 dB 归一化），驱动空格键声波高度 */
    var voiceVolume: Float = 0f
        set(value) {
            field = value.coerceIn(0f, 1f)
        }

    /** 每帧向 [voiceVolume] 目标平滑后的显示音量（攻击快、释放慢，30fps 丝滑） */
    private var displayVolume = 0f

    /** 静音呼吸动画的相位（缓慢推进，仅静音时用于低幅度起伏） */
    private var breathPhase = 0f

    /** 每帧把显示音量向真实目标逼近：说话时快速上升、停顿时平滑回落 */
    private fun updateDisplayVolume() {
        val target = voiceVolume.coerceIn(0f, 1f)
        val rate = if (target > displayVolume) ATTACK_RATE else RELEASE_RATE
        displayVolume += (target - displayVolume) * rate
        breathPhase = (breathPhase + BREATH_STEP) % (2.0 * Math.PI).toFloat()
    }

    private val keyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val glyphStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val glyphFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    // 绘制阶段复用这些对象：onDraw 里不再 new Path / new RectF（避免每帧分配 → GC 抖动）
    private val glyphPath = Path()
    private val glyphRect = RectF()

    /** 玻璃键帽的边缘高光描边（Liquid Glass 的 rim）：只描边、不填充 */
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f
    }

    /** 键帽底部轻微投影：让键帽与底板分离（iOS 键帽层次），复用字段、绘制零分配 */
    private val keyShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val keyShadowRect = android.graphics.RectF()

    /** 粉白胶囊立体键面复用矩形：键面（上层）/ 内容区，避免 onDraw 分配 */
    private val keyFaceRect = RectF()
    private val keyContentRect = RectF()

    /** 粉白胶囊内容投影遍：true 时文字/图标统一画成投影色、偏移一小截再画正文 */
    private var capsuleContentShadowPass = false

    /** 液态玻璃内容高光遍：文字/图标上移画白色高光，玻璃浮雕感 */
    private var glassContentHighlightPass = false
    private val glassKeyShaderCache = HashMap<Int, android.graphics.LinearGradient>()
    private val glassKeyMatrix = android.graphics.Matrix()
    private val glassSpecularPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }

    /** 合并块当前厚度（px），内容上移半个厚度对齐键面中心 */
    private var stackDepthPx = 0f
    private val stackDepths = HashMap<Int, Float>()

    /** 按键放大预览气泡（iOS 标志性 pop-up）复用的矩形 */
    private val popupRect = RectF()

    /** 缓存解析后的尺寸，避免 onDraw / onMeasure 每次都构造一个 KeyboardLayoutMetrics */
    private var cachedMetrics: KeyboardLayoutMetrics? = null
    private var metricsDirty = true

    private val longPressRunnable = Runnable {
        val key = keys.getOrNull(pressedIndex) ?: return@Runnable
        // 没有长按动作的键（字母/数字/符号/123 等）不能吞输入：
        // 不置 longPressFired，抬手时照常上屏。
        if (!hasLongPressAction(key)) return@Runnable
        longPressFired = true
        if (key.type == KeyType.BACKSPACE) {
            // 先问宿主能不能滑删：能则整行变滑轨（滑块在原位），
            // 宽限期内左拖进滑删、期满未拖回落连删；不能（密码 / OTP /
            // 数字框 / 搜索态等）保持原长按连删，一点不变
            if (!beginDeleteSlide(pressedIndex)) {
                startBackspaceRepeat(key)
            }
        } else {
            if (key.type == KeyType.SPACE) spaceVoiceActive = true
            listener?.onKeyLongPress(key)
        }
    }

    init {
        isClickable = true
        // 键盘区底色由外框 keyboard_float 统一提供（支持「键盘背景不透明度」半透明），
        // 这里不再重复铺一层，否则半透明底色会双层叠加、实际透明度与设置值不符。
        setBackgroundColor(Color.TRANSPARENT)
    }

    fun applyTheme(theme: KeyboardTheme) {
        // 主题切换时滑删预览先恢复（回弹阶段已提交，不打断）
        if (deleteSlidePhase == DeleteSlidePhase.ARMED ||
            deleteSlidePhase == DeleteSlidePhase.SLIDING
        ) {
            cancelDeleteSlide()
            deleteSlideTouchDone = true
        }
        cancelDeleteMenu()
        clearKeyPressAnims()
        if (theme.pianoKeys) com.board.ime.sound.PianoSynth.init(context)
        this.theme = theme
        // 粉白胶囊手写字体：未就绪先系统字体画首帧，就绪后刷新（不卡首帧）
        textPaint.typeface = CapsuleFont.resolve(
            context, theme.useHandwrittenFont,
            Typeface.create("sans-serif-medium", Typeface.NORMAL),
            owner = this,
        ) {
            if (this.theme.useHandwrittenFont) {
                CapsuleFont.get(context)?.let { textPaint.typeface = it }
                invalidate()
            }
        }
        setBackgroundColor(Color.TRANSPARENT)
        metricsDirty = true
        rebuildKeyBounds()
        requestLayout()
        invalidate()
    }

    /** 注入当前屏幕算出来的尺寸（横屏悬浮布局会用到） */
    fun applyMetrics(metrics: KeyboardLayoutMetrics) {
        this.metrics = metrics
        metricsDirty = true
        rebuildKeyBounds()
        requestLayout()
        invalidate()
    }

    private fun resolvedMetrics(): KeyboardLayoutMetrics {
        cachedMetrics?.let { if (!metricsDirty) return it }
        val resolved = metrics ?: KeyboardLayoutMetrics(
            floating = false,
            widthPx = width,
            keyHeightPx = theme.keyHeight,
            keyGapHorizontalPx = theme.keyGapHorizontal,
            keyGapVerticalPx = theme.keyGapVertical,
            paddingHorizontalPx = theme.keyboardPaddingHorizontal,
            paddingVerticalPx = theme.keyboardPaddingVertical,
            cornerRadiusPx = theme.keyCornerRadius,
            edgeMarginPx = 0,
            alignEnd = false,
        )
        cachedMetrics = resolved
        metricsDirty = false
        return resolved
    }

    fun setShiftState(active: Boolean, locked: Boolean) {
        shiftActive = active
        capsLock = locked
    }

    // ---------------------------------------------------------------- 测量 / 布局

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val rowCount = keyboardLayout.rowCount.coerceAtLeast(0)
        val metrics = resolvedMetrics()
        val desiredHeight = metrics.keyboardHeightPx(rowCount) + pianoExtraHeightPx

        setMeasuredDimension(
            resolveSize(suggestedMinimumWidth, widthMeasureSpec),
            resolveSize(desiredHeight, heightMeasureSpec),
        )
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // 旋转 / 分屏改变尺寸时滑轨几何失效：取消滑删恢复预览
        if ((w != oldw || h != oldh) &&
            (deleteSlidePhase == DeleteSlidePhase.ARMED ||
                deleteSlidePhase == DeleteSlidePhase.SLIDING)
        ) {
            cancelDeleteSlide()
            deleteSlideTouchDone = true
        }
        rebuildKeyBounds()
    }

    private fun rebuildKeyBounds() {
        keys.clear()
        bounds.clear()
        keyRows.clear()
        pianoCells.clear()
        hitBounds.clear()
        stackRects.clear()

        val width = width
        if (width <= 0) return

        val metrics = resolvedMetrics()
        val padH = metrics.paddingHorizontalPx
        val contentWidth = width - padH * 2f
        if (contentWidth <= 0f) return

        // 命中区域向外扩半个间隙 → 键与键之间不再有「点了没反应」的死区
        val expandX = metrics.keyGapHorizontalPx / 2f
        val expandY = metrics.keyGapVerticalPx / 2f

        keyboardLayout.rows.forEachIndexed { rowIndex, row ->
            val unit = contentWidth / row.unitsWith()
            if (unit <= 0f) return@forEachIndexed

            val top = pianoExtraHeightPx + metrics.paddingVerticalPx +
                rowIndex * (metrics.keyHeightPx + metrics.keyGapVerticalPx)
            var cursor = padH + row.leadingPadUnits * unit

            row.keys.forEach { key ->
                val width = key.unitsFor() * unit
                val left = cursor + metrics.keyGapHorizontalPx / 2f
                val right = cursor + width - metrics.keyGapHorizontalPx / 2f
                val rect = RectF(left, top, right, top + metrics.keyHeightPx)
                keys += key
                bounds += rect
                keyRows += rowIndex
                pianoCells += RectF(
                    cursor, top - metrics.keyGapVerticalPx / 2f,
                    cursor + width, top + metrics.keyHeightPx + metrics.keyGapVerticalPx / 2f,
                )
                hitBounds += RectF(
                    rect.left - expandX,
                    rect.top - expandY,
                    rect.right + expandX,
                    rect.bottom + expandY,
                )
                cursor += width
            }
        }

        // 布局重建后下标可能指向别的键：按下键绑定优先，下标对不上就清按下态
        if (pressedIndex >= 0 && keys.getOrNull(pressedIndex) != pressedKey) {
            pressedIndex = -1
        }
        // 竖列合并块：同一 stackId 的键合成一个外接矩形
        for (index in keys.indices) {
            val id = keys[index].stackId
            if (id == 0) continue
            val rect = bounds[index]
            val existing = stackRects[id]
            if (existing == null) stackRects[id] = RectF(rect) else existing.union(rect)
        }
    }

    /** 某个键的实际宽度单位：功能键按设置的功能键宽度倍率缩放。 */
    private fun KeySpec.unitsFor(): Float =
        if (isFunctionalKey(this)) units * resolvedMetrics().functionKeyWidthRatio else units

    /** 一行的总单位数（与 unitsFor 同口径，行宽重新归一不溢出） */
    private fun KeyRow.unitsWith(): Float {
        var sum = leadingPadUnits + trailingPadUnits
        keys.forEach { sum += it.unitsFor() }
        return sum
    }

    // ---------------------------------------------------------------- 绘制

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val radius = resolvedMetrics().cornerRadiusPx
        if (theme.pianoKeys) drawPianoPanel(canvas)

        // 合并块先画整块底色 / 分隔线，再按普通流程画每格的文字
        if (stackRects.isNotEmpty() && !theme.pianoKeys) drawStackBackgrounds(canvas, radius)

        for (index in keys.indices) {
            val key = keys[index]
            val rect = bounds[index]
            if (rect.width() <= 0f) continue
            // 删除滑轨期间整行变形：该行原键不画，滑轨在循环后统一画
            if (deleteSlidePhase != DeleteSlidePhase.NONE &&
                keyRows.getOrNull(index) == deleteSlideRow
            ) {
                continue
            }

            // 按下反馈：普通主题瞬时放大 1.05；粉白胶囊走动画 amount
            // （按下缩到 0.96 + 粉色过渡，松手回弹过冲），动画中的键即使
            // 已不是 pressedIndex 也继续画回弹。
            val pressed = index == pressedIndex
            val animAmount = if (capsuleSkin) keyPressAnims[index]?.amount else null
            val scale = when {
                animAmount != null -> 1f - (1f - CAPSULE_PRESSED_SCALE) * animAmount
                pressed && theme.pianoKeys -> 0.94f
                pressed -> PRESSED_SCALE
                else -> 1f
            }
            if (scale != 1f) {
                canvas.save()
                canvas.scale(scale, scale, rect.centerX(), rect.centerY())
            }
            // 粉白胶囊：立体键帽（投影 + 底部厚度侧壁 + 键面 + 顶部高光），
            // 按下 amount 越大厚度/投影越收、键面越下沉，与缩放动画同步。
            val capsuleAmount = if (capsuleSkin) {
                animAmount ?: if (pressed) 1f else 0f
            } else {
                0f
            }
            var contentRect = rect
            if (theme.pianoKeys) {
                drawPianoKeyCap(canvas, index, key, rect, pressed)
                pianoContentOverride = pianoContentColorFor(index, key, pressed)
            } else if (key.stackId == 0) {
                if (capsuleSkin) {
                    val faceColor = if (animAmount != null) {
                        blendColor(
                            backgroundColorFor(key, pressed = false),
                            capsulePressedColorFor(key),
                            animAmount.coerceIn(0f, 1f),
                        )
                    } else {
                        backgroundColorFor(key, pressed = pressed)
                    }
                    drawCapsuleKeyCap(canvas, rect, radius, faceColor, capsuleAmount, isBottomRowKey(key))
                    contentRect = keyContentRect
                } else {
                    // 先画一层向下偏移的柔和投影，再画键面（按下时不画投影，模拟键被压下去）
                    if (!pressed) {
                        if (theme.softKeyShadow) {
                            // 雾灰：两层柔影（远淡近实），白键帽浮在灰蓝底板上
                            keyShadowPaint.color = if (theme.isDark) {
                                Color.argb(52, 0, 0, 0)
                            } else {
                                Color.argb(26, 40, 52, 72)
                            }
                            keyShadowRect.set(
                                rect.left, rect.top + dp(2.5f),
                                rect.right, rect.bottom + dp(2.5f),
                            )
                            canvas.drawRoundRect(keyShadowRect, radius, radius, keyShadowPaint)
                            keyShadowPaint.color = if (theme.isDark) {
                                Color.argb(64, 0, 0, 0)
                            } else {
                                Color.argb(34, 40, 52, 72)
                            }
                            keyShadowRect.set(
                                rect.left, rect.top + dp(1f),
                                rect.right, rect.bottom + dp(1f),
                            )
                            canvas.drawRoundRect(keyShadowRect, radius, radius, keyShadowPaint)
                        } else {
                            keyShadowPaint.color = if (theme.isDark) {
                                Color.argb(70, 0, 0, 0)
                            } else {
                                Color.argb(36, 30, 40, 60)
                            }
                            keyShadowRect.set(rect.left, rect.top + radius * 0.10f, rect.right, rect.bottom + radius * 0.10f)
                            canvas.drawRoundRect(keyShadowRect, radius, radius, keyShadowPaint)
                        }
                    }
                    keyPaint.color = backgroundColorFor(key, pressed = pressed)
                    canvas.drawRoundRect(rect, radius, radius, keyPaint)
                    // Liquid Glass 边缘高光：键帽描一圈极淡的高光边，模拟玻璃 rim；
                    // 雾灰扁平干净，高光边减弱
                    rimPaint.color = when {
                        theme.softKeyShadow && theme.isDark -> Color.argb(28, 255, 255, 255)
                        theme.softKeyShadow -> Color.argb(64, 255, 255, 255)
                        theme.isDark -> Color.argb(46, 255, 255, 255)
                        else -> Color.argb(120, 255, 255, 255)
                    }
                    canvas.drawRoundRect(rect, radius, radius, rimPaint)
                }
            } else if (capsuleSkin) {
                // 合并块内容对齐上移后的键面中心
                val d = (stackDepths[key.stackId] ?: 0f) / 2f
                keyContentRect.set(rect.left, rect.top - d, rect.right, rect.bottom - d)
                contentRect = keyContentRect
            }
            if (capsuleSkin && !(key.type == KeyType.SPACE && voiceActive)) {
                // 文字/图标浮起投影：先偏移画一遍投影色，再画正文；
                // 按下越深投影偏移越小（内容随键面一起压下去）
                val shadowDy = dp(CAPSULE_CONTENT_SHADOW_DP) *
                    (1f - 0.55f * capsuleAmount.coerceIn(0f, 1f))
                canvas.save()
                canvas.translate(0f, shadowDy)
                capsuleContentShadowPass = true
                drawKeyContent(canvas, key, contentRect)
                capsuleContentShadowPass = false
                canvas.restore()
                if (theme.floatingModule) {
                    // 液态玻璃图标/文字高光：上移一线白色浮雕
                    canvas.save()
                    canvas.translate(0f, -dp(0.6f))
                    glassContentHighlightPass = true
                    drawKeyContent(canvas, key, contentRect)
                    glassContentHighlightPass = false
                    canvas.restore()
                }
            }
            drawKeyContent(canvas, key, contentRect)
            pianoContentOverride = null
            if (scale != 1f) canvas.restore()
        }

        drawDeleteSlideTrack(canvas, radius)
        drawDeleteMenu(canvas)
        drawKeyPreviewPopup(canvas, radius)
    }


    // ---------------------------------------------------------------- 拟物琴键绘制

    /** 黑键判定：字母层第二行（ASDFGHJKL）/ 123 与符号层第二行符号，像钢琴黑键 */
    private fun isPianoBlackKey(index: Int, key: KeySpec): Boolean {
        if (keyRows.getOrNull(index) != 1) return false
        // 九键/数字九宫格整排白键，不套黑键行（列宽不同，黑白会乱）
        if (keyboardLayout.ignoresFunctionKeyRatio) return false
        return key.type == KeyType.CHARACTER || key.type == KeyType.SYMBOL
    }

    private fun pianoContentColorFor(index: Int, key: KeySpec, pressed: Boolean): Int = when {
        key.type == KeyType.SHIFT && (shiftActive || capsLock) -> Color.WHITE
        key.type == KeyType.ENTER && enterLabel != null -> Color.WHITE
        isPianoBlackKey(index, key) -> Color.WHITE
        else -> if (theme.isDark) Color.rgb(0x1E, 0x20, 0x22) else Color.rgb(0x2A, 0x2A, 0x2C)
    }

    private fun pianoPanelColor(): Int =
        if (theme.isDark) Color.rgb(0x3A, 0x3D, 0x42) else Color.rgb(0xE9, 0xEA, 0xEC)

    private fun pianoGridColor(): Int =
        if (theme.isDark) Color.argb(120, 0x1E, 0x20, 0x24) else Color.argb(110, 0x9A, 0x9C, 0xA0)

    /**
     * 拟物面板：银白铝外框 + 网格分隔线 + 显示屏/旋钮行 + 走带行。
     * 扬声器孔点阵缓存坐标，不逐帧重算；其余为少量圆/线绘制。
     */
    private fun drawPianoPanel(canvas: Canvas) {
        val inset = dp(4f)
        pianoRect.set(inset, dp(2f), width - inset, height - dp(4f))
        pianoPaint.color = pianoPanelColor()
        canvas.drawRoundRect(pianoRect, dp(14f), dp(14f), pianoPaint)
        pianoStroke.color = pianoGridColor()
        pianoStroke.strokeWidth = dp(1f)
        canvas.drawRoundRect(pianoRect, dp(14f), dp(14f), pianoStroke)

        // 按键网格分隔线：横线贯通整幅（第二行左右留白也有格子），
        // 竖线按第一行列位贯通按键区，像合成器面板的整幅网格
        pianoStroke.color = pianoGridColor()
        val rowTops = sortedSetOf<Float>()
        var keysTop = Float.MAX_VALUE
        var keysBottom = 0f
        for (cell in pianoCells) {
            rowTops += cell.top
            keysTop = minOf(keysTop, cell.top)
            keysBottom = maxOf(keysBottom, cell.bottom)
            canvas.drawLine(cell.left, cell.top, cell.left, cell.bottom, pianoStroke)
        }
        for (top in rowTops) {
            canvas.drawLine(pianoRect.left, top, pianoRect.right, top, pianoStroke)
        }
        if (keysBottom > keysTop) {
            canvas.drawLine(pianoRect.left, keysBottom, pianoRect.right, keysBottom, pianoStroke)
            val firstRow = pianoCells.filter { it.top == keysTop }
            for (cell in firstRow) {
                canvas.drawLine(cell.left, keysTop, cell.left, keysBottom, pianoStroke)
            }
            firstRow.lastOrNull()?.let {
                canvas.drawLine(it.right, keysTop, it.right, keysBottom, pianoStroke)
            }
        }

        drawPianoHeader(canvas)
        drawPianoTransport(canvas)
    }

    private fun pianoHeaderRect(): RectF {
        val inset = dp(4f)
        return RectF(inset, dp(2f), width - inset, dp(2f) + dp(PIANO_HEADER_DP))
    }

    private fun pianoTransportRect(): RectF {
        val inset = dp(4f)
        val top = dp(2f) + dp(PIANO_HEADER_DP)
        return RectF(inset, top, width - inset, top + dp(PIANO_TRANSPORT_DP))
    }

    private fun drawPianoHeader(canvas: Canvas) {
        val header = pianoHeaderRect()
        val displayW = header.width() * 0.40f
        // 显示屏：黑底 + 五线谱 + 音符 / 参数数字
        pianoRect.set(header.left + dp(6f), header.top + dp(6f), header.left + displayW, header.bottom - dp(6f))
        pianoPaint.color = Color.rgb(0x0B, 0x0B, 0x0D)
        canvas.drawRoundRect(pianoRect, dp(4f), dp(4f), pianoPaint)
        val now = android.os.SystemClock.uptimeMillis()
        val param = pianoParamShown?.takeIf { now - pianoParamShownAt < 1800 }
        if (param != null) {
            val value = com.board.ime.sound.PianoSynth.value(param)
            textPaint.textAlign = Paint.Align.LEFT
            textPaint.color = pianoParamColor(param)
            textPaint.textSize = dp(9f)
            canvas.drawText(param.label, pianoRect.left + dp(8f), pianoRect.top + dp(14f), textPaint)
            textPaint.textAlign = Paint.Align.RIGHT
            textPaint.textSize = dp(26f)
            canvas.drawText(
                value.toString(), pianoRect.right - dp(10f),
                pianoRect.centerY() + dp(10f), textPaint,
            )
            textPaint.textAlign = Paint.Align.CENTER
            // 参数条
            val fraction = (value - param.min).toFloat() / (param.max - param.min)
            pianoPaint.color = Color.argb(70, 255, 255, 255)
            canvas.drawRoundRect(
                pianoRect.left + dp(8f), pianoRect.bottom - dp(10f),
                pianoRect.right - dp(10f), pianoRect.bottom - dp(7f), dp(2f), dp(2f), pianoPaint,
            )
            pianoPaint.color = pianoParamColor(param)
            canvas.drawRoundRect(
                pianoRect.left + dp(8f), pianoRect.bottom - dp(10f),
                pianoRect.left + dp(8f) + (pianoRect.width() - dp(18f)) * fraction,
                pianoRect.bottom - dp(7f), dp(2f), dp(2f), pianoPaint,
            )
        } else {
            textPaint.textAlign = Paint.Align.LEFT
            textPaint.color = Color.argb(200, 255, 255, 255)
            textPaint.textSize = dp(8f)
            canvas.drawText("KEYS", pianoRect.left + dp(8f), pianoRect.top + dp(12f), textPaint)
            textPaint.textAlign = Paint.Align.CENTER
            // 五线谱横线
            pianoStroke.color = Color.argb(90, 255, 255, 255)
            pianoStroke.strokeWidth = dp(0.8f)
            val staffTop = pianoRect.top + dp(16f)
            val staffGap = (pianoRect.height() - dp(24f)) / 4f
            for (i in 0..4) {
                val y = staffTop + i * staffGap
                canvas.drawLine(pianoRect.left + dp(6f), y, pianoRect.right - dp(6f), y, pianoStroke)
            }
            // 最近弹过的音符（白描边音符涂鸦，随按键跳动，旧的淡出）
            while (pianoNotes.isNotEmpty() && now - pianoNotes.first().second > 4000) {
                pianoNotes.removeFirst()
            }
            pianoNotes.forEachIndexed { i, (midi, at) ->
                val age = (now - at) / 4000f
                val alpha = ((1f - age) * 235).toInt().coerceIn(40, 235)
                val x = pianoRect.left + dp(18f) + i * dp(22f)
                if (x > pianoRect.right - dp(12f)) return@forEachIndexed
                val frac = com.board.ime.sound.PianoNotes.staffFraction(midi)
                val y = staffTop + (1f - frac) * staffGap * 4f
                pianoStroke.color = Color.argb(alpha, 255, 255, 255)
                pianoStroke.strokeWidth = dp(1.4f)
                pianoRect2.set(x - dp(4.5f), y - dp(3.2f), x + dp(4.5f), y + dp(3.2f))
                canvas.save()
                canvas.rotate(-18f, x, y)
                canvas.drawOval(pianoRect2, pianoStroke)
                canvas.restore()
                canvas.drawLine(x + dp(4.2f), y - dp(1f), x + dp(4.2f), y - dp(13f), pianoStroke)
                canvas.drawLine(x + dp(4.2f), y - dp(13f), x + dp(8.5f), y - dp(9.5f), pianoStroke)
            }
        }

        // 4 个旋钮格：深蓝/棕黄/灰/红，同心圆凹槽 + 指示点
        val knobAreaLeft = header.left + displayW + dp(4f)
        val cellW = (header.right - knobAreaLeft) / 4f
        val params = com.board.ime.sound.PianoSynth.Param.entries
        for (i in 0..3) {
            val cellLeft = knobAreaLeft + i * cellW
            pianoStroke.color = pianoGridColor()
            pianoStroke.strokeWidth = dp(1f)
            canvas.drawLine(cellLeft, header.top, cellLeft, header.bottom, pianoStroke)
            val cx = cellLeft + cellW / 2f
            val cy = header.centerY()
            val outerR = min(cellW, header.height()) * 0.40f
            // 凹槽同心圆
            pianoPaint.color = if (theme.isDark) Color.rgb(0x2E, 0x30, 0x34) else Color.rgb(0xDD, 0xDE, 0xE0)
            canvas.drawCircle(cx, cy, outerR, pianoPaint)
            pianoStroke.color = pianoGridColor()
            canvas.drawCircle(cx, cy, outerR, pianoStroke)
            canvas.drawCircle(cx, cy, outerR * 0.78f, pianoStroke)
            // 彩色旋钮
            val pressed = pianoKnobIndex == i
            val knobR = outerR * if (pressed) 0.52f else 0.56f
            pianoPaint.color = Color.argb(60, 0, 0, 0)
            canvas.drawCircle(cx, cy + dp(1.6f), knobR, pianoPaint)
            pianoPaint.color = pianoKnobColor(i)
            canvas.drawCircle(cx, cy, knobR, pianoPaint)
            pianoStroke.color = Color.argb(70, 0, 0, 0)
            canvas.drawCircle(cx, cy, knobR, pianoStroke)
            // 指示点（按参数值转角）
            val param = params[i]
            val fraction = (com.board.ime.sound.PianoSynth.value(param) - param.min).toFloat() /
                (param.max - param.min)
            val angle = Math.toRadians(-225.0 + fraction * 270.0)
            val dotR = knobR * 0.68f
            pianoPaint.color = Color.WHITE
            canvas.drawCircle(
                cx + (kotlin.math.cos(angle) * dotR).toFloat(),
                cy + (kotlin.math.sin(angle) * dotR).toFloat(),
                dp(2f), pianoPaint,
            )
        }
    }

    private fun pianoKnobColor(index: Int): Int = when (index) {
        0 -> Color.rgb(0x2B, 0x3A, 0x8F)
        1 -> Color.rgb(0xB9, 0x8A, 0x4A)
        2 -> Color.rgb(0x8A, 0x8D, 0x90)
        else -> Color.rgb(0xD8, 0x40, 0x2E)
    }

    private fun pianoParamColor(param: com.board.ime.sound.PianoSynth.Param): Int = when (param) {
        com.board.ime.sound.PianoSynth.Param.TONE -> Color.rgb(0x5B, 0x8C, 0xFF)
        com.board.ime.sound.PianoSynth.Param.PITCH -> Color.rgb(0xE0, 0xB0, 0x60)
        com.board.ime.sound.PianoSynth.Param.VOLUME -> Color.rgb(0xE8, 0xE9, 0xEB)
        com.board.ime.sound.PianoSynth.Param.TEMPO -> Color.rgb(0xFF, 0x3B, 0x30)
    }

    /** 走带行：● ▶ ■ 1 2 3 4 白圆键 + 扬声器孔阵 */
    private fun drawPianoTransport(canvas: Canvas) {
        val row = pianoTransportRect()
        pianoStroke.color = pianoGridColor()
        pianoStroke.strokeWidth = dp(1f)
        canvas.drawLine(row.left, row.top, row.right, row.top, pianoStroke)
        canvas.drawLine(row.left, row.bottom, row.right, row.bottom, pianoStroke)
        val cellW = row.width() / 10f
        val labels = listOf("", "", "", "1", "2", "3", "4")
        for (i in 0..6) {
            val cellLeft = row.left + i * cellW
            canvas.drawLine(cellLeft, row.top, cellLeft, row.bottom, pianoStroke)
            val cx = cellLeft + cellW / 2f
            val cy = row.centerY()
            val r = min(cellW, row.height()) * 0.38f
            drawPianoRoundCap(canvas, cx, cy, r, black = false, pressed = pianoTransportPressed == i)
            when (i) {
                0 -> {
                    pianoPaint.color = Color.rgb(0xD8, 0x40, 0x2E)
                    val dotR = if (com.board.ime.sound.PianoSynth.recording) r * 0.42f else r * 0.30f
                    canvas.drawCircle(cx, cy, dotR, pianoPaint)
                }
                1 -> {
                    pianoPaint.color = if (com.board.ime.sound.PianoSynth.playing) {
                        Color.rgb(0xD8, 0x40, 0x2E)
                    } else {
                        Color.rgb(0x2A, 0x2A, 0x2C)
                    }
                    glyphPath.reset()
                    glyphPath.moveTo(cx - r * 0.28f, cy - r * 0.42f)
                    glyphPath.lineTo(cx + r * 0.48f, cy)
                    glyphPath.lineTo(cx - r * 0.28f, cy + r * 0.42f)
                    glyphPath.close()
                    canvas.drawPath(glyphPath, pianoPaint)
                }
                2 -> {
                    pianoPaint.color = Color.rgb(0x2A, 0x2A, 0x2C)
                    canvas.drawRect(cx - r * 0.32f, cy - r * 0.32f, cx + r * 0.32f, cy + r * 0.32f, pianoPaint)
                }
                else -> drawLabel(
                    canvas, RectF(cx - r, cy - r, cx + r, cy + r), labels[i],
                    Color.rgb(0x2A, 0x2A, 0x2C), theme.keyTextSize * 0.9f,
                )
            }
        }
        // 扬声器孔阵（右侧 3 格，点阵坐标缓存）
        val spkLeft = row.left + 7 * cellW
        canvas.drawLine(spkLeft, row.top, spkLeft, row.bottom, pianoStroke)
        val key = (width.toLong() shl 32) or row.height().toInt().toLong()
        if (speakerPoints == null || speakerPointsKey != key) {
            speakerPointsKey = key
            val points = ArrayList<Float>()
            val gap = dp(5.2f)
            var y = row.top + dp(7f)
            while (y < row.bottom - dp(5f)) {
                var x = spkLeft + dp(9f)
                while (x < row.right - dp(7f)) {
                    points += x; points += y
                    x += gap
                }
                y += gap
            }
            speakerPoints = points.toFloatArray()
        }
        pianoStroke.color = if (theme.isDark) Color.rgb(0x1E, 0x20, 0x24) else Color.rgb(0x3A, 0x3A, 0x3C)
        pianoStroke.strokeWidth = dp(2.2f)
        speakerPoints?.let { canvas.drawPoints(it, pianoStroke) }
    }

    /** 凸起圆形键帽：投影 + 键面 + 细描边 + 顶部高光 */
    private fun drawPianoRoundCap(canvas: Canvas, cx: Float, cy: Float, r: Float, black: Boolean, pressed: Boolean) {
        val sink = if (pressed) dp(1.2f) else 0f
        pianoPaint.color = Color.argb(if (pressed) 40 else 70, 0, 0, 0)
        canvas.drawCircle(cx, cy + dp(2f), r, pianoPaint)
        pianoPaint.color = when {
            black && pressed -> Color.rgb(0x33, 0x33, 0x36)
            black -> Color.rgb(0x1C, 0x1C, 0x1E)
            pressed -> Color.rgb(0xE0, 0xE1, 0xE3)
            theme.isDark -> Color.rgb(0xE8, 0xE9, 0xEB)
            else -> Color.rgb(0xF7, 0xF7, 0xF5)
        }
        canvas.drawCircle(cx, cy + sink, r, pianoPaint)
        pianoStroke.color = Color.argb(90, 0x60, 0x62, 0x66)
        pianoStroke.strokeWidth = dp(0.9f)
        canvas.drawCircle(cx, cy + sink, r, pianoStroke)
        // 顶部高光弧
        pianoStroke.color = Color.argb(if (black) 90 else 160, 255, 255, 255)
        pianoStroke.strokeWidth = dp(1.4f)
        pianoRect.set(cx - r * 0.72f, cy + sink - r * 0.72f, cx + r * 0.72f, cy + sink + r * 0.72f)
        canvas.drawArc(pianoRect, 200f, 110f, false, pianoStroke)
    }

    /** 拟物键帽：单字键圆形、功能/空格/回车横向胶囊，黑白按行 */
    private fun drawPianoKeyCap(canvas: Canvas, index: Int, key: KeySpec, rect: RectF, pressed: Boolean) {
        val black = isPianoBlackKey(index, key)
        val capsule = key.units > 1.05f || key.type == KeyType.SPACE ||
            key.type == KeyType.SHIFT || key.type == KeyType.BACKSPACE ||
            key.type == KeyType.ENTER || key.type == KeyType.LANGUAGE ||
            key.stackId != 0
        if (!capsule) {
            val r = min(rect.width(), rect.height()) * 0.44f
            drawPianoRoundCap(canvas, rect.centerX(), rect.centerY(), r, black, pressed)
            return
        }
        val sink = if (pressed) dp(1.2f) else 0f
        val capH = rect.height() * 0.82f
        pianoRect.set(
            rect.left + dp(2f), rect.centerY() - capH / 2f + sink,
            rect.right - dp(2f), rect.centerY() + capH / 2f + sink,
        )
        pianoPaint.color = Color.argb(if (pressed) 40 else 70, 0, 0, 0)
        pianoRect2.set(pianoRect.left, pianoRect.top + dp(2f), pianoRect.right, pianoRect.bottom + dp(2f))
        canvas.drawRoundRect(pianoRect2, capH / 2f, capH / 2f, pianoPaint)
        pianoPaint.color = when {
            key.type == KeyType.SHIFT && (shiftActive || capsLock) -> theme.accent
            key.type == KeyType.ENTER && enterLabel != null -> theme.accent
            black -> Color.rgb(0x1C, 0x1C, 0x1E)
            pressed -> Color.rgb(0xE0, 0xE1, 0xE3)
            theme.isDark -> Color.rgb(0xE8, 0xE9, 0xEB)
            else -> Color.rgb(0xF7, 0xF7, 0xF5)
        }
        canvas.drawRoundRect(pianoRect, capH / 2f, capH / 2f, pianoPaint)
        pianoStroke.color = Color.argb(90, 0x60, 0x62, 0x66)
        pianoStroke.strokeWidth = dp(0.9f)
        canvas.drawRoundRect(pianoRect, capH / 2f, capH / 2f, pianoStroke)
    }

    /** 按键落下时显示屏记一个音符 */
    private fun pianoNoteOn(key: KeySpec) {
        if (!theme.pianoKeys) return
        val midi = com.board.ime.sound.PianoNotes.midiFor(key)
        pianoNotes.addLast(midi to android.os.SystemClock.uptimeMillis())
        while (pianoNotes.size > 9) pianoNotes.removeFirst()
        invalidate()
    }

    /** 粉白胶囊静止厚度（px）：约 3dp，键高太矮时按比例收，避免键面被吃掉 */
    private fun capsuleRestDepth(rect: RectF): Float =
        min(dp(CAPSULE_DEPTH_DP), rect.height() * 0.10f)

    /** amount 0=静止全厚度，1=压到底只剩约 1/4；回弹过冲（amount<0）略增高 */
    private fun capsuleDepth(rect: RectF, amount: Float): Float {
        val rest = capsuleRestDepth(rect)
        val factor = (1f - 0.72f * amount).coerceIn(0.28f, 1.18f)
        return rest * factor
    }

    /** 侧壁色：键面色向深处压一档（白键→灰粉侧壁，粉底行→深粉侧壁，深色版→更深） */
    private fun capsuleSideColor(faceColor: Int, bottom: Boolean = false): Int {
        // 深色键面侧壁压深约 28%：与键面、背景板都拉开一档，厚度边看得见
        // 又不沉到与背景同色；底行深色模式仍浅粉，侧壁保持浅色档 16%
        val lum = (0.299f * Color.red(faceColor) + 0.587f * Color.green(faceColor) +
            0.114f * Color.blue(faceColor)) / 255f
        return blendColor(faceColor, Color.BLACK, if (theme.isDark && !bottom && lum < 0.35f) 0.28f else 0.16f)
    }

    /** 内容投影色（文字/图标浮起感） */
    private fun capsuleContentShadowColor(): Int = if (theme.isDark &&
        (0.299f * Color.red(theme.keyBackground) + 0.587f * Color.green(theme.keyBackground) +
            0.114f * Color.blue(theme.keyBackground)) / 255f < 0.35f
    ) {
        Color.argb(110, 0, 0, 0)
    } else {
        Color.argb(42, 110, 70, 90)
    }

    /** 投影/高光遍时把内容色统一换色，其余时候原样 */
    private fun contentColor(color: Int): Int = when {
        pianoContentOverride != null -> {
            val override = pianoContentOverride!!
            if (Color.alpha(color) < 255) {
                Color.argb(Color.alpha(color), Color.red(override), Color.green(override), Color.blue(override))
            } else {
                override
            }
        }
        capsuleContentShadowPass -> capsuleContentShadowColor()
        glassContentHighlightPass ->
            Color.argb(if (theme.isDark) 110 else 140, 255, 255, 255)
        else -> color
    }

    /**
     * 粉白胶囊立体键帽：分层柔影 → 底部厚度侧壁（整块深一号）→ 键面
     * （随按下下沉）→ 顶部高光带 + rim。键面矩形写入 [keyContentRect]
     * 供内容对齐键面中心。只在粉白胶囊皮肤调用。
     */
    private fun drawCapsuleKeyCap(
        canvas: Canvas,
        rect: RectF,
        radius: Float,
        faceColor: Int,
        amount: Float,
        bottom: Boolean = false,
    ) {
        val restDepth = capsuleRestDepth(rect)
        val depth = capsuleDepth(rect, amount)
        val pressedFraction = amount.coerceIn(0f, 1f)

        // 分层柔影：三层向下偏移、逐层变淡变宽；按下时整体收淡收近
        val shadowStrength = 1f - 0.62f * pressedFraction
        for (layer in 1 downTo 0) {
            val spread = dp(0.9f) * layer
            val offsetY = depth * 0.85f + dp(1.1f) + dp(1.3f) * layer
            val alpha = ((if (theme.isDark) 52 else 30) - layer * 9) * shadowStrength
            if (alpha <= 0f) continue
            keyShadowPaint.color = if (theme.isDark) {
                Color.argb(alpha.toInt(), 0, 0, 0)
            } else {
                Color.argb(alpha.toInt(), 70, 55, 80)
            }
            keyShadowRect.set(
                rect.left - spread,
                rect.top + offsetY,
                rect.right + spread,
                rect.bottom + offsetY - depth,
            )
            canvas.drawRoundRect(keyShadowRect, radius, radius, keyShadowPaint)
        }

        // 厚度侧壁：整块键帽范围画深一号色，键面盖住上部，只露出底部一截
        keyPaint.color = capsuleSideColor(faceColor, bottom)
        canvas.drawRoundRect(rect, radius, radius, keyPaint)

        // 键面：静止时贴顶、底边抬高一个厚度；按下时整体下沉、厚度变薄
        val sink = restDepth - depth
        keyFaceRect.set(rect.left, rect.top + sink, rect.right, rect.bottom - depth)
        if (theme.floatingModule) {
            keyPaint.color = faceColor
            canvas.drawRoundRect(keyFaceRect, radius, radius, keyPaint)
        } else {
            keyPaint.color = faceColor
            canvas.drawRoundRect(keyFaceRect, radius, radius, keyPaint)
        }

        // 无高光带：高度只靠厚度边+投影暗示，高光会显双层玻璃（用户反馈）
        val faceRadius = minOf(radius, keyFaceRect.height() / 2f)
        keyPaint.color = Color.argb(if (theme.isDark) 40 else 22, 60, 40, 60)
        canvas.drawRect(
            keyFaceRect.left + faceRadius * 0.5f, keyFaceRect.bottom - dp(1f),
            keyFaceRect.right - faceRadius * 0.5f, keyFaceRect.bottom,
            keyPaint,
        )
        rimPaint.color = when {
            theme.floatingModule && theme.isDark -> Color.argb(61, 255, 255, 255)
            theme.floatingModule -> Color.argb(179, 255, 255, 255)
            theme.isDark -> Color.argb(45, 255, 255, 255)
            else -> Color.argb(70, 255, 255, 255)
        }
        canvas.drawRoundRect(keyFaceRect, radius, radius, rimPaint)
        keyContentRect.set(keyFaceRect)
    }

    /**
     * iOS 式按键放大预览：按住字母键时，在键帽上方浮出一个放大字符的玻璃气泡。
     *
     * 只对普通字符键生效；气泡用键面色 + 高光描边，字符居中放大。
     * 第一行按键的气泡会与键帽重叠一部分（View 顶部没有额外空间），与 iOS 的
     * 实际观感接近，且不改变任何布局高度。
     */
    private fun drawKeyPreviewPopup(canvas: Canvas, radius: Float) {
        val index = pressedIndex
        if (index < 0 || longPressFired) return
        val key = keys.getOrNull(index) ?: return
        if (key.type != KeyType.CHARACTER) return
        val rect = bounds.getOrNull(index) ?: return
        val label = characterLabel(key)
        if (label.isEmpty()) return

        val popupW = maxOf(rect.width() * 1.55f, rect.height() * 1.1f)
        val popupH = rect.height() * 1.5f
        var left = rect.centerX() - popupW / 2f
        var top = rect.top - popupH * 0.82f
        if (left < 0f) left = 0f
        if (left + popupW > width) left = width - popupW
        if (top < 0f) top = 0f
        popupRect.set(left, top, left + popupW, top + popupH)

        keyPaint.color = if (theme.pianoKeys && isPianoBlackKey(pressedIndex, key)) {
            Color.rgb(0x1C, 0x1C, 0x1E)
        } else {
            theme.keyBackground
        }
        canvas.drawRoundRect(popupRect, radius * 1.4f, radius * 1.4f, keyPaint)
        rimPaint.color = if (theme.isDark) {
            Color.argb(90, 255, 255, 255)
        } else {
            Color.argb(170, 255, 255, 255)
        }
        canvas.drawRoundRect(popupRect, radius * 1.4f, radius * 1.4f, rimPaint)
        drawLabel(
            canvas, popupRect, label,
            if (theme.pianoKeys && isPianoBlackKey(pressedIndex, key)) Color.WHITE else theme.keyText,
            theme.keyTextSize * 1.7f,
        )
    }

    /**
     * 合并块：整块画成一张圆角卡片，格与格之间只留一条细分隔线。
     * 按下某一格时只填充那一格，并裁剪到整块圆角内，避免盖住外圈圆角。
     */
    private fun drawStackBackgrounds(canvas: Canvas, radius: Float) {
        val dividerHeight = theme.dividerHeight.coerceAtLeast(1).toFloat()
        stackDepthPx = 0f
        stackDepths.clear()

        for (id in stackRects.keys) {
            val union = stackRects[id] ?: continue
            if (capsuleSkin) {
                // 合并块同样立体：任一格按下时整块厚度同步收
                var amount = 0f
                keys.forEachIndexed { index, key ->
                    if (key.stackId == id) {
                        val a = keyPressAnims[index]?.amount
                            ?: if (index == pressedIndex) 1f else 0f
                        if (a > amount) amount = a
                    }
                }
                drawCapsuleKeyCap(canvas, union, radius, theme.keyBackground, amount)
                stackDepthPx = capsuleDepth(union, amount)
                stackDepths[id] = stackDepthPx
            } else {
                keyPaint.color = theme.keyBackground
                canvas.drawRoundRect(union, radius, radius, keyPaint)
            }

            keys.forEachIndexed { index, key ->
                if (key.stackId != id) return@forEachIndexed
                val anim = if (capsuleSkin) keyPressAnims[index] else null
                if (index != pressedIndex && anim == null) return@forEachIndexed
                val rect = bounds[index]
                glyphPath.reset()
                if (capsuleSkin) {
                    // 按下填充裁剪到键面（不盖侧壁），键面范围即 keyContentRect 当前值
                    glyphPath.addRoundRect(keyContentRect, radius, radius, Path.Direction.CW)
                } else {
                    glyphPath.addRoundRect(union, radius, radius, Path.Direction.CW)
                }
                canvas.save()
                canvas.clipPath(glyphPath)
                keyPaint.color = if (capsuleSkin) {
                    blendColor(
                        theme.keyBackground,
                        capsulePressedColorFor(key),
                        (anim?.amount ?: 1f).coerceIn(0f, 1f),
                    )
                } else {
                    theme.keyPressedBackground
                }
                canvas.drawRect(
                    rect.left, rect.top - stackDepthPx / 2f,
                    rect.right, rect.bottom - stackDepthPx / 2f,
                    keyPaint,
                )
                canvas.restore()
            }

            var previousBottom = Float.NaN
            keys.forEachIndexed { index, key ->
                if (key.stackId != id) return@forEachIndexed
                val rect = bounds[index]
                if (!previousBottom.isNaN()) {
                    val mid = (previousBottom + rect.top) / 2f - stackDepthPx / 2f
                    keyPaint.color = theme.divider
                    canvas.drawRect(
                        rect.left,
                        mid - dividerHeight / 2f,
                        rect.right,
                        mid + dividerHeight / 2f,
                        keyPaint,
                    )
                }
                previousBottom = rect.bottom
            }
        }
    }

    /** iOS 式功能键集合：比字母键深一档的玻璃灰（空格与字母 / 数字 / 符号键同色） */
    private fun isFunctionalKey(key: KeySpec): Boolean = when (key.type) {
        KeyType.SHIFT, KeyType.BACKSPACE, KeyType.ENTER, KeyType.ENTER_NEWLINE,
        KeyType.LANGUAGE, KeyType.TO_NUMBERS, KeyType.TO_LETTERS, KeyType.TO_SYMBOLS,
        KeyType.TO_MORE_SYMBOLS, KeyType.TO_EXTRA_SYMBOLS, KeyType.TO_MAIN_SYMBOLS,
        KeyType.RESET, KeyType.NOT_IMPLEMENTED -> true

        else -> false
    }

    /** 底行键集合：粉白胶囊等皮肤给整行单独底色（空格 / 符号 / 123 / 中英 / 回车） */
    private fun isBottomRowKey(key: KeySpec): Boolean = when (key.type) {
        KeyType.SPACE, KeyType.LANGUAGE, KeyType.ENTER, KeyType.ENTER_NEWLINE,
        KeyType.TO_NUMBERS, KeyType.TO_LETTERS, KeyType.TO_SYMBOLS,
        KeyType.TO_MORE_SYMBOLS, KeyType.TO_EXTRA_SYMBOLS, KeyType.TO_MAIN_SYMBOLS,
        KeyType.COMMA, KeyType.PERIOD, KeyType.PUNCTUATION, KeyType.VOICE -> true

        else -> false
    }

    private fun backgroundColorFor(key: KeySpec, pressed: Boolean): Int {
        val bottom = theme.bottomKeyBackground
        return when {
        // 强调色只出现在“Shift 激活 / 大写锁定”这种状态
        key.type == KeyType.SHIFT && (shiftActive || capsLock) -> theme.accent
        // 皮肤底行色优先于回车强调色（粉白胶囊的「发送」是浅粉底深字）
        bottom != null && isBottomRowKey(key) ->
            if (pressed) theme.bottomKeyPressedBackground ?: bottom else bottom
        // 回车在可发送 / 搜索等场景用强调色胶囊（iOS 行为），文案由 [enterLabel] 决定
        key.type == KeyType.ENTER && enterLabel != null -> theme.accent
        // 功能键（shift / 退格 / 123 / 符号 / 中EN / 回车）用更深一档的玻璃灰，对齐 iOS
        isFunctionalKey(key) -> if (pressed) theme.functionKeyPressedBackground else theme.functionKeyBackground
        pressed -> theme.keyPressedBackground
        else -> theme.keyBackground
        }
    }

    /** 粉白胶囊按下色：底行粉→深粉；白键→浅粉（不用灰色按下态，保皮肤感） */
    private fun capsulePressedColorFor(key: KeySpec): Int {
        val bottomPressed = theme.bottomKeyPressedBackground
        return if (bottomPressed != null && isBottomRowKey(key)) {
            bottomPressed
        } else {
            theme.candidateSelectedBackground
        }
    }

    private fun blendColor(from: Int, to: Int, fraction: Float): Int {
        if (fraction <= 0f) return from
        if (fraction >= 1f) return to
        return Color.argb(
            (Color.alpha(from) + (Color.alpha(to) - Color.alpha(from)) * fraction).toInt(),
            (Color.red(from) + (Color.red(to) - Color.red(from)) * fraction).toInt(),
            (Color.green(from) + (Color.green(to) - Color.green(from)) * fraction).toInt(),
            (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * fraction).toInt(),
        )
    }

    private fun drawKeyContent(canvas: Canvas, key: KeySpec, rect: RectF) {
        val shiftOn = key.type == KeyType.SHIFT && (shiftActive || capsLock)
        val onAccentColor = if (shiftOn) theme.accentText else theme.functionKeyText

        when (key.type) {
            KeyType.CHARACTER -> {
                drawAdaptiveLabel(
                    canvas = canvas,
                    rect = rect,
                    text = characterLabel(key),
                    color = theme.keyText,
                )
                // 键面副标签（第一行数字 / 第二行标点）：右上角小字、主文字色降透明度；
                // 显示与上屏共用映射：英文半角、日语 ，→、 / 、→・、中文全角
                // 拟物琴键 / 简洁模式键面干净不画副标签（上滑数字/标点功能保留）
                if (!theme.pianoKeys && !minimalMode) key.subLabel?.let { rawSub ->
                    val sub = rawSub.map { ch ->
                        com.board.ime.keyboard.KeyboardLayouts.secondRowPunctFor(
                            ch,
                            english = keyboardMode == InputMode.ENGLISH,
                            japanese = keyboardMode == InputMode.JAPANESE,
                        )
                    }.joinToString("")
                    textPaint.color = contentColor(dimmedColor(theme.keyText, SUB_LABEL_ALPHA))
                    textPaint.textSize = theme.keyTextSize * 0.45f
                    val m = textPaint.fontMetrics
                    canvas.drawText(
                        sub,
                        rect.right - rect.width() * 0.20f,
                        rect.top + rect.height() * 0.16f - (m.ascent + m.descent) / 2f,
                        textPaint,
                    )
                }
            }

            // 九键数字键：大数字在上，小字母组在下（对齐搜狗 / 讯飞九键）
            KeyType.T9_DIGIT -> drawT9Digit(canvas, key, rect)

            KeyType.SYMBOL -> {
                // 竖条（如九键左侧 ，。？！）多字符时竖排，单字符正常居中
                if (key.stackId != 0 && key.displayText.length > 1) {
                    drawStackedLabel(canvas, rect, key.displayText, theme.keyText, theme.keyTextSize * 0.9f)
                } else {
                    drawAdaptiveLabel(
                        canvas = canvas,
                        rect = rect,
                        text = key.displayText,
                        color = theme.keyText,
                    )
                }
            }

            KeyType.COMMA -> drawLabel(
                canvas = canvas,
                rect = rect,
                text = commaLabel(),
                color = if (capsuleSkin) bottomTextColor() else theme.keyText,
                size = theme.keyTextSize,
            )

            KeyType.PERIOD -> drawLabel(
                canvas = canvas,
                rect = rect,
                text = periodLabel(),
                color = if (capsuleSkin) bottomTextColor() else theme.keyText,
                size = theme.keyTextSize,
            )

            // 标点键「，。」（当前布局未使用）：主标点是逗号，上方小号浅色句号提示上滑输入
            KeyType.PUNCTUATION -> {
                val cx = rect.centerX()
                // 简洁模式不画上方句号小提示（上滑句号功能保留），逗号居中
                if (!minimalMode) drawCenteredText(
                    canvas = canvas,
                    cx = cx,
                    cy = rect.centerY() - rect.height() * 0.17f,
                    text = periodLabel(),
                    color = dimmedColor(if (capsuleSkin) bottomTextColor() else theme.keyText, PERIOD_HINT_ALPHA),
                    size = theme.keyTextSize * 0.5f,
                )
                drawCenteredText(
                    canvas = canvas,
                    cx = cx,
                    cy = rect.centerY() + if (minimalMode) 0f else rect.height() * 0.15f,
                    text = commaLabel(),
                    color = if (capsuleSkin) bottomTextColor() else theme.keyText,
                    size = theme.keyTextSize,
                )
            }

            KeyType.NOT_IMPLEMENTED -> drawLabel(
                canvas = canvas,
                rect = rect,
                text = key.displayText,
                color = theme.functionKeyText,
                size = theme.functionKeyTextSize,
            )

            KeyType.SPACE -> {
                if (voiceActive) {
                    drawSpaceVoiceWave(canvas, rect)
                } else {
                    drawLabel(
                        canvas = canvas,
                        rect = rect,
                        text = when {
                            // 雾灰字母层空格用中文「空格」；123 / 符号层仍显示
                            // 背后语言名作模式指示，不丢功能信息
                            theme.chineseSpaceLabel && keyboardMode.isLetterMode -> "空格"
                            // 中文显示「空格」、英文显示「Space」、日文显示「空白」；
                            // 123 / 符号层空格显示背后语言名作模式指示（中文 / English / 日本語），
                            // 数字盘空格是窄侧键，留空
                            keyboardMode == InputMode.CHINESE -> "空格"
                            keyboardMode == InputMode.ENGLISH -> "Space"
                            keyboardMode == InputMode.JAPANESE -> "空白"
                            keyboardMode == InputMode.NUMBER ||
                                keyboardMode == InputMode.SYMBOL -> letterLanguage.displayName
                            else -> ""
                        },
                        color = if (capsuleSkin) bottomTextColor() else theme.functionKeyText,
                        size = theme.functionKeyTextSize,
                    )
                }
            }

            KeyType.SHIFT -> if (theme.pianoKeys) {
                drawLabel(canvas, rect, "shift", onAccentColor, theme.functionKeyTextSize)
            } else {
                drawShiftGlyph(canvas, rect, onAccentColor)
            }
            KeyType.BACKSPACE -> drawBackspaceGlyph(canvas, rect, theme.functionKeyText)
            KeyType.ENTER -> {
                val label = enterLabel
                if (label != null) {
                    // 底行皮肤色是浅底时用功能键字色，否则强调色底配 accentText
                    val labelColor = if (theme.bottomKeyBackground != null) {
                        bottomTextColor()
                    } else {
                        theme.accentText
                    }
                    drawLabel(canvas, rect, label, labelColor, theme.functionKeyTextSize)
                } else {
                    // 无动作标签时回车图标（雾灰同样）；有动作标签时上面已走动作名
                    drawEnterGlyph(canvas, rect, if (capsuleSkin) bottomTextColor() else theme.functionKeyText)
                }
            }
            KeyType.ENTER_NEWLINE -> drawFunctionLabel(
                canvas,
                rect,
                key.displayText.ifEmpty { "换行" },
            )

            // 「中/EN」：当前语言的半区用正常文字色，另一半用同一颜色降透明度
            KeyType.LANGUAGE -> drawLanguageLabel(canvas, rect)

            KeyType.TO_NUMBERS -> drawFunctionLabel(canvas, rect, key.displayText.ifEmpty { "123" })
            KeyType.TO_LETTERS -> drawFunctionLabel(canvas, rect, key.displayText.ifEmpty { "←" })
            KeyType.TO_SYMBOLS -> drawFunctionLabel(canvas, rect, key.displayText.ifEmpty { "符号" })
            KeyType.TO_MORE_SYMBOLS -> drawFunctionLabel(canvas, rect, key.displayText.ifEmpty { "#+=" })
            KeyType.TO_EXTRA_SYMBOLS -> drawFunctionLabel(canvas, rect, key.displayText.ifEmpty { "更多" })
            KeyType.TO_MAIN_SYMBOLS -> drawFunctionLabel(canvas, rect, key.displayText.ifEmpty { "符号" })

            // 九键底部行的语音键：声波波形（普通键底色，用主文字色）
            KeyType.VOICE -> drawVoiceGlyph(canvas, rect, if (capsuleSkin) bottomTextColor() else theme.keyText)

            // 九键右侧列的「重输」
            KeyType.RESET -> drawFunctionLabel(canvas, rect, "重输")
        }
    }

    /** 单字符用正常字号，多字符（如「——」，"…"）自动降一号，避免超出按键 */
    private fun drawAdaptiveLabel(canvas: Canvas, rect: RectF, text: String, color: Int) {
        if (text.isEmpty()) return
        val size = if (text.length > 1) theme.functionKeyTextSize else theme.keyTextSize
        drawLabel(canvas, rect, text, color, size)
    }

    /** 九键数字键：只显示字母组 / 分词居中，不显示数字（不切数字面板就不显示数字） */
    private fun drawT9Digit(canvas: Canvas, key: KeySpec, rect: RectF) {
        val rawSub = key.subLabel
        if (rawSub.isNullOrEmpty()) {
            drawLabel(canvas, rect, key.label ?: key.text ?: return, theme.keyText, theme.keyTextSize)
            return
        }
        // 雾灰九键字母组同样小写（分词等中文标签 lowercase 无影响）
        val sub = if (theme.lowercaseLetters) rawSub.lowercase() else rawSub
        // 字母组大字居中；4 个字母（PQRS / WXYZ）降一号避免溢出，「分词」两字也稍收一点
        val size = when (sub.length) {
            1 -> theme.keyTextSize
            2 -> theme.keyTextSize * 0.85f
            3 -> theme.keyTextSize * 0.9f
            else -> theme.keyTextSize * 0.72f
        }
        drawLabel(canvas, rect, sub, theme.keyText, size)
    }

    /** 逗号键显示：中文「，」/ 日语「、」/ 其它「,」 */
    private fun commaLabel(): String = when (keyboardMode) {
        InputMode.CHINESE -> "，"
        InputMode.JAPANESE -> "、"
        else -> ","
    }

    /** 句号键显示：中文 / 日语「。」/ 其它「.」 */
    private fun periodLabel(): String = when (keyboardMode) {
        InputMode.CHINESE, InputMode.JAPANESE -> "。"
        else -> "."
    }

    /** 底行字色：胶囊深色底行仍浅粉，用专属深灰字；其余沿用功能键字色 */
    private fun bottomTextColor(): Int = theme.bottomKeyText ?: theme.functionKeyText

    private fun drawFunctionLabel(canvas: Canvas, rect: RectF, text: String) {
        // 123/ABC/符号/重输等功能标签都在底行（或功能列），胶囊时用底行字色
        val color = if (capsuleSkin) bottomTextColor() else theme.functionKeyText
        drawLabel(canvas, rect, text, color, theme.functionKeyTextSize)
    }

    private fun characterLabel(key: KeySpec): String {
        val text = key.text ?: return ""
        if (text.length != 1 || !text[0].isLetter()) return text
        // 雾灰小写键面；Shift / 大写锁定时显示大写，与实际输入一致
        return if (theme.lowercaseLetters && !shiftActive && !capsLock) {
            text.lowercase()
        } else {
            text.uppercase()
        }
    }

    private fun drawLabel(canvas: Canvas, rect: RectF, text: String, color: Int, size: Float) {
        if (text.isEmpty()) return
        textPaint.color = contentColor(color)
        textPaint.textSize = size
        val metrics = textPaint.fontMetrics
        val baseline = rect.centerY() - (metrics.ascent + metrics.descent) / 2f
        canvas.drawText(text, rect.centerX(), baseline, textPaint)
    }

    /**
     * 空格键语音激活时的声波频谱：多根圆角竖条，中心高、两侧自然递减，
     * 高度由**真实麦克风音量**（dB 归一化后的 [displayVolume]）驱动，替代「空格 / 输入法名」文字。
     *
     * - 说话时：柱子随真实音量明显升高，较大音量可达最大高度的 80%～100%；
     * - 静音时：进入低幅度「呼吸」动画（约 0.04～0.10 缓慢起伏），不剧烈、不静止；
     * - 每根柱子叠加一个**幅度随真实音量缩放**的微扰，静音时归零，形成频谱层次感。
     * 声波整体占空格键高度的 3/4，居中显示。
     */
    private fun drawSpaceVoiceWave(canvas: Canvas, rect: RectF) {
        keyPaint.color = contentColor(theme.accent)
        val centerX = rect.centerX()
        val centerY = rect.centerY()
        val n = SPACE_WAVE_ENVELOPE.size
        val barWidth = dp(2.5f)
        val gap = dp(1.5f)
        val totalWidth = n * barWidth + (n - 1) * gap
        var x = centerX - totalWidth / 2f + barWidth / 2f
        val minH = dp(3f)
        val maxH = rect.height() * 0.75f

        // 静音判定：目标音量极低（噪声门限以下）时进入低幅度呼吸，否则用真实显示音量
        val silent = voiceVolume < VOICE_GATE && displayVolume < VOICE_GATE
        val level = if (silent) {
            BREATH_MIN + BREATH_AMP * (0.5f + 0.5f * sin(breathPhase).toFloat())
        } else {
            displayVolume
        }

        for (i in 0 until n) {
            val env = SPACE_WAVE_ENVELOPE[i]
            // 独立微扰：幅度随真实音量缩放（静音时 displayVolume≈0 → 无扰动，不靠固定循环动画伪装）
            val jitter = 1f + JITTER * env * displayVolume *
                sin(breathPhase * 2f + i * 0.618f).toFloat()
            val h = (minH + (maxH - minH) * env * level * jitter).coerceIn(minH, maxH)
            val half = h / 2f
            canvas.drawRoundRect(
                x - barWidth / 2f, centerY - half,
                x + barWidth / 2f, centerY + half,
                barWidth / 2f, barWidth / 2f, keyPaint,
            )
            x += barWidth + gap
        }
    }

    /** 以 (cx, cy) 为中心绘制一段文字（保持 textPaint 的居中对齐） */
    private fun drawCenteredText(canvas: Canvas, cx: Float, cy: Float, text: String, color: Int, size: Float) {
        textPaint.color = contentColor(color)
        textPaint.textSize = size
        val metrics = textPaint.fontMetrics
        canvas.drawText(text, cx, cy - (metrics.ascent + metrics.descent) / 2f, textPaint)
    }

    /**
     * 「中/EN」或「日/EN」键：当前语言的半区用正常文字色，另一半同色降透明度。
     * 透明度变化只会让颜色更浅，不会比整体文字更深；[LANGUAGE_WEAK_ALPHA]
     * 保留一半不透明度，深色 / 浅色主题下都还能看清。
     */
    private fun drawLanguageLabel(canvas: Canvas, rect: RectF) {
        val size = theme.functionKeyTextSize * 0.8f
        val base = if (capsuleSkin) bottomTextColor() else theme.functionKeyText
        val strong = contentColor(base)
        val weak = contentColor(dimmedColor(base, LANGUAGE_WEAK_ALPHA))
        if (languageLocked) {
            // 密码 / 邮箱 / 验证码框固定英文：只画置灰 EN，不暗示可切中/日
            drawLabel(canvas, rect, "EN", weak, size)
            return
        }
        val left = if (languageIsJapanese) "日" else "中"
        val leftActive = letterLanguage ==
            (if (languageIsJapanese) InputMode.JAPANESE else InputMode.CHINESE)
        val rightActive = letterLanguage == InputMode.ENGLISH
        val slash = "/"
        val en = "EN"

        textPaint.textSize = size
        textPaint.textAlign = Paint.Align.LEFT
        val metrics = textPaint.fontMetrics
        val baseline = rect.centerY() - (metrics.ascent + metrics.descent) / 2f
        val wLeft = textPaint.measureText(left)
        val wSlash = textPaint.measureText(slash)
        val wEn = textPaint.measureText(en)
        var x = rect.centerX() - (wLeft + wSlash + wEn) / 2f

        textPaint.color = if (leftActive) strong else weak
        canvas.drawText(left, x, baseline, textPaint)
        x += wLeft
        textPaint.color = weak
        canvas.drawText(slash, x, baseline, textPaint)
        x += wSlash
        textPaint.color = if (rightActive) strong else weak
        canvas.drawText(en, x, baseline, textPaint)

        textPaint.textAlign = Paint.Align.CENTER
    }

    /** 同色降低不透明度（只会更浅，不会比原色更深） */
    private fun dimmedColor(color: Int, alpha: Float): Int = Color.argb(
        (Color.alpha(color) * alpha).toInt(),
        Color.red(color),
        Color.green(color),
        Color.blue(color),
    )

    // 下面四个功能键全部用矢量绘制，避免依赖字体里是否存在 ⇧ ⌫ ↵ 🌐 这些符号
    // （Path / RectF 全部复用字段，绘制阶段零分配）
    private fun drawShiftGlyph(canvas: Canvas, rect: RectF, color: Int) {
        val cx = rect.centerX()
        val cy = rect.centerY()
        val halfHeight = rect.height() * 0.15f
        val halfWidth = rect.width() * 0.16f

        glyphFill.color = contentColor(color)
        glyphStroke.color = contentColor(color)
        glyphStroke.strokeWidth = halfWidth * 0.62f

        val topY = cy - halfHeight
        val shoulderY = cy - halfHeight * 0.28f

        glyphPath.reset()
        glyphPath.moveTo(cx, topY)
        glyphPath.lineTo(cx - halfWidth, shoulderY)
        glyphPath.lineTo(cx + halfWidth, shoulderY)
        glyphPath.close()
        canvas.drawPath(glyphPath, glyphFill)
        canvas.drawLine(cx, shoulderY, cx, cy + halfHeight, glyphStroke)

        if (capsLock) {
            val barTop = cy + halfHeight * 1.35f
            val barBottom = barTop + glyphStroke.strokeWidth
            canvas.drawRoundRect(
                cx - halfWidth,
                barTop,
                cx + halfWidth,
                barBottom,
                glyphStroke.strokeWidth / 2f,
                glyphStroke.strokeWidth / 2f,
                glyphFill,
            )
        }
    }

    /**
     * 删除图标：横向退格轮廓——左侧向左凸出的圆弧（钝尖）、上下水平边、
     * 右侧竖边双圆角；较粗描边、圆头端点、不填充；内部中央粗 × 略偏右。
     * 所有层统一此图标，颜色随主题功能键文字色（滑块上反白由调用方传色）。
     */
    private fun drawBackspaceGlyph(canvas: Canvas, rect: RectF, color: Int) {
        val cx = rect.centerX()
        val cy = rect.centerY()
        val halfHeight = rect.height() * 0.21f
        val halfWidth = minOf(rect.width() * 0.27f, halfHeight * 1.6f)
        val arcRx = halfHeight * 0.78f
        val corner = halfHeight * 0.42f
        val left = cx - halfWidth
        val right = cx + halfWidth
        val top = cy - halfHeight
        val bottom = cy + halfHeight

        glyphStroke.color = contentColor(color)
        glyphStroke.strokeWidth = dp(2.1f)
        glyphPath.reset()
        // 上边（左弧顶 → 右上圆角）
        glyphPath.moveTo(left + arcRx, top)
        glyphPath.lineTo(right - corner, top)
        glyphPath.quadTo(right, top, right, top + corner)
        // 右边 + 右下圆角
        glyphPath.lineTo(right, bottom - corner)
        glyphPath.quadTo(right, bottom, right - corner, bottom)
        // 下边 → 左弧底，再沿凸弧回到弧顶
        glyphPath.lineTo(left + arcRx, bottom)
        glyphPath.arcTo(
            RectF(left, top, left + arcRx * 2f, bottom),
            90f,
            180f,
            false,
        )
        glyphPath.close()
        canvas.drawPath(glyphPath, glyphStroke)

        // 内部粗 ×，中心略偏右（避开左侧弧区）
        val crossCx = cx + halfWidth * 0.16f
        val crossArm = halfHeight * 0.40f
        glyphStroke.strokeWidth = dp(2.3f)
        canvas.drawLine(
            crossCx - crossArm, cy - crossArm,
            crossCx + crossArm, cy + crossArm,
            glyphStroke,
        )
        canvas.drawLine(
            crossCx - crossArm, cy + crossArm,
            crossCx + crossArm, cy - crossArm,
            glyphStroke,
        )
    }

    private fun drawEnterGlyph(canvas: Canvas, rect: RectF, color: Int) {
        val cx = rect.centerX()
        val cy = rect.centerY()
        val halfHeight = rect.height() * 0.20f
        val halfWidth = rect.width() * 0.20f

        glyphStroke.color = contentColor(color)
        glyphStroke.strokeWidth = dp(1.8f)
        glyphFill.color = contentColor(color)

        val stemX = cx + halfWidth * 0.55f
        val tipX = cx - halfWidth * 0.55f
        val topY = cy - halfHeight * 0.95f
        val baseY = cy + halfHeight * 0.5f

        glyphPath.reset()
        glyphPath.moveTo(stemX, topY)
        glyphPath.lineTo(stemX, baseY)
        glyphPath.lineTo(tipX, baseY)
        canvas.drawPath(glyphPath, glyphStroke)

        glyphPath.reset()
        glyphPath.moveTo(tipX - halfHeight * 0.55f, baseY)
        glyphPath.lineTo(tipX, baseY - halfHeight * 0.55f)
        glyphPath.lineTo(tipX, baseY + halfHeight * 0.55f)
        glyphPath.close()
        canvas.drawPath(glyphPath, glyphFill)
    }

    private fun drawGlobeGlyph(canvas: Canvas, rect: RectF, color: Int) {
        val cx = rect.centerX()
        val cy = rect.centerY()
        val radius = min(rect.width(), rect.height()) * 0.26f

        glyphStroke.color = contentColor(color)
        glyphStroke.strokeWidth = dp(1.7f)

        canvas.drawCircle(cx, cy, radius, glyphStroke)
        glyphRect.set(
            cx - radius * 0.46f,
            cy - radius,
            cx + radius * 0.46f,
            cy + radius,
        )
        canvas.drawOval(glyphRect, glyphStroke)
        canvas.drawLine(cx - radius, cy, cx + radius, cy, glyphStroke)

        val offsetY = radius * 0.5f
        val halfChord = radius * 0.866f
        canvas.drawLine(cx - halfChord, cy - offsetY, cx + halfChord, cy - offsetY, glyphStroke)
        canvas.drawLine(cx - halfChord, cy + offsetY, cx + halfChord, cy + offsetY, glyphStroke)
    }

    /** 声波波形（语音键）：中间最高、两侧对称渐矮的竖条，非麦克风 */
    private fun drawVoiceGlyph(canvas: Canvas, rect: RectF, color: Int) {
        val cx = rect.centerX()
        val cy = rect.centerY()
        val maxHalf = rect.height() * 0.28f
        val barW = rect.width() * 0.045f
        val gap = rect.width() * 0.06f
        val heights = floatArrayOf(0.42f, 0.76f, 1f, 0.76f, 0.42f)

        glyphFill.color = contentColor(color)
        for (i in heights.indices) {
            val half = maxHalf * heights[i]
            val x = cx + (i - 2) * (barW + gap)
            canvas.drawRoundRect(
                x - barW / 2f,
                cy - half,
                x + barW / 2f,
                cy + half,
                barW / 2f,
                barW / 2f,
                glyphFill,
            )
        }
    }

    /** 竖排绘制多字符（九键左侧标点竖条），逐字符从上到下 */
    private fun drawStackedLabel(canvas: Canvas, rect: RectF, text: String, color: Int, size: Float) {
        if (text.isEmpty()) return
        textPaint.color = contentColor(color)
        textPaint.textSize = size
        val metrics = textPaint.fontMetrics
        val lineHeight = (metrics.descent - metrics.ascent) * 0.9f
        val totalHeight = lineHeight * text.length
        var baseline = rect.centerY() - totalHeight / 2f - metrics.ascent
        for (ch in text) {
            canvas.drawText(ch.toString(), rect.centerX(), baseline, textPaint)
            baseline += lineHeight
        }
    }

    // ---------------------------------------------------------------- 触摸

    /** 有长按动作的键型（与宿主 onKeyLongPress 的处理一一对应） */
    private fun hasLongPressAction(key: KeySpec): Boolean = when (key.type) {
        KeyType.BACKSPACE, KeyType.LANGUAGE, KeyType.PUNCTUATION,
        KeyType.ENTER, KeyType.SHIFT, KeyType.SPACE,
        -> true
        else -> false
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!touchEnabled) return false
        if (theme.pianoKeys && handlePianoTouch(event)) return true
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activePointerId = event.getPointerId(0)
                downX = event.x
                downY = event.y
                spaceCursorDrag.reset()
                letterSwipeDown.reset()
                letterSwipeUp.reset()
                punctuationSwipeUp.reset()
                spaceVoiceActive = false
                spaceVoiceCancelled = false
                deleteSlideTouchDone = false
                deleteMenuDenied = false
                if (deleteMenuClosing) cancelDeleteMenu()
                // 回弹未完就按下新键：收掉回弹视觉，整行立即恢复
                if (deleteSlidePhase == DeleteSlidePhase.REBOUND) {
                    endDeleteSlideVisual()
                }
                val index = findKeyIndex(event.x, event.y)
                if (index >= 0) {
                    longPressFired = false
                    setPressedIndex(index)
                    scheduleLongPress(index)
                }
            }

            MotionEvent.ACTION_MOVE -> {
                val moveIndex = event.findPointerIndex(activePointerId)
                if (moveIndex < 0) return true
                val touchX = event.getX(moveIndex)
                val touchY = event.getY(moveIndex)
                // 语音已因滑出取消：闩锁整段触摸，后续移动不再移光标 / 换键
                if (spaceVoiceCancelled) return true
                // 滑删已提交 / 取消：闩锁整段触摸，剩余手指不换键
                if (deleteSlideTouchDone) return true
                // 删除滑轨进行中：移动全归滑轨（宽限 / 阈值 / 跟手），不换键
                if (deleteSlidePhase == DeleteSlidePhase.ARMED ||
                    deleteSlidePhase == DeleteSlidePhase.SLIDING
                ) {
                    handleDeleteSlideMove(touchX, touchY)
                    return true
                }
                // 删除键上滑菜单进行中：移动全归菜单命中判定，不换键
                if (deleteMenuOpen) {
                    updateDeleteMenuSelection(touchX, touchY)
                    return true
                }
                // 删除键上滑（长按成立前、纵向占优）：开上滑菜单；
                // 与长按左拖滑删方向锁定区分，互不冲突
                if (!longPressFired && !deleteMenuDenied &&
                    keys.getOrNull(pressedIndex)?.type == KeyType.BACKSPACE
                ) {
                    val menuDx = touchX - downX
                    val menuDy = touchY - downY
                    if (menuDy < -dp(DELETE_MENU_OPEN_DP) &&
                        -menuDy > kotlin.math.abs(menuDx) * 1.15f
                    ) {
                        if (tryOpenDeleteMenu(pressedIndex)) {
                            cancelPendingTouch()
                            updateDeleteMenuSelection(touchX, touchY)
                            return true
                        }
                        deleteMenuDenied = true
                    }
                    // 上滑意图未达阈值前不换键：删除键上方的 l 键不抢走手势
                    if (!deleteMenuDenied && menuDy < -touchSlop &&
                        -menuDy > kotlin.math.abs(menuDx)
                    ) {
                        return true
                    }
                }
                // 长按删除连删中明显左拖（滑删未启用，如密码框）：停连删并
                // 闩锁，不滑到字母键上误输入；右 / 下滑走仍走原换键行为
                if (longPressFired &&
                    keys.getOrNull(pressedIndex)?.type == KeyType.BACKSPACE
                ) {
                    val dragDx = touchX - downX
                    val dragDy = touchY - downY
                    if (dragDx < -dp(DELETE_SLIDE_THRESHOLD_DP) &&
                        -dragDx > kotlin.math.abs(dragDy)
                    ) {
                        cancelPendingTouch()
                        deleteSlideTouchDone = true
                        setPressedIndex(-1)
                        return true
                    }
                }
                // 长按空格已进入语音：手指一旦移出空格键就取消，锁定本次触摸不再换键
                if (spaceVoiceActive) {
                    val idx = findKeyIndex(touchX, touchY)
                    if (idx < 0 || keys.getOrNull(idx)?.type != KeyType.SPACE) {
                        spaceVoiceActive = false
                        spaceVoiceCancelled = true
                        cancelPendingTouch()
                        spaceCursorDrag.reset()
                        setPressedIndex(-1)
                        listener?.onSpaceVoiceCancel()
                    }
                    return true
                }

                // 空格键横向滑动：移动光标（判定成立后锁定空格键，不再换键、不再长按）
                if (keys.getOrNull(pressedIndex)?.type == KeyType.SPACE) {
                    val move = spaceCursorDrag.onMove(touchX - downX, touchY - downY)
                    if (spaceCursorDrag.isActive) {
                        cancelPendingTouch()
                        emitCursorMove(move)
                        return true
                    }
                }

                // 标点键按住上滑：句号（判定成立后锁定，抬手不再输入逗号）
                if (punctuationSwipeUp.isActive) return true
                val punctuationKey = keys.getOrNull(pressedIndex)
                if (punctuationKey != null && punctuationKey.type == KeyType.PUNCTUATION) {
                    if (punctuationSwipeUp.onMove(touchX - downX, touchY - downY)) {
                        cancelPendingTouch()
                        listener?.onKeySwipeUp(punctuationKey)
                        return true
                    }
                }

                // 第一行字母键按住上滑：输入右上角数字（q→1 … p→0）
                if (letterSwipeUp.isActive) return true
                val upKey = keys.getOrNull(pressedIndex)
                if (upKey != null && upKey.type == KeyType.CHARACTER &&
                    upKey.subLabel?.singleOrNull()?.let { ch ->
                        ch.isDigit() ||
                            com.board.ime.keyboard.KeyboardLayouts.HALF_WIDTH_PUNCT.containsKey(ch)
                    } == true
                ) {
                    if (letterSwipeUp.onMove(touchX - downX, touchY - downY)) {
                        cancelPendingTouch()
                        listener?.onKeySwipeUp(upKey)
                        return true
                    }
                }

                // 字母键按住下滑：z / x / c / v（全选 / 剪切 / 复制 / 粘贴）
                if (letterSwipeDown.isActive) return true
                val downKey = keys.getOrNull(pressedIndex)
                if (downKey != null && downKey.type == KeyType.CHARACTER &&
                    downKey.text in SWIPE_DOWN_LETTERS
                ) {
                    if (letterSwipeDown.onMove(touchX - downX, touchY - downY)) {
                        cancelPendingTouch()
                        listener?.onKeySwipeDown(downKey)
                        return true
                    }
                }

                // 轻微的抖动 / 滑动不换键：只有离开按下点超过 touch slop 才重新判定
                val dx = touchX - downX
                val dy = touchY - downY
                if (dx * dx + dy * dy < touchSlop * touchSlop) {
                    if (pressedIndex >= 0) return true
                }
                val index = findKeyIndex(touchX, touchY)
                if (index != pressedIndex) {
                    cancelPendingTouch()
                    longPressFired = false
                    // 换键即重置手势原点并清各滑动判定（走到这里时它们都未成立，
                    // 成立的手势已在上方 return 锁定）：新键的下滑全选 / 上滑数字 /
                    // 空格移光标只从手指进入新键的位置起算，不吃旧键的累计位移。
                    downX = touchX
                    downY = touchY
                    spaceCursorDrag.reset()
                    letterSwipeDown.reset()
                    letterSwipeUp.reset()
                    punctuationSwipeUp.reset()
                    setPressedIndex(index)
                    if (index >= 0) {
                        scheduleLongPress(index)
                    }
                }
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                // 双拇指重叠打字（rollover）：第二指落下时先提交第一指的键，
                // 再把第二指设为主触摸点——两键都不丢、顺序不乱。
                // 语音/滑动手势/长按已成立时不抢占，忽略额外手指。
                val gestureActive = spaceVoiceActive || spaceVoiceCancelled || longPressFired ||
                    spaceCursorDrag.isActive || letterSwipeDown.isActive ||
                    letterSwipeUp.isActive || punctuationSwipeUp.isActive ||
                    deleteSlidePhase != DeleteSlidePhase.NONE || deleteSlideTouchDone ||
                    deleteMenuOpen
                if (!gestureActive) {
                    val pointerIndex = event.actionIndex
                    val previous = keys.getOrNull(pressedIndex)
                    cancelPendingTouch()
                    if (previous != null) {
                        listener?.onKey(previous)
                        performClick()
                    }
                    activePointerId = event.getPointerId(pointerIndex)
                    downX = event.getX(pointerIndex)
                    downY = event.getY(pointerIndex)
                    spaceCursorDrag.reset()
                    letterSwipeDown.reset()
                    letterSwipeUp.reset()
                    punctuationSwipeUp.reset()
                    longPressFired = false
                    val index = findKeyIndex(downX, downY)
                    setPressedIndex(index)
                    if (index >= 0) {
                        scheduleLongPress(index)
                    }
                }
            }

            MotionEvent.ACTION_POINTER_UP -> {
                // 主触摸点抬起：按普通抬手提交；剩下的手指已提交过，
                // 只接管 id 防它抬起时误触发，pressed 保持 -1。
                if (event.getPointerId(event.actionIndex) == activePointerId) {
                    handlePointerUp(event.getX(event.actionIndex), event.getY(event.actionIndex))
                    activePointerId = (0 until event.pointerCount)
                        .firstOrNull { it != event.actionIndex }
                        ?.let { event.getPointerId(it) }
                        ?: MotionEvent.INVALID_POINTER_ID
                }
            }

            MotionEvent.ACTION_UP -> {
                activePointerId = MotionEvent.INVALID_POINTER_ID
                handlePointerUp(event.x, event.y)
                // 所有手指都抬起了，语音取消闩锁到此解除
                spaceVoiceCancelled = false
                deleteSlideTouchDone = false
            }

            MotionEvent.ACTION_CANCEL -> {
                activePointerId = MotionEvent.INVALID_POINTER_ID
                spaceVoiceCancelled = false
                deleteSlideTouchDone = false
                // 手势被系统取消：滑删恢复预览、一字不删；上滑菜单收起不执行
                cancelDeleteSlide()
                cancelDeleteMenu()
                if (spaceVoiceActive) {
                    spaceVoiceActive = false
                    listener?.onSpaceVoiceCancel()
                }
                cancelPendingTouch()
                setPressedIndex(-1)
                spaceCursorDrag.reset()
                letterSwipeDown.reset()
                letterSwipeUp.reset()
                punctuationSwipeUp.reset()
            }
        }
        return true
    }


    /**
     * 拟物顶部两行触摸：旋钮竖拖调参（显示屏实时显示），走带键点按
     * （● 录音开关 / ▶ 回放 / ■ 停止 / 1-4 输入数字），扬声器区吞触摸。
     * 返回 true 表示已消费，不落到按键判定。
     */
    private fun handlePianoTouch(event: MotionEvent): Boolean {
        val header = pianoHeaderRect()
        val transport = pianoTransportRect()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (event.y < header.bottom) {
                    val displayW = header.width() * 0.40f
                    val knobLeft = header.left + displayW + dp(4f)
                    if (event.x >= knobLeft) {
                        val cellW = (header.right - knobLeft) / 4f
                        pianoKnobIndex = ((event.x - knobLeft) / cellW).toInt().coerceIn(0, 3)
                        pianoKnobStartY = event.y
                        val param = com.board.ime.sound.PianoSynth.Param.entries[pianoKnobIndex]
                        pianoKnobStartValue = com.board.ime.sound.PianoSynth.value(param)
                        pianoParamShown = param
                        pianoParamShownAt = android.os.SystemClock.uptimeMillis()
                        invalidate()
                    }
                    return true
                }
                if (event.y < transport.bottom) {
                    val cellW = transport.width() / 10f
                    val cell = ((event.x - transport.left) / cellW).toInt()
                    pianoTransportPressed = if (cell in 0..6) cell else -1
                    invalidate()
                    return true
                }
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                if (pianoKnobIndex >= 0) {
                    val param = com.board.ime.sound.PianoSynth.Param.entries[pianoKnobIndex]
                    val range = param.max - param.min
                    val delta = ((pianoKnobStartY - event.y) / dp(170f) * range).toInt()
                    com.board.ime.sound.PianoSynth.setValue(param, pianoKnobStartValue + delta)
                    pianoParamShown = param
                    pianoParamShownAt = android.os.SystemClock.uptimeMillis()
                    invalidate()
                    return true
                }
                return pianoTransportPressed >= 0
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (pianoKnobIndex >= 0) {
                    pianoKnobIndex = -1
                    pianoParamShownAt = android.os.SystemClock.uptimeMillis()
                    invalidate()
                    // 松手后显示屏参数停留片刻再回五线谱
                    handler.postDelayed({ invalidate() }, 1900)
                    return true
                }
                if (pianoTransportPressed >= 0) {
                    val cell = pianoTransportPressed
                    pianoTransportPressed = -1
                    if (event.actionMasked == MotionEvent.ACTION_UP) {
                        when (cell) {
                            0 -> com.board.ime.sound.PianoSynth.toggleRecording()
                            1 -> com.board.ime.sound.PianoSynth.playSequence(
                                if (com.board.ime.sound.KeyboardSoundManager.soundOn) 0.8f else 0f,
                            )
                            2 -> com.board.ime.sound.PianoSynth.stopSequence()
                            in 3..6 -> {
                                val digit = (cell - 2).toString()
                                val key = KeySpec(KeyType.CHARACTER, text = digit)
                                pianoNoteOn(key)
                                listener?.onKey(key)
                            }
                        }
                    }
                    invalidate()
                    return true
                }
                return false
            }
            else -> return pianoKnobIndex >= 0 || pianoTransportPressed >= 0
        }
    }

    /** 主触摸点抬手：提交当前键（布局中途变化时下标越界也不崩） */
    private fun handlePointerUp(upX: Float, upY: Float) {
        // 上滑菜单松手：命中项执行、取消区不删；剩余手指闩锁不误触
        if (deleteMenuOpen) {
            updateDeleteMenuSelection(upX, upY)
            finishDeleteMenu(execute = true)
            deleteSlideTouchDone = true
            cancelPendingTouch()
            setPressedIndex(-1)
            pressedKey = null
            performClick()
            return
        }
        // 删除滑轨松手：拖过则提交删除并回弹；长按出滑轨未拖则取消
        // 会话并删一字（与点按一致，这次长按不被滑轨吞掉）
        if (deleteSlidePhase == DeleteSlidePhase.ARMED ||
            deleteSlidePhase == DeleteSlidePhase.SLIDING
        ) {
            val sliding = deleteSlidePhase == DeleteSlidePhase.SLIDING
            val count = deleteSlideCount
            val key = keys.getOrNull(deleteSlideKeyIndex)
            // rollover 剩余手指闩锁到全部抬起，不换键误触
            deleteSlideTouchDone = true
            cancelPendingTouch()
            setPressedIndex(-1)
            spaceCursorDrag.reset()
            letterSwipeDown.reset()
            letterSwipeUp.reset()
            punctuationSwipeUp.reset()
            if (sliding) {
                listener?.onDeleteSlideCommit(count)
                startDeleteSlideRebound()
            } else {
                endDeleteSlideVisual()
                listener?.onDeleteSlideCancel()
                key?.let { listener?.onKey(it) }
            }
            pressedKey = null
            performClick()
            return
        }
        // 滑删已取消 / 连删左拖闩锁：抬手什么都不提交
        if (deleteSlideTouchDone) {
            cancelPendingTouch()
            setPressedIndex(-1)
            spaceCursorDrag.reset()
            letterSwipeDown.reset()
            letterSwipeUp.reset()
            punctuationSwipeUp.reset()
            pressedKey = null
            performClick()
            return
        }
        // 语音已滑出取消：抬手什么都不提交（不输入空格、不补移光标）。
        // 闩锁不在这里清——rollover 时还有手指没抬，留到 ACTION_UP / CANCEL 解除。
        if (spaceVoiceCancelled) {
            cancelPendingTouch()
            setPressedIndex(-1)
            spaceCursorDrag.reset()
            letterSwipeDown.reset()
            letterSwipeUp.reset()
            punctuationSwipeUp.reset()
            performClick()
            return
        }
        // 长按空格语音：松开 = 停止录音并提交，不再输入空格
        if (spaceVoiceActive) {
            spaceVoiceActive = false
            cancelPendingTouch()
            setPressedIndex(-1)
            spaceCursorDrag.reset()
            letterSwipeDown.reset()
            punctuationSwipeUp.reset()
            listener?.onSpaceVoiceRelease()
            performClick()
            return
        }
        val index = pressedIndex
        val wasLongPress = longPressFired
        val wasCursorDrag = spaceCursorDrag.isActive
        val wasSwipeDown = letterSwipeDown.isActive
        val wasSwipeUp = punctuationSwipeUp.isActive
        val wasLetterSwipeUp = letterSwipeUp.isActive
        if (wasCursorDrag) {
            emitCursorMove(spaceCursorDrag.onMove(upX - downX, upY - downY))
        }
        cancelPendingTouch()
        setPressedIndex(-1)
        spaceCursorDrag.reset()
        letterSwipeDown.reset()
        letterSwipeUp.reset()
        punctuationSwipeUp.reset()
        if (!wasLongPress && !wasCursorDrag && !wasSwipeDown && !wasSwipeUp && !wasLetterSwipeUp) {
            (pressedKey ?: keys.getOrNull(index))?.let { listener?.onKey(it) }
        }
        pressedKey = null
        performClick()
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun startBackspaceRepeat(key: KeySpec) {
        repeatRunnable?.let(handler::removeCallbacks)
        val runnable = object : Runnable {
            override fun run() {
                listener?.onKeyRepeat(key)
                handler.postDelayed(this, REPEAT_INTERVAL_MS)
            }
        }
        repeatRunnable = runnable
        // 长按判定成立时先删一个，避免长按后立刻抬手漏掉一次删除
        handler.post(runnable)
    }

    // ---------------------------------------------------------------- 删除滑轨

    /**
     * 长按删除键：整行变滑轨。滑轨范围 = 删除键所在行全部键的外接范围
     * （字母 / 九键 / 日语 / 123 / 符号层同理，行变形范围一致）。
     *
     * @return true = 滑轨已出现（宽限期内等拖动）；false = 宿主不启用
     *   滑删或行太窄，调用方回落原长按连删
     */
    private fun beginDeleteSlide(index: Int): Boolean {
        val key = keys.getOrNull(index) ?: return false
        if (key.type != KeyType.BACKSPACE) return false
        val row = keyRows.getOrNull(index) ?: return false
        val keyRect = bounds.getOrNull(index) ?: return false
        var left = Float.MAX_VALUE
        var right = -Float.MAX_VALUE
        for (i in keys.indices) {
            if (keyRows[i] != row) continue
            left = minOf(left, bounds[i].left)
            right = maxOf(right, bounds[i].right)
        }
        // 行宽不足两个删除键宽时行程太短，不滑（现有布局都远宽于此）
        if (right - left < keyRect.width() * 2f) return false
        val maxCount = listener?.onDeleteSlideBegin() ?: -1
        if (maxCount < 0) return false
        deleteSlidePhase = DeleteSlidePhase.ARMED
        deleteSlideRow = row
        deleteSlideKeyIndex = index
        deleteSlideMaxCount = maxCount
        deleteSlideCount = 0
        deleteSlideDragged = false
        deleteSlideTrackRect.set(left, keyRect.top, right, keyRect.bottom)
        deleteSlideHomeCenterX = keyRect.centerX()
        deleteSlideSliderCenterX = deleteSlideHomeCenterX
        deleteSlideTravelPx =
            (deleteSlideHomeCenterX - (left + keyRect.width() / 2f)).coerceAtLeast(1f)
        deleteSlideAppear = 0f
        deleteSlideAppearStartMs = android.os.SystemClock.uptimeMillis()
        handler.postDelayed(deleteSlideGraceRunnable, DELETE_SLIDE_GRACE_MS)
        postDeleteSlideFrame()
        invalidate()
        return true
    }

    /** 滑轨出现 / 拖动中的移动处理（宽限、阈值、滑出取消都在这里判定） */
    private fun handleDeleteSlideMove(touchX: Float, touchY: Float) {
        val dx = touchX - downX
        val dy = touchY - downY
        if (deleteSlidePhase == DeleteSlidePhase.ARMED) {
            when {
                // 长按后左拖越过阈值且横向占优才进滑删：普通滑动输入
                // （未长按）与下滑手势都不会走到这里，防误触
                dx < -dp(DELETE_SLIDE_THRESHOLD_DP) &&
                    -dx > kotlin.math.abs(dy) -> {
                    deleteSlidePhase = DeleteSlidePhase.SLIDING
                    deleteSlideDragged = true
                    handler.removeCallbacks(deleteSlideGraceRunnable)
                    deleteSlideDragOriginX = downX - dp(DELETE_SLIDE_THRESHOLD_DP)
                    updateDeleteSlide(touchX)
                }
                // 宽限期内明显滑出（下 / 右）：取消滑删并闩锁整段触摸，
                // 松手不删也不输入其它键
                dy > dp(DELETE_SLIDE_CANCEL_DP) || dx > dp(DELETE_SLIDE_CANCEL_DP) -> {
                    cancelDeleteSlide()
                    deleteSlideTouchDone = true
                    cancelPendingTouch()
                    setPressedIndex(-1)
                }
                else -> Unit // 宽限期内小抖动忽略，等拖动或宽限期满连删
            }
            return
        }
        if (deleteSlidePhase == DeleteSlidePhase.SLIDING) {
            updateDeleteSlide(touchX)
        }
    }

    /** 滑块跟手 + 待删字数换算（字数变化才通知宿主更新预览） */
    private fun updateDeleteSlide(touchX: Float) {
        val sliderWidth = deleteSlideSliderWidth()
        val minCenter = deleteSlideTrackRect.left + sliderWidth / 2f
        val center = (deleteSlideHomeCenterX + (touchX - deleteSlideDragOriginX))
            .coerceIn(minCenter, deleteSlideHomeCenterX)
        deleteSlideSliderCenterX = center
        val fraction = DeleteSlideMath.fractionForDrag(
            deleteSlideHomeCenterX - center,
            deleteSlideTravelPx,
        )
        val count = DeleteSlideMath.countForFraction(fraction, deleteSlideMaxCount)
        if (count != deleteSlideCount) {
            deleteSlideCount = count
            listener?.onDeleteSlideUpdate(count)
        }
        invalidate()
    }

    /** 两套布局键位是否同构（行数 + 每行键型/文本序列一致） */
    private fun sameLayoutShape(a: KeyboardLayout, b: KeyboardLayout): Boolean {
        if (a.rows.size != b.rows.size) return false
        for (r in a.rows.indices) {
            val rowA = a.rows[r].keys
            val rowB = b.rows[r].keys
            if (rowA.size != rowB.size) return false
            for (i in rowA.indices) {
                if (rowA[i].type != rowB[i].type || rowA[i].text != rowB[i].text) return false
            }
        }
        return true
    }

    private fun deleteSlideSliderWidth(): Float =
        bounds.getOrNull(deleteSlideKeyIndex)?.width()
            ?: (deleteSlideTrackRect.height() * 1.5f)

    /** 松手后滑块回弹到原位，随后整行恢复 */
    private fun startDeleteSlideRebound() {
        handler.removeCallbacks(deleteSlideGraceRunnable)
        deleteSlidePhase = DeleteSlidePhase.REBOUND
        deleteSlideReboundFromX = deleteSlideSliderCenterX
        deleteSlideReboundStartMs = android.os.SystemClock.uptimeMillis()
        deleteSlideAppear = 1f
        postDeleteSlideFrame()
        invalidate()
    }

    /**
     * 取消滑删并恢复整行（手势取消 / 切层 / 键盘隐藏 / 主题切换）。
     * 回弹阶段已提交删除，只收视觉、不再通知取消。
     */
    private fun cancelDeleteSlide() {
        if (deleteSlidePhase == DeleteSlidePhase.NONE) return
        val wasRebound = deleteSlidePhase == DeleteSlidePhase.REBOUND
        endDeleteSlideVisual()
        if (!wasRebound) listener?.onDeleteSlideCancel()
        invalidate()
    }

    private fun endDeleteSlideVisual() {
        handler.removeCallbacks(deleteSlideGraceRunnable)
        removeCallbacks(deleteSlideFrame)
        deleteSlideFramePosted = false
        deleteSlidePhase = DeleteSlidePhase.NONE
        deleteSlideRow = -1
        deleteSlideKeyIndex = -1
        deleteSlideMaxCount = 0
        deleteSlideCount = 0
        deleteSlideDragged = false
        deleteSlideAppear = 0f
    }

    private fun postDeleteSlideFrame() {
        if (!deleteSlideFramePosted) {
            deleteSlideFramePosted = true
            postOnAnimation(deleteSlideFrame)
        }
    }

    private fun stepDeleteSlideAnim() {
        val now = android.os.SystemClock.uptimeMillis()
        when (deleteSlidePhase) {
            DeleteSlidePhase.ARMED, DeleteSlidePhase.SLIDING -> {
                deleteSlideAppear = ((now - deleteSlideAppearStartMs).toFloat() /
                    DELETE_SLIDE_APPEAR_MS).coerceIn(0f, 1f)
                invalidate()
                if (deleteSlideAppear < 1f) postDeleteSlideFrame()
            }
            DeleteSlidePhase.REBOUND -> {
                val t = ((now - deleteSlideReboundStartMs).toFloat() /
                    DELETE_SLIDE_REBOUND_MS).coerceIn(0f, 1f)
                // easeOutBack：滑块回原位时轻微过冲再落定（行回弹感）
                val c1 = 1.2f
                val c3 = c1 + 1f
                val u = t - 1f
                val eased = 1f + c3 * u * u * u + c1 * u * u
                deleteSlideSliderCenterX = deleteSlideReboundFromX +
                    (deleteSlideHomeCenterX - deleteSlideReboundFromX) * eased
                if (t >= 1f) {
                    endDeleteSlideVisual()
                } else {
                    postDeleteSlideFrame()
                }
                invalidate()
            }
            DeleteSlidePhase.NONE -> Unit
        }
    }


    // ---------------------------------------------------------------- 删除键上滑菜单

    /**
     * 删除键上滑菜单：删除键上方一行横向长条，三选项等宽
     * （清空光标前 / 清空光标后 / 全部清空，全部清空在删除键正上方）。
     * 手指不松开横滑选择、红色胶囊高亮跟手；滑回删除键下方或滑离菜单松手取消。
     * 与长按左拖滑删靠方向锁定区分：上滑（纵向占优、长按成立前）开菜单，
     * 长按成立后归滑轨 / 连删，不再开菜单。
     */
    private var deleteMenuOpen = false
    private var deleteMenuClosing = false
    private var deleteMenuDenied = false
    private var deleteMenuKeyIndex = -1
    private val deleteMenuRect = RectF()
    private var deleteMenuOptionWidth = 0f
    /** 当前命中项 0/1/2，-1 = 取消区（无高亮） */
    private var deleteMenuSelection = -1
    /** 高亮胶囊中心 x（动画跟随命中项中心，切换时滑动过渡） */
    private var deleteMenuHighlightCenterX = 0f
    private var deleteMenuHighlightAlpha = 0f
    /** 菜单弹出进度 0..1（缩放 + 淡入）；关闭时反向收起 */
    private var deleteMenuProgress = 0f
    private var deleteMenuAnimStartMs = 0L
    private var deleteMenuAnimFrom = 0f
    private var deleteMenuFramePosted = false

    private val deleteMenuFrame = Runnable {
        deleteMenuFramePosted = false
        stepDeleteMenuAnim()
    }

    private fun postDeleteMenuFrame() {
        if (deleteMenuFramePosted) return
        deleteMenuFramePosted = true
        handler.postDelayed(deleteMenuFrame, 16L)
    }

    /** 尝试打开上滑菜单；宿主不允许（敏感框 / 搜索态等）返回 false 走原手势 */
    private fun tryOpenDeleteMenu(index: Int): Boolean {
        val key = keys.getOrNull(index) ?: return false
        if (key.type != KeyType.BACKSPACE) return false
        val keyRect = bounds.getOrNull(index) ?: return false
        if (listener?.onDeleteMenuBegin() != true) return false
        val optionWidth = keyRect.width().coerceAtLeast(dp(64f))
        val menuWidth = optionWidth * 3f
        val menuHeight = keyRect.height()
        // 右端与删除键右缘（键盘右缘）齐平：全部清空正对删除键上方
        val right = keyRect.right
        val left = (right - menuWidth).coerceAtLeast(dp(4f))
        var bottom = keyRect.top - dp(6f)
        var top = bottom - menuHeight
        if (top < dp(2f)) {
            // 删除键在顶行：菜单改到删除键下方一行
            top = keyRect.bottom + dp(6f)
            bottom = top + menuHeight
        }
        deleteMenuRect.set(left, top, left + menuWidth, bottom)
        deleteMenuOptionWidth = menuWidth / 3f
        deleteMenuKeyIndex = index
        deleteMenuOpen = true
        deleteMenuClosing = false
        deleteMenuSelection = -1
        deleteMenuHighlightAlpha = 0f
        deleteMenuAnimFrom = deleteMenuProgress
        deleteMenuAnimStartMs = android.os.SystemClock.uptimeMillis()
        postDeleteMenuFrame()
        invalidate()
        return true
    }

    /** 手指移动更新命中项（取消区 = -1） */
    private fun updateDeleteMenuSelection(x: Float, y: Float) {
        val selection = DeleteMenuLogic.selectionAt(
            x = x,
            y = y,
            menuLeft = deleteMenuRect.left,
            menuTop = deleteMenuRect.top,
            menuRight = deleteMenuRect.right,
            menuBottom = deleteMenuRect.bottom,
            optionWidth = deleteMenuOptionWidth,
            cancelMarginPx = dp(DELETE_MENU_CANCEL_MARGIN_DP),
        )
        if (selection != deleteMenuSelection) {
            deleteMenuSelection = selection
            if (selection >= 0 && deleteMenuHighlightAlpha <= 0f) {
                // 首次命中直接落在该项，不从别处滑过来
                deleteMenuHighlightCenterX = deleteMenuOptionCenterX(selection)
            }
            postDeleteMenuFrame()
            invalidate()
        }
    }

    private fun deleteMenuOptionCenterX(option: Int): Float =
        deleteMenuRect.left + deleteMenuOptionWidth * (option + 0.5f)

    /** 松手：命中项执行、取消区不删；菜单收起动画随后播放 */
    private fun finishDeleteMenu(execute: Boolean) {
        val selection = deleteMenuSelection
        deleteMenuOpen = false
        deleteMenuClosing = true
        deleteMenuAnimFrom = deleteMenuProgress
        deleteMenuAnimStartMs = android.os.SystemClock.uptimeMillis()
        postDeleteMenuFrame()
        if (execute && selection in 0..2) {
            listener?.onDeleteMenuAction(DeleteMenuAction.entries[selection])
        }
        invalidate()
    }

    /** 外部取消（切层 / 主题 / 隐藏 / 手势取消）：立即收起、一字不删 */
    private fun cancelDeleteMenu() {
        if (!deleteMenuOpen && !deleteMenuClosing) return
        deleteMenuOpen = false
        deleteMenuClosing = false
        deleteMenuProgress = 0f
        deleteMenuSelection = -1
        deleteMenuHighlightAlpha = 0f
        invalidate()
    }

    private fun stepDeleteMenuAnim() {
        val now = android.os.SystemClock.uptimeMillis()
        val duration = if (deleteMenuClosing) DELETE_MENU_CLOSE_MS else DELETE_MENU_OPEN_MS
        val fraction = ((now - deleteMenuAnimStartMs).toFloat() / duration).coerceIn(0f, 1f)
        val eased = 1f - (1f - fraction) * (1f - fraction)
        val target = if (deleteMenuClosing) 0f else 1f
        deleteMenuProgress = deleteMenuAnimFrom + (target - deleteMenuAnimFrom) * eased
        // 高亮胶囊滑动跟随命中项 + 取消区淡出
        var highlightMoving = false
        if (deleteMenuSelection >= 0) {
            val targetX = deleteMenuOptionCenterX(deleteMenuSelection)
            val delta = targetX - deleteMenuHighlightCenterX
            if (kotlin.math.abs(delta) > 0.5f) {
                deleteMenuHighlightCenterX += delta * 0.38f
                highlightMoving = true
            } else {
                deleteMenuHighlightCenterX = targetX
            }
            if (deleteMenuHighlightAlpha < 1f) {
                deleteMenuHighlightAlpha = (deleteMenuHighlightAlpha + 0.25f).coerceAtMost(1f)
                highlightMoving = true
            }
        } else if (deleteMenuHighlightAlpha > 0f) {
            deleteMenuHighlightAlpha = (deleteMenuHighlightAlpha - 0.25f).coerceAtLeast(0f)
            highlightMoving = true
        }
        invalidate()
        if (fraction < 1f || highlightMoving) {
            postDeleteMenuFrame()
        } else if (deleteMenuClosing) {
            deleteMenuClosing = false
            deleteMenuProgress = 0f
            deleteMenuSelection = -1
            deleteMenuHighlightAlpha = 0f
            invalidate()
        }
    }

    /** 绘制上滑菜单：白色（深色主题深色面）圆角长条 + 红色胶囊高亮 + 三选项文字 */
    private fun drawDeleteMenu(canvas: Canvas) {
        if (!deleteMenuOpen && !deleteMenuClosing) return
        val progress = deleteMenuProgress.coerceIn(0f, 1f)
        if (progress <= 0f) return
        val rect = deleteMenuRect
        if (rect.width() <= 0f) return
        // 从删除键方向缩放弹出：锚点取菜单右下（删除键上方）
        val scale = 0.82f + 0.18f * progress
        canvas.save()
        canvas.scale(scale, scale, rect.right, rect.bottom)
        val radius = minOf(dp(14f), rect.height() / 2f)
        fun withAlpha(color: Int, alphaScale: Float = progress): Int = Color.argb(
            (Color.alpha(color) * alphaScale).toInt(),
            Color.red(color), Color.green(color), Color.blue(color),
        )
        // 轻投影
        keyShadowPaint.color = Color.argb(
            ((if (theme.isDark) 110 else 48) * progress).toInt(), 0, 0, 0,
        )
        keyShadowRect.set(rect.left, rect.top + dp(3f), rect.right, rect.bottom + dp(3f))
        canvas.drawRoundRect(keyShadowRect, radius, radius, keyShadowPaint)
        // 菜单面：浅色白色、深色深色面
        keyPaint.color = withAlpha(
            if (theme.isDark) theme.panelSurface else Color.WHITE,
        )
        canvas.drawRoundRect(rect, radius, radius, keyPaint)
        // 高亮胶囊（跟手滑动）
        if (deleteMenuHighlightAlpha > 0f) {
            val inset = dp(4f)
            val pillHalf = deleteMenuOptionWidth / 2f - inset
            keyPaint.color = withAlpha(DELETE_MENU_RED, progress * deleteMenuHighlightAlpha)
            canvas.drawRoundRect(
                deleteMenuHighlightCenterX - pillHalf,
                rect.top + inset,
                deleteMenuHighlightCenterX + pillHalf,
                rect.bottom - inset,
                radius,
                radius,
                keyPaint,
            )
        }
        // 三选项文字等宽居中、无分隔线；命中项白字
        val labels = DELETE_MENU_LABELS
        val textSize = minOf(
            theme.functionKeyTextSize,
            deleteMenuOptionWidth / 5.9f,
        )
        textPaint.textSize = textSize
        val metrics = textPaint.fontMetrics
        val baseline = rect.centerY() - (metrics.ascent + metrics.descent) / 2f
        for (option in labels.indices) {
            val selected = option == deleteMenuSelection && deleteMenuHighlightAlpha > 0.5f
            textPaint.color = withAlpha(
                if (selected) Color.WHITE else theme.candidateText,
            )
            canvas.drawText(
                labels[option],
                deleteMenuOptionCenterX(option),
                baseline,
                textPaint,
            )
        }
        canvas.restore()
    }

    /**
     * 绘制删除滑轨：浅色填充（滑块右侧已划过区）+ 刻度竖线 +
     * 强调色圆角滑块（白圈 + 删除字形）。材质全部由当前主题派生：
     * 轨底 = 功能键色与底板色混合、填充 = 强调色向键面色冲淡、
     * 滑块 = 强调色——所有皮肤 / 悬浮胶囊 / 拟物琴键自动适配。
     */
    private fun drawDeleteSlideTrack(canvas: Canvas, radius: Float) {
        if (deleteSlidePhase == DeleteSlidePhase.NONE) return
        val track = deleteSlideTrackRect
        if (track.width() <= 0f || track.height() <= 0f) return
        val appear = deleteSlideAppear.coerceIn(0f, 1f)
        fun withAlpha(color: Int): Int = Color.argb(
            (Color.alpha(color) * appear).toInt(),
            Color.red(color), Color.green(color), Color.blue(color),
        )
        val trackRadius = minOf(maxOf(radius, dp(8f)), track.height() / 2f)
        val baseColor = blendColor(theme.functionKeyBackground, theme.keyboardBackground, 0.45f)
        val fillColor = blendColor(theme.accent, theme.keyBackground, 0.74f)
        val sliderWidth = deleteSlideSliderWidth()
        val sliderRight = deleteSlideSliderCenterX + sliderWidth / 2f

        // 轨底柔影 + 轨底
        keyShadowPaint.color = Color.argb(
            ((if (theme.isDark) 70 else 36) * appear).toInt(), 0, 0, 0,
        )
        keyShadowRect.set(track.left, track.top + dp(1.5f), track.right, track.bottom + dp(1.5f))
        canvas.drawRoundRect(keyShadowRect, trackRadius, trackRadius, keyShadowPaint)
        keyPaint.color = withAlpha(baseColor)
        canvas.drawRoundRect(track, trackRadius, trackRadius, keyPaint)

        // 已划过区填充 + 刻度（裁剪到轨的圆角内）
        canvas.save()
        deleteSlideClipPath.reset()
        deleteSlideClipPath.addRoundRect(track, trackRadius, trackRadius, Path.Direction.CW)
        canvas.clipPath(deleteSlideClipPath)
        if (sliderRight < track.right) {
            keyPaint.color = withAlpha(fillColor)
            canvas.drawRect(sliderRight, track.top, track.right, track.bottom, keyPaint)
        }
        glyphStroke.strokeWidth = dp(1.6f)
        val tickSpacing = track.width() / DELETE_SLIDE_TICK_COUNT
        for (i in 1 until DELETE_SLIDE_TICK_COUNT) {
            val x = track.left + tickSpacing * i
            val major = i % 3 == 0
            val tickHeight = track.height() * if (major) 0.36f else 0.20f
            glyphStroke.color = withAlpha(
                if (x > sliderRight) {
                    blendColor(theme.accent, fillColor, 0.45f)
                } else {
                    blendColor(theme.functionKeyText, baseColor, 0.55f)
                },
            )
            canvas.drawLine(
                x, track.centerY() - tickHeight / 2f,
                x, track.centerY() + tickHeight / 2f,
                glyphStroke,
            )
        }
        canvas.restore()

        // 滑块：强调色圆角块 + 白圈 + 删除字形，出现时轻微放大
        val scale = 0.92f + 0.08f * appear
        val sliderW = sliderWidth * scale
        val sliderH = track.height() * scale
        deleteSlideSliderRect.set(
            deleteSlideSliderCenterX - sliderW / 2f,
            track.centerY() - sliderH / 2f,
            deleteSlideSliderCenterX + sliderW / 2f,
            track.centerY() + sliderH / 2f,
        )
        val sliderRadius = minOf(maxOf(radius * 0.8f, dp(10f)), sliderH / 2f)
        keyShadowPaint.color = Color.argb(
            ((if (theme.isDark) 90 else 56) * appear).toInt(), 0, 0, 0,
        )
        keyShadowRect.set(
            deleteSlideSliderRect.left, deleteSlideSliderRect.top + dp(2f),
            deleteSlideSliderRect.right, deleteSlideSliderRect.bottom + dp(2f),
        )
        canvas.drawRoundRect(keyShadowRect, sliderRadius, sliderRadius, keyShadowPaint)
        keyPaint.color = withAlpha(theme.accent)
        canvas.drawRoundRect(deleteSlideSliderRect, sliderRadius, sliderRadius, keyPaint)
        glyphStroke.color = withAlpha(theme.accentText)
        glyphStroke.strokeWidth = dp(1.6f)
        canvas.drawCircle(
            deleteSlideSliderRect.centerX(), deleteSlideSliderRect.centerY(),
            sliderH * 0.36f, glyphStroke,
        )
        glyphRect.set(
            deleteSlideSliderRect.centerX() - sliderH * 0.30f,
            deleteSlideSliderRect.centerY() - sliderH * 0.30f,
            deleteSlideSliderRect.centerX() + sliderH * 0.30f,
            deleteSlideSliderRect.centerY() + sliderH * 0.30f,
        )
        drawBackspaceGlyph(canvas, glyphRect, theme.accentText)
    }

    /** 把「本次要移动的字符数」转成回调（0 表示不用动） */
    private fun emitCursorMove(steps: Int) {
        if (steps == 0) return
        listener?.onCursorMove(if (steps > 0) 1 else -1, if (steps > 0) steps else -steps)
    }

    /**
     * 主题切换前取消进行中的触摸：长按 repeat/长按判定/按下态全清，
     * 多指或长按退格不绕过覆盖层继续输入。语音激活则取消语音。
     */
    fun cancelActiveTouch() {
        // 滑删进行中被外部取消（主题切换 / 键盘隐藏）：恢复预览不误删，
        // 剩余触摸闩锁到全部抬起
        if (deleteSlidePhase == DeleteSlidePhase.ARMED ||
            deleteSlidePhase == DeleteSlidePhase.SLIDING
        ) {
            cancelDeleteSlide()
            deleteSlideTouchDone = true
        } else if (deleteSlidePhase == DeleteSlidePhase.REBOUND) {
            endDeleteSlideVisual()
        }
        cancelDeleteMenu()
        cancelPendingTouch()
        if (spaceVoiceActive) {
            spaceVoiceActive = false
            spaceVoiceCancelled = true
            listener?.onSpaceVoiceCancel()
        }
        pressedIndex = -1
        pressedKey = null
        pianoKnobIndex = -1
        pianoTransportPressed = -1
        clearKeyPressAnims()
        activePointerId = MotionEvent.INVALID_POINTER_ID
        spaceCursorDrag.reset()
        letterSwipeDown.reset()
        letterSwipeUp.reset()
        punctuationSwipeUp.reset()
        invalidate()
    }

    private fun cancelPendingTouch() {
        handler.removeCallbacks(longPressRunnable)
        repeatRunnable?.let(handler::removeCallbacks)
        repeatRunnable = null
    }

    private fun setPressedIndex(index: Int) {
        pressedKey = keys.getOrNull(index)
        if (index >= 0 && index != pressedIndex) pressedKey?.let { pianoNoteOn(it) }
        if (pressedIndex == index) return
        val previous = pressedIndex
        pressedIndex = index
        if (capsuleSkin) {
            if (previous >= 0) startKeyPressAnim(previous, pressed = false)
            if (index >= 0) startKeyPressAnim(index, pressed = true)
            invalidate()
        } else {
            invalidate()
        }
    }

    /**
     * 命中判定：在**扩大后的可点区域**里挑「离手指最近的那颗键」。
     *
     * 因为相邻键的命中矩形会互相重叠，直接取第一个匹配会在边界上忽左忽右；
     * 取最近中心点既消除死区，又不会在缝里乱跳。
     */
    private fun findKeyIndex(x: Float, y: Float): Int {
        var best = -1
        var bestDistance = Float.MAX_VALUE
        for (index in hitBounds.indices) {
            val rect = hitBounds[index]
            if (!rect.contains(x, y)) continue
            val dx = x - rect.centerX()
            val dy = y - rect.centerY()
            val distance = dx * dx + dy * dy
            if (distance < bestDistance) {
                bestDistance = distance
                best = index
            }
        }
        return best
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // 每次挂载都同步一次最新语音长按时长，并监听后续改动即时生效
        longPressDelayMs = preferences.voiceLongPressDelayMs.toLong()
        preferences.registerListener(voiceDelayListener)
    }

    override fun onDetachedFromWindow() {
        preferences.unregisterListener(voiceDelayListener)
        // 键盘隐藏 / 视图摘除：滑删预览恢复，不残留不误删；上滑菜单收起
        cancelDeleteSlide()
        cancelDeleteMenu()
        deleteSlideTouchDone = false
        clearKeyPressAnims()
        cancelPendingTouch()
        super.onDetachedFromWindow()
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    private companion object {
        const val DEFAULT_LONG_PRESS_DELAY_MS = 400L
        const val REPEAT_INTERVAL_MS = 55L

        /** 空格键语音声波的帧间隔（约 30fps） */
        const val VOICE_WAVE_FRAME_MS = 33L

        /** 声波柱子数量（中心高、两侧递减的频谱状分布） */
        const val SPACE_WAVE_BAR_COUNT = 28

        /** 声波柱包络：Hann 窗 + 底部基线，中心 1.0、两端 0.25，两侧自然递减 */
        val SPACE_WAVE_ENVELOPE = FloatArray(SPACE_WAVE_BAR_COUNT) { i ->
            val hann = 0.5f - 0.5f * kotlin.math.cos(
                2.0 * Math.PI * i / (SPACE_WAVE_BAR_COUNT - 1),
            ).toFloat()
            0.25f + 0.75f * hann
        }

        /** 目标音量低于该值视为静音（噪声门限以下），进入呼吸动画 */
        const val VOICE_GATE = 0.03f

        /** 静音呼吸：最低高度与摆动幅度（低幅度轻微起伏，不剧烈） */
        const val BREATH_MIN = 0.04f
        const val BREATH_AMP = 0.06f

        /** 呼吸相位推进（每帧 rad，30fps 下周期约 3.5s） */
        const val BREATH_STEP = 0.06f

        /** 显示音量的攻击/释放速率：攻击快、释放慢（每帧向目标逼近的比例） */
        const val ATTACK_RATE = 0.5f
        const val RELEASE_RATE = 0.10f

        /** 柱子独立微扰幅度（随真实音量缩放，静音时≈0） */
        const val JITTER = 0.20f

        /**
         * 空格键横向滑动移动光标：死区 40dp（约 15mm，以内算点按 → 输入空格）。
         *
         * 之前是 24dp，但长按空格触发语音期间手指的轻微水平晃动很容易超过 24dp，
         * 被误判成「滑动移动光标」而取消长按（这正是长按语音经常触发不了的根因）。
         * 40dp 既能保留滑动光标手势，又给长按语音留足稳定的判定空间。
         */
        const val SPACE_CURSOR_DEAD_ZONE_DP = 40f

        /** 越过死区后每 20dp 移动 1 个字符（微信是 33dp；这里调小以提高灵敏度） */
        const val SPACE_CURSOR_STEP_DP = 20f

        /** 字母键按住下滑的触发距离：竖直位移超过 28dp 才触发（避免打字时误触） */
        const val SWIPE_DOWN_TRIGGER_DP = 28f

        /** 标点键按住上滑的触发距离：24dp（比下滑略短，句号是高频操作） */
        const val SWIPE_UP_TRIGGER_DP = 24f

        /** 逗号键上方的句号提示：同色半透明，浅一点但仍可辨认 */
        const val PERIOD_HINT_ALPHA = 0.55f

        /** 九键数字键下方字母组的透明度（浅色小字） */
        const val T9_SUB_ALPHA = 0.6f

        /** 「中/EN」未激活的一半：保留 50% 不透明度，浅但不至于看不见 */
        const val LANGUAGE_WEAK_ALPHA = 0.5f

        /** 支持下滑快捷操作的字母键：z 全选 / x 剪切 / c 复制 / v 粘贴 */
        val SWIPE_DOWN_LETTERS = setOf("z", "x", "c", "v")

        /** 按下时键帽的放大比例（iOS 式弹跳反馈，只跑 transform） */
        const val PRESSED_SCALE = 1.05f

        /** 粉白胶囊按下缩放（胶囊键压下去而非放大） */
        const val CAPSULE_PRESSED_SCALE = 0.96f
        const val CAPSULE_DEPTH_DP = 3f
        const val CAPSULE_CONTENT_SHADOW_DP = 1.2f
        const val PRESS_IN_MS = 70L
        const val PRESS_RELEASE_MS = 150L
        const val RELEASE_OVERSHOOT = 1.6f

        const val PIANO_HEADER_DP = 54f
        const val PIANO_TRANSPORT_DP = 42f

        /** 键面副标签（数字提示）的透明度 */
        const val SUB_LABEL_ALPHA = 0.45f

        /**
         * 删除滑轨宽限期：长按出滑轨后等拖动的窗口，期满未拖回落连删。
         * 太长拖慢连删起手、太短来不及拖，280ms 为两者折中。
         */
        const val DELETE_SLIDE_GRACE_MS = 280L

        /** 长按后左拖进滑删的阈值（横向占优才算，防误触） */
        const val DELETE_SLIDE_THRESHOLD_DP = 16f

        /** 宽限期内滑出取消的距离（下 / 右） */
        const val DELETE_SLIDE_CANCEL_DP = 36f

        /** 滑轨出现动画时长 */
        const val DELETE_SLIDE_APPEAR_MS = 140L

        /** 松手后滑块回弹时长 */
        const val DELETE_SLIDE_REBOUND_MS = 220L

        /** 滑轨刻度段数（刻度线在段界上，每 3 段一根长刻度） */
        const val DELETE_SLIDE_TICK_COUNT = 12

        /** 删除键上滑开菜单的纵向位移阈值（dp，纵向占优才开） */
        const val DELETE_MENU_OPEN_DP = 20f

        /** 菜单取消区边距（dp）：滑出菜单此距离外松手取消不删 */
        const val DELETE_MENU_CANCEL_MARGIN_DP = 20f

        const val DELETE_MENU_OPEN_MS = 180L
        const val DELETE_MENU_CLOSE_MS = 140L

        /** 菜单高亮红（与剪贴板右滑删除同红） */
        const val DELETE_MENU_RED = 0xFFE5484D.toInt()

        val DELETE_MENU_LABELS = arrayOf("清空光标前", "清空光标后", "全部清空")
    }
}

/** 删除键上滑菜单三选项（顺序与菜单左→右一致） */
enum class DeleteMenuAction {
    CLEAR_BEFORE,
    CLEAR_AFTER,
    CLEAR_ALL,
}

/** 上滑菜单命中判定纯逻辑（JVM 单测覆盖） */
internal object DeleteMenuLogic {

    /**
     * 手指位置 → 命中项 0/1/2；-1 = 取消区：
     * 滑回菜单下方超过边距、滑到菜单左右边距之外、或滑得太高，
     * 松手一律取消不删。菜单横向内（含边距内）按等宽分段命中。
     */
    fun selectionAt(
        x: Float,
        y: Float,
        menuLeft: Float,
        menuTop: Float,
        menuRight: Float,
        menuBottom: Float,
        optionWidth: Float,
        cancelMarginPx: Float,
    ): Int {
        if (optionWidth <= 0f) return -1
        if (y > menuBottom + cancelMarginPx) return -1
        if (y < menuTop - (menuBottom - menuTop)) return -1
        if (x < menuLeft - cancelMarginPx) return -1
        if (x > menuRight + cancelMarginPx) return -1
        val index = ((x - menuLeft) / optionWidth).toInt()
        return index.coerceIn(0, 2)
    }
}
