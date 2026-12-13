package com.board.ime.keyboard

/**
 * 键盘布局集合（对齐微信输入法的分层键盘）。
 *
 * 分层：
 * - [letters]       字母层（英文 / 中文共用）
 * - [numbersRow]    手动 123 进入的 iOS 横排数字层（中英两套行2/行3标点）
 * - [numericPad]    九宫格数字盘：仅数字 / 电话输入框自动弹出
 * - [symbolsAscii] / [symbolsCjk]  符号层（微信「符号」第一页）
 * - [symbolsMore]   符号层第二页（中文标点 / 箭头 / 常用图形）
 * - [symbolsExtra]  符号层第三页（货币 / 数学 / 其它）
 *
 * 符号页的翻页键都显示「符号」：第一页 → 第二页 → 第三页 → 第一页。
 *
 * 所有布局都是 4 行，切换面板时键盘高度不变；每行严格等于 10 个宽度单位，
 * 因此布局天然自适应屏幕宽度。布局只是“键位表”，具体显示哪一层由 `InputController` 决定。
 */
object KeyboardLayouts {

    private const val ROW_UNITS = 10f

    /**
     * 数字层左右两列比中间数字列略窄（参考图中 93 : 108）。
     * 中间三列均分剩余宽度。
     */
    private const val PAD_SIDE_UNIT = 1.8f
    private const val PAD_DIGIT_UNIT = (ROW_UNITS - PAD_SIDE_UNIT * 2f) / 3f

    /** 数字层左侧 @ % ？ 三键合并块编号 */
    private const val NUM_PAD_STACK = 1

    /** 第二行字母键的标点副标签（a→， s→。 … l→）），中文全角，按住上滑输入 */
    private val SECOND_ROW_PUNCT = listOf("，", "。", "？", "！", "、", "；", "：", "（", "）")

    /** 全角标点 → 半角（英文模式下副标签的显示与上屏用；、 对应 /） */
    val HALF_WIDTH_PUNCT: Map<Char, Char> = mapOf(
        '，' to ',', '。' to '.', '？' to '?', '！' to '!', '、' to '/',
        '；' to ';', '：' to ':', '（' to '(', '）' to ')',
    )

    /** 符号键（普通 1 单位） */
    private fun s(text: String): KeySpec = KeySpec(KeyType.SYMBOL, text = text)

    // ------------------------------------------------------------ 字母层（微信）

    val letters: KeyboardLayout = KeyboardLayout(
        listOf(
            // 第一行带数字副标签：q→1 … p→0，画在键面右上角小字；
            // 按住上滑即输入该数字（点按 / 长按行为不变）。
            KeyRow(
                keys = "qwertyuiop".mapIndexed { index, ch ->
                    KeySpec(
                        KeyType.CHARACTER,
                        text = ch.toString(),
                        subLabel = ((index + 1) % 10).toString(),
                    )
                },
            ),
            // 第二行带标点副标签：a→， … l→），画在键面右上角小字，按住上滑输入；
            // 英文模式下显示与上屏自动换半角（, . ? ! / ; : ( )）
            KeyRow(
                keys = "asdfghjkl".mapIndexed { index, ch ->
                    KeySpec(
                        KeyType.CHARACTER,
                        text = ch.toString(),
                        subLabel = SECOND_ROW_PUNCT[index],
                    )
                },
                leadingPadUnits = 0.5f,
                trailingPadUnits = 0.5f,
            ),
            KeyRow(
                keys = buildList {
                    add(KeySpec(KeyType.SHIFT, units = 1.5f))
                    "zxcvbnm".forEach { add(KeySpec(KeyType.CHARACTER, text = it.toString())) }
                    add(KeySpec(KeyType.BACKSPACE, units = 1.5f))
                },
            ),
            // 底行：123 · 符号 · 空格 · 中/EN · 搜索
            // 空格左边不放撇号键（英文撇号走 123 层 / 符号层，缩略词候选也能补），
            // 腾出的宽度全给空格，整行仍为 10 单位不变。
            KeyRow(
                keys = listOf(
                    KeySpec(KeyType.TO_NUMBERS, label = "123", units = 1.15f),
                    KeySpec(KeyType.TO_SYMBOLS, label = "符号", units = 1.4f),
                    KeySpec(KeyType.SPACE, units = 4.65f),
                    KeySpec(KeyType.LANGUAGE, units = 1.4f),
                    KeySpec(KeyType.ENTER, units = 1.4f),
                ),
            ),
        ),
    )

