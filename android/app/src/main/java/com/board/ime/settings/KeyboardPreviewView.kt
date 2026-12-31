package com.board.ime.settings

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.board.ime.engine.Candidate
import com.board.ime.engine.InputMode
import com.board.ime.keyboard.KeyboardLayoutCalculator
import com.board.ime.keyboard.KeyboardLayoutMetrics
import com.board.ime.keyboard.KeyboardLayouts
import com.board.ime.ui.KeyboardTheme
import com.board.ime.ui.KeyboardTrayDrawable
import com.board.ime.ui.KeyboardTrayOverlayDrawable
import com.board.ime.ui.KeyboardView
import com.board.ime.ui.panel.CandidateBar
import com.board.ime.ui.panel.ToolId
import com.board.ime.ui.panel.ToolbarView
import kotlin.math.roundToInt

/**
 * 设置页底部的键盘实时预览。
 *
 * 结构与真实键盘一致：顶部面板（工具栏 / 候选栏二选一）→ 字母键盘，
 * 用的是真实的 [ToolbarView] / [CandidateBar]。
 * 所有颜色、圆角、字号、键高 / 间距调整都会立刻反映到这里。
 * 预览容器只包裹键盘本体高度，不在键盘上方留空带。
 *
 * 尺寸走与输入法服务**同一条计算链路**（[KeyboardLayoutCalculator]）：
 * 竖屏预览按真实屏幕宽度 1:1 渲染，键高、底部留白、功能键宽度都与真键盘相同，
 * 不是缩小后的小卡片。横屏 / 悬浮作用域超出竖屏宽度时才按比例缩小塞进设置页。
 *
 */
class KeyboardPreviewView(context: Context) : FrameLayout(context) {

    /** 键盘内容本体（顶部面板 + 分隔线 + 字母键盘）；托盘外不画背板，透明透出设置页背景 */
    private val content = LinearLayout(context)
    private val panelHost = FrameLayout(context)
    private val toolbar = ToolbarView(context)
    private val candidateBar = CandidateBar(context)
    private val divider = View(context)
    private val keyboard = KeyboardView(context)

    /** true = 显示候选栏；false = 显示待机工具栏（真实键盘默认状态） */
    private var showCandidates = false

    /** 预览层下标：字母 / 123 横排 / #+= / 九键 / 数字盘，点按预览键盘区域循环切换（真实布局，非静态图） */
    private var previewLayerIndex = 0

    private val previewLayers: List<Pair<com.board.ime.keyboard.KeyboardLayout, InputMode>>
        get() = listOf(
            com.board.ime.keyboard.KeyboardLayouts.letters to InputMode.CHINESE,
            com.board.ime.keyboard.KeyboardLayouts.numbersRow(chinese = false) to InputMode.NUMBER,
            com.board.ime.keyboard.KeyboardLayouts.symbolsMore to InputMode.SYMBOL,
            com.board.ime.keyboard.KeyboardLayouts.t9 to InputMode.CHINESE,
            com.board.ime.keyboard.KeyboardLayouts.numericPad to InputMode.NUMBER_PAD,
        )

    /** 切换到下一层预览（设置页点按预览时调用） */
    fun cyclePreviewLayer() {
        previewLayerIndex = (previewLayerIndex + 1) % previewLayers.size
        val (layout, mode) = previewLayers[previewLayerIndex]
        keyboard.keyboardLayout = layout
        keyboard.keyboardMode = mode
        keyboard.requestLayout()
        keyboard.invalidate()
    }

    /** 预览候选是否带英文释义（跟随设置页开关） */
    private var sampleGloss = false

    /** 工具栏图标：跟随用户真实的自定义工具栏 */
    private var tools: List<ToolId> = SAMPLE_TOOLS

    /** 是否已经应用过主题（未应用时不能直接 render，候选栏内部还是默认主题） */
    private var themed = false

