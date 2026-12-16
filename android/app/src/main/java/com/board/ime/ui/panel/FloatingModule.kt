package com.board.ime.ui.panel

/**
 * 「悬浮模块」皮肤的分离/融合几何与动画进度纯逻辑（JVM 单测覆盖）。
 *
 * 这是两个模块像水滴一样融合/分开，不是菜单展开：
 * 分离态：左侧圆形「更多」底座 + 间距 + 主条（候选/工具），两个独立模块；
 * 融合：两模块互相靠近收拢间距，中间长出液态桥颈（metaball 拉丝，
 * 颈部先细后宽），并拢成一条完整横向功能栏，功能图标随融合显露；
 * 分离：桥颈拉长变细断开，圆钮弹回左侧原位，两模块重新拉开间距。
 * 动画只驱动一个 progress（0=分离，1=融合），模块位置、桥颈粗细、
 * 图标显露全部由它派生，保证严格同步、反向续接无跳变。
 */
internal object FloatingModuleGeometry {

    /** 悬浮模块与面板边缘的内缩（dp），与胶囊条 8dp/5dp 内缩一致 */
    const val INSET_X_DP = 8f
    const val INSET_Y_DP = 5f

    /**
     * 悬浮模块皮肤的顶栏总高（dp）：比常规 56dp 降一档。
     * 圆钮与主条（候选/工具）同高 = 总高 − 上下内缩 = 38dp，
     * 两模块等高对齐，融合时无高度跳变。
     */
    const val PANEL_HEIGHT_DP = 48f
    const val MODULE_HEIGHT_DP = PANEL_HEIGHT_DP - 2f * INSET_Y_DP

    /** 分离态主条与圆形底座之间的明显间距（dp） */
    const val GAP_DP = 14f

    /** 分离⇄融合动画时长（ms）：280–350 区间内取 320 */
    const val DURATION_MS = 320L

    /** 靠近阶段占总进度：0..[APPROACH_END] 收拢间距+桥颈并拢 */
    const val APPROACH_END = 0.45f

    /**
     * 放松阶段起点：与靠近阶段尾段重叠。两段若首尾相接，smoothstep
     * 在接点两侧导数都为 0，模块会先停顿再重新启动（肉眼可见的卡顿）；
     * 重叠后速度连续过渡，并拢瞬间整条已经在回落。
     */
    const val RELAX_START = 0.34f

    /** 圆形底座直径（px）：与主条同高（面板高 − 上下内缩），融合时无高度跳变 */
    fun circleDiameterPx(panelHeightPx: Float, density: Float): Float =
        (panelHeightPx - 2f * INSET_Y_DP * density).coerceAtLeast(0f)

    /** 分离态圆形底座左缘（px，面板坐标）：贴面板左内缩，更多钮在最左不被遮挡 */
    fun circleLeftPx(widthPx: Float, panelHeightPx: Float, density: Float): Float =
        INSET_X_DP * density

    /** 分离态圆形底座右缘（px） */
    fun circleRightPx(widthPx: Float, panelHeightPx: Float, density: Float): Float =
        circleLeftPx(widthPx, panelHeightPx, density) +
            circleDiameterPx(panelHeightPx, density)

    /** 分离态主条左缘（px）：圆钮右缘再让出间距，候选/工具只在主条内 */
    fun mainBarLeftPx(widthPx: Float, panelHeightPx: Float, density: Float): Float =
        circleRightPx(widthPx, panelHeightPx, density) + GAP_DP * density

    /** 主条右缘（px）：贴面板右内缩 */
    fun mainBarRightPx(widthPx: Float, panelHeightPx: Float, density: Float): Float =
        widthPx - INSET_X_DP * density

    /**
     * 融合态工具滚动视口左缘（px）：整条表面虽已并拢到左内缩，
     * 左端仍是更多圆钮区，工具排布/横滚/显露位移都必须让出
     * 圆钮+间距，首个工具图标不得压到圆钮上（动画全程同理）。
     */
    fun toolViewportLeftPx(widthPx: Float, panelHeightPx: Float, density: Float): Float =
        mainBarLeftPx(widthPx, panelHeightPx, density)