    // ------------------------------------------------------------ 数字层（九宫格小键盘）

    private fun padKey(text: String): KeySpec = KeySpec(KeyType.CHARACTER, text = text, units = PAD_DIGIT_UNIT)

    /** 左侧竖条上的符号键（同一 [NUM_PAD_STACK] 合并成一块，中间只有细分隔线） */
    private fun padSide(text: String): KeySpec =
        KeySpec(KeyType.SYMBOL, text = text, units = PAD_SIDE_UNIT, stackId = NUM_PAD_STACK)

    /** 右列等未合并的普通符号键 */
    private fun padSym(text: String): KeySpec = KeySpec(KeyType.SYMBOL, text = text, units = PAD_SIDE_UNIT)

    /**
     * 数字层：九宫格数字小键盘。
     *
     * 左列 - * #（负号/电话键）、中间 1-9、右列 ⌫ / 空格 / +，底部 ← 符号 0 . , 搜索。
     * 参考图左列是 @ % - + 四个小格；按需求这里左列只保留
     * @ % ？三个键（+ 仍在右列第三行，不放进左列）。
     */
    val numericPad: KeyboardLayout = KeyboardLayout(
        listOf(
            KeyRow(
                keys = listOf(
                    padSide("-"), padKey("1"), padKey("2"), padKey("3"),
                    KeySpec(KeyType.BACKSPACE, units = PAD_SIDE_UNIT),
                ),
            ),
            KeyRow(
                keys = listOf(
                    padSide("*"), padKey("4"), padKey("5"), padKey("6"),
                    KeySpec(KeyType.SPACE, units = PAD_SIDE_UNIT),
                ),
            ),
            KeyRow(
                keys = listOf(
                    padSide("#"),
                    padKey("7"), padKey("8"), padKey("9"), padSym("+"),
                ),
            ),
            KeyRow(
                keys = listOf(
                    KeySpec(KeyType.TO_LETTERS, label = "←", units = PAD_SIDE_UNIT),
                    KeySpec(KeyType.TO_SYMBOLS, label = "符号", units = PAD_SIDE_UNIT),
                    KeySpec(KeyType.CHARACTER, text = "0", units = 2.0f),
                    KeySpec(KeyType.SYMBOL, text = ".", units = 1.3f),
                    KeySpec(KeyType.SYMBOL, text = ",", units = 1.3f),
                    KeySpec(KeyType.ENTER, units = PAD_SIDE_UNIT),
                ),
            ),
        ),
        ignoresFunctionKeyRatio = true,
    )

    /** 旧名兼容：[numbers] 即 [numericPad]（九宫格数字盘） */
    val numbers: KeyboardLayout get() = numericPad

