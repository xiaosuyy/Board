package com.board.ime.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

/** 日期 / 时间 / 星期 / 计算器 / 金额：纯函数，固定时钟即可断言。 */
class SmartInputTest {

    private val now = LocalDateTime.of(2026, 11, 14, 15, 52, 7)

    private fun displays(raw: String): List<String> =
        SmartInput.suggestions(raw, now).map { it.display }

    @Test
    fun `riqi gives today in three forms`() {
        assertEquals(
            listOf("2026年11月14日", "2026-11-14", "11月14日"),
            displays("riqi"),
        )
        assertEquals(displays("riqi"), displays("rq"))
    }

    @Test
    fun `mingtian is tomorrow`() {
        assertEquals("2026年11月15日", displays("mingtian").first())
    }

    @Test
    fun `shijian gives the current time`() {
        assertEquals(listOf("15:52", "15:52:07", "15点52分"), displays("sj"))
    }

    @Test
    fun `xingqi gives the weekday`() {
        assertEquals(listOf("星期六", "周六", "星期六 2026-11-14"), displays("xingqi"))
    }

    @Test
    fun `spaced preedit still matches full pinyin commands`() {
        // librime preedit 带音节空格：ri qi / jin tian / xing qi
        assertEquals(displays("riqi"), displays("ri qi"))
        assertEquals(displays("jintian"), displays("jin tian"))
        assertEquals(displays("xingqi"), displays("xing qi"))
    }

    @Test
    fun `huge amount does not crash`() {
        // >=10^16：节单位不够，只给原数
        val list = SmartInput.expression("v10000000000000000", now)
        assertEquals(listOf("10000000000000000"), list.map { it.commit })
        assertEquals("10000000000000000", SmartInput.formatRmb("10000000000000000".toBigDecimal()))
        assertEquals("10000000000000000", SmartInput.formatAmount("10000000000000000".toBigDecimal()))
        // 上限内仍正常读大写
        assertEquals("壹万亿元整", SmartInput.formatRmb("1000000000000".toBigDecimal()))
    }

    @Test
    fun `unknown input has no smart candidates`() {
        assertEquals(emptyList<String>(), displays("nihao"))
        assertEquals(emptyList<String>(), displays("ri"))
    }

    @Test
    fun `calculator evaluates expression`() {
        assertEquals("7", SmartInput.expression("v1+2*3", now).first().commit)
        assertEquals("9", SmartInput.expression("v(1+2)*3", now).first().commit)
        assertEquals("2.5", SmartInput.expression("v10/4", now).first().commit)
        assertEquals("0.3", SmartInput.expression("v0.1+0.2", now).first().commit)
    }

    @Test
    fun `invalid expression yields nothing`() {
        assertEquals(emptyList<SmartInput.Suggestion>(), SmartInput.expression("v1+", now))
        assertEquals(emptyList<SmartInput.Suggestion>(), SmartInput.expression("v1/0", now))
        assertEquals(emptyList<SmartInput.Suggestion>(), SmartInput.expression("v", now))
        assertEquals(emptyList<SmartInput.Suggestion>(), SmartInput.expression("nihao", now))
    }

    @Test
    fun `a single number gives RMB uppercase then reading`() {
        // 输入 v12345.67 直接给「大写金额」+「数字读法」两个候选
        val list = SmartInput.expression("v12345.67", now)
        assertEquals(2, list.size)
        assertEquals("壹万贰仟叁佰肆拾伍元陆角柒分", list[0].commit)
        assertEquals("一万二千三百四十五点六七", list[1].commit)
    }

    @Test
    fun `rmb zero handling`() {
        assertEquals("壹佰元零伍分", SmartInput.formatRmb("100.05".toBigDecimal()))
        assertEquals("壹拾元整", SmartInput.formatRmb("10".toBigDecimal()))
        assertEquals("零元整", SmartInput.formatRmb("0".toBigDecimal()))
        assertEquals("壹万零壹元整", SmartInput.formatRmb("10001".toBigDecimal()))
    }

    @Test
    fun `amount reading keeps decimal digits`() {
        assertEquals("一百点零五", SmartInput.formatAmount("100.05".toBigDecimal()))
        assertEquals("一万二千三百四十五点六七", SmartInput.formatAmount("12345.67".toBigDecimal()))
    }

