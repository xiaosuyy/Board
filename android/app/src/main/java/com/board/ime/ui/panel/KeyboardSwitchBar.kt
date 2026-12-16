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
    private val circleRect = RectF()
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
        if (width <= 0 || height <= 0) {
            super.dispatchDraw(canvas)
            return
        }
        val density = resources.displayMetrics.density
        if (theme.floatingModule) {
            drawFloating(canvas, density)
            return
        }
        val capsuleColor = theme.toolbarCapsuleBackground
        if (capsuleColor == null) {
            super.dispatchDraw(canvas)
            return
        }
        capsuleRect.set(
            8f * density, 5f * density,
            width - 8f * density, height - 5f * density,
        )
        com.board.ime.ui.CapsuleSurface.draw(
            canvas, capsuleRect, capsuleRect.height() / 2f,
            capsuleColor, theme.isDark, density, glass = theme.floatingModule,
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

    /**
     * 悬浮模块切换条：左侧圆形返回钮与主条（键盘选项）分离悬浮，
     * 与候选栏/工具箱同几何——旧式整条单胶囊与其它悬浮状态
     * 表面不一致，切进来整条跳变、返回钮压在主条上。
     */
    private fun drawFloating(canvas: Canvas, density: Float) {
        val surface = theme.toolbarCapsuleBackground ?: theme.panelSurface
        val insetY = FloatingModuleGeometry.INSET_Y_DP * density
        val mainLeft = FloatingModuleGeometry.mainBarLeftPx(
            width.toFloat(), height.toFloat(), density,
        )
        val mainRight = FloatingModuleGeometry.mainBarRightPx(
            width.toFloat(), height.toFloat(), density,
        )
        capsuleRect.set(mainLeft, insetY, mainRight, height - insetY)
        com.board.ime.ui.CapsuleSurface.draw(
            canvas, capsuleRect, capsuleRect.height() / 2f,
            surface, theme.isDark, density, glass = true,
            faceOut = capsuleFaceRect,
        )
        val circleLeft = FloatingModuleGeometry.circleLeftPx(
            width.toFloat(), height.toFloat(), density,
        )
        val circleD = FloatingModuleGeometry.circleDiameterPx(height.toFloat(), density)
        capsuleRect.set(circleLeft, insetY, circleLeft + circleD, height - insetY)
        com.board.ime.ui.CapsuleSurface.draw(
            canvas, capsuleRect, capsuleRect.height() / 2f,
            surface, theme.isDark, density, glass = true,
        )
        val save = canvas.save()
        capsuleClipPath.reset()
        val r = capsuleFaceRect.height() / 2f
        capsuleClipPath.addRoundRect(capsuleFaceRect, r, r, Path.Direction.CW)
        circleRect.set(circleLeft, insetY, circleLeft + circleD, height - insetY)
        capsuleClipPath.addRoundRect(
            circleRect, circleRect.height() / 2f, circleRect.height() / 2f,
            Path.Direction.CW,
        )
        canvas.clipPath(capsuleClipPath)
        super.dispatchDraw(canvas)
        canvas.restoreToCount(save)
    }

    override fun onDetachedFromWindow() {
        backSlot.clearPressedState()
        optionViews.forEach { it.isPressed = false }
        super.onDetachedFromWindow()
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
        backSlot.clearPressedState()
        optionViews.forEach { it.isPressed = false }
        val density = resources.displayMetrics.density
        if (theme.floatingModule) {
            // 左圆钮（返回）+ 间距 + 主条选项，与工具箱同几何：
            // 返回钮热区就是圆钮本身，选项只在主条内不压圆钮/间距
            val insetX = kotlin.math.round(
                FloatingModuleGeometry.INSET_X_DP * density,
            ).toInt()
            setPadding(0, 0, insetX, 0)
            val circleD = kotlin.math.round(
                FloatingModuleGeometry.circleDiameterPx(
                    theme.topPanelHeight.toFloat(), density,
                ),
            ).toInt()
            (backSlot.layoutParams as? LayoutParams)?.let {
                it.width = circleD
                it.leftMargin = insetX
                it.rightMargin = kotlin.math.round(
                    FloatingModuleGeometry.GAP_DP * density,
                ).toInt()
                backSlot.layoutParams = it
            }
            backSlot.pressScaleEnabled = true
        } else {
            val capsulePad = if (theme.toolbarCapsuleBackground != null) {
                (8f * density).toInt()
            } else {
                0
            }
            setPadding(capsulePad, 0, capsulePad, 0)
            (backSlot.layoutParams as? LayoutParams)?.let {
                it.width = theme.toolHitSize
                it.leftMargin = 0
                it.rightMargin = 0
                backSlot.layoutParams = it
            }
            backSlot.pressScaleEnabled = false
        }
        backSlot.applyTheme(theme)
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
                val vMargin = when {
                    // 悬浮主条面上下 inset 内，按压底不溢出主条
                    theme.floatingModule -> kotlin.math.round(
                        FloatingModuleGeometry.INSET_Y_DP * density,
                    ).toInt()
                    theme.toolbarCapsuleBackground != null ->
                        (7f * density).toInt()
                    else -> theme.spaceXs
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