    /**
     * 手动点「123」进入的 iOS 横排数字层。
     *
     * 骨架（对齐 iOS 123 层）：行1 数字横排 1–0；行2 标点；行3 #+= 切符号二层 + 标点 + 退格；
     * 行4 与符号层共用骨架（ABC / 中EN / #+= / 空格 / 回车）。
     * 中文模式行2/行3 用 iOS 中文键盘的全角标点，英文模式用半角，共用同一骨架。
     */
    fun numbersRow(chinese: Boolean): KeyboardLayout = KeyboardLayout(
        listOf(
            KeyRow(keys = "1234567890".map { KeySpec(KeyType.CHARACTER, text = it.toString()) }),
            if (chinese) {
                KeyRow(keys = listOf("、", "，", "。", "：", "；", "（", "）", "￥", "-", "@").map { s(it) })
            } else {
                KeyRow(keys = listOf("-", "/", ":", ";", "(", ")", "$", "&", "@", "\"").map { s(it) })
            },
            if (chinese) {
                KeyRow(
                    keys = buildList {
                        add(KeySpec(KeyType.TO_MORE_SYMBOLS, label = "#+=", units = 1.5f))
                        listOf("？", "！", "＂", "＇", "～", "·").forEach {
                            add(KeySpec(KeyType.SYMBOL, text = it, units = 7f / 6f))
                        }
                        add(KeySpec(KeyType.BACKSPACE, units = 1.5f))
                    },
                )
            } else {
                KeyRow(
                    keys = buildList {
                        add(KeySpec(KeyType.TO_MORE_SYMBOLS, label = "#+=", units = 1.5f))
                        listOf(".", ",", "?", "!", "'").forEach {
                            add(KeySpec(KeyType.SYMBOL, text = it, units = 7f / 5f))
                        }
                        add(KeySpec(KeyType.BACKSPACE, units = 1.5f))
                    },
                )
            },
            // 底行：ABC 回字母层 / #+= 进符号二层 / 空格 / 回车
            // 中英切换键只在字母界面，数字/符号界面不放，宽度给空格
            KeyRow(
                keys = listOf(
                    KeySpec(KeyType.TO_LETTERS, label = "ABC", units = 1.3f),
                    KeySpec(KeyType.TO_MORE_SYMBOLS, label = "#+=", units = 1.5f),
                    KeySpec(KeyType.SPACE, units = 4.8f),
                    KeySpec(KeyType.ENTER, units = 2.4f),
                ),
            ),
        ),
    )

    // ------------------------------------------------------------ 九键层（T9）

    /** 九键左侧标点竖条合并块编号（，。？ 连成一张圆角卡片，不含感叹号） */
    private const val T9_PUNCT_STACK = 2

    /** 九键数字键：中间三列，宽度与数字层一致（左右列窄、中间均分） */
    private fun t9Digit(text: String, letters: String? = null): KeySpec =
        KeySpec(KeyType.T9_DIGIT, text = text, label = text, subLabel = letters, units = PAD_DIGIT_UNIT)

    /**
     * 九键（T9）拼音层（对齐搜狗 / 讯飞九键）：
     * - 左列竖条：，。？（不含感叹号）
     * - 中间 3×3：1 分词 / 2–9 字母组（不显示数字，不切数字面板就打不出数字）
     * - 右列：退格 / 重输 / ！
     * - 底部：符 · 123 · 空格 · 中/英 · 回车（每个键对齐上方列宽，回车不再单独加宽）
     * 整行仍为 10 单位，自适应宽度。
     */
    val t9: KeyboardLayout = KeyboardLayout(
        listOf(
            KeyRow(
                keys = listOf(
                    KeySpec(KeyType.SYMBOL, text = "，", units = PAD_SIDE_UNIT, stackId = T9_PUNCT_STACK),
                    t9Digit("1", "分词"),
                    t9Digit("2", "ABC"),
                    t9Digit("3", "DEF"),
                    KeySpec(KeyType.BACKSPACE, units = PAD_SIDE_UNIT),
                ),
            ),
            KeyRow(
                keys = listOf(
                    KeySpec(KeyType.SYMBOL, text = "。", units = PAD_SIDE_UNIT, stackId = T9_PUNCT_STACK),
                    t9Digit("4", "GHI"),
                    t9Digit("5", "JKL"),
                    t9Digit("6", "MNO"),
                    KeySpec(KeyType.RESET, units = PAD_SIDE_UNIT),
                ),
            ),
            KeyRow(
                keys = listOf(
                    KeySpec(KeyType.SYMBOL, text = "？", units = PAD_SIDE_UNIT, stackId = T9_PUNCT_STACK),
                    t9Digit("7", "PQRS"),
                    t9Digit("8", "TUV"),
                    t9Digit("9", "WXYZ"),
                    KeySpec(KeyType.SYMBOL, text = "！", units = PAD_SIDE_UNIT),
                ),
            ),
            KeyRow(
                keys = listOf(
                    KeySpec(KeyType.TO_SYMBOLS, label = "符", units = PAD_SIDE_UNIT),
                    KeySpec(KeyType.TO_NUMBERS, label = "123", units = PAD_DIGIT_UNIT),
                    KeySpec(KeyType.SPACE, units = PAD_DIGIT_UNIT),
                    KeySpec(KeyType.LANGUAGE, units = PAD_DIGIT_UNIT),
                    KeySpec(KeyType.ENTER, units = PAD_SIDE_UNIT),
                ),
            ),
        ),
        ignoresFunctionKeyRatio = true,
    )