    init {
        keyboard.keyboardLayout = KeyboardLayouts.letters
        keyboard.keyboardMode = InputMode.CHINESE
        // 真实键盘待机时 Shift 不高亮，预览也不高亮，避免「预览里有、真键盘没有」
        keyboard.setShiftState(false, false)
        // 预览不参与输入，也不拦截触摸：让手势交给外层设置页 ScrollView 滚动
        keyboard.touchEnabled = false
        // 点按预览（键盘区域）循环切换层：字母 / 123 / #+= / 九键 / 数字盘
        isClickable = true
        setOnClickListener { cyclePreviewLayer() }

        content.orientation = LinearLayout.VERTICAL
        // 子 View 的背景是不透明矩形，不裁剪的话外层圆角会被完全盖住，「键盘圆角」拖了没反应
        content.clipToOutline = true

        panelHost.addView(toolbar, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        panelHost.addView(candidateBar, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        // 透明覆盖层：点一下切换工具栏 / 候选栏，预览本身不参与真实输入
        panelHost.addView(
            View(context).apply {
                isClickable = true
                setOnClickListener {
                    showCandidates = !showCandidates
                    applyPanelState()
                }
            },
            FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )

        content.addView(panelHost, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(34f)))
        // 预览与真键盘一致：面板与键盘之间无分界线
        content.addView(divider, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0))
        content.addView(keyboard, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        // 只加键盘本体，不垫背景层：托盘圆角外透明，与设置页背景一致
        // 键盘本体贴底：预览容器可能高于键盘，键盘钉在底部（调高度时底部固定、向上生长）
        addView(
            content,
            FrameLayout.LayoutParams(
                LayoutParams.MATCH_PARENT,
                LayoutParams.WRAP_CONTENT,
                android.view.Gravity.BOTTOM,
            ),
        )
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // outline 依赖实际宽高，尺寸变化后要重算，否则裁剪圆角还是旧的
        content.invalidateOutline()
    }

    /**
     * 预览容器高度 = 键盘本体高度，不额外撑高，
     * 否则键盘贴底后上方多出一块空白深色带。
     */
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val contentHeightSpec = android.view.View.MeasureSpec.makeMeasureSpec(
            android.view.View.MeasureSpec.getSize(heightMeasureSpec),
            android.view.View.MeasureSpec.UNSPECIFIED,
        )
        measureChildWithMargins(content, widthMeasureSpec, 0, contentHeightSpec, 0)
        val contentHeight = content.measuredHeight
        val width = resolveSize(suggestedMinimumWidth, widthMeasureSpec)
        setMeasuredDimension(width, contentHeight)
    }

    fun applyTheme(
        theme: KeyboardTheme,
        geometry: KeyboardGeometry = KeyboardGeometry.DEFAULT,
        appearance: AppearanceConfig = AppearanceConfig.DEFAULT,
        floating: Boolean = false,
        keyboardLift: Boolean = true,
        screenWidthPx: Int = resources.displayMetrics.widthPixels,
        screenHeightPx: Int = resources.displayMetrics.heightPixels,
        minimal: Boolean = false,
    ) {
        val radius = theme.trayRadiusPx
        if (floating) {
            // 悬浮键盘：四角都圆（与 BoardInputMethodService.floatingCard 一致）
            content.background = KeyboardTrayDrawable(
                surfaceColor = theme.keyboardBackground,
                isDark = theme.isDark,
                radiusPx = radius,
                density = resources.displayMetrics.density,
                docked = false,
                topInsetPx = if (theme.floatingModule) theme.topPanelHeight.toFloat() else 0f,
            )
            content.foreground = KeyboardTrayOverlayDrawable(
                surfaceColor = theme.keyboardBackground,
                isDark = theme.isDark,
                radiusPx = radius,
                density = resources.displayMetrics.density,
                docked = false,
                topInsetPx = if (theme.floatingModule) theme.topPanelHeight.toFloat() else 0f,
            )
            content.outlineProvider = ViewOutlineProvider.BACKGROUND
        } else {
            // 停靠键盘：只圆上面两角，下面贴边直角（与真实键盘的模拟方式一致）
            content.background = KeyboardTrayDrawable(
                surfaceColor = theme.keyboardBackground,
                isDark = theme.isDark,
                radiusPx = radius,
                density = resources.displayMetrics.density,
                docked = true,
                topInsetPx = if (theme.floatingModule) theme.topPanelHeight.toFloat() else 0f,
            )
            content.foreground = KeyboardTrayOverlayDrawable(
                surfaceColor = theme.keyboardBackground,
                isDark = theme.isDark,
                radiusPx = radius,
                density = resources.displayMetrics.density,
                docked = true,
                topInsetPx = if (theme.floatingModule) theme.topPanelHeight.toFloat() else 0f,
            )
            content.outlineProvider = object : ViewOutlineProvider() {
                private val path = android.graphics.Path()
                override fun getOutline(v: View, outline: android.graphics.Outline) {
                    val r = radius.coerceAtMost(minOf(v.width, v.height) / 2f)
                    path.reset()
                    path.addRoundRect(
                        0f, 0f, v.width.toFloat(), v.height.toFloat(),
                        floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f),
                        android.graphics.Path.Direction.CW,
                    )
                    outline.setConvexPath(path)
                }
            }
        }
        content.clipToOutline = !theme.floatingModule
        // 换了背景 drawable 后必须重新计算 outline，否则 clipToOutline 还用旧圆角
        content.invalidateOutline()

        val panelParams = panelHost.layoutParams as LinearLayout.LayoutParams
        panelParams.height = theme.topPanelHeight
        panelHost.layoutParams = panelParams
        val dividerParams = divider.layoutParams as LinearLayout.LayoutParams
        dividerParams.height = 0
        divider.layoutParams = dividerParams

