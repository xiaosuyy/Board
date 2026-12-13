package com.board.ime.ui.panel

import android.content.Context
import android.graphics.Canvas
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Color
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import com.board.ime.settings.KeyboardKind
import com.board.ime.ui.CapsuleFont
import com.board.ime.ui.KeyboardTheme

/**
 * 键盘内切换条（KEYBOARD_SWITCH 状态）：占工具栏同一区域，不调系统选择器、不退出键盘。
 *
 * ```
 * [←]  [ 九键输入法 ]  [ 日语输入法 ]
 * ```
 * 左边返回回工具栏（不切换）；点选项直接切换到对应 [KeyboardKind]。
 * 选项由宿主按当前键盘种类下发另外两种（见 TopPanelController.showKeyboardSwitch）。
 */
class KeyboardSwitchBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : LinearLayout(context, attrs, defStyleAttr) {

    var onBack: (() -> Unit)? = null
    var onPick: ((KeyboardKind) -> Unit)? = null

    private var theme: KeyboardTheme = KeyboardTheme.from(
        context,
        com.board.ime.settings.ThemeMode.SYSTEM,
    )

    private val backSlot = PanelIconSlot(context, PanelIcon.BACK)
    private val capsuleRect = RectF()
    private val capsuleFaceRect = RectF()
    private val capsuleClipPath = Path()
    private val optionViews = ArrayList<TextView>()
    private var options: List<KeyboardKind> = emptyList()

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        backSlot.contentDescription = "返回工具栏"
        backSlot.onSlotClick = { onBack?.invoke() }
        addView(backSlot, LayoutParams(theme.toolHitSize, LayoutParams.MATCH_PARENT))
        applyTheme(theme)
    }

    /** 粉白胶囊：整条进白色立体胶囊（厚度边 + 投影 + 高光），内容裁剪在胶囊内 */
    override fun dispatchDraw(canvas: Canvas) {
        val capsuleColor = theme.toolbarCapsuleBackground
        if (capsuleColor == null || width <= 0 || height <= 0) {
            super.dispatchDraw(canvas)
            return
        }
        val density = resources.displayMetrics.density
        capsuleRect.set(
            8f * density, 5f * density,
            width - 8f * density, height - 5f * density,
        )
        com.board.ime.ui.CapsuleSurface.draw(
            canvas, capsuleRect, capsuleRect.height() / 2f,
            capsuleColor, theme.isDark, density,
            faceOut = capsuleFaceRect,
        )
        val save = canvas.save()
        capsuleClipPath.reset()
        val r = capsuleFaceRect.height() / 2f
        capsuleClipPath.addRoundRect(capsuleFaceRect, r, r, Path.Direction.CW)
        canvas.clipPath(capsuleClipPath)
        super.dispatchDraw(canvas)
        canvas.restoreToCount(save)
    }

    /** 下发另外两种键盘选项（顺序即显示顺序） */
    fun setOptions(list: List<KeyboardKind>) {
        if (options == list && optionViews.size == list.size) return
        options = list
        optionViews.forEach { removeView(it) }
        optionViews.clear()
        list.forEachIndexed { index, kind ->
            val view = TextView(context).apply {
                text = labelOf(kind)
                maxLines = 1
                setSingleLine(true)
                ellipsize = android.text.TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
                contentDescription = labelOf(kind)
                isClickable = true
                isFocusable = true
                setOnClickListener { onPick?.invoke(kind) }
            }
            optionViews += view
            addView(
                view,
                LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).apply {
                    // 只有非末位选项留间隔，末位不再多一段 margin 偏心
                    marginEnd = if (index < list.lastIndex) theme.spaceXs else 0
                    topMargin = theme.spaceXs
                    bottomMargin = theme.spaceXs
                },
            )
        }
        applyTheme(theme)
    }

    fun applyTheme(theme: KeyboardTheme) {
        this.theme = theme
        setBackgroundColor(android.graphics.Color.TRANSPARENT)
        val capsulePad = if (theme.toolbarCapsuleBackground != null) (8f * resources.displayMetrics.density).toInt() else 0
        setPadding(capsulePad, 0, capsulePad, 0)
        backSlot.applyTheme(theme)
        (backSlot.layoutParams as? LayoutParams)?.let {
            it.width = theme.toolHitSize
            backSlot.layoutParams = it
        }
        val optionTypeface = CapsuleFont.resolve(
            context, theme.useHandwrittenFont, android.graphics.Typeface.DEFAULT, owner = this,
        ) { if (this.theme.useHandwrittenFont) applyTheme(this.theme) }
        optionViews.forEachIndexed { index, view ->
            view.typeface = optionTypeface
            view.setTextColor(theme.candidateText)
            view.setTextSize(TypedValue.COMPLEX_UNIT_PX, theme.candidateTextSize * 0.9f)
            // 直接显示文字：透明底与工具栏一致，不用白底药丸；
            // 点按区域仍是整块 weight 布局，不变
            // 透明底 + 按压态半透明底色：直接显示文字，但点按有反馈
            view.background = android.graphics.drawable.StateListDrawable().apply {
                addState(
                    intArrayOf(android.R.attr.state_pressed),
                    android.graphics.drawable.ColorDrawable(
                        (theme.candidateText and 0x00FFFFFF) or 0x33000000,
                    ),
                )
                addState(intArrayOf(), android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            }
            (view.layoutParams as? LayoutParams)?.let { lp ->
                lp.marginEnd = if (index < optionViews.lastIndex) theme.spaceXs else 0
                val vMargin = if (theme.toolbarCapsuleBackground != null) {
                    (7f * resources.displayMetrics.density).toInt()
                } else {
                    theme.spaceXs
                }
                lp.topMargin = vMargin
                lp.bottomMargin = vMargin
                view.layoutParams = lp
            }
        }
        requestLayout()
        invalidate()
    }

    companion object {
        fun labelOf(kind: KeyboardKind): String = when (kind) {
            KeyboardKind.QWERTY -> "26键输入法"
            KeyboardKind.T9 -> "九键输入法"
            KeyboardKind.JAPANESE -> "日语输入法"
        }

        /** 当前种类之外的另外两种，顺序固定 26键 → 九键 → 日语 */
        fun optionsFor(current: KeyboardKind): List<KeyboardKind> =
            KeyboardKind.entries.filter { it != current }
    }
}
