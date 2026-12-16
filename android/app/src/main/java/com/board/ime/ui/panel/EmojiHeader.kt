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
 * 表情面板的顶部固定行（与其它状态共用 56dp 高度）。
 *
 * ```
 * [←]      表情          [⌫] [🔍]
 * ```
 * 退格键删刚上屏的表情（表情面板占键盘位置时没有键盘退格可用）。
 * - 非搜索时中间显示「表情」标题；
 * - 搜索时标题区显示当前输入的关键字（拼音 / 英文 / 中文），右侧变回「×」= 退出搜索。
 */
class EmojiHeader @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : LinearLayout(context, attrs, defStyleAttr) {

    var onBack: (() -> Unit)? = null

    /** 搜索图标：未搜索时开始搜索，搜索中退出搜索 */
    var onToggleSearch: (() -> Unit)? = null

    /** 退格：删光标前一个字（刚点错的表情不用退出面板删） */
    var onBackspace: (() -> Unit)? = null

    private val backSlot = PanelIconSlot(context, PanelIcon.BACK)
    private val backspaceSlot = PanelIconSlot(context, PanelIcon.BACKSPACE)
    private val searchSlot = PanelIconSlot(context, PanelIcon.SEARCH)
    private val titleHost = LinearLayout(context)
    private val titleView = TextView(context)
    private val queryView = TextView(context)

    private var theme: KeyboardTheme = KeyboardTheme.from(
        context,
        com.board.ime.settings.ThemeMode.SYSTEM,
    )

    private var searching = false
    private var query = ""

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        clipChildren = true
        clipToPadding = true

        addView(backSlot, LayoutParams(theme.toolHitSize, LayoutParams.MATCH_PARENT))

        titleView.apply {
            gravity = Gravity.CENTER
            text = "表情"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            includeFontPadding = false
            maxLines = 1
        }

        queryView.apply {
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            includeFontPadding = false
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            visibility = GONE
        }

        titleHost.orientation = VERTICAL
        titleHost.gravity = Gravity.CENTER
        titleHost.addView(titleView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        titleHost.addView(queryView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(titleHost, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        addView(backspaceSlot, LayoutParams(theme.toolHitSize, LayoutParams.MATCH_PARENT))
        addView(searchSlot, LayoutParams(theme.toolHitSize, LayoutParams.MATCH_PARENT))

        backSlot.contentDescription = "返回"
        backspaceSlot.contentDescription = "退格"
        searchSlot.contentDescription = "搜索表情"
        backSlot.onSlotClick = { onBack?.invoke() }
        backspaceSlot.onSlotClick = { onBackspace?.invoke() }
        searchSlot.onSlotClick = { onToggleSearch?.invoke() }

        applyTheme(theme)
    }

    fun applyTheme(theme: KeyboardTheme) {
        this.theme = theme
        setBackgroundColor(Color.TRANSPARENT)
        val density = resources.displayMetrics.density
        if (theme.floatingModule) {
            // 悬浮：左内缩贴圆钮左缘、右内缩贴主条右缘，标题区让出
            // 圆钮与主条之间的间距（内容只落在模块内）
            val insetX = (FloatingModuleGeometry.INSET_X_DP * density).toInt()
            setPadding(insetX, 0, insetX, 0)
            (titleHost.layoutParams as? LayoutParams)?.let {
                it.leftMargin = (FloatingModuleGeometry.GAP_DP * density).toInt()
                titleHost.layoutParams = it
            }
        } else {
            setPadding(theme.panelHorizontalPadding, 0, theme.panelHorizontalPadding, 0)
            (titleHost.layoutParams as? LayoutParams)?.let {
                if (it.leftMargin != 0) {
                    it.leftMargin = 0
                    titleHost.layoutParams = it
                }
            }
        }
        backSlot.pressScaleEnabled = theme.floatingModule
        titleView.setTextColor(theme.accent)
        queryView.setTextColor(theme.candidateText)
        backSlot.applyTheme(theme)
        backspaceSlot.applyTheme(theme)
        searchSlot.applyTheme(theme)
        // 返回槽悬浮时宽=圆钮直径（图标居中于圆钮），其余槽保持热区宽
        val backWidth = if (theme.floatingModule) {
            (FloatingModuleGeometry.MODULE_HEIGHT_DP * density).toInt()
        } else {
            theme.toolHitSize
        }
        listOf(backSlot to backWidth, backspaceSlot to theme.toolHitSize, searchSlot to theme.toolHitSize)
            .forEach { (slot, slotWidth) ->
                (slot.layoutParams as? LayoutParams)?.let {
                    if (it.width != slotWidth) {
                        it.width = slotWidth
                        slot.layoutParams = it
                    }
                }
            }
        renderText()
    }

    fun setSearching(value: Boolean) {
        if (searching == value) return
        searching = value
        searchSlot.setIcon(if (value) PanelIcon.CLOSE else PanelIcon.SEARCH)
        searchSlot.contentDescription = if (value) "退出搜索" else "搜索表情"
        renderText()
    }

    fun setQuery(value: String) {
        if (query == value) return
        query = value
        renderText()
    }

    private fun renderText() {
        titleView.visibility = if (searching) GONE else VISIBLE
        queryView.visibility = if (searching) VISIBLE else GONE
        queryView.text = when {
            !searching -> ""
            query.isEmpty() -> "搜索表情或符号"
            else -> query
        }
        queryView.setTextColor(
            if (searching && query.isEmpty()) theme.candidateMutedText else theme.candidateText,
        )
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
}
