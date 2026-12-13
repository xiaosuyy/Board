package com.board.ime.ime

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * 输入端的小工具：日期 / 时间 / 星期 / 计算器 / 大写金额。
 *
 * 纯函数、无 Android 依赖，方便单元测试。所有结果都是**候选**：
 * 用户选择后才上屏，不会自动替换正在输入的拼音。
 */
object SmartInput {

    data class Suggestion(val display: String, val commit: String)

    /** 拼音命令 → 候选（首选后面紧跟真实日期 / 时间 / 星期） */
    fun suggestions(raw: String, now: LocalDateTime = LocalDateTime.now()): List<Suggestion> =
        when (raw.trim().lowercase().filter { it != ' ' && it != '\'' }) {
            "riqi", "rq", "jintian", "jt" -> dates(now.toLocalDate())
            "mingtian", "mt" -> dates(now.toLocalDate().plusDays(1))
            "zuotian", "zt" -> dates(now.toLocalDate().minusDays(1))
            "shijian", "sj", "xianzai", "xz" -> times(now)
            "xingqi", "xq", "zhouji" -> weekdays(now.toLocalDate())
            else -> emptyList()
        }

    /**
     * `v` + 表达式：`v1+2*3` → 7；只打一个数 `v12345.67` → 大写金额 + 数字读法。
     * 表达式非法时返回空列表（不弹错误、不影响正常输入）。
     */
    fun expression(raw: String, now: LocalDateTime = LocalDateTime.now()): List<Suggestion> {
        val body = raw.trim().removePrefix("v").removePrefix("V").trim()
        if (body.isEmpty() || body.length > MAX_EXPRESSION_LENGTH) return emptyList()

        val number = body.toBigDecimalOrNull()
        if (number != null) {
            // 科学计数限幅：v1e100000000 的 BigDecimal 本身很小，但
            // toPlainString() 会展开成上亿字符直接 OOM。指数 / 位数 /
            // 展开后长度任一超限就拒绝（返回空候选，不影响正常输入）。
            if (!isWithinPlainLimits(number)) return emptyList()
            // 超大数（>=10^16）大写金额节单位不够用，只给原数，不崩
            if (number.abs() >= MAX_AMOUNT) {
                val plain = number.stripTrailingZeros().toPlainString()
                return listOf(Suggestion(plain, plain))
            }
            val rmb = formatRmb(number)
            val amount = formatAmount(number)
            return listOf(Suggestion(rmb, rmb), Suggestion(amount, amount))
        }
        val value = Calculator.evaluate(body) ?: return emptyList()
        if (!isWithinPlainLimits(value)) return emptyList()
        val plain = formatCalculatorValue(value)
        if (plain.length > MAX_PLAIN_LENGTH) return emptyList()
        return listOf(Suggestion(plain, plain), Suggestion("= $plain", plain))
    }

    /**
     * 计算器结果展示：内部用高精度算（1/3*3 不丢），展示保留 10 位小数四舍五入。
     * 旧实现除法只算 10 位小数，1/3*3 = 0.9999999999 直接上屏。
     */
    private fun formatCalculatorValue(value: BigDecimal): String =
        value.setScale(CALCULATOR_DISPLAY_SCALE, RoundingMode.HALF_UP)
            .stripTrailingZeros()
            .toPlainString()

    private const val CALCULATOR_DISPLAY_SCALE = 10

    // ------------------------------------------------------------ 日期 / 时间

    private fun dates(date: LocalDate): List<Suggestion> = listOf(
        Suggestion(formatChineseDate(date), formatChineseDate(date)),
        Suggestion(formatIsoDate(date), formatIsoDate(date)),
        Suggestion("${date.monthValue}月${date.dayOfMonth}日", "${date.monthValue}月${date.dayOfMonth}日"),
    )

    private fun times(now: LocalDateTime): List<Suggestion> {
        val hm = now.format(DateTimeFormatter.ofPattern("HH:mm"))
        val hms = now.format(DateTimeFormatter.ofPattern("HH:mm:ss"))
        val chinese = "${now.hour}点${now.minute}分"
        return listOf(Suggestion(hm, hm), Suggestion(hms, hms), Suggestion(chinese, chinese))
    }

