package com.board.ime.ui.panel

import android.graphics.Color
import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import com.board.ime.ui.KeyboardTheme

/**
 * v + 空格 打开的快捷面板（TOOLBOX 状态）。
 *
 * 与「更多」共用同一块固定高度的 TopPanel，展示**全部**工具
 * （剪贴板 / 表情 / 简繁 / 简洁 / 主题 / 翻译 / 语音 / 常用语 /
 * 符号 / 设置 / 切换键盘），横向可滑动。
 */
class ToolboxView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : LinearLayout(context, attrs, defStyleAttr) {

    enum class Action {
        CLOSE,
        CLIPBOARD,
        PHRASES,
        SYMBOLS,
        EMOJI,
        SETTINGS,
        SWITCH_KEYBOARD,
        SCRIPT,
        MINIMAL,
        THEME,
        TRANSLATE,
        VOICE,
    }

    var onAction: ((Action) -> Unit)? = null

    private var theme: KeyboardTheme = KeyboardTheme.from(
        context,
        com.board.ime.settings.ThemeMode.SYSTEM,
    )

    private val closeSlot = PanelIconSlot(context, PanelIcon.CHEVRON_DOWN)
    private val row = LinearLayout(context)
    private val scroll = HorizontalScrollView(context)
    private val itemViews = ArrayList<Pair<Action, ToolItemView>>()

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(closeSlot, LayoutParams(theme.toolHitSize, LayoutParams.MATCH_PARENT))

        row.orientation = HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        scroll.isHorizontalScrollBarEnabled = false
        scroll.overScrollMode = OVER_SCROLL_NEVER
        scroll.addView(row, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
        addView(scroll, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))

        entries.forEach { (action, icon, label) ->
            val item = ToolItemView(context, icon, label)
            item.onItemClick = { onAction?.invoke(action) }
            itemViews += action to item
            row.addView(item, LayoutParams(theme.moreItemWidth, LayoutParams.MATCH_PARENT))
        }

        closeSlot.contentDescription = "收起工具箱"
        closeSlot.onSlotClick = { onAction?.invoke(Action.CLOSE) }
        applyTheme(theme)
    }

    /** 开关型工具（简繁 / 简洁）的开启态高亮 */
    fun setActiveTools(active: Set<ToolId>) {
        itemViews.forEach { (action, view) ->
            view.active = when (action) {
                Action.SCRIPT -> ToolId.SCRIPT in active
                Action.MINIMAL -> ToolId.MINIMAL in active
                else -> false
            }
        }
    }

    fun applyTheme(theme: KeyboardTheme) {
        this.theme = theme
        setBackgroundColor(Color.TRANSPARENT)
        closeSlot.applyTheme(theme)
        itemViews.forEach { it.second.applyTheme(theme) }
        (closeSlot.layoutParams as? LayoutParams)?.let {
            it.width = theme.toolHitSize
            closeSlot.layoutParams = it
        }
        itemViews.forEach {
            (it.second.layoutParams as? LayoutParams)?.let { lp ->
                lp.width = theme.moreItemWidth
                it.second.layoutParams = lp
            }
        }
        requestLayout()
        invalidate()
    }

    fun desiredHeight(): Int = theme.topPanelHeight

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val desired = resolveSize(theme.topPanelHeight, heightMeasureSpec)
        if (measuredHeight != desired) setMeasuredDimension(measuredWidth, desired)
    }

    private data class Entry(val action: Action, val icon: PanelIcon, val label: String)

    private companion object {
        val entries = listOf(
            Entry(Action.CLIPBOARD, PanelIcon.CLIPBOARD, "剪贴板"),
            Entry(Action.EMOJI, PanelIcon.EMOJI, "表情"),
            Entry(Action.SCRIPT, PanelIcon.SCRIPT, "简繁切换"),
            Entry(Action.MINIMAL, PanelIcon.MINIMAL, "简洁模式"),
            Entry(Action.THEME, PanelIcon.THEME, "主题"),
            Entry(Action.TRANSLATE, PanelIcon.TRANSLATE, "翻译"),
            Entry(Action.VOICE, PanelIcon.VOICE, "语音"),
            Entry(Action.PHRASES, PanelIcon.PHRASES, "常用语"),
            Entry(Action.SYMBOLS, PanelIcon.EDIT, "符号"),
            Entry(Action.SETTINGS, PanelIcon.SETTINGS, "设置"),
            Entry(Action.SWITCH_KEYBOARD, PanelIcon.SWITCH_KEYBOARD, "切换键盘"),
        )
    }
}