    // ------------------------------------------------------------ 符号层（微信 符号）

    /** 微信「符号」层：英文 / 中文共用同一套（原「中文标点」层并入）。 */
    val symbolsAscii: KeyboardLayout = wechatSymbols()
    val symbolsCjk: KeyboardLayout = symbolsAscii

    private fun wechatSymbols(): KeyboardLayout = symbolsMainWithRecent(emptyList())

    /**
     * 符号第一页：把「最近使用」的符号置顶到第一行前面（对齐搜狗 / 讯飞）。
     *
     * - 固定第一行是 10 个最常用中文标点；最近使用里命中这些的**不再重复置顶**
     * - 真正置顶的是第二 / 三页才会出现的符号（箭头、货币、数学等），
     *   它们被提到第一行后，固定标点顺延，凑满整行 10 个
     * - ～ … — 是受保护符号：最近符号再多也不许把它们挤出第一行
     *   （旧实现 5 个最近符号会把 ；：～…— 全部挤掉），
     *   被挤掉的只能是 、；： 这类第二行附近还有替代的标点
     */
    fun symbolsMainWithRecent(recent: List<String>, fromNumericPad: Boolean = false): KeyboardLayout {
        val base = listOf("，", "。", "？", "！", "、", "；", "：", "～", "…", "—")
        val alreadyOnPage = base + listOf(
            "“", "”", "‘", "’", "（", "）", "【", "】", "《", "》",
            "·", "￥", "×", "÷", "°", "±",
        )
        val recents = recent
            .map { it.trim() }
            .filter { it.length == 1 && it !in alreadyOnPage }
            .distinct()
            .take(RECENT_SYMBOL_COUNT)
        val protectedTail = listOf("～", "…", "—")
        val flexibleBase = base.filter { it !in protectedTail }
        val firstRow = (recents +
            flexibleBase.take(10 - protectedTail.size - recents.size) +
            protectedTail).map { s(it) }
        return KeyboardLayout(
            listOf(
                KeyRow(keys = firstRow),
                KeyRow(keys = listOf("“", "”", "‘", "’", "（", "）", "【", "】", "《", "》").map { s(it) }),
                KeyRow(
                    keys = buildList {
                        add(KeySpec(KeyType.TO_NUMBERS, label = "123", units = 1.5f))
                        listOf("·", "￥", "×", "÷", "°", "±").forEach {
                            add(KeySpec(KeyType.SYMBOL, text = it, units = 7f / 6f))
                        }
                        add(KeySpec(KeyType.BACKSPACE, units = 1.5f))
                    },
                ),
                // 常用符号优先（对齐搜狗/讯飞）：第一页即最常用的中文标点，
                // 西文编程符号 / 箭头 / 货币 / 数学放后续两页，不再把半角符号压在首屏。
                symbolBottomRow(KeyType.TO_MORE_SYMBOLS, fromNumericPad),
            ),
        )
    }

    /** 最近使用符号最多置顶几个 */
    private const val RECENT_SYMBOL_COUNT = 5

    // ------------------------------------------------------------ 符号第二页（iOS #+= 层）

    /**
     * 第二页 = iOS 的 #+= 层：行1 [ ] { } # % ^ * + =，行2 _ \ | ~ < > € £ ¥ •，
     * 行3 123 返回键 + . , ? ! ' + 退格，行4 骨架与其他层一致（末键进第三页更多符号）。
     */
    val symbolsMore: KeyboardLayout = symbolsMoreLayout()

    /**
     * 符号第二页。[fromNumericPad] 为 true（从数字九宫格进符号页）时
     * 底行首键回数字盘，与第一页一致；否则回字母层。
     * 控制器在数字 / 电话编辑器下应传 true（同 symbolsMainWithRecent）。
     */
    fun symbolsMoreLayout(fromNumericPad: Boolean = false): KeyboardLayout = KeyboardLayout(
        listOf(
            KeyRow(keys = listOf("[", "]", "{", "}", "#", "%", "^", "*", "+", "=").map { s(it) }),
            KeyRow(keys = listOf("_", "\\", "|", "~", "<", ">", "€", "£", "¥", "•").map { s(it) }),
            KeyRow(
                keys = buildList {
                    add(KeySpec(KeyType.TO_NUMBERS, label = "123", units = 1.5f))
                    listOf(".", ",", "?", "!", "'").forEach {
                        add(KeySpec(KeyType.SYMBOL, text = it, units = 7f / 5f))
                    }
                    add(KeySpec(KeyType.BACKSPACE, units = 1.5f))
                },
            ),
            symbolBottomRow(KeyType.TO_EXTRA_SYMBOLS, fromNumericPad),
        ),
    )