    /**
     * 待机窄胶囊左缘（px）：无输入且未打开更多时，主条不展开满宽，
     * 只在右侧大致包裹工具（默认剪切板）+ 收起图标。工具越多胶囊越宽，
     * 但左缘不越过分离态主条左缘（不压圆钮/间距）；简洁/无工具时只包收起。
     * [hitPx] 为单个图标热区边长，[sidePaddingPx] 为胶囊内左右留白。
     */
    fun idleBarLeftPx(
        widthPx: Float,
        panelHeightPx: Float,
        density: Float,
        toolCount: Int,
        hitPx: Float,
        sidePaddingPx: Float,
        gapPx: Float,
    ): Float {
        if (!widthPx.isFinite() || widthPx <= 0f) return mainBarLeftPx(widthPx, panelHeightPx, density)
        val slots = toolCount.coerceAtLeast(0) + 1 // 工具 + 收起
        val capsuleWidth = 2f * sidePaddingPx.coerceAtLeast(0f) +
            slots * hitPx.coerceAtLeast(0f) +
            toolCount.coerceAtLeast(0) * gapPx.coerceAtLeast(0f)
        val left = mainBarRightPx(widthPx, panelHeightPx, density) - capsuleWidth
        return left.coerceAtLeast(mainBarLeftPx(widthPx, panelHeightPx, density))
    }

    /**
     * 分离态宿主（候选栏/工具箱）绘制主条左缘钳制：跨宿主续接
     * 起步左缘可落在满宽左缘左侧（融合中途转边），但分离画面
     * 主条不得压进圆钮+间距区，否则胶囊左缘与圆钮叠压双层。
     */
    fun separatedMainLeftPx(
        leftPx: Float, widthPx: Float, panelHeightPx: Float, density: Float,
    ): Float = if (leftPx.isFinite()) {
        maxOf(leftPx, mainBarLeftPx(widthPx, panelHeightPx, density))
    } else {
        mainBarLeftPx(widthPx, panelHeightPx, density)
    }

    /** 分离态主条是否处于待机窄胶囊（左缘明显右于满宽主条左缘） */
    fun isIdleNarrow(
        widthPx: Float, panelHeightPx: Float, density: Float, separatedMainLeftPx: Float,
    ): Boolean = separatedMainLeftPx.isFinite() &&
        separatedMainLeftPx > mainBarLeftPx(widthPx, panelHeightPx, density) + 1f

    /** 窄胶囊⇄候选栏宽动画时长（ms） */
    const val BAR_EXPAND_DURATION_MS = 340L

    /** 窄胶囊起步融合/分离时长（ms）：路程更长，略放宽保速度连续 */
    const val NARROW_FUSION_DURATION_MS = 360L

    /**
     * 窄胶囊⇄满宽主条左缘（px）：[expandProgress] 0=窄胶囊左缘，
     * 1=满宽主条左缘。缓动由动画器统一提供，这里线性插值保同步。
     */
    fun barLeftAtExpandPx(
        narrowLeftPx: Float, fullLeftPx: Float, expandProgress: Float,
    ): Float {
        val p = if (expandProgress.isFinite()) expandProgress.coerceIn(0f, 1f) else 1f
        if (!narrowLeftPx.isFinite() || !fullLeftPx.isFinite()) return fullLeftPx
        return narrowLeftPx + (fullLeftPx - narrowLeftPx) * p
    }

    /** 由当前主条左缘反推展开进度（动画中途反向续接用） */
    fun expandProgressForLeft(
        currentLeftPx: Float, narrowLeftPx: Float, fullLeftPx: Float,
    ): Float {
        if (!currentLeftPx.isFinite() || !narrowLeftPx.isFinite() ||
            !fullLeftPx.isFinite() || narrowLeftPx <= fullLeftPx + 1f
        ) return 1f
        return ((narrowLeftPx - currentLeftPx) / (narrowLeftPx - fullLeftPx))
            .coerceIn(0f, 1f)
    }

    private fun smoothstep(t: Float): Float {
        val x = if (t.isFinite()) t.coerceIn(0f, 1f) else 0f
        return x * x * (3f - 2f * x)
    }

    /** 靠近进度 0..1：两模块收拢间距（progress 0..[APPROACH_END]） */
    fun approachProgress(progress: Float): Float =
        smoothstep(progress / APPROACH_END)

    /** 放松进度 0..1：整条左缘回落到内缩位（与靠近尾段重叠，速度连续） */
    fun relaxProgress(progress: Float): Float =
        smoothstep((progress - RELAX_START) / (1f - RELAX_START))

