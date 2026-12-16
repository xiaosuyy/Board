package com.board.ime.ui.panel

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.view.View
import android.view.animation.PathInterpolator
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 悬浮模块主条窄⇄宽动画的统一接口：候选栏、工具箱共用同一套
 * 进度/缓动/时长，闲置窄胶囊、输入展开、工具箱呼出之间转化不跳变。
 * 进度 0=待机窄胶囊（靠右包裹剪切板+收起），1=满宽主条。
 *
 * [playBarExpand] 的 fromLeftPx 是**当前表面左缘**（跨宿主续接时
 * 是另一宿主动画中途的左缘），narrowLeftPx 是**窄胶囊端点**，
 * 两者必须区分：旧式把当前左缘当窄端点，进度被反推成 0，
 * 内容透明度/位移重置、时长拉满，续接处一顿。
 */
internal interface FloatingBarAnimatable {
    val isBarAnimating: Boolean
    fun currentMainLeftPx(): Float
    fun playBarExpand(
        fromLeftPx: Float,
        narrowLeftPx: Float = Float.NaN,
        onEnd: () -> Unit = {},
    )
    fun playBarShrink(
        toLeftPx: Float,
        fromLeftPx: Float = Float.NaN,
        onEnd: () -> Unit = {},
    )
    fun cancelBarAnimation()
}

/**
 * 主条展开/收窄动画驱动（表面左缘单值动画、反向/跨宿主续接、
 * 逐帧零分配）。直接动画表面左缘而非进度：当前左缘可以落在
 * 满宽左缘左侧（融合中途转边的主条左缘）、窄端点与满宽之间
 * 或窄端点右侧，任何起步位置都连续出发，不被进度钳制弹回满宽。
 * [fullLeftPx] 为满宽主条左缘；[onProgress] 收到 (进度, 窄胶囊左缘)，
 * 宿主据此平移/淡入内容，进度由表面左缘反推，与表面严格同步。
 */