    private fun weekdays(date: LocalDate): List<Suggestion> {
        val full = weekdayText(date)
        val short = "周" + full.last()
        return listOf(
            Suggestion(full, full),
            Suggestion(short, short),
            Suggestion("$full ${formatIsoDate(date)}", "$full ${formatIsoDate(date)}"),
        )
    }

    private fun weekdayText(date: LocalDate): String = when (date.dayOfWeek.value) {
        1 -> "星期一"
        2 -> "星期二"
        3 -> "星期三"
        4 -> "星期四"
        5 -> "星期五"
        6 -> "星期六"
        else -> "星期日"
    }

    private fun formatChineseDate(date: LocalDate): String =
        "${date.year}年${date.monthValue}月${date.dayOfMonth}日"

    private fun formatIsoDate(date: LocalDate): String =
        "%04d-%02d-%02d".format(date.year, date.monthValue, date.dayOfMonth)

    // ------------------------------------------------------------ 金额

    private val UPPER_DIGITS = "零壹贰叁肆伍陆柒捌玖"
    private val LOWER_DIGITS = "零一二三四五六七八九"
    private val SECTION_UNITS = arrayOf("", "万", "亿", "万亿")
    private val PLACE_UNITS = arrayOf("", "拾", "佰", "仟")
    private val LOWER_PLACE_UNITS = arrayOf("", "十", "百", "千")

    /**
     * 人民币大写：12345.67 → 壹万贰仟叁佰肆拾伍元陆角柒分。
     *
     * - 分以下**四舍五入**（旧实现 DOWN 截断，1.005 → 壹元整，少一分）；
     * - 角后无分加「整」：1.5 → 壹元伍角整（财务书写通则，旧实现漏「整」）；
     * - 负数统一「负」前缀：-0.5 → 负零元伍角整（旧实现小金额拼成
     *   「零元伍角（负）」，且 -0.001 截断成 0 后负号直接消失）。
     */
    fun formatRmb(value: BigDecimal): String {
        if (!isWithinPlainLimits(value)) return ""
        if (value.abs() >= MAX_AMOUNT) return value.stripTrailingZeros().toPlainString()
        val negative = value.signum() < 0
        val normalized = value.abs().setScale(2, RoundingMode.HALF_UP)
        // 四舍五入后可能进位到上限（如 9999999999999999.999），节单位不够就给原数
        if (normalized >= MAX_AMOUNT) return normalized.stripTrailingZeros().toPlainString()

        val integer = normalized.toBigInteger().toLong()
        val cents = normalized.subtract(BigDecimal(integer)).movePointRight(2).toLong()
        val jiao = cents / 10
        val fen = cents % 10

        val sb = StringBuilder()
        if (negative) sb.append('负')
        sb.append(sections(integer, UPPER_DIGITS, PLACE_UNITS, dropLeadingOneBeforeTen = false))
            .append('元')
        when {
            jiao == 0L && fen == 0L -> sb.append('整')
            fen == 0L -> sb.append(UPPER_DIGITS[jiao.toInt()]).append("角整")
            else -> {
                if (jiao > 0) sb.append(UPPER_DIGITS[jiao.toInt()]).append('角')
                if (jiao == 0L && integer > 0) sb.append('零')
                sb.append(UPPER_DIGITS[fen.toInt()]).append('分')
            }
        }
        return sb.toString()
    }

    /** 数字读法：12345.67 → 一万二千三百四十五点六七 */
    fun formatAmount(value: BigDecimal): String {
        if (!isWithinPlainLimits(value)) return ""
        if (value.abs() >= MAX_AMOUNT) return value.stripTrailingZeros().toPlainString()
        val normalized = value.stripTrailingZeros()
        if (normalized.signum() < 0) return "负" + formatAmount(normalized.negate())

        val plain = normalized.toPlainString()
        val parts = plain.split('.')
        val integer = parts[0].toLongOrNull() ?: return plain
        val sb = StringBuilder(sections(integer, LOWER_DIGITS, LOWER_PLACE_UNITS, dropLeadingOneBeforeTen = true))
        if (parts.size == 2) {
            sb.append('点')
            parts[1].forEach { ch -> sb.append(LOWER_DIGITS[ch - '0']) }
        }
        return sb.toString()
    }

