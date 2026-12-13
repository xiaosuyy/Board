package com.board.ime.engine

/**
 * 罗马字 → 平假名 转换（Hepburn）。
 *
 * 用于日语输入的**显示与整串提交**：Rime 内部以罗马字为编码做候选匹配，
 * 编辑区展示时把罗马字转成平假名，与主流日语输入法一致。
 *
 * 规则：
 * - 清音 / 浊音 / 半浊音 / 拗音 按 Hepburn 对应表；
 * - `n` 后接元音 → な行假名（なにぬねの），`nya/nyu/nyo` → にゃ行，
 *   `n` 后接其它辅音 / 词尾 → ん（`n'` 强制ん）；
 * - 两个相同辅音（促音）→ っ，`tch`（matcha）同样是促音；
 * - 拗音优先长匹配（sha / kya / tsu / chi），常见异拼（si/ti/tu/hu/zi、
 *   sya/tya/jya、fa/fi/fe/fo、she/che/je 等）一并认；
 * - 未打完的尾巴（k / ky / sh / sak 的 k）**原样保留**不丢弃：
 *   composing 必须非空，否则退格会删到光标前的正文、空格会把
 *   半截罗马字留在引擎里与显示脱节。
 */
object JapaneseRomanizer {

    private val map = mapOf(
        "a" to "あ", "i" to "い", "u" to "う", "e" to "え", "o" to "お",
        "ka" to "か", "ki" to "き", "ku" to "く", "ke" to "け", "ko" to "こ",
        "sa" to "さ", "shi" to "し", "su" to "す", "se" to "せ", "so" to "そ",
        "ta" to "た", "chi" to "ち", "tsu" to "つ", "te" to "て", "to" to "と",
        "na" to "な", "ni" to "に", "nu" to "ぬ", "ne" to "ね", "no" to "の",
        "ha" to "は", "hi" to "ひ", "fu" to "ふ", "he" to "へ", "ho" to "ほ",
        "ma" to "ま", "mi" to "み", "mu" to "む", "me" to "め", "mo" to "も",
        "ya" to "や", "yu" to "ゆ", "yo" to "よ",
        "ra" to "ら", "ri" to "り", "ru" to "る", "re" to "れ", "ro" to "ろ",
        "wa" to "わ", "wo" to "を",
        "ga" to "が", "gi" to "ぎ", "gu" to "ぐ", "ge" to "げ", "go" to "ご",
        "za" to "ざ", "ji" to "じ", "zu" to "ず", "ze" to "ぜ", "zo" to "ぞ",
        "da" to "だ", "di" to "ぢ", "du" to "づ", "de" to "で", "do" to "ど",
        "ba" to "ば", "bi" to "び", "bu" to "ぶ", "be" to "べ", "bo" to "ぼ",
        "pa" to "ぱ", "pi" to "ぴ", "pu" to "ぷ", "pe" to "ぺ", "po" to "ぽ",
        "kya" to "きゃ", "kyu" to "きゅ", "kyo" to "きょ",
        "sha" to "しゃ", "shu" to "しゅ", "sho" to "しょ",
        "cha" to "ちゃ", "chu" to "ちゅ", "cho" to "ちょ",
        "nya" to "にゃ", "nyu" to "にゅ", "nyo" to "にょ",
        "hya" to "ひゃ", "hyu" to "ひゅ", "hyo" to "ひょ",
        "mya" to "みゃ", "myu" to "みゅ", "myo" to "みょ",
        "rya" to "りゃ", "ryu" to "りゅ", "ryo" to "りょ",
        "gya" to "ぎゃ", "gyu" to "ぎゅ", "gyo" to "ぎょ",
        "ja" to "じゃ", "ju" to "じゅ", "jo" to "じょ",
        "bya" to "びゃ", "byu" to "びゅ", "byo" to "びょ",
        "pya" to "ぴゃ", "pyu" to "ぴゅ", "pyo" to "ぴょ",
        // 常见异拼（训令式 / 键盘习惯）：词典编码是 Hepburn，但用户
        // 按 si/ti 打字时显示也要跟上，不能把字母吞掉
        "si" to "し", "ti" to "ち", "tu" to "つ", "hu" to "ふ", "zi" to "じ",
        "sya" to "しゃ", "syu" to "しゅ", "syo" to "しょ",
        "tya" to "ちゃ", "tyu" to "ちゅ", "tyo" to "ちょ",
        "jya" to "じゃ", "jyu" to "じゅ", "jyo" to "じょ",
        "zya" to "じゃ", "zyu" to "じゅ", "zyo" to "じょ",
        "dya" to "ぢゃ", "dyu" to "ぢゅ", "dyo" to "ぢょ",
        "she" to "しぇ", "che" to "ちぇ", "je" to "じぇ",
        "tsa" to "つぁ", "tsi" to "つぃ", "tse" to "つぇ", "tso" to "つぉ",
        "fa" to "ふぁ", "fi" to "ふぃ", "fe" to "ふぇ", "fo" to "ふぉ",
        "wi" to "うぃ", "we" to "うぇ", "va" to "ゔぁ", "vi" to "ゔぃ",
        "vu" to "ゔ", "ve" to "ゔぇ", "vo" to "ゔぉ",
        "kye" to "きぇ", "gye" to "ぎぇ", "nye" to "にぇ", "hye" to "ひぇ",
        "mye" to "みぇ", "rye" to "りぇ", "bye" to "びぇ", "pye" to "ぴぇ",
        "xa" to "ぁ", "xi" to "ぃ", "xu" to "ぅ", "xe" to "ぇ", "xo" to "ぉ",
        "xya" to "ゃ", "xyu" to "ゅ", "xyo" to "ょ", "xtu" to "っ", "xtsu" to "っ",
        "la" to "ぁ", "li" to "ぃ", "lu" to "ぅ", "le" to "ぇ", "lo" to "ぉ",
        "lya" to "ゃ", "lyu" to "ゅ", "lyo" to "ょ", "ltu" to "っ", "ltsu" to "っ",
    )