internal class FloatingBarAnimator(
    private val owner: View,
    private val fullLeftPx: () -> Float,
    private val onProgress: (progress: Float, narrowLeftPx: Float) -> Unit,
) : FloatingBarAnimatable {

    var progress: Float = 1f
        private set
    var narrowLeftPx: Float = Float.NaN
        private set

    /** 当前表面左缘（px）；NaN=尚未动画过，表面在满宽位 */
    private var surfaceLeftPx: Float = Float.NaN

    private var animator: ValueAnimator? = null
    private var targetExpand: Boolean = true
    private var pendingEnd: (() -> Unit)? = null

    override val isBarAnimating: Boolean
        get() = animator?.isRunning == true

    override fun currentMainLeftPx(): Float {
        // 无窄端点且已落满宽：左缘随当前尺寸现算，不吃布局前缓存的旧值
        if (!narrowLeftPx.isFinite() && !isBarAnimating) return fullLeftPx()
        if (surfaceLeftPx.isFinite()) return surfaceLeftPx
        val full = fullLeftPx()
        if (!narrowLeftPx.isFinite()) return full
        return FloatingModuleGeometry.barLeftAtExpandPx(narrowLeftPx, full, progress)
    }

    override fun playBarExpand(fromLeftPx: Float, narrowLeftPx: Float, onEnd: () -> Unit) {
        val full = fullLeftPx()
        // 动画中续接以当前表面为准，fromLeftPx 只作非动画起步位置
        val currentLeft = when {
            isBarAnimating -> currentMainLeftPx()
            fromLeftPx.isFinite() -> fromLeftPx
            else -> currentMainLeftPx()
        }
        this.narrowLeftPx = when {
            narrowLeftPx.isFinite() -> narrowLeftPx
            this.narrowLeftPx.isFinite() -> this.narrowLeftPx
            fromLeftPx.isFinite() && fromLeftPx > full -> fromLeftPx
            else -> maxOf(currentLeft, full)
        }
        surfaceLeftPx = currentLeft
        play(expand = true, onEnd = onEnd)
    }

    override fun playBarShrink(toLeftPx: Float, fromLeftPx: Float, onEnd: () -> Unit) {
        // 分离中途转边收窄：fromLeftPx 是分离动画当前主条左缘，
        // 表面从那里连续收窄，不先弹回满宽再收
        val currentLeft = when {
            isBarAnimating -> currentMainLeftPx()
            fromLeftPx.isFinite() -> fromLeftPx
            else -> currentMainLeftPx()
        }
        if (toLeftPx.isFinite()) narrowLeftPx = toLeftPx
        surfaceLeftPx = currentLeft
        play(expand = false, onEnd = onEnd)
    }

    private fun targetLeftPx(): Float =
        if (targetExpand) fullLeftPx() else narrowLeftPx

    private fun play(expand: Boolean, onEnd: () -> Unit) {
        targetExpand = expand
        animator?.cancel()
        animator = null
        pendingEnd = onEnd
        val from = currentMainLeftPx()
        surfaceLeftPx = from
        val target = targetLeftPx()
        if (!target.isFinite() || !ValueAnimator.areAnimatorsEnabled() ||
            abs(target - from) < 0.5f
        ) {
            finish()
            return
        }
        // 时长按剩余距离占全程比例的平方根缩放：中途反向/跨宿主
        // 续接不拖尾、速度衔接自然；起步在满宽左侧的短距离放松
        // 同样按比例缩短，不占满一整个展开时长
        val reference = abs(narrowLeftPx - fullLeftPx()).coerceAtLeast(1f)
        val ratio = (abs(target - from) / reference).coerceIn(0f, 1f)
        val duration = (FloatingModuleGeometry.BAR_EXPAND_DURATION_MS *
            sqrt(ratio.toDouble())).toLong().coerceAtLeast(90L)
        animator = ValueAnimator.ofFloat(from, target).apply {
            this.duration = duration
            // easeInOutCubic：起步/落位速度都为 0，与融合动画同曲线族
            interpolator = PathInterpolator(0.65f, 0f, 0.35f, 1f)
            addUpdateListener { setSurface(it.animatedValue as Float) }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (!cancelled) finish()
                }
            })
            start()
        }
        // 首帧立即按当前表面画一次，避免旧表面残留一帧
        setSurface(from)
    }

    private fun setSurface(value: Float) {
        surfaceLeftPx = value
        progress = FloatingModuleGeometry.expandProgressForLeft(
            value, narrowLeftPx, fullLeftPx(),
        )
        onProgress(progress, narrowLeftPx)
        owner.invalidate()
    }

    /** 按当前表面重发一次进度（主题刷新后恢复内容变换，不重置到满宽） */
    fun refresh() {
        if (narrowLeftPx.isFinite() || surfaceLeftPx.isFinite()) {
            setSurface(currentMainLeftPx())
        }
    }

    private fun finish() {
        animator = null
        val target = targetLeftPx()
        if (target.isFinite()) setSurface(target)
        val end = pendingEnd
        pendingEnd = null
        end?.invoke()
    }

    /** 中途打断（切其它状态/皮肤）：落满宽终态，不回调旧 onEnd */
    override fun cancelBarAnimation() {
        animator?.cancel()
        animator = null
        pendingEnd = null
        narrowLeftPx = Float.NaN
        surfaceLeftPx = fullLeftPx()
        progress = 1f
        onProgress(1f, Float.NaN)
        owner.invalidate()
    }

    /** detach 时落终态并回调，避免宿主可见性卡在动画中途 */
    fun finishOnDetach() {
        if (!isBarAnimating) return
        animator?.cancel()
        animator = null
        finish()
    }

    /**
     * 尺寸变化（旋转/分屏）端点重基：窄胶囊端点右锚定随宽度平移，
     * 当前表面按进度比例平移（窄端全移、满宽端不移），动画从
     * 重基后的表面续接目标，不拿旧宽度端点落位跳变。
     */
    fun rebaseForWidthDelta(deltaPx: Float) {
        if (!deltaPx.isFinite() || deltaPx == 0f) return
        if (narrowLeftPx.isFinite()) narrowLeftPx += deltaPx
        if (surfaceLeftPx.isFinite()) {
            surfaceLeftPx += deltaPx * (1f - progress)
        }
        if (isBarAnimating) {
            val end = pendingEnd ?: {}
            play(expand = targetExpand, onEnd = end)
        } else if (surfaceLeftPx.isFinite()) {
            setSurface(surfaceLeftPx)
        }
    }
}