    /**
     * 分离端点的「窄度」0..1：端点在满宽主条左缘时为 0（满宽轨迹），
     * 右移一个间距以上为 1（待机窄胶囊轨迹），中间连续过渡。
     * 端点混合（目标端点中途变化）时主条/圆钮轨迹随窄度连续变形，
     * 不在满宽/窄胶囊两套公式之间跳变。
     */
    fun narrowness(
        widthPx: Float,
        panelHeightPx: Float,
        density: Float,
        separatedMainLeftPx: Float,
    ): Float {
        if (!separatedMainLeftPx.isFinite() || !density.isFinite() || density <= 0f) {
            return 0f
        }
        val fullLeft = mainBarLeftPx(widthPx, panelHeightPx, density)
        return ((separatedMainLeftPx - fullLeft) / (GAP_DP * density))
            .coerceIn(0f, 1f)
    }

    /** 图标显露起点随窄度连续后移（窄胶囊先展开再显露图标） */
    fun revealStartFor(
        widthPx: Float,
        panelHeightPx: Float,
        density: Float,
        separatedMainLeftPx: Float,
    ): Float {
        val n = narrowness(widthPx, panelHeightPx, density, separatedMainLeftPx)
        return REVEAL_START + (NARROW_REVEAL_START - REVEAL_START) * n
    }

    /** 融合/分离时长随窄度连续放宽（窄起步路程更长） */
    fun fusionDurationMsFor(
        widthPx: Float,
        panelHeightPx: Float,
        density: Float,
        separatedMainLeftPx: Float,
    ): Long {
        val n = narrowness(widthPx, panelHeightPx, density, separatedMainLeftPx)
        return (DURATION_MS + (NARROW_FUSION_DURATION_MS - DURATION_MS) * n).toLong()
    }

    /**
     * 圆钮向主条靠近的位移（px）：靠近阶段右移吃掉 65% 间距，
     * 放松阶段随整条落位回落到 0；分离时反向——先被桥颈拉住右移，
     * 桥断后弹回 0。主条吃掉其余 35%，两模块是互相靠近。
     */
    fun circleShiftPx(progress: Float, density: Float): Float =
        GAP_DP * density * CIRCLE_SHARE *
            approachProgress(progress) * (1f - relaxProgress(progress))

    /**
     * 圆钮位移（分离端点可为待机窄胶囊）：
     * - progress=0 时恒为 0，任何端点下圆钮都与待机画面严格对齐，
     *   不因胶囊离得近就先跳一截（旧式 proximity 在 p=0 已有位移）；
     * - 窄胶囊还远在右侧时圆钮不动，等主条左缘展开到接近圆钮
     *   （间距进入两倍间距内）才被桥颈拉住右移，峰值小于满宽版
     *   （主条终点已贴到圆钮右缘，圆钮不必再吃掉大半间距）；
     * - 放松回落推迟到并拢之后（[NARROW_RELAX_START] 起），
     *   并拢瞬间圆钮仍被拉住、实际间距 ≤1dp，不再像旧式那样
     *   放松提前把圆钮拽回、留着 7dp 多的间距硬切单表面（0.80 pop）；
     * - 满宽与窄版按 [narrowness] 连续混合，端点混合时位移连续。
     */
    fun circleShiftPx(
        progress: Float,
        widthPx: Float,
        panelHeightPx: Float,
        density: Float,
        separatedMainLeftPx: Float,
    ): Float {
        val fullShift = circleShiftPx(progress, density)
        if (!separatedMainLeftPx.isFinite() || !density.isFinite() || density <= 0f) {
            return fullShift
        }
        val n = narrowness(widthPx, panelHeightPx, density, separatedMainLeftPx)
        if (n <= 0f) return fullShift
        val p = if (progress.isFinite()) progress.coerceIn(0f, 1f) else 0f
        val baseMainLeft = baseMainLeftAtPx(
            widthPx, panelHeightPx, density, p, separatedMainLeftPx,
        )
        val gapBeforeShift = baseMainLeft -
            circleRightPx(widthPx, panelHeightPx, density)
        val proximity = smoothstep(1f - gapBeforeShift / (2f * GAP_DP * density))
        // 起步门控：p=0 位移恒 0，胶囊展开途中圆钮才逐渐被拉住
        val gate = smoothstep(p / NARROW_SHIFT_GATE_END)
        val relax = smoothstep(
            (p - NARROW_RELAX_START) / (1f - NARROW_RELAX_START),
        )
        val narrowShift = GAP_DP * density * NARROW_CIRCLE_SHARE *
            proximity * gate * (1f - relax)
        return fullShift + (narrowShift - fullShift) * n
    }

    /** 动画中圆钮左缘（px） */
    fun circleLeftAtPx(
        widthPx: Float, panelHeightPx: Float, density: Float, progress: Float,
    ): Float = circleLeftPx(widthPx, panelHeightPx, density) +
        circleShiftPx(progress, density)

