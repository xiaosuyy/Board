package com.board.ime.keyboard

/**
 * 键盘布局集合（对齐微信输入法的分层键盘）。
 *
 * 分层：
 * - [letters]       字母层（英文 / 中文共用）
 * - [numbersRow]    手动 123 进入的 iOS 横排数字层（中英两套行2/行3标点）
 * - [numericPad]    九宫格数字盘：仅数字 / 电话输入框自动弹出
 * - [symbolsAscii] / [symbolsCjk]  符号层第一页（常用中文标点 + 最近使用置顶）
 * - [symbolsMore]   符号层第二页（iOS #+= 半角符号 / 货币）
 * - [symbolsExtra]  符号层第三页（箭头 / 图形 / 数学 / 其它）
 *
 * 符号页翻页键标签写去向：第一页 #+= → 第二页「更多」→ 第三页「符号」→ 第一页。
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

    /** 数字盘左侧 - * # 三键合并块编号 */
    private const val NUM_PAD_STACK = 1

    /** 第二行字母键的标点副标签（a→， s→。 … l→）），中文全角，按住上滑输入 */
    private val SECOND_ROW_PUNCT = listOf("，", "。", "？", "！", "、", "；", "：", "（", "）")

    /** 全角标点 → 半角（英文模式下副标签的显示与上屏用；、 对应 /） */
    val HALF_WIDTH_PUNCT: Map<Char, Char> = mapOf(
        '，' to ',', '。' to '.', '？' to '?', '！' to '!', '、' to '/',
        '；' to ';', '：' to ':', '（' to '(', '）' to ')',
    )

    /**
     * 日语模式第二行副标签映射（显示与上屏共用同一份，避免键面写「，」
     * 上屏却是「、」、键面「、」上屏「・」的对不上）：
     * a→、 s→。 d→？ f→！ g→・ h→； j→： k→（ l→）
     */
    val JAPANESE_PUNCT: Map<Char, Char> = mapOf('，' to '、', '、' to '・')

    /** 第二行副标签在当前语言下的实际字符（英文半角 / 日语映射 / 中文原样） */
    fun secondRowPunctFor(raw: Char, english: Boolean, japanese: Boolean): Char = when {
        english -> HALF_WIDTH_PUNCT[raw] ?: raw
        japanese -> JAPANESE_PUNCT[raw] ?: raw
        else -> raw
    }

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
                    // 回车统一 1.8（与 123 / 符号层一致，切层不跳变），宽度从空格出
                    KeySpec(KeyType.SPACE, units = 4.25f),
                    KeySpec(KeyType.LANGUAGE, units = 1.4f),
                    KeySpec(KeyType.ENTER, units = 1.8f),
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
     * 左列 - * #（负号/电话键）、中间 1-9、右列 ⌫ / 空格 / +，
     * 底部 ← 符号 0 . , : 搜索（: 给时间 12:30，电话 * # + . , 一个不丢；
     * 底行中段 4.6 单位里 0 占 1.6、. , : 各 1.0，左右列宽与上方对齐不变）。
     * 左列 - * # 三键合并成竖条（负号 / 电话键），+ 在右列第三行。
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
                    KeySpec(KeyType.CHARACTER, text = "0", units = 1.6f),
                    KeySpec(KeyType.SYMBOL, text = ".", units = 1.0f),
                    KeySpec(KeyType.SYMBOL, text = ",", units = 1.0f),
                    KeySpec(KeyType.SYMBOL, text = ":", units = 1.0f),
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
     * 骨架：行1 数字横排 1–0；行2 标点；行3 #+= 切符号二页 + 标点 + 退格；
     * 行4 ← 回字母层 / 符号 进符号一页 / 空格 / 回车（底行位置含义与字母层、数字盘统一）。
     * 中文模式行2/行3 用 iOS 中文键盘的全角标点，英文模式用半角，共用同一骨架。
     */
    fun numbersRow(chinese: Boolean, japanese: Boolean = false): KeyboardLayout = KeyboardLayout(
        listOf(
            KeyRow(keys = "1234567890".map { KeySpec(KeyType.CHARACTER, text = it.toString()) }),
            if (japanese) {
                // 日语 123：顿号 / 句号 / 「」/ 长音 ー / 中点 ・ 是日语高频，
                // 此前日语只能用英文行、这几个字无处可打；: / - @ 保留数字语境
                KeyRow(keys = listOf("、", "。", "「", "」", "ー", "・", ":", "/", "-", "@").map { s(it) })
            } else if (chinese) {
                // 数字语境优先半角：, 千分位 / : 时间（全角 ，： 在符号一页与
                // 字母上滑仍可达）；。；（） 保持中文全角，. 在第三行已有半角
                KeyRow(keys = listOf("、", ",", "。", ":", "；", "（", "）", "￥", "-", "@").map { s(it) })
            } else {
                // + % 进 123 层（电话 / 百分比不用翻 #+=）；被换下的 & " 挪到
                // 符号第三页不丢失，_ 仍在 #+= 第二行
                KeyRow(keys = listOf("-", "/", ":", ";", "(", ")", "$", "+", "@", "%").map { s(it) })
            },
            if (japanese) {
                KeyRow(
                    keys = buildList {
                        add(KeySpec(KeyType.TO_MORE_SYMBOLS, label = "#+=", units = 1.5f))
                        listOf("？", "！", "￥", "%", ".", "～").forEach {
                            add(KeySpec(KeyType.SYMBOL, text = it, units = 7f / 6f))
                        }
                        add(KeySpec(KeyType.BACKSPACE, units = 1.5f))
                    },
                )
            } else if (chinese) {
                KeyRow(
                    keys = buildList {
                        add(KeySpec(KeyType.TO_MORE_SYMBOLS, label = "#+=", units = 1.5f))
                        // / % _ 进中文 123（日期 2026/12/16、百分比、账号下划线
                        // 不用翻符号页；# 仍在符号二页 / 数字盘）：换下低频的
                        // 全角引号 ＂＇（“”‘’ 在符号一页）与 ～（符号一页受保护位）
                        listOf("？", "！", "/", "%", "_", ".").forEach {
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
            // 底行：← 回字母层 / 符号 进符号一页 / 空格 / 回车
            // 第三行 #+= 进符号二页，底行不再重复；← 与数字盘、符号页统一
            // （九键 / 日语下回的不是 ABC 层，标签不撒谎）
            // 中英切换键只在字母界面，数字/符号界面不放，宽度给空格
            KeyRow(
                keys = listOf(
                    KeySpec(KeyType.TO_LETTERS, label = "←", units = 1.3f),
                    KeySpec(KeyType.TO_SYMBOLS, label = "符号", units = 1.5f),
                    // 回车统一 1.8（原 2.4 与字母层 1.4 跳变过大），多出宽度给空格
                    KeySpec(KeyType.SPACE, units = 5.4f),
                    KeySpec(KeyType.ENTER, units = 1.8f),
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
     * - 底部：123 · 符 · 空格 · 中/英 · 回车（与字母层 123·符号 顺序统一；
     *   槽宽不变保列对齐——123 落左列 1.8 单位、符落数字列 2.13 单位）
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
                    KeySpec(KeyType.TO_NUMBERS, label = "123", units = PAD_SIDE_UNIT),
                    KeySpec(KeyType.TO_SYMBOLS, label = "符", units = PAD_DIGIT_UNIT),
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
     * - ？！；：～ 是受保护符号：最近符号再多也不许把它们挤出第一行，
     *   最近置顶上限降到 3（旧实现 5 个会把 ？！、；： 整组挤掉）；
     *   … — 固定在第三行（换下低频 ° ±），同样不被挤出第一页；
     *   被挤掉的只能是 、（中文 123 / 字母上滑仍可达）
     */
    fun symbolsMainWithRecent(recent: List<String>, fromNumericPad: Boolean = false): KeyboardLayout {
        val base = listOf("，", "。", "？", "！", "、", "；", "：", "～", "…", "—")
        val alreadyOnPage = base + listOf(
            "“", "”", "‘", "’", "（", "）", "【", "】", "《", "》",
            "·", "￥", "×", "÷", "…", "—",
        )
        val recents = recent
            .map { it.trim() }
            .filter { it.length == 1 && it !in alreadyOnPage }
            .distinct()
            .take(RECENT_SYMBOL_COUNT)
        val protectedTail = listOf("？", "！", "；", "：", "～")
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
                        // … — 固定第三行：最近置顶再多也不消失（° ± 低频让位，
                        // 用过后会经最近使用置顶回来）
                        listOf("·", "￥", "×", "÷", "…", "—").forEach {
                            add(KeySpec(KeyType.SYMBOL, text = it, units = 7f / 6f))
                        }
                        add(KeySpec(KeyType.BACKSPACE, units = 1.5f))
                    },
                ),
                // 常用符号优先（对齐搜狗/讯飞）：第一页即最常用的中文标点，
                // 西文编程符号 / 箭头 / 货币 / 数学放后续两页，不再把半角符号压在首屏。
                symbolBottomRow(KeyType.TO_MORE_SYMBOLS, "#+="),
            ),
        )
    }

    /** 最近使用符号最多置顶几个（3 个 + 受保护 ？！；：～ + ，。 恰好一行） */
    private const val RECENT_SYMBOL_COUNT = 3

    // ------------------------------------------------------------ 符号第二页（iOS #+= 层）

    /**
     * 第二页 = iOS 的 #+= 层：行1 [ ] { } # % ^ * + =，行2 _ \ | ~ < > € £ ¥ $，
     * 行3 123 返回键 + . , ? ! ' + 退格，行4 骨架与其他层一致（末键进第三页更多符号）。
     * $ 与 € £ ¥ 同属货币组（换下低频 •，中点 · 在第一页）；半角 ; ( ) 在第三页。
     */
    val symbolsMore: KeyboardLayout = symbolsMoreLayout()

    /**
     * 符号第二页。[fromNumericPad] 保留兼容调用方：底行首键恒为 ← 回字母层，
     * 第三行 123 由控制器在数字 / 电话编辑器下映射回九宫格数字盘，不再两处重复。
     */
    fun symbolsMoreLayout(fromNumericPad: Boolean = false): KeyboardLayout = KeyboardLayout(
        listOf(
            KeyRow(keys = listOf("[", "]", "{", "}", "#", "%", "^", "*", "+", "=").map { s(it) }),
            KeyRow(keys = listOf("_", "\\", "|", "~", "<", ">", "€", "£", "¥", "$").map { s(it) }),
            KeyRow(
                keys = buildList {
                    add(KeySpec(KeyType.TO_NUMBERS, label = "123", units = 1.5f))
                    listOf(".", ",", "?", "!", "'").forEach {
                        add(KeySpec(KeyType.SYMBOL, text = it, units = 7f / 5f))
                    }
                    add(KeySpec(KeyType.BACKSPACE, units = 1.5f))
                },
            ),
            symbolBottomRow(KeyType.TO_EXTRA_SYMBOLS, "更多"),
        ),
    )

    // ------------------------------------------------------------ 符号第三页（更多符号）

    /**
     * 第三页：箭头 / 图形 / 数学 / 其它（iOS 两层之外的补充）。
     * 第二行补半角 ; ( )（中文 / 日语语境不用切英文 123）：换下与第一页
     * 重复的 × ÷ 与低频 ∞（× ÷ 第一页第三行仍在）。
     * 第三行补半角 : @ /（时间 / 邮箱 / 路径，符号三页此前只有全角 ：）
     * 与英文 123 层换下的 & "；牺牲生僻的 ¶ † ¿ ¡ ¢（½ ` © ® 保留）。
     */
    val symbolsExtra: KeyboardLayout = symbolsExtraLayout()

    /** 符号第三页。[fromNumericPad] 语义同 [symbolsMoreLayout]。 */
    fun symbolsExtraLayout(fromNumericPad: Boolean = false): KeyboardLayout = KeyboardLayout(
        listOf(
            KeyRow(keys = listOf("→", "←", "↑", "↓", "★", "☆", "✓", "℃", "℉", "§").map { s(it) }),
            KeyRow(keys = listOf("＋", "－", ";", "(", ")", "＝", "≈", "≠", "≤", "≥").map { s(it) }),
            KeyRow(
                keys = buildList {
                    add(KeySpec(KeyType.TO_NUMBERS, label = "123", units = 1.5f))
                    listOf(":", "@", "/", "&", "\"", "½", "`", "©", "®").forEach {
                        add(KeySpec(KeyType.SYMBOL, text = it, units = 7f / 9f))
                    }
                    add(KeySpec(KeyType.BACKSPACE, units = 1.5f))
                },
            ),
            symbolBottomRow(KeyType.TO_MAIN_SYMBOLS, "符号"),
        ),
    )

    /**
     * 符号层底部行：← 回字母层 + 翻页（标签写去向：一页 #+= / 二页 更多 / 三页 符号）
     * + 空格 + 回车。回数字层走第三行 123（控制器在数字编辑器下映射回数字盘），
     * 底行不再重复 123。
     */
    private fun symbolBottomRow(pageToggle: KeyType, pageToggleLabel: String): KeyRow = KeyRow(
        keys = listOf(
            KeySpec(KeyType.TO_LETTERS, label = "←", units = 1.3f),
            KeySpec(pageToggle, label = pageToggleLabel, units = 1.5f),
            // 回车统一 1.8（与字母 / 123 层一致），多出宽度给空格
            KeySpec(KeyType.SPACE, units = 5.4f),
            KeySpec(KeyType.ENTER, units = 1.8f),
        ),
    )

    init {
        // 布局是手工维护的常量表，这里在类加载时做一次断言，避免以后改错单位。
        val all = listOf(letters, t9, numericPad, numbersRow(chinese = false), numbersRow(chinese = true), numbersRow(chinese = false, japanese = true), symbolsAscii, symbolsCjk, symbolsMore, symbolsExtra, symbolsMoreLayout(fromNumericPad = true), symbolsExtraLayout(fromNumericPad = true), symbolsMainWithRecent(listOf("→", "★", "✓", "℃", "§"), fromNumericPad = true))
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