    @Test
    fun `negative small amount keeps its sign`() {
        assertEquals("负零元伍角整", SmartInput.formatRmb("-0.5".toBigDecimal()))
        assertEquals("负零元伍分", SmartInput.formatRmb("-0.05".toBigDecimal()))
        assertEquals("负伍元整", SmartInput.formatRmb("-5".toBigDecimal()))
        assertEquals("负零点五", SmartInput.formatAmount("-0.5".toBigDecimal()))
        assertEquals("负十", SmartInput.formatAmount("-10".toBigDecimal()))
        val list = SmartInput.expression("v-0.5", now)
        assertEquals("负零元伍角整", list[0].commit)
        assertEquals("负零点五", list[1].commit)
    }

    @Test
    fun `rmb rounds half up and adds zheng after jiao`() {
        assertEquals("壹元零壹分", SmartInput.formatRmb("1.005".toBigDecimal()))
        assertEquals("壹元整", SmartInput.formatRmb("1.004".toBigDecimal()))
        assertEquals("贰元整", SmartInput.formatRmb("1.999".toBigDecimal()))
        assertEquals("壹元伍角整", SmartInput.formatRmb("1.5".toBigDecimal()))
        assertEquals("壹元伍角整", SmartInput.formatRmb("1.50".toBigDecimal()))
        assertEquals("零元伍角整", SmartInput.formatRmb("0.5".toBigDecimal()))
        assertEquals("壹元伍角壹分", SmartInput.formatRmb("1.51".toBigDecimal()))
    }

    @Test
    fun `amount reading drops leading one before ten`() {
        assertEquals("十", SmartInput.formatAmount("10".toBigDecimal()))
        assertEquals("十五", SmartInput.formatAmount("15".toBigDecimal()))
        assertEquals("十万", SmartInput.formatAmount("100000".toBigDecimal()))
        assertEquals("一万零十", SmartInput.formatAmount("10010".toBigDecimal()))
        assertEquals("一千零十五", SmartInput.formatAmount("1015".toBigDecimal()))
        assertEquals("一百一十", SmartInput.formatAmount("110".toBigDecimal()))
        assertEquals("二百一十五", SmartInput.formatAmount("215".toBigDecimal()))
        assertEquals("壹拾元整", SmartInput.formatRmb("10".toBigDecimal()))
        assertEquals("壹拾伍元整", SmartInput.formatRmb("15".toBigDecimal()))
    }

    @Test
    fun `division keeps precision so one third times three is one`() {
        assertEquals("1", SmartInput.expression("v1/3*3", now).first().commit)
        assertEquals("0.3333333333", SmartInput.expression("v1/3", now).first().commit)
        assertEquals("0.6666666667", SmartInput.expression("v2/3", now).first().commit)
        assertTrue(SmartInput.expression("v10/3*3", now).first().commit == "10")
    }

    @Test
    fun `implicit multiplication and percent`() {
        assertEquals("14", SmartInput.expression("v2(3+4)", now).first().commit)
        assertEquals("21", SmartInput.expression("v(1+2)(3+4)", now).first().commit)
        assertEquals("9", SmartInput.expression("v(1+2)3", now).first().commit)
        assertEquals("0.5", SmartInput.expression("v50%", now).first().commit)
        assertEquals("20", SmartInput.expression("v200*10%", now).first().commit)
        assertEquals("0.02", SmartInput.expression("v(1+1)%", now).first().commit)
        assertEquals("100.1", SmartInput.expression("v100+10%", now).first().commit)
    }

    @Test
    fun `scientific notation huge exponent is rejected not expanded`() {
        // v1e100000000：toPlainString 展开上亿字符会 OOM，必须限幅拒绝
        assertEquals(emptyList<SmartInput.Suggestion>(), SmartInput.expression("v1e100000000", now))
        assertEquals(emptyList<SmartInput.Suggestion>(), SmartInput.expression("v1e-100000000", now))
        assertEquals(emptyList<SmartInput.Suggestion>(), SmartInput.expression("v9.9e99999999", now))
        assertEquals("", SmartInput.formatRmb("1e100000000".toBigDecimal()))
        assertEquals("", SmartInput.formatAmount("1e-100000000".toBigDecimal()))
        // 合理范围的科学计数仍可用
        assertEquals("十万", SmartInput.expression("v1e5", now)[1].commit)
        assertEquals("一千五百", SmartInput.expression("v1.5e3", now)[1].commit)
        // 零不误杀
        assertTrue(SmartInput.expression("v0e100000000", now).isNotEmpty())
    }
}