    fun circleLeftAtPx(
        widthPx: Float,
        panelHeightPx: Float,
        density: Float,
        progress: Float,
        separatedMainLeftPx: Float,
    ): Float = circleLeftPx(widthPx, panelHeightPx, density) +
        circleShiftPx(progress, widthPx, panelHeightPx, density, separatedMainLeftPx)

    /** 并拢点主条左缘：满宽主条左移吃掉 35% 间距后与圆钮相接处 */
    fun mergeMainLeftPx(widthPx: Float, panelHeightPx: Float, density: Float): Float =
        mainBarLeftPx(widthPx, panelHeightPx, density) -
            GAP_DP * density * (1f - CIRCLE_SHARE)

    /** 动画中主条左缘（px）：靠近阶段左移吃掉 35% 间距与圆钮相接 */
    fun mainLeftAtPx(
        widthPx: Float, panelHeightPx: Float, density: Float, progress: Float,
    ): Float = mainBarLeftPx(widthPx, panelHeightPx, density) -
        GAP_DP * density * (1f - CIRCLE_SHARE) * approachProgress(progress)

    /** 主条展开完成进度（满宽 [APPROACH_END] 与窄版之间按窄度混合） */
    private fun expandEndFor(narrowness: Float): Float =
        APPROACH_END + (NARROW_EXPAND_END - APPROACH_END) * narrowness

    /**
     * 主条左缘基础轨迹（px）：分离端点向并拢终点展开。
     * 并拢终点随窄度从满宽并拢点（主条只吃 35% 间距、圆钮吃 65%）
     * 连续移到圆钮右缘（窄胶囊展开路程长，主条一路贴到圆钮）；
     * 展开完成进度同样随窄度从 [APPROACH_END] 推迟到
     * [NARROW_EXPAND_END]。端点在满宽左缘时与满宽公式严格一致，
     * 端点左于满宽（融合中途转边的主条左缘）时从该位置连续出发。
     */
    private fun baseMainLeftAtPx(
        widthPx: Float,
        panelHeightPx: Float,
        density: Float,
        progress: Float,
        separatedMainLeftPx: Float,
    ): Float {
        val fullLeft = mainBarLeftPx(widthPx, panelHeightPx, density)
        val separated = if (separatedMainLeftPx.isFinite()) {
            separatedMainLeftPx
        } else {
            fullLeft
        }
        val p = if (progress.isFinite()) progress.coerceIn(0f, 1f) else 0f
        val n = narrowness(widthPx, panelHeightPx, density, separated)
        val expand = smoothstep(p / expandEndFor(n))
        val mergeLeft = mergeMainLeftPx(widthPx, panelHeightPx, density) +
            (circleRightPx(widthPx, panelHeightPx, density) -
                mergeMainLeftPx(widthPx, panelHeightPx, density)) * n
        return separated + (mergeLeft - separated) * expand
    }

    /**
     * 动画中主条左缘（px，分离态左缘可为待机窄胶囊）：
     * 窄胶囊先向左展开贴到圆钮（进度 0..[NARROW_EXPAND_END]，
     * smoothstep 起止速度为 0），桥颈随实际间距收拢变宽；
     * 展开完成后主条左缘贴住圆钮右缘（间距 ≤1dp）随圆钮放松
     * 一起回落——中间窄度下并拢终点本在圆钮右缘右侧，若不贴住，
     * 圆钮放松回落会把已并拢的间距重新拉开、单表面中途裂回两模块。
     * 分离时反向：先贴住、桥颈拉细，再收窄回右侧。
     */
    fun mainLeftAtPx(
        widthPx: Float,
        panelHeightPx: Float,
        density: Float,
        progress: Float,
        separatedMainLeftPx: Float,
    ): Float {
        val base = baseMainLeftAtPx(
            widthPx, panelHeightPx, density, progress, separatedMainLeftPx,
        )
        val p = if (progress.isFinite()) progress.coerceIn(0f, 1f) else 0f
        val n = narrowness(widthPx, panelHeightPx, density, separatedMainLeftPx)
        if (p < expandEndFor(n)) return base
        val stickCap = circleRightPx(widthPx, panelHeightPx, density) +
            circleShiftPx(progress, widthPx, panelHeightPx, density, separatedMainLeftPx) +
            density // 贴住时保留至多 1dp 间距，桥颈已近全高
        return minOf(base, stickCap)
    }