        toolbar.setMinimal(minimal)
        candidateBar.setMinimal(minimal)
        keyboard.minimalMode = minimal
        toolbar.applyTheme(theme)
        toolbar.setTools(tools)
        candidateBar.applyTheme(theme)
        candidateBar.render(sampleCandidates(), InputMode.CHINESE, "ni hao", null)

        keyboard.applyTheme(theme)
        keyboard.applyMetrics(metricsFor(geometry, appearance, floating, keyboardLift, screenWidthPx, screenHeightPx, theme))

        themed = true
        applyPanelState()
        requestLayout()
        invalidate()
    }

    /** 工具栏图标与真实键盘保持一致（读取用户自己的工具栏配置） */
    fun setTools(tools: List<ToolId>) {
        if (this.tools == tools) return
        this.tools = tools
        if (!themed) return
        toolbar.setTools(tools)
    }

    /** 切到候选栏（调整候选字号 / 释义 / 颜色时让预览直接展示对应状态） */
    fun showCandidates(show: Boolean) {
        if (showCandidates == show) return
        showCandidates = show
        applyPanelState()
    }

    /** 候选英文释义开关：预览里的示例候选跟着变（对应真实候选栏的两行模式） */
    fun setSampleEnglishGloss(enabled: Boolean) {
        if (sampleGloss == enabled) return
        sampleGloss = enabled
        if (!themed) return
        candidateBar.render(sampleCandidates(), InputMode.CHINESE, "ni hao", null)
    }

    private fun sampleCandidates(): List<Candidate> = listOf(
        Candidate("你好", englishGloss = if (sampleGloss) "hello" else null),
        Candidate("尼好"),
        Candidate("拟好", englishGloss = if (sampleGloss) "fit" else null),
        Candidate("你号"),
        Candidate("尼"),
        Candidate("泥"),
    )

    private fun applyPanelState() {
        toolbar.visibility = if (showCandidates) GONE else VISIBLE
        candidateBar.visibility = if (showCandidates) VISIBLE else GONE
    }

    /**
     * 与 [com.board.ime.ime.BoardInputMethodService.applyLayoutMetrics] 完全同一条链路：
     * 设计基准 → 几何参数 → 屏幕约束，算出键高 / 留白 / 间距 / 圆角。
     * 这样预览里的底部留白、行距、功能键宽度和真键盘一致，不是另算一套。
     */
    private fun metricsFor(
        geometry: KeyboardGeometry,
        appearance: AppearanceConfig,
        floating: Boolean,
        keyboardLift: Boolean,
        screenWidthPx: Int,
        screenHeightPx: Int,
        theme: KeyboardTheme? = null,
    ): KeyboardLayoutMetrics {
        val density = resources.displayMetrics.density
        val resolved = KeyboardLayoutCalculator.metrics(
            config = KeyboardLayoutCalculator.configFor(context, floating, geometry, keyboardLift),
            screenWidthPx = screenWidthPx,
            screenHeightPx = screenHeightPx,
            density = density,
            rowCount = keyboard.keyboardLayout.rowCount,
        )
        val keyRadiusPx = appearance.radii[AppearanceRadius.KEY]?.let { radiusDp ->
            radiusDp.coerceIn(AppearanceRadius.KEY.minDp, AppearanceRadius.KEY.maxDp) * density
        } ?: theme?.paletteKeyCornerRadiusPx?.takeIf { !geometry.hasCustomRadius }
        return if (keyRadiusPx != null) resolved.copy(cornerRadiusPx = keyRadiusPx) else resolved
    }

    private fun dp(value: Float): Int = (value * resources.displayMetrics.density).roundToInt()

    companion object {
        /** 兜底工具栏：只在调用方没注入真实工具栏配置时使用 */
        private val SAMPLE_TOOLS = listOf(ToolId.SWITCH_KEYBOARD, ToolId.EMOJI, ToolId.CLIPBOARD, ToolId.VOICE, ToolId.TRANSLATE)

        /**
         * 生成缩小密度的 Context：dpi 乘以 [scale]，dp / sp 资源全部等比缩小。
         *
         * 只有横屏 / 悬浮这类「真实宽度超过竖屏」的预览才需要；竖屏预览直接用原 Context，
         * 1:1 渲染。不能只缩放几个尺寸字段——候选栏私有尺寸、文字测量、圆角都依赖 density。
         */
        fun scaledContext(base: Context, scale: Float): Context {
            val config = android.content.res.Configuration(base.resources.configuration)
            val metrics = base.resources.displayMetrics
            config.densityDpi = (metrics.densityDpi * scale).roundToInt()
            return base.createConfigurationContext(config)
        }
    }
}

