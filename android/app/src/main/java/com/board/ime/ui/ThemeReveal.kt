package com.board.ime.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import kotlin.math.hypot
import kotlin.math.max

/**
 * 记录最近一次按下位置的根布局：主题切换动画从点击点晕开，
 * 子 View 消费触摸前先在 dispatch 阶段记下坐标，不拦截、不改变任何手势。
 */
class TouchPointFrameLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    var lastDownX: Float = -1f
        private set
    var lastDownY: Float = -1f
        private set

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            lastDownX = ev.x
            lastDownY = ev.y
        }
        val handled = super.dispatchTouchEvent(ev)
        // 点击回调在 super 分发 ACTION_UP 时同步执行、已读到按下点；
        // 分发完即清，避免无障碍/程序化触发主题切换时误用上一次触摸的旧坐标
        if (ev.actionMasked == MotionEvent.ACTION_UP ||
            ev.actionMasked == MotionEvent.ACTION_CANCEL
        ) {
            lastDownX = -1f
            lastDownY = -1f
        }
        return handled
    }
}

/**
 * 主题切换圆形晕开（circular reveal）：
 * 切换前截取旧主题快照，切换后把快照盖在新主题上，
 * 从点击点挖一个不断扩大的圆洞，新主题从圆内扩散覆盖旧主题（约 360ms）。
 *
 * - 动画期间覆盖层消费全部触摸，按键/点击不误触
 * - 结束（或被 detach / 取消）即移除覆盖层并回收快照
 * - 系统关闭动画（animator scale=0）时直接跳过
 * - 快照 0.35 倍分辨率截取（像素量约 1/8），绘制时还原到源尺寸；
 *   必须用带 alpha 的 ARGB_8888：RGB_565 无透明度，悬浮键盘四周与
 *   停靠圆角外的透明区会被截成黑块盖在新主题上。
 *   整树 draw 仍在主线程（视图树遍历成本不变），
 *   首帧是否还卡只能真机验；
 *   旧实现整屏 ARGB_8888 同步 draw + 每帧整屏 clipOutPath，
 *   设置页整屏时首帧要等截取与路径裁剪，真机表现为第一秒卡全屏
 * - 每帧只对圆外区域分块 clipRect 绘制，路径裁剪只限圆的外接
 *   方框，不再整屏 clipOutPath
 */
object ThemeReveal {

    private const val DURATION_MS = 360L

    /** 覆盖层未上屏时动画启动的兜底超时：到点清理回收，不滞留快照 */
    private const val START_TIMEOUT_MS = 2_000L

    /**
     * 覆盖层 elevation（dp）：必须高于悬浮/横屏键盘卡片的 24dp，
     * 否则快照被键盘卡片压住（晕开只在卡片外可见），且卡片先吃触摸、
     * 动画期按键不被拦。32dp 留足余量，又不至于盖过系统级浮层。
     */
    internal const val OVERLAY_ELEVATION_DP = 32f

    /** 悬浮键盘卡片 elevation（dp），覆盖层必须严格高于它 */
    internal const val KEYBOARD_CARD_ELEVATION_DP = 24f

    internal fun overlayElevationPx(density: Float): Float =
        OVERLAY_ELEVATION_DP * density

    /** 快照降采样比例：边长减半、像素量 1/4，晕开动画里肉眼无差 */
    internal const val CAPTURE_SCALE = 0.35f

    internal fun scaledDimension(px: Int): Int =
        max(1, (px * CAPTURE_SCALE).toInt())