    /** 窄胶囊展开完成进度：之后主条贴住圆钮、整条放松 */
    const val NARROW_EXPAND_END = 0.78f

    /**
     * 窄胶囊至迟并拢的进度（名义值）：实际并拢由 [isMerged] 按
     * 实际间距 ≤1dp 且桥颈近全高判定，通常早于此值；不再以固定
     * 进度硬切单表面（旧 0.80 时实际间距还有约 7.7dp，切过去就是 pop）。
     */
    const val NARROW_MERGED_AT = 0.80f

    /** 窄版圆钮位移起步门控完成进度（p=0 位移恒 0） */
    private const val NARROW_SHIFT_GATE_END = 0.35f

    /** 窄版圆钮放松起点：并拢之后才回落，不提前拉开间距 */
    private const val NARROW_RELAX_START = 0.68f

    /** 窄版圆钮被桥颈拉住的位移份额（主条终点已贴圆钮，份额小于满宽版） */
    private const val NARROW_CIRCLE_SHARE = 0.45f

    /** 两模块当前间距（px）：分离态 [GAP_DP]，并拢后 0 */
    fun gapPx(progress: Float, density: Float): Float =
        GAP_DP * density * (1f - approachProgress(progress))

    /** 两模块当前实际间距（px，含窄胶囊展开路程） */
    fun gapPx(
        progress: Float,
        widthPx: Float,
        panelHeightPx: Float,
        density: Float,
        separatedMainLeftPx: Float,
    ): Float {
        val mainLeft = mainLeftAtPx(
            widthPx, panelHeightPx, density, progress, separatedMainLeftPx,
        )
        val circleRight = circleLeftAtPx(
            widthPx, panelHeightPx, density, progress, separatedMainLeftPx,
        ) + circleDiameterPx(panelHeightPx, density)
        return (mainLeft - circleRight).coerceAtLeast(0f)
    }

    /** 是否已并拢成一条（桥颈完全并入整条表面） */
    fun isMerged(progress: Float): Boolean =
        progress.isFinite() && progress >= APPROACH_END

    fun isMerged(
        progress: Float,
        widthPx: Float,
        panelHeightPx: Float,
        density: Float,
        separatedMainLeftPx: Float,
    ): Boolean {
        if (!progress.isFinite()) return false
        // 按实际间距判定，不看固定进度——间距 ≤1dp 且桥颈近全高
        // （≥90% 表面半高）时两模块并集与单表面几乎重合，切换才
        // 无 pop；展开完成后主条贴住圆钮，判定不会中途翻回。
        val mainLeft = mainLeftAtPx(
            widthPx, panelHeightPx, density, progress, separatedMainLeftPx,
        )
        val circleRight = circleLeftAtPx(
            widthPx, panelHeightPx, density, progress, separatedMainLeftPx,
        ) + circleDiameterPx(panelHeightPx, density)
        return isMergedGap(mainLeft - circleRight, panelHeightPx, density)
    }

    /** 实际间距是否已并拢：≤1dp 且桥颈近全高（端点混合的偏移位置同样适用） */
    fun isMergedGap(gapPx: Float, panelHeightPx: Float, density: Float): Boolean {
        if (!gapPx.isFinite() || gapPx > density) return false
        val faceHalf = circleDiameterPx(panelHeightPx, density) / 2f
        if (faceHalf <= 0f) return true
        val neckHalf = bridgeNeckHalfPx(faceHalf, gapPx.coerceAtLeast(0f), density)
        return neckHalf >= faceHalf * MERGED_NECK_RATIO
    }

    /**
     * 端点混合的偏移剩余比例：打断点为 1、目标进度为 0，
     * smoothstep 使偏移在起止两端速度都为 0，位置与速度都连续。
     */
    fun blendRemaining(progress: Float, startProgress: Float, targetProgress: Float): Float {
        val span = startProgress - targetProgress
        if (!progress.isFinite() || span == 0f) return 0f
        return smoothstep((progress - targetProgress) / span)
    }

    /** 并拢判定要求桥颈达到的表面半高比例（近全高） */
    private const val MERGED_NECK_RATIO = 0.90f

    /** 并拢后整条表面左缘（px）：放松阶段从并拢点回落到左内缩 */
    fun mergedLeftPx(progress: Float, density: Float): Float =
        INSET_X_DP * density + circleShiftPx(progress, density)

