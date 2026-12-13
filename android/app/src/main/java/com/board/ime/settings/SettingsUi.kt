package com.board.ime.settings

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.graphics.ColorUtils
import com.board.ime.R
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.card.MaterialCardView
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout

/**
 * 设置页的小控件工厂（Liquid Glass：半透明玻璃卡片、发丝高光描边、
 * 胶囊按钮、分段玻璃轨道；分组标签在卡片外）。
 *
 * 设置页大多是「分组标题 + 说明 + 一个开关 / 一组按钮 / 一个输入框 / 一行入口」这类重复结构，
 * 集中在这里生成，避免每个页面各写一套。
 *
 * 令牌来源：
 * - 颜色：主题属性（`colorSurface` / `colorOnSurface` / `colorOnSurfaceVariant` /
 *   `colorOutline` / `colorPrimary`），**不写死黑白**；
 * - 尺寸：`dimens.xml` 的 `app_*`（圆角 10/16/28、类型刻度、行高）；
 *
 * 结构约定（参考 Lyra）：卡片 = `surface` 色、28dp 圆角、**无描边无阴影**；
 * 分组标题是卡片外的一行 12sp 淡色标签；入口行最小 60dp，左侧是 22dp 蓝色图标本体
 * （不再加色块底），右侧是蓝色箭头。
 */
object SettingsUi {

    // ---------------------------------------------------------------- Liquid Glass 材质
    // 规格照 GitHub 项目库空间：彩色壁纸光晕 + 半透明白玻璃 + 白色发丝边
    // + inset 顶高光。Android 无真 backdrop blur，卡片用 glass-lite 档
    // 不透明度（白 .74 / 深 rgba(34,36,50,.82)），不要用 .5 档。

    fun isDark(context: Context): Boolean =
        context.resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES

    /**
     * 页面底：极淡纵向渐变。Liquid Glass 的玻璃面靠底色透出层次，
     * 但设置页要安静——不用彩色壁纸，只给玻璃一点可折射的明暗。
     */
    fun wallpaper(context: Context): android.graphics.drawable.Drawable =
        GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            if (isDark(context)) {
                intArrayOf(0xFF14161F.toInt(), 0xFF0B0E1D.toInt())
            } else {
                intArrayOf(0xFFF2F2F7.toInt(), 0xFFF2F2F7.toInt())
            },
        )

    /** 玻璃卡片底色（glass-lite 档）。 */
    fun glassColor(context: Context): Int =
        if (isDark(context)) 0xCC222432.toInt() else 0xD9FFFFFF.toInt()

    /** 白色发丝描边。 */
    fun glassBorder(context: Context): Int =
        if (isDark(context)) 0x33FFFFFF else 0xCCFFFFFF.toInt()

    // ---------------------------------------------------------------- 布局骨架

    fun screen(context: Context): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        // 背景是根布局上的固定壁纸，这里透明
        setPadding(
            dimen(context, R.dimen.app_screen_padding),
            dp(context, 6f),
            dimen(context, R.dimen.app_screen_padding),
            dp(context, 32f),
        )
    }

    /** 分组内容容器（本身不画背景，交给 [cardView] 包一层卡片） */
    fun card(context: Context): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        )
    }

    /**
     * 卡片外壳：surface、28dp 圆角、**无描边无阴影**。
     *
     * 内容第一行如果是 [heading]，会被提到卡片**外面**（Lyra 的分组标签就挂在卡片上方）。
     * 这样所有现有页面不用改调用方式就能得到「标签在卡外」的排版。
     */
    fun cardView(context: Context, content: View): LinearLayout {
        val card = MaterialCardView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            radius = dp(context, 28f).toFloat()
            cardElevation = 0f
            // Liquid Glass（照 GitHub 项目库空间）：glass-lite 白 .74 +
            // 1px 白色发丝边 + inset 顶高光 + 柔和大阴影
            strokeWidth = dp(context, 1.5f)
            strokeColor = glassBorder(context)
            setCardBackgroundColor(glassColor(context))
            foreground = glassForeground(context, 28f)
            val pad = dimen(context, R.dimen.app_card_padding)
            setContentPadding(dp(context, 18f), dp(context, 8f), dp(context, 18f), dp(context, 8f))
            addView(content)
        }

        val wrapper = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
             ).apply { topMargin = dp(context, 12f) }
        }
        if (content is LinearLayout && content.childCount > 0) {
            val first = content.getChildAt(0)
            if (first is TextView && first.tag == HEADING_TAG) {
                content.removeViewAt(0)
                first.setPadding(dp(context, 4f), dp(context, 20f), 0, dp(context, 8f))
                (wrapper.layoutParams as LinearLayout.LayoutParams).topMargin = 0
                wrapper.addView(first)
            }
        }
        wrapper.addView(card)
        return wrapper
    }

    /** 玻璃前景：白亮边 + 顶部高光弧，只画边不填面。 */
    fun glassForeground(context: Context, radiusDp: Float): android.graphics.drawable.Drawable =
        object : android.graphics.drawable.Drawable() {
            private val stroke = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                style = android.graphics.Paint.Style.STROKE
                strokeWidth = dp(context, 1.5f).toFloat()
                color = if (isDark(context)) 0x59FFFFFF else 0xE6FFFFFF.toInt()
            }
            private val highlight = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                style = android.graphics.Paint.Style.STROKE
                strokeWidth = dp(context, 2f).toFloat()
                strokeCap = android.graphics.Paint.Cap.ROUND
                color = 0xFFFFFFFF.toInt()
            }
            override fun draw(canvas: android.graphics.Canvas) {
                val r = dp(context, radiusDp).toFloat()
                val inset = stroke.strokeWidth / 2f
                val rect = android.graphics.RectF(
                    bounds.left + inset, bounds.top + inset,
                    bounds.right - inset, bounds.bottom - inset,
                )
                canvas.drawRoundRect(rect, r, r, stroke)
            }
            override fun setAlpha(alpha: Int) { stroke.alpha = alpha; highlight.alpha = alpha }
            override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
                stroke.colorFilter = colorFilter; highlight.colorFilter = colorFilter
            }
            @Deprecated("deprecated")
            override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
        }

    private const val HEADING_TAG = "settings_heading"

    // ---------------------------------------------------------------- 文字

    /** 分组标签：13sp 半粗、次级色，卡片上方左对齐 */
    fun heading(context: Context, text: String): TextView = TextView(context).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setTypeface(typeface, Typeface.BOLD)
        letterSpacing = 0.02f
        setTextColor(secondaryColor(context))
        setPadding(0, 0, 0, dp(context, 8f))
        tag = HEADING_TAG
    }

    fun label(context: Context, text: String): TextView = TextView(context).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_PX, dimen(context, R.dimen.app_text_body).toFloat())
        setTextColor(primaryTextColor(context))
    }

    fun hint(context: Context, text: String): TextView = TextView(context).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_PX, dimen(context, R.dimen.app_text_caption).toFloat())
        setTextColor(secondaryColor(context))
        setLineSpacing(dp(context, 3f).toFloat(), 1f)
        setPadding(0, dp(context, 2f), 0, dp(context, 6f))
    }

    fun value(context: Context, text: String): TextView = TextView(context).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_PX, dimen(context, R.dimen.app_text_subhead).toFloat())
        setTextColor(secondaryColor(context))
        setLineSpacing(dp(context, 2f).toFloat(), 1f)
        setPadding(0, dp(context, 4f), 0, 0)
    }

    // ---------------------------------------------------------------- 按钮

    /** 次要按钮：淡灰填充、无描边、16dp 圆角（Lyra 的 secondary 按钮） */
    fun button(context: Context, text: String, onClick: () -> Unit): MaterialButton =
        MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            this.text = text
            styleButton(context)
            strokeWidth = 1
            strokeColor = ColorStateList.valueOf(glassBorder(context))
            // 参考图按钮：整宽胶囊、淡紫灰填充、白发丝边、居中文字
            backgroundTintList = ColorStateList.valueOf(
                if (isDark(context)) 0xB32A2C3E.toInt() else 0xD9EFF0F7.toInt(),
            )
            elevation = 0f
            setTextColor(primaryTextColor(context))
            setOnClickListener { onClick() }
        }

    /** 主要按钮（强调色填充）。用于一组里最重要的那一个动作。 */
    fun primaryButton(context: Context, text: String, onClick: () -> Unit): MaterialButton =
        MaterialButton(context).apply {
            this.text = text
            styleButton(context)
            // 主 CTA：accent 纯色胶囊 + 蓝色辉光阴影
            backgroundTintList = ColorStateList.valueOf(
                if (isDark(context)) 0xFF0A84FF.toInt() else 0xFF007AFF.toInt(),
            )
            setTextColor(Color.WHITE)
            elevation = 0f
            setOnClickListener { onClick() }
        }

    private fun MaterialButton.styleButton(context: Context) {
        minWidth = 0
        minimumHeight = dp(context, 54f)
        insetTop = 0
        insetBottom = 0
        insetLeft = 0
        insetRight = 0
        isAllCaps = false
        cornerRadius = dp(context, 999f)
        setTextSize(TypedValue.COMPLEX_UNIT_PX, dimen(context, R.dimen.app_text_subhead).toFloat())
        letterSpacing = 0f
        setPadding(dp(context, 20f), paddingTop, dp(context, 20f), paddingBottom)
        // 整宽胶囊（参考图排版）；buttonRow 纵向堆叠时同样整宽
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(context, 10f) }
    }

    fun buttonRow(context: Context, buttons: List<MaterialButton>): LinearLayout =
        LinearLayout(context).apply {
            // 纵向堆叠整宽胶囊（参考图排版），间距 12dp
            orientation = LinearLayout.VERTICAL
            for ((index, button) in buttons.withIndex()) {
                button.layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = if (index > 0) dp(context, 12f) else dp(context, 10f) }
                addView(button)
            }
        }


    // ---------------------------------------------------------------- 选择行 + 玻璃下拉菜单
    // 照参考图：行内左标题、右灰色当前值 + 小箭头；点开是悬浮玻璃菜单，
    // 半透明圆角面板、选项逐行、当前项强调色带勾。

    fun choiceRow(
        context: Context,
        title: String,
        value: String,
        options: List<String>,
        selectedIndex: Int,
        onPick: (Int) -> Unit,
    ): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(context, 56f)
        setPadding(0, dp(context, 8f), 0, dp(context, 8f))
        isClickable = true
        isFocusable = true
        addView(
            TextView(context).apply {
                text = title
                setTextSize(TypedValue.COMPLEX_UNIT_PX, dimen(context, R.dimen.app_text_body).toFloat())
                setTextColor(primaryTextColor(context))
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        addView(
            TextView(context).apply {
                text = value
                setTextSize(TypedValue.COMPLEX_UNIT_PX, dimen(context, R.dimen.app_text_body).toFloat())
                setTextColor(secondaryColor(context))
            },
        )
        addView(
            TextView(context).apply {
                text = "⌄"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                setTextColor(secondaryColor(context))
                setPadding(dp(context, 6f), 0, 0, dp(context, 6f))
            },
        )
        setOnClickListener { choiceMenu(this, options, selectedIndex, onPick) }
    }

    /** 悬浮玻璃选择菜单（锚定在触发行下方靠右）。 */
    fun choiceMenu(
        anchor: View,
        options: List<String>,
        selectedIndex: Int,
        onPick: (Int) -> Unit,
    ) {
        val context = anchor.context
        val dark = isDark(context)
        val list = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 8f), dp(context, 8f), dp(context, 8f), dp(context, 8f))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(context, 24f).toFloat()
                setColor(if (dark) 0xE61C1E2A.toInt() else 0xE6FFFFFF.toInt())
                setStroke(1, glassBorder(context))
            }
            elevation = dp(context, 16f).toFloat()
        }
        val popup = android.widget.PopupWindow(
            list,
            dp(context, 220f),
            LinearLayout.LayoutParams.WRAP_CONTENT,
            true,
        ).apply {
            isOutsideTouchable = true
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            animationStyle = android.R.style.Animation_Dialog
        }
        options.forEachIndexed { index, option ->
            if (index > 0) {
                list.addView(View(context).apply {
                    setBackgroundColor(translucent(primaryTextColor(context), 0.08f))
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1).apply {
                        setMargins(dp(context, 16f), 0, dp(context, 16f), 0)
                    }
                })
            }
            list.addView(
                TextView(context).apply {
                    text = if (index == selectedIndex) "✓  $option" else "     $option"
                    setTextSize(
                        TypedValue.COMPLEX_UNIT_PX,
                        dimen(context, R.dimen.app_text_body).toFloat(),
                    )
                    setTextColor(
                        if (index == selectedIndex) {
                            if (dark) 0xFF0A84FF.toInt() else 0xFF007AFF.toInt()
                        } else {
                            primaryTextColor(context)
                        },
                    )
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(context, 16f), dp(context, 14f), dp(context, 16f), dp(context, 14f))
                    isClickable = true
                    setOnClickListener {
                        popup.dismiss()
                        onPick(index)
                    }
                },
            )
        }
        val xOff = anchor.width - dp(context, 220f)
        popup.showAsDropDown(anchor, xOff, dp(context, 4f))
    }

    // ---------------------------------------------------------------- 行

    /**
     * 一行开关：整行可点，右侧 MaterialSwitch。
     * [subtitle] 非空时在标题下以小字次级色显示一行说明，
     * 替代单独的 hint 行，排版更紧凑。
     */
    fun switchRow(
        context: Context,
        text: String,
        checked: Boolean,
        subtitle: String? = null,
        onChanged: (Boolean) -> Unit,
    ): LinearLayout {
        val toggle = MaterialSwitch(context).apply {
            isChecked = checked
            contentDescription = text
            // Lyra / iOS 的开关：打开 = 绿色轨道 + 白色滑块；关闭 = 淡灰轨道
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(
                    androidx.core.content.ContextCompat.getColor(context, R.color.app_green),
                    translucent(primaryTextColor(context), 0.22f),
                ),
            )
            setOnCheckedChangeListener { _, value -> onChanged(value) }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(context, 12f) }
        }
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dimen(context, R.dimen.app_row_min_height)
            setPadding(0, dp(context, 8f), 0, dp(context, 8f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            // 整行可点：点标题 / 空白处也切换（开关本身消费自己的点击，不会重复触发）
            isClickable = true
            isFocusable = true
            setOnClickListener { toggle.isChecked = !toggle.isChecked }
            addView(
                LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        0,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        1f,
                    )
                    addView(
                        TextView(context).apply {
                            this.text = text
                            setTextSize(
                                TypedValue.COMPLEX_UNIT_PX,
                                dimen(context, R.dimen.app_text_body).toFloat(),
                            )
                            setTextColor(primaryTextColor(context))
                        },
                    )
                    if (subtitle != null) {
                        addView(
                            TextView(context).apply {
                                this.text = subtitle
                                setTextSize(
                                    TypedValue.COMPLEX_UNIT_PX,
                                    dimen(context, R.dimen.app_text_caption).toFloat(),
                                )
                                setTextColor(secondaryColor(context))
                                setPadding(0, dp(context, 2f), 0, 0)
                            },
                        )
                    }
                },
            )
            // 开关贴右边缘
            addView(toggle)
        }
    }

    /**
     * 一行数值调节：`名称  值` + 下面一根 SeekBar。
     * 拖动过程中就回调 [onChange]（实时预览），不等到松手。
     *
     * [step] > 0 时按步长吸附（显示值 = 回调值 = 落盘值，不出现「显示 373ms、存 350ms」）；
     * [step] = 0 时连续调节（100 格）。
     */
    fun sliderRow(
        context: Context,
        label: String,
        value: Float,
        min: Float,
        max: Float,
        unit: String,
        step: Float = 0f,
        onChange: (Float) -> Unit,
    ): LinearLayout {
        val span = (max - min).takeIf { it > 0f } ?: 1f
        val steps = if (step > 0f) {
            kotlin.math.round(span / step).toInt().coerceAtLeast(1)
        } else {
            100
        }
        fun valueAt(progress: Int): Float = if (step > 0f) {
            (min + step * progress).coerceIn(min, max)
        } else {
            min + span * (progress.toFloat() / steps)
        }
        val initialProgress = if (step > 0f) {
            kotlin.math.round((value.coerceIn(min, max) - min) / step).toInt()
        } else {
            (((value - min) / span) * steps).toInt()
        }.coerceIn(0, steps)

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(context, 10f), 0, 0)
        }
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val valueView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, dimen(context, R.dimen.app_text_subhead).toFloat())
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(secondaryColor(context))
            text = formatValue(valueAt(initialProgress), unit)
        }
        header.addView(
            TextView(context).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_PX, dimen(context, R.dimen.app_text_body).toFloat())
                setTextColor(primaryTextColor(context))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        header.addView(valueView)
        row.addView(header)

        row.addView(
            android.widget.SeekBar(context).apply {
                this.max = steps
                progress = initialProgress
                setOnSeekBarChangeListener(
                    object : android.widget.SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(
                            seekBar: android.widget.SeekBar?,
                            progress: Int,
                            fromUser: Boolean,
                        ) {
                            val resolved = valueAt(progress)
                            valueView.text = formatValue(resolved, unit)
                            if (fromUser) onChange(resolved)
                        }

                        override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) = Unit
                        override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) = Unit
                    },
                )
            },
        )
        return row
    }

    private fun formatValue(value: Float, unit: String): String = when (unit) {
        "x" -> String.format(java.util.Locale.US, "%.2fx", value)
        "dp" -> String.format(java.util.Locale.US, "%.0fdp", value)
        "%" -> String.format(java.util.Locale.US, "%.0f%%", value)
        "ms" -> String.format(java.util.Locale.US, "%.0fms", value)
        else -> String.format(java.util.Locale.US, "%.1f%s", value, unit)
    }

    /** 单选分段控件：玻璃轨道 + 选中白胶囊（自绘，不用 MaterialButtonToggleGroup）。 */
    fun toggleGroup(
        context: Context,
        options: List<String>,
        selectedIndex: Int,
        onSelect: (Int) -> Unit,
    ): LinearLayout {
        // 越界选中项夹回范围内，避免整组无选中、点已选项无反应
        var selected = if (options.isEmpty()) -1 else selectedIndex.coerceIn(options.indices)
        val track = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            val pad = dp(context, 3f)
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(context, 999f).toFloat()
                setColor(if (isDark(context)) 0xFF232433.toInt() else 0xFFE9E9EF.toInt())
                setStroke(1, glassBorder(context))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        val cells = ArrayList<TextView>()
        fun refresh() {
            cells.forEachIndexed { index, cell ->
                cell.background = if (index == selected) {
                    GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(context, 999f).toFloat()
                        setColor(if (isDark(context)) 0xFF3A3C4E.toInt() else 0xFFFFFFFF.toInt())
                        setStroke(1, glassBorder(context))
                    }
                } else {
                    null
                }
                cell.setTypeface(cell.typeface, if (index == selected) Typeface.BOLD else Typeface.NORMAL)
                // 无障碍选中态与视觉一致（主题/字号等分段控件）
                cell.isSelected = index == selected
            }
        }
        options.forEachIndexed { index, option ->
            val cell = TextView(context).apply {
                text = option
                gravity = Gravity.CENTER
                minimumHeight = dp(context, 44f)
                setTextSize(TypedValue.COMPLEX_UNIT_PX, dimen(context, R.dimen.app_text_caption).toFloat())
                setTextColor(primaryTextColor(context))
                setPadding(dp(context, 4f), dp(context, 10f), dp(context, 4f), dp(context, 10f))
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    if (selected != index) {
                        selected = index
                        refresh()
                        onSelect(index)
                    }
                }
            }
            cells += cell
            track.addView(cell)
        }
        refresh()
        track.tag = { index: Int ->
            selected = index
            refresh()
        }
        return track
    }

    @Suppress("UNCHECKED_CAST")
    fun selectToggle(group: LinearLayout, index: Int) {
        (group.tag as? (Int) -> Unit)?.invoke(index)
    }

    /** 输入框（密码框默认打码，且永远不回显明文以外的信息） */
    fun textField(
        context: Context,
        hintText: String,
        initial: String,
        password: Boolean = false,
    ): Pair<TextInputLayout, TextInputEditText> {
        val edit = TextInputEditText(context).apply {
            setText(initial)
            inputType = if (password) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            } else {
                InputType.TYPE_CLASS_TEXT
            }
            setSingleLine(true)
            // 去掉 Material 自带的底部横线（Lyra 的输入框只有底色）
            background = null
            setPadding(dp(context, 22f), dp(context, 16f), dp(context, 22f), dp(context, 16f))
        }
        val radius = dp(context, 999f)
        val layout = TextInputLayout(
            context,
            null,
            com.google.android.material.R.style.Widget_Material3_TextInputLayout_OutlinedBox,
        ).apply {
            hint = hintText
            // 无描边、淡灰填充（Lyra 的输入框）：只留底色和 16dp 圆角
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_FILLED
            setBoxBackgroundColor(
                if (isDark(context)) 0xB32A2C3E.toInt() else 0xD9EFF0F7.toInt(),
            )
            setBoxCornerRadii(radius.toFloat(), radius.toFloat(), radius.toFloat(), radius.toFloat())
            boxStrokeWidth = 0
            boxStrokeWidthFocused = 0
            setBoxStrokeColor(glassBorder(context))
            if (password) endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(context, 10f) }
            addView(edit)
            if (password) {
                // 默认打码（真机上出现过「一打开页面密码就是明文」）。
                //
                // 实测：Material 的密码可见性 delegate 会在**挂载/首次布局**时把「可见」写进
                // EditText，所以我们这里 post 到消息队列尾部，保证打码是最后生效的那次；
                // 再让它以「已打码」的状态重新初始化一次，使内部状态与真实状态一致
                // （否则第一次点眼睛会出现「点了没反应」）。
                // 之后显示/隐藏仍由 Material 自己的 toggle 处理，行为标准。
                edit.post {
                    edit.transformationMethod = PasswordTransformationMethod.getInstance()
                    endIconMode = TextInputLayout.END_ICON_NONE
                    endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
                }
            }
        }
        return layout to edit
    }

    /**
     * 首页 / 卡片里的「图标 + 标题 + 一句话说明 + 右侧箭头」入口行。
     *
     * 有 [iconRes] 时左侧是一个 36dp 的强调色图标底（对齐 iOS 设置那种一屏一眼能扫完的列表）。
     */
    fun entryRow(
        context: Context,
        title: String,
        summary: String,
        onClick: () -> Unit,
    ): LinearLayout = entryRow(context, 0, title, summary, onClick = onClick)

    fun entryRow(
        context: Context,
        @DrawableRes iconRes: Int,
        title: String,
        summary: String,
        tintStart: Int = 0xFF007AFF.toInt(),
        tintEnd: Int = 0xFF5AC8FA.toInt(),
        onClick: () -> Unit,
    ): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isClickable = true
        isFocusable = true
        background = null
        minimumHeight = dimen(context, R.dimen.app_row_min_height)
        setPadding(0, dp(context, 10f), 0, dp(context, 10f))
        setOnClickListener { onClick() }

        if (iconRes != 0) addView(iconTile(context, iconRes, tintStart, tintEnd))

        addView(
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { if (iconRes != 0) marginStart = dp(context, 16f) }
                addView(label(context, title))
                addView(
                    TextView(context).apply {
                        text = summary
                        setTextSize(TypedValue.COMPLEX_UNIT_PX, dimen(context, R.dimen.app_text_caption).toFloat())
                        setTextColor(secondaryColor(context))
                        setPadding(0, dp(context, 2f), 0, 0)
                    },
                )
            },
        )
        addView(
            TextView(context).apply {
                text = "›"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                setTextColor(secondaryColor(context))
            },
        )
    }

    /** 入口行左侧：44dp 玻璃图标块（半透明底 + 发丝边 + 主色图标），全设置统一一色。 */
    fun iconTile(
        context: Context,
        @DrawableRes iconRes: Int,
        tintStart: Int = 0xFF007AFF.toInt(),
        tintEnd: Int = 0xFF5AC8FA.toInt(),
    ): View {
        val tileSize = dp(context, 44f)
        val frame = android.widget.FrameLayout(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(context, 13f).toFloat()
                setColor(if (isDark(context)) 0x33FFFFFF else 0xFFF0F0F5.toInt())
                setStroke(1, glassBorder(context))
            }
            layoutParams = LinearLayout.LayoutParams(tileSize, tileSize)
        }
        val iconSize = dp(context, 22f)
        frame.addView(
            ImageView(context).apply {
                setImageResource(iconRes)
                setColorFilter(primaryTextColor(context))
                layoutParams = android.widget.FrameLayout.LayoutParams(iconSize, iconSize).apply {
                    gravity = Gravity.CENTER
                }
            },
        )
        return frame
    }

    /** 一条状态：`● 名称：值`，只显示最重要的状态，不带日志/HTTP 码 */
    fun statusRow(
        context: Context,
        name: String,
        value: String,
        ok: Boolean,
    ): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, dp(context, 8f), 0, dp(context, 8f))
        addView(
            View(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(
                        if (ok) {
                            androidx.core.content.ContextCompat.getColor(context, R.color.app_green)
                        } else {
                            translucent(primaryTextColor(context), 0.3f)
                        },
                    )
                }
                layoutParams = LinearLayout.LayoutParams(dp(context, 8f), dp(context, 8f))
                    .apply { marginEnd = dp(context, 10f) }
            },
        )
        addView(
            TextView(context).apply {
                text = name
                setTextSize(TypedValue.COMPLEX_UNIT_PX, dimen(context, R.dimen.app_text_callout).toFloat())
                setTextColor(primaryTextColor(context))
                setPadding(0, 0, dp(context, 10f), 0)
            },
        )
        addView(
            TextView(context).apply {
                text = value
                setTextSize(TypedValue.COMPLEX_UNIT_PX, dimen(context, R.dimen.app_text_callout).toFloat())
                setTextColor(secondaryColor(context))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
    }

    fun spacer(context: Context, heightDp: Float): View = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(context, heightDp),
        )
    }

    /** 行间分隔线：1dp、主文字色 10%，左侧让过图标（Lyra 的 inset separator）。 */
    fun divider(context: Context): View = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(context, 1f),
        )
        setBackgroundColor(translucent(primaryTextColor(context), 0.07f))
    }

    // ---------------------------------------------------------------- 主题取色

    private fun primaryTextColor(context: Context): Int =
        attrColor(context, com.google.android.material.R.attr.colorOnSurface)

    private fun secondaryColor(context: Context): Int =
        attrColor(context, com.google.android.material.R.attr.colorOnSurfaceVariant)

    /** 把主题色压成淡色（铺在卡片底色上做填充，不用写死透明灰）。 */
    private fun translucent(color: Int, fraction: Float): Int =
        ColorUtils.setAlphaComponent(color, (fraction * 255).toInt().coerceIn(0, 255))

    private fun attrColor(context: Context, attr: Int): Int {
        val value = TypedValue()
        context.theme.resolveAttribute(attr, value, true)
        return if (value.resourceId != 0) {
            androidx.core.content.ContextCompat.getColor(context, value.resourceId)
        } else {
            value.data
        }
    }

    private fun dimen(context: Context, res: Int): Int = context.resources.getDimensionPixelSize(res)

    private fun dp(context: Context, value: Float): Int =
        (value * context.resources.displayMetrics.density).toInt()

    // ---------------------------------------------------------------- WindowInsets

    /**
     * 让根布局避开状态栏 / 挖孔。
     *
     * Android 15（targetSdk 35+）强制 edge-to-edge：不加这一步，标题会画到状态栏底下。
     *
     * 关键：设置页会**重建内容视图**（例如点「立即同步」后重新 render），
     * 新视图 padding 从 0 开始，而 WindowInsets 是**异步**重发的 ——
     * 中间那一瞬间标题就会跳到状态栏下面。所以这里缓存上次的 inset，重建时立刻套用。
     */
    @Volatile
    private var cachedTopInset = 0

    @Volatile
    private var cachedBottomInset = 0

    fun applySystemBarInset(view: View) {
        val originalTop = view.paddingTop
        val originalBottom = view.paddingBottom
        val extraTop = (8 * view.resources.displayMetrics.density).toInt()

        // 先用缓存值立即撑开，避免重建瞬间 padding 归零
        view.setPadding(
            view.paddingLeft,
            cachedTopInset + originalTop + extraTop,
            view.paddingRight,
            cachedBottomInset + originalBottom,
        )

        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(view) { target, insets ->
            val bars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            cachedTopInset = bars.top
            cachedBottomInset = bars.bottom
            target.setPadding(
                target.paddingLeft,
                bars.top + originalTop + extraTop,
                target.paddingRight,
                bars.bottom + originalBottom,
            )
            insets
        }
        androidx.core.view.ViewCompat.requestApplyInsets(view)
    }
}