    /** 旧主题快照：降采样 bitmap + 源 view 原始尺寸（绘制 dest 必须等于源尺寸，禁止拉伸） */
    class Snapshot(val bitmap: Bitmap, val sourceWidth: Int, val sourceHeight: Int) {
        fun recycle() {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    /** dest rect 恒为源尺寸：快照只从降采样尺寸还原到源尺寸，绝不拉伸到 parent 全尺寸 */
    internal fun destSize(sourceWidth: Int, sourceHeight: Int): Pair<Int, Int> =
        sourceWidth to sourceHeight

    /** 圆心钳制到源 bounds 内；无按下点（-1）或越界时回退中心/边缘，不让圆心飞出画面 */
    internal fun clampCenter(center: Float, size: Int): Float =
        if (!center.isFinite() || center == -1f || size <= 0) {
            size / 2f
        } else {
            center.coerceIn(0f, size.toFloat())
        }

    private const val OVERLAY_TAG = "board_theme_reveal_overlay"

    /**
     * 截取 [view] 当前画面（降采样）；尺寸为 0 或失败返回 null（调用方直接硬切）。
     * 记录源尺寸，播放时覆盖层按源尺寸固定大小绘制。
     *
     * 连点时上一轮覆盖层还盖在画面上：截取前先隐藏它，截到的是当前
     * 真实主题而不是上一轮的旧快照，截完恢复（随后 play 会取消它）。
     */
    fun capture(view: View): Snapshot? {
        if (view.width <= 0 || view.height <= 0) return null
        val overlays = (view as? ViewGroup)?.let { group ->
            (0 until group.childCount).map { group.getChildAt(it) }
                .filter { it.tag == OVERLAY_TAG && it.visibility == View.VISIBLE }
        }.orEmpty()
        overlays.forEach { it.visibility = View.INVISIBLE }
        var bitmap: Bitmap? = null
        return try {
            bitmap = Bitmap.createBitmap(
                scaledDimension(view.width),
                scaledDimension(view.height),
                Bitmap.Config.ARGB_8888,
            )
            val canvas = Canvas(bitmap)
            canvas.scale(CAPTURE_SCALE, CAPTURE_SCALE)
            view.draw(canvas)
            Snapshot(bitmap, view.width, view.height).also { bitmap = null }
        } catch (t: Throwable) {
            // draw 抛异常时回收已分配的 bitmap，不泄漏
            bitmap?.recycle()
            null
        } finally {
            overlays.forEach { it.visibility = View.VISIBLE }
        }
    }

    /**
     * 在 [parent] 上播放晕开动画。[snapshot] 源 view 即 [parent] 本身
     * （键盘 keyboardRoot / 设置页 decor），点击点为 parent 坐标系。
     * 无论是否播放，快照都会被回收。
     *
     * 覆盖层尺寸固定为源尺寸，绝不用 MATCH_PARENT：keyboardRoot 是
     * wrap_content，MATCH_PARENT 子 View 会把根撑到 IME 窗口全高，
     * 快照再被拉伸到全高（键帽纵向变形、新主题只占上半屏，真机实测）。
     */
    fun play(parent: ViewGroup, snapshot: Snapshot?, centerX: Float, centerY: Float) {
        if (snapshot == null) return
        if (!ValueAnimator.areAnimatorsEnabled()) {
            snapshot.recycle()
            return
        }
        // 尺寸校验：旋转/折叠后源尺寸与 parent 差太多就硬切，不错位盖屏
        if (parent.width > 0 && parent.height > 0 &&
            (kotlin.math.abs(parent.width - snapshot.sourceWidth) > parent.width * 0.02f ||
                kotlin.math.abs(parent.height - snapshot.sourceHeight) > parent.height * 0.02f)
        ) {
            snapshot.recycle()
            return
        }
        // 连点（无障碍/程序化触发能绕过覆盖层触摸拦截）：先取消上一轮，
        // 避免两层快照叠加、旧动画结束时把新覆盖层一起带走
        // 覆盖层只能挂 FrameLayout（decor / keyboardRoot 都是）：挂进
        // LinearLayout 等流式布局会占位把内容顶走，此时直接硬切
        if (parent !is FrameLayout) {
            snapshot.recycle()
            return
        }
        cancelExisting(parent)
        val (width, height) = destSize(snapshot.sourceWidth, snapshot.sourceHeight)
        val cx = clampCenter(centerX, width)
        val cy = clampCenter(centerY, height)
        val overlay = RevealOverlay(parent.context, snapshot, cx, cy)
        overlay.tag = OVERLAY_TAG
        // 固定源尺寸 + 居中：parent 与源同尺寸时与左上对齐无异；
        // 设置页重建后尺寸变化（旋转/折叠屏）时快照居中、不拉伸变形，
        // 露出的边缘直接是新主题。绝不用 MATCH_PARENT 撑大 wrap_content 的键盘根。
        val params = FrameLayout.LayoutParams(width, height, Gravity.CENTER)
        try {
            parent.addView(overlay, params)
        } catch (t: Throwable) {
            snapshot.recycle()
            return
        }
        overlay.bringToFront()
        overlay.start(width, height)
    }

    /** 切框/收起/旋转时取消覆盖层，不盖新框、不吞触摸 */
    fun cancel(parent: ViewGroup) = cancelExisting(parent)

    private fun cancelExisting(parent: ViewGroup) {
        // 收集后再取消：cleanup 会 removeView，边遍历边删会跳过相邻子 View
        val existing = (0 until parent.childCount).map { parent.getChildAt(it) }
            .filterIsInstance<RevealOverlay>()
        existing.forEach { it.cancelReveal() }
    }

    private class RevealOverlay(
        context: Context,
        private val snapshot: Snapshot,
        private val centerX: Float,
        private val centerY: Float,
    ) : View(context) {

        private val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
            // SRC 替换而非叠加：半透明快照盖新主题不双层叠色变深
            xfermode = android.graphics.PorterDuffXfermode(
                android.graphics.PorterDuff.Mode.SRC,
            )
        }
        private val hole = Path()
        private var radius = 0f
        private var fraction = 0f
        private var startWidth = 0
        private var startHeight = 0
        private var animator: ValueAnimator? = null
        private var cleaned = false
        private var started = false
        private val mainHandler = Handler(Looper.getMainLooper())
        // postOnAnimation 在未 attach 时要等 attach 才跑：parent 永不上屏
        // （设置页重建后立刻离开、键盘根被丢弃）时动画永不开始、快照永不回收。
        // 超时兜底清理，正常路径动画 360ms 内结束、远早于超时。
        private val startTimeout = Runnable { if (!started) cleanup() }

        init {
            // 动画期间吞掉全部触摸，防止误触按键/工具
            isClickable = true
            isFocusable = true
            // 无障碍同样拦截：动画期焦点落覆盖层，不穿透到下层按键
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
            contentDescription = "主题切换中"
            // 高于悬浮键盘卡片（24dp）：绘制压在卡片之上，触摸分发也先到覆盖层，
            // 悬浮/横屏下晕开完整可见且动画期按键被拦
            elevation = overlayElevationPx(resources.displayMetrics.density)
            // 只借 elevation 排 z 序，不要矩形投影在键盘上形成阴影带
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    outline.setEmpty()
                }
            }
        }