    /**
     * 按「四位一节」读整数。
     *
     * 零的处理：连续 0 只读一个「零」；节末尾的 0 不读；
     * 小节不足千位时（如 10001）要补读一个「零」。
     */
    private fun sections(
        number: Long,
        digits: String,
        places: Array<String>,
        dropLeadingOneBeforeTen: Boolean,
    ): String {
        if (number == 0L) return digits[0].toString()

        val groups = ArrayList<Int>(4)
        var rest = number
        while (rest > 0) {
            groups += (rest % 10000).toInt()
            rest /= 10000
        }

        val sb = StringBuilder()
        var zeroPending = false
        for (index in groups.indices.reversed()) {
            val group = groups[index]
            if (group == 0) {
                if (sb.isNotEmpty()) zeroPending = true
                continue
            }
            if (sb.isNotEmpty() && (zeroPending || group < 1000)) {
                // 已有内容且当前小节最高位是 0 → 补一个「零」
                if (sb.last() != digits[0]) sb.append(digits[0])
            }
            sb.append(group(group, digits, places, dropLeadingOneBeforeTen)).append(SECTION_UNITS[index])
            zeroPending = false
        }
        return sb.toString()
    }

    private fun group(
        value: Int,
        digits: String,
        places: Array<String>,
        dropLeadingOneBeforeTen: Boolean,
    ): String {
        val sb = StringBuilder()
        var rest = value
        var zeroPending = false
        for (place in 3 downTo 0) {
            val digit = rest / POW10[place]
            rest %= POW10[place]
            if (digit == 0) {
                if (sb.isNotEmpty()) zeroPending = true
                continue
            }
            if (zeroPending) {
                sb.append(digits[0])
                zeroPending = false
            }
            // 数字读法：一十 → 十、一十五 → 十五、十万（小节开头的一十省「一」）；
            // 一百一十 / 二百一十 中段的「一十」保留。大写金额壹拾不省。
            val dropOne = dropLeadingOneBeforeTen && digit == 1 && place == 1 &&
                (sb.isEmpty() || sb.last() == digits[0])
            if (!dropOne) sb.append(digits[digit])
            sb.append(places[place])
        }
        return sb.toString()
    }

    /** 按下标取位权：place 3 = 千位 */
    private val POW10 = intArrayOf(1, 10, 100, 1000)

    private const val MAX_EXPRESSION_LENGTH = 48

    /** 展开成普通十进制串的最大长度（候选上屏文本上限，防科学计数展开 OOM） */
    private const val MAX_PLAIN_LENGTH = 64

    /** 科学计数指数绝对值上限：|exp| 超过它展开长度必然失控，直接拒绝 */
    private const val MAX_EXPONENT = 60

    /**
     * 数值展开限幅（不真正展开就估算长度）：
     * - 有效位数（precision）超限拒绝；
     * - scale 绝对值超限拒绝（1e100000000 的 scale = -100000000，
     *   1e-100000000 的 scale = 100000000，两头都堵）；
     * - 估算的 plain 长度（整数位 + 小数位 + 符号/小数点）超限拒绝。
     * 零的 scale 可能为负大数（0e100000000），strip 后是 "0"，不误杀。
     */
    private fun isWithinPlainLimits(value: BigDecimal): Boolean {
        if (value.signum() == 0) return true
        if (value.precision() > MAX_PLAIN_LENGTH) return false
        val scale = value.scale()
        if (scale > MAX_EXPONENT || scale < -MAX_EXPONENT) return false
        // 整数位数 = precision - scale（可为负，表示 0.00…x）
        val integerDigits = value.precision() - scale
        val plainLength = maxOf(integerDigits, 1) +
            (if (scale > 0) scale + 1 else 0) + 1
        return plainLength <= MAX_PLAIN_LENGTH
    }