    private val vowels = setOf('a', 'i', 'u', 'e', 'o')

    /** 把整串小写罗马字转成平假名；未打完 / 无法识别的字母原样保留 */
    fun toKana(romaji: CharSequence): String {
        val s = romaji.toString().lowercase()
        val out = StringBuilder(s.length)
        var i = 0
        val n = s.length
        while (i < n) {
            val ch = s[i]
            if (ch == 'n') {
                if (i + 1 < n) {
                    val next = s[i + 1]
                    when {
                        next == '\'' -> { out.append('ん'); i += 2; continue }
                        next in vowels -> {
                            map["n$next"]?.let { out.append(it) }
                            i += 2
                            continue
                        }
                        // nya/nyu/nyo/nye 是にゃ行拗音，不是ん+や行
                        // （旧实现 n 见 y 就出ん，nyu → んゆ）
                        next == 'y' && i + 2 < n && map.containsKey(s.substring(i, i + 3)) -> {
                            out.append(map.getValue(s.substring(i, i + 3)))
                            i += 3
                            continue
                        }
                        else -> { out.append('ん'); i += 1; continue }
                    }
                } else {
                    out.append('ん')
                    i += 1
                    continue
                }
            }
            // m 后接 b/p/m 是ん（shimbun → しんぶん）；mm 本身走促音
            if (ch == 'm' && i + 1 < n && s[i + 1] in "bp") {
                out.append('ん')
                i += 1
                continue
            }
            // tch 是促音（matcha → まっちゃ），t 不是双写辅音不能靠下面规则
            if (ch == 't' && i + 2 < n && s[i + 1] == 'c' && s[i + 2] == 'h') {
                out.append('っ')
                i += 1
                continue
            }
            // 促音：两个相同辅音
            if (i + 1 < n && ch == s[i + 1] && ch !in vowels && ch != 'n') {
                out.append('っ')
                i += 1
                continue
            }
            var matched = false
            for (len in intArrayOf(4, 3, 2, 1)) {
                if (i + len <= n) {
                    val key = s.substring(i, i + len)
                    val kana = map[key]
                    if (kana != null) {
                        out.append(kana)
                        i += len
                        matched = true
                        break
                    }
                }
            }
            if (!matched) {
                // 未打完的辅音尾巴原样保留（k/ky/sh/sak）：丢掉会让
                // composing 变空，退格 / 空格 / 切层全与引擎状态脱节。
                // 分隔符（空格 / 隔音符）不显示。
                if (ch in 'a'..'z') out.append(ch)
                i += 1
            }
        }
        return out.toString()
    }
}