        fun start(sourceWidth: Int, sourceHeight: Int) {
            startWidth = sourceWidth
            startHeight = sourceHeight
            animator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = DURATION_MS
                interpolator = DecelerateInterpolator(1.2f)
                addUpdateListener {
                    fraction = it.animatedValue as Float
                    // 半径按覆盖层当前实际尺寸算（参数名曾与 View.width 同名
                    // 把实际尺寸遮蔽掉，注释写的「当前尺寸」从未生效）：
                    // 布局尺寸变化时圆仍能扩到角落
                    val w = if (this@RevealOverlay.width > 0) this@RevealOverlay.width else startWidth
                    val h = if (this@RevealOverlay.height > 0) this@RevealOverlay.height else startHeight
                    radius = fraction * max(
                        hypot(centerX, centerY),
                        max(
                            hypot(w - centerX, centerY),
                            max(hypot(centerX, h - centerY), hypot(w - centerX, h - centerY)),
                        ),
                    )
                    invalidate()
                }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) = cleanup()
                    override fun onAnimationCancel(animation: android.animation.Animator) = cleanup()
                })
            }
            mainHandler.postDelayed(startTimeout, START_TIMEOUT_MS)
            // 等覆盖层真正上屏一帧再扩散，避免重建首帧动画已跑掉一半
            postOnAnimation {
                if (!cleaned) {
                    started = true
                    animator?.start()
                }
            }
        }

        /** 连点取消上一轮：动画已开始走 cancel，未开始直接清理 */
        fun cancelReveal() {
            if (cleaned) return
            val current = animator
            if (started && current != null && current.isStarted) {
                current.cancel()
            } else {
                cleanup()
            }
        }

        private val dest = android.graphics.RectF()

        override fun onDraw(canvas: Canvas) {
            if (cleaned || width <= 0 || height <= 0) return
            // dest 恒为源尺寸：只从降采样还原，尺寸变化（旋转/重建）也不拉伸变形
            dest.set(0f, 0f, snapshot.sourceWidth.toFloat(), snapshot.sourceHeight.toFloat())
            if (radius <= 0f) {
                canvas.drawBitmap(snapshot.bitmap, null, dest, paint)
                return
            }
            // 只画圆外区域：圆外接方框之外的四条带用 clipRect（GPU 廉价），
            // 路径裁剪只限外接方框本身。旧实现每帧整屏 clipOutPath，
            // 设置页整屏时路径裁剪走慢路径，首帧卡住全屏。
            val left = centerX - radius
            val top = centerY - radius
            val right = centerX + radius
            val bottom = centerY + radius
            drawClipped(canvas, 0f, 0f, width.toFloat(), top)
            drawClipped(canvas, 0f, bottom, width.toFloat(), height.toFloat())
            drawClipped(canvas, 0f, top, left, bottom)
            drawClipped(canvas, right, top, width.toFloat(), bottom)
            // 外接方框内、圆外四角
            val save = canvas.save()
            canvas.clipRect(left, top, right, bottom)
            hole.reset()
            hole.addCircle(centerX, centerY, radius, Path.Direction.CW)
            canvas.clipOutPath(hole)
            canvas.drawBitmap(snapshot.bitmap, null, dest, paint)
            canvas.restoreToCount(save)
        }

        private fun drawClipped(canvas: Canvas, l: Float, t: Float, r: Float, b: Float) {
            if (r <= 0f || b <= 0f || l >= width || t >= height || r <= l || b <= t) return
            val save = canvas.save()
            canvas.clipRect(l, t, r, b)
            canvas.drawBitmap(snapshot.bitmap, null, dest, paint)
            canvas.restoreToCount(save)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean = true

        override fun onDetachedFromWindow() {
            animator?.cancel()
            cleanup()
            super.onDetachedFromWindow()
        }

        private fun cleanup() {
            if (cleaned) return
            cleaned = true
            mainHandler.removeCallbacks(startTimeout)
            (parent as? ViewGroup)?.removeView(this)
            snapshot.recycle()
        }
    }
}