    /**
     * 并拢后整条表面左缘（px，分离端点可为窄胶囊）：与圆钮同一位移，
     * 整条左缘就是圆钮左缘，切换单表面时左缘不跳。旧式窄版误用
     * 满宽位移，与圆钮实际位置差一截，是 0.80 pop 的一部分。
     */
    fun mergedLeftPx(
        progress: Float,
        widthPx: Float,
        panelHeightPx: Float,
        density: Float,
        separatedMainLeftPx: Float,
    ): Float = INSET_X_DP * density + circleShiftPx(
        progress, widthPx, panelHeightPx, density, separatedMainLeftPx,
    )

    /**
     * 液态桥颈半高（px）：靠近时桥颈由细拉丝变宽并入整条；
     * 分离时反向拉长变细，approach 跌破 [BRIDGE_BREAK] 桥颈断开（0）。
     * [faceHalfPx] 为表面半高，颈部最宽不超过表面。
     */
    fun bridgeNeckHalfPx(progress: Float, faceHalfPx: Float): Float {
        val approach = approachProgress(progress)
        if (approach <= BRIDGE_BREAK || !faceHalfPx.isFinite() || faceHalfPx <= 0f) {
            return 0f
        }
        val t = ((approach - BRIDGE_BREAK) / (1f - BRIDGE_BREAK)).coerceIn(0f, 1f)
        // 先细后宽且在断开点连续归零：旧式 0.16 起跳会在桥颈出现/断开
        // 瞬间跳出一截细颈（pop）；t^1.5 在 t=0 处值为 0、导数也为 0，
        // 拉丝阶段保持收窄、临并拢才快速变宽，形态连续
        val factor = t * kotlin.math.sqrt(t) * (1.2f - 0.2f * t)
        return faceHalfPx * factor.coerceIn(0f, 1f)
    }

    /**
     * 桥颈半高（按实际间距）：胶囊还远时无桥，左缘进入
     * [BRIDGE_MAX_GAP_DP] 内才拉丝，间距归零时颈部并入整条。
     * 窄胶囊展开途中不会对着空气拉一根长桥。
     */
    fun bridgeNeckHalfPx(
        faceHalfPx: Float, gapPx: Float, density: Float,
    ): Float {
        if (!faceHalfPx.isFinite() || faceHalfPx <= 0f || !gapPx.isFinite()) return 0f
        val maxGap = BRIDGE_MAX_GAP_DP * density
        if (gapPx >= maxGap) return 0f
        val t = (1f - gapPx.coerceAtLeast(0f) / maxGap).coerceIn(0f, 1f)
        val factor = t * kotlin.math.sqrt(t) * (1.2f - 0.2f * t)
        return faceHalfPx * factor.coerceIn(0f, 1f)
    }

    private const val CIRCLE_SHARE = 0.65f
    private const val BRIDGE_BREAK = 0.08f
    private const val BRIDGE_MAX_GAP_DP = 22f

    /**
     * 第 [index] 个功能图标的显露进度（0..1）：图标随融合显露——
     * 靠近阶段末尾开始、放松阶段完成，离圆钮越近（越靠左）越先显露，
     * 依次向右错峰；分离时反向先隐。每个图标占显露区间的 [ITEM_SPAN]。
     */
    fun itemProgress(progress: Float, index: Int, count: Int): Float =
        itemProgress(progress, index, count, REVEAL_START)

    /**
     * 图标显露（可指定显露起点）：窄胶囊起步时胶囊先展开、桥接，
     * 图标延后到 [NARROW_REVEAL_START] 才浮现，不在窄胶囊里挤成一团。
     */
    fun itemProgress(
        progress: Float, index: Int, count: Int, revealStart: Float,
    ): Float {
        val p = if (progress.isFinite()) progress.coerceIn(0f, 1f) else 0f
        val start = revealStart.coerceIn(0f, 0.9f)
        val reveal = ((p - start) / (1f - start)).coerceIn(0f, 1f)
        if (count <= 1) return smoothstep(reveal)
        val delay = index.coerceAtLeast(0).toFloat() / count * (1f - ITEM_SPAN)
        // smoothstep 让每个图标显露的起止速度都为 0，与模块运动同曲线族，
        // 不再靠 View 层二次缓动（双重缓动会让尾段拖沓）
        return smoothstep(((reveal - delay) / ITEM_SPAN).coerceIn(0f, 1f))
    }

    private const val REVEAL_START = 0.30f
    const val NARROW_REVEAL_START = 0.55f

    /** 单个图标显露占显露区间的比例：越大越柔和、错峰越不明显 */
    private const val ITEM_SPAN = 0.55f
}
