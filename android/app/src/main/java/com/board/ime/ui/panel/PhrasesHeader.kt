package com.board.ime.ui.panel

import android.graphics.Canvas
import android.graphics.Color
import android.content.Context
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import com.board.ime.ui.KeyboardTheme

/**
 * 常用语状态下的顶部固定面板（与其它状态**共用 56dp 高度**）。
 *
 * ```
 * [←]  常用语                              ＋ 新增
 * ```
 */
class PhrasesHeader @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : LinearLayout(context, attrs, defStyleAttr) {

    var onBack: (() -> Unit)? = null

    /** 右侧「＋ 新增」 */
    var onAdd: (() -> Unit)? = null

    private val backSlot = PanelIconSlot(context, PanelIcon.BACK)
    private val titleView = TextView(context)
    private val addView = TextView(context)

    private var theme: KeyboardTheme = KeyboardTheme.from(
        context,
        com.board.ime.settings.ThemeMode.SYSTEM,
    )

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        clipChildren = true
        clipToPadding = true

        addView(backSlot, LayoutParams(theme.toolHitSize, LayoutParams.MATCH_PARENT))

        titleView.apply {
            text = "常用语"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            includeFontPadding = false
        }
        addView(titleView, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

        addView(addView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))

        backSlot.contentDescription = "返回"
        backSlot.onSlotClick = { onBack?.invoke() }
        addView.setOnClickListener { onAdd?.invoke() }

        applyTheme(theme)
    }

    fun applyTheme(theme: KeyboardTheme) {
        this.theme = theme
        setBackgroundColor(Color.TRANSPARENT)
        titleView.setTextColor(theme.candidateText)
        addView.apply {
            text = "＋ 新增"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(theme.candidateText)
            gravity = Gravity.CENTER
            setPadding(dp(14), 0, dp(14), 0)
        }
        backSlot.applyTheme(theme)
        backSlot.pressScaleEnabled = theme.floatingModule
        // 悬浮：容器内缩贴模块边缘，返回槽宽=圆钮直径，标题让出间距
        // 并在主条内留内边距；非悬浮恢复原布局（无内缩/热区宽）
        val density = resources.displayMetrics.density
        val insetX = if (theme.floatingModule) {
            (FloatingModuleGeometry.INSET_X_DP * density).toInt()
        } else {
            0
        }
        setPadding(insetX, 0, insetX, 0)
        val backWidth = if (theme.floatingModule) {
            (FloatingModuleGeometry.MODULE_HEIGHT_DP * density).toInt()
        } else {
            theme.toolHitSize
        }
        (backSlot.layoutParams as? LayoutParams)?.let {
            if (it.width != backWidth) {
                it.width = backWidth
                backSlot.layoutParams = it
            }
        }
        (titleView.layoutParams as? LayoutParams)?.let {
            val margin = if (theme.floatingModule) {
                (FloatingModuleGeometry.GAP_DP * density).toInt()
            } else {
                0
            }
            if (it.leftMargin != margin) {
                it.leftMargin = margin
                titleView.layoutParams = it
            }
        }
        titleView.setPadding(if (theme.floatingModule) dp(12) else 0, 0, 0, 0)
    }

    override fun dispatchDraw(canvas: Canvas) {
        val capsuleColor = if (theme.floatingModule) {
            theme.floatingModuleSurface
        } else {
            theme.toolbarCapsuleBackground
        }
        capsuleColor?.let { c ->
            val density = resources.displayMetrics.density
            if (theme.floatingModule) {
                // 悬浮：拆圆钮+主条，不画满宽玻璃（见 FloatingHeaderSurface）
                FloatingHeaderSurface.draw(canvas, width, height, c, theme.isDark, density)
            } else {
                com.board.ime.ui.CapsuleSurface.drawTopBar(
                    canvas, width, height, c, theme.isDark, density, glass = false,
                )
            }
        }
        super.dispatchDraw(canvas)
    }

    fun desiredHeight(): Int = theme.topPanelHeight

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