    /** 大写金额上限（不含）：节单位到万亿为止，>=10^16 不再读大写 */
    private val MAX_AMOUNT = BigDecimal("10000000000000000")

    // ------------------------------------------------------------ 计算器

    /**
     * 四则运算 + 括号 + 小数 + 隐式乘法（2(3+4) / (1+2)(3+4)）+ 百分号
     * （50% = 0.5、200*10% = 20；百分号是紧绑的后缀除以 100，
     * 所以 100+10% = 100.1，不是手机计算器的 110）。除零 / 语法错误返回 null。
     * 除法用 34 位精度，展示时再收敛到 10 位小数，1/3*3 ≈ 1。
     */
    object Calculator {

        fun evaluate(expression: String): BigDecimal? = runCatching {
            val parser = Parser(normalizeSymbols(expression))
            val value = parser.expression()
            if (parser.hasMore()) null else value
        }.getOrNull()

        /** 全角 / 乘除号归一（符号层常打出 × ÷ ＋ － （） ％） */
        private fun normalizeSymbols(text: String): String = buildString(text.length) {
            for (ch in text) {
                append(
                    when (ch) {
                        '×', '✕', '＊' -> '*'
                        '÷', '／' -> '/'
                        '＋' -> '+'
                        '－', '−' -> '-'
                        '（' -> '('
                        '）' -> ')'
                        '％' -> '%'
                        '．' -> '.'
                        else -> ch
                    },
                )
            }
        }

        private val DIVISION_CONTEXT = MathContext(34, RoundingMode.HALF_UP)
        private val HUNDRED = BigDecimal(100)

        private class Parser(private val text: String) {
            private var index = 0

            fun hasMore(): Boolean {
                skipSpaces()
                return index < text.length
            }

            fun expression(): BigDecimal {
                var value = term()
                while (true) {
                    skipSpaces()
                    value = when (peek()) {
                        '+' -> { index++; value + term() }
                        '-' -> { index++; value - term() }
                        else -> return value
                    }
                }
            }

            private fun term(): BigDecimal {
                var value = factor()
                while (true) {
                    skipSpaces()
                    value = when (peek()) {
                        '*' -> { index++; value * factor() }
                        '/' -> {
                            index++
                            val divisor = factor()
                            if (divisor.signum() == 0) throw ArithmeticException("divide by zero")
                            value.divide(divisor, DIVISION_CONTEXT)
                        }
                        // 隐式乘法：2(3+4)、(1+2)(3+4)、(1+2)3、50%(1+1)
                        '(', in '0'..'9', '.' -> value * factor()

                        else -> return value
                    }
                }
            }

            private fun factor(): BigDecimal {
                skipSpaces()
                var value = when (val ch = peek()) {
                    '(' -> {
                        index++
                        val inner = expression()
                        skipSpaces()
                        if (peek() != ')') throw IllegalArgumentException("missing )")
                        index++
                        inner
                    }

                    '-' -> {
                        index++
                        factor().negate()
                    }

                    '+' -> {
                        index++
                        factor()
                    }

                    else -> {
                        if (!ch.isDigit() && ch != '.') throw IllegalArgumentException("unexpected $ch")
                        val start = index
                        while (index < text.length && (text[index].isDigit() || text[index] == '.')) index++
                        BigDecimal(text.substring(start, index))
                    }
                }
                // 百分号后缀（可连写 50%%）：紧绑当前因子，除以 100
                while (true) {
                    skipSpaces()
                    if (peek() != '%') break
                    index++
                    value = value.divide(HUNDRED, DIVISION_CONTEXT)
                }
                return value
            }

            private fun peek(): Char = if (index < text.length) text[index] else '\u0000'

            private fun skipSpaces() {
                while (index < text.length && text[index] == ' ') index++
            }
        }
    }
}