    // ------------------------------------------------------------ 符号第三页（更多符号）

    /** 第三页：箭头 / 图形 / 数学 / 生僻符号（iOS 两层之外的补充，一个符号都不丢）。 */
    val symbolsExtra: KeyboardLayout = symbolsExtraLayout()

    /** 符号第三页。[fromNumericPad] 语义同 [symbolsMoreLayout]：底行首键回数字盘。 */
    fun symbolsExtraLayout(fromNumericPad: Boolean = false): KeyboardLayout = KeyboardLayout(
        listOf(
            KeyRow(keys = listOf("→", "←", "↑", "↓", "★", "☆", "✓", "℃", "℉", "§").map { s(it) }),
            KeyRow(keys = listOf("＋", "－", "×", "÷", "＝", "≈", "≠", "≤", "≥", "∞").map { s(it) }),
            KeyRow(
                keys = buildList {
                    add(KeySpec(KeyType.TO_NUMBERS, label = "123", units = 1.5f))
                    listOf("¶", "†", "¿", "¡", "½", "`", "¢", "©", "®").forEach {
                        add(KeySpec(KeyType.SYMBOL, text = it, units = 7f / 9f))
                    }
                    add(KeySpec(KeyType.BACKSPACE, units = 1.5f))
                },
            ),
            symbolBottomRow(KeyType.TO_MAIN_SYMBOLS, fromNumericPad),
        ),
    )

    /** 符号层底部行：← + 翻页 + 空格 + 搜索（中英切换只在字母界面） */
    private fun symbolBottomRow(pageToggle: KeyType, fromNumericPad: Boolean = false): KeyRow = KeyRow(
        keys = listOf(
            // 从数字九宫格进符号页时底行首键回数字层（控制器需把 TO_NUMBERS
            // 在数字/电话编辑器下映射回 NUMBER_PAD，见汇报）
            if (fromNumericPad) {
                KeySpec(KeyType.TO_NUMBERS, label = "123", units = 1.3f)
            } else {
                KeySpec(KeyType.TO_LETTERS, label = "←", units = 1.3f)
            },
            KeySpec(pageToggle, units = 1.5f),
            KeySpec(KeyType.SPACE, units = 4.8f),
            KeySpec(KeyType.ENTER, units = 2.4f),
        ),
    )

    init {
        // 布局是手工维护的常量表，这里在类加载时做一次断言，避免以后改错单位。
        val all = listOf(letters, t9, numericPad, numbersRow(chinese = false), numbersRow(chinese = true), symbolsAscii, symbolsCjk, symbolsMore, symbolsExtra, symbolsMoreLayout(fromNumericPad = true), symbolsExtraLayout(fromNumericPad = true), symbolsMainWithRecent(listOf("→", "★", "✓", "℃", "§"), fromNumericPad = true))
        all.forEach { layout ->
            layout.rows.forEachIndexed { index, row ->
                check(kotlin.math.abs(row.totalUnits - ROW_UNITS) < 0.001f) {
                    "键盘布局第 ${index + 1} 行宽度单位不是 $ROW_UNITS：${row.totalUnits}"
                }
            }
        }
    }
}

/** 一套键盘布局：若干行按键 */
class KeyboardLayout(
    val rows: List<KeyRow>,
    /**
     * 功能键宽度倍率是否忽略。
     * 数字九宫格按固定列宽排布，倍率参与会把各行的功能键各自伸缩、
     * 导致上下列对不齐，所以数字层固定按基础单位布局。
     */
    val ignoresFunctionKeyRatio: Boolean = false,
) {

    val rowCount: Int
        get() = rows.size
}
