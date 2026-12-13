package com.board.ime.dictionary

import android.util.Log
import com.board.ime.engine.rime.RimeFuzzyGroup
import com.board.ime.engine.rime.RimeSchemaOptions
import com.board.ime.engine.rime.RimeRuntime
import com.board.ime.engine.rime.ShuangpinScheme
import java.io.File

/**
 * 按用户设置生成 Rime 方案文件。
 *
 * ## 为什么要写「影子 schema」
 *
 * 模糊音 / 简拼 / 纠错是 `speller/algebra` 里的拼写运算。Rime 的 `.custom.yaml`
 * 只能把新规则**追加**到已有列表末尾，而双拼方案的键位转换（xform 链）就在同一列表里：
 * 追加在末尾等于对双拼码做模糊，不会生效；全拼方案自带的 3 组规则又无法通过 patch 删除。
 *
 * 所以这里把共享目录里的 base schema 复制到用户目录（Rime 会优先读取用户目录的同名文件），
 * 把**选中的分组规则直接内联**进 `speller/algebra`：
 * - 全拼（`luna_pinyin.schema.yaml`）：用选中规则替换原有 algebra（原有内容就是那 3 组）；
 * - 双拼（`double_pinyin*.schema.yaml`）：把规则插在键位转换链**之前**。
 *
 * 用户目录 schema 带 [MARKER] 标记，每次设置变化都会重写；
 * 如果用户自己放了同名文件（没有标记），则不动它。
 */
object RimeSchemaBuilder {

    private const val TAG = "BoardRimeSchema"

    const val MARKER = RimeDictionaryBridge.PATCH_MARKER

    /** 全拼 base schema（luna_pinyin_simp 通过 __include 复用它） */
    private const val LUNA_BASE = "luna_pinyin.schema.yaml"

    /**
     * 写入本次设置对应的全部 Rime 配置：
     * 影子 base schema + 方案 patch + default.custom.yaml（方案列表）。
     *
     * 所有文件都只写到 Rime 用户目录；共享目录（assets 释放出来的）保持只读。
     */
    fun applyAll(
        sharedDir: File,
        userDir: File,
        options: RimeSchemaOptions,
        sources: List<DictionarySource>,
    ): Boolean {
        val rules = readGroupRules(sharedDir, options)
        // 纠错是否开启由分组决定：模糊音关时拼写 / 按键纠错组不在列表里，
        // librime 原生纠错（enable_correction）也必须同步关掉才算关干净。
        val correctionOn = options.fuzzyGroups.any {
            it == RimeFuzzyGroup.SPELLING_CORRECTION.key ||
                it == RimeFuzzyGroup.KEY_CORRECTION.key
        }
        var ok = writeLunaBase(sharedDir, userDir, rules)
        ok = RimeDictionaryBridge.applySchemaPatch(userDir, sources, options) && ok
        if (options.shuangpin.isDoublePinyin) {
            ok = writeDoublePinyinBase(
                sharedDir, userDir, options.shuangpin, rules, correctionOn,
            ) && ok
            ok = RimeDictionaryBridge.applyDoublePinyinPatch(
                userDir,
                options.shuangpin,
                sources,
                options,
            ) && ok
        }
        if (!correctionOn) {
            ok = disableCorrectionInGeneratedPatches(userDir, options) && ok
        }
        // 九键繁体：影子 board_t9.schema.yaml 按繁体开关改 switches reset + 简繁 filter
        ok = writeT9Shadow(sharedDir, userDir, options.traditional) && ok
        // 双拼自定义词：把 custom_phrase 的全拼编码转换成双拼键位编码追加进去
        ok = syncDoublePinyinCustomCodes(sharedDir, userDir, options) && ok
        ok = writeDefaultSchemaList(userDir, options) && ok
        Log.i(
            TAG,
            "Rime 方案配置：双拼=${options.shuangpin.label} 繁体=${options.traditional} " +
                "分组=${options.orderedGroups().joinToString(",") { it.key }} ok=$ok",
        )
        return ok
    }

    // ------------------------------------------------------------ base schema

    /** 全拼：替换 algebra（基础 schema 的 algebra 只包含简拼 / 纠错 3 组）。 */
    private fun writeLunaBase(sharedDir: File, userDir: File, rules: List<String>): Boolean {
        val source = File(sharedDir, LUNA_BASE)
        if (!source.isFile) {
            Log.w(TAG, "缺少 ${source.name}，跳过全拼 algebra 生成")
            return false
        }
        val text = runCatching { source.readText() }.getOrNull() ?: return false
        val patched = replaceAlgebra(text, rules) ?: run {
            Log.w(TAG, "${LUNA_BASE} 未找到 speller/algebra")
            return false
        }
        return writeShadow(userDir, LUNA_BASE, patched)
    }

    /** 双拼：把模糊音 / 简拼 / 纠错规则插到键位转换链之前。 */
    private fun writeDoublePinyinBase(
        sharedDir: File,
        userDir: File,
        scheme: ShuangpinScheme,
        rules: List<String>,
        correctionOn: Boolean,
    ): Boolean {
        val name = "${scheme.schemaId}.schema.yaml"
        val source = File(sharedDir, name)
        if (!source.isFile) {
            Log.w(TAG, "缺少双拼方案 $name")
            return false
        }
        val text = runCatching { source.readText() }.getOrNull() ?: return false
        var patched = prependToAlgebra(text, rules) ?: return false
        if (!correctionOn) {
            // 双拼 base schema 自带 translator/enable_correction: true，纠错关时一并关掉
            patched = patched.replace("enable_correction: true", "enable_correction: false")
        }
        return writeShadow(userDir, name, patched)
    }

    /**
     * 纠错关时，把已生成的 patch 里的 librime 原生纠错关干净。
     *
     * patch 由 RimeDictionaryBridge 生成且恒写 enable_correction: true
     * （主 translator + board_common / board_modern），它不读纠错开关；
     * 这里在生成后按开关改写 Board 自己生成的 managed 文件（带 MARKER 才动）。
     * board_ext 本来就是 false，导入词源未写该项（默认关），都不受影响。
     */
    private fun disableCorrectionInGeneratedPatches(
        userDir: File,
        options: RimeSchemaOptions,
    ): Boolean {
        val names = mutableListOf("${RimeDictionaryBridge.DEFAULT_SCHEMA}.custom.yaml")
        if (options.shuangpin.isDoublePinyin) {
            names += "${options.shuangpin.schemaId}.custom.yaml"
        }
        var ok = true
        names.forEach { name ->
            val file = File(userDir, name)
            if (!file.isFile) return@forEach
            val text = runCatching { file.readText() }.getOrNull() ?: return@forEach
            if (!text.lineSequence().firstOrNull().orEmpty().contains(MARKER)) return@forEach
            val patched = text
                .replace(
                    "\"translator/enable_correction\": true",
                    "\"translator/enable_correction\": false",
                )
                .replace("    enable_correction: true", "    enable_correction: false")
            if (patched != text) {
                ok = runCatching { RimeDictionaryBridge.writeTextAtomic(file, patched) }
                    .onFailure { Log.e(TAG, "改写 $name 纠错开关失败：${it.message}", it) }
                    .isSuccess && ok
            }
        }
        return ok
    }

    private fun writeShadow(userDir: File, name: String, text: String): Boolean {
        val target = File(userDir, name)
        if (target.isFile) {
            // 读失败 ≠ 没有标记：读不出来就绝不覆盖用户文件
            val existing = runCatching { target.readText() }.getOrNull() ?: return false
            if (!existing.lineSequence().firstOrNull().orEmpty().contains(MARKER)) {
                Log.w(TAG, "$name 是用户自己的文件，不覆盖")
                return false
            }
        }
        return try {
            val body = if (text.startsWith(MARKER)) text else "$MARKER\n$text"
            RimeDictionaryBridge.writeTextAtomic(target, body)
            Log.i(TAG, "已写入影子方案：$name")
            true
        } catch (throwable: Throwable) {
            Log.e(TAG, "写影子方案 $name 失败：${throwable.message}", throwable)
            false
        }
    }

    /**
     * 替换 `speller/algebra` 的整个内容（保留 `speller:` 里其他键）。
     * 找不到 speller/algebra 时返回 null。
     */
    private fun replaceAlgebra(text: String, rules: List<String>): String? {
        val (lines, start, end) = algebraRange(text) ?: return null
        val out = ArrayList<String>(lines.size + rules.size)
        // start 指向 algebra: 的下一行，原 algebra: 行由这里重新生成（避免重复的键）
        out += lines.subList(0, start - 1)
        if (rules.isEmpty()) {
            out += "  algebra: []"
        } else {
            out += "  algebra:"
            rules.forEach { out += "    - $it" }
        }
        out += lines.subList(end, lines.size)
        return out.joinToString("\n")
    }

    /** 在 `speller/algebra` 已有内容**之前**插入规则（双拼键位链保留）。 */
    private fun prependToAlgebra(text: String, rules: List<String>): String? {
        if (rules.isEmpty()) return text
        val (lines, start, _) = algebraRange(text) ?: return null
        val out = ArrayList<String>(lines.size + rules.size)
        out += lines.subList(0, start - 1)
        // `algebra: []` 是流式空列表，改成块状才能追加规则行
        out += "  algebra:"
        rules.forEach { out += "    - $it" }
        out += lines.subList(start, lines.size)
        return out.joinToString("\n")
    }

    /**
     * 定位 speller 段里的 `algebra:` 行以及它的内容范围。
     * @return (lines, contentStart, contentEnd)；`contentStart` 是 `algebra:` 的下一行
     */
    private fun algebraRange(text: String): Triple<List<String>, Int, Int>? {
        val lines = text.lines()
        val speller = lines.indexOfFirst { it.trimEnd() == "speller:" }
        if (speller < 0) return null
        var alg = -1
        for (i in speller + 1 until lines.size) {
            val line = lines[i]
            if (line.isNotEmpty() && !line.startsWith("  ")) break
            val trimmed = line.trimEnd()
            if (trimmed == "  algebra:" || trimmed == "  algebra: []") {
                alg = i
                break
            }
        }
        if (alg < 0) return null
        var end = alg + 1
        while (end < lines.size && (lines[end].startsWith("    ") || lines[end].isBlank())) end++
        // 内容后的空行不属于 algebra 块，避免把下一个小节前的空行吞掉
        while (end > alg + 1 && lines[end - 1].isBlank()) end--
        return Triple(lines, alg + 1, end)
    }

    // ------------------------------------------------------------ pinyin.yaml

    /**
     * 从共享目录的 `pinyin.yaml` 读取所选分组的规则行（原样保留，含引号 / 行内注释）。
     * 分组顺序由 [RimeSchemaOptions.orderedGroups] 决定（模糊音 → 简拼 → 纠错）。
     */
    private fun readGroupRules(sharedDir: File, options: RimeSchemaOptions): List<String> {
        val file = File(sharedDir, "pinyin.yaml")
        val lines = runCatching { file.readLines() }.getOrElse {
            Log.w(TAG, "读取 pinyin.yaml 失败：${it.message}")
            return emptyList()
        }
        val rules = ArrayList<String>()
        options.orderedGroups().forEach { group ->
            val idx = lines.indexOfFirst { it.trimEnd() == "${group.key}:" }
            if (idx < 0) {
                Log.w(TAG, "pinyin.yaml 里没有分组 ${group.key}")
                return@forEach
            }
            var i = idx + 1
            while (i < lines.size) {
                val line = lines[i]
                if (line.isNotEmpty() && !line.startsWith(" ")) break
                val trimmed = line.trimStart()
                if (line.startsWith("    - ")) {
                    rules += trimmed.removePrefix("- ")
                }
                i++
            }
        }
        return rules
    }

    // ------------------------------------------------------------ 九键繁体

    /**
     * 九键影子 schema：让工具栏「简繁切换」在九键下也生效。
     *
     * board_t9 词典里简繁两种字形都在，靠 simplifier filter 统一：
     * 简体时 zh_hans（t2s）把繁体转简体，繁体时 zh_hant（s2t）把简体转繁体，
     * uniquifier 去重。原方案只有 zh_hans filter 且 zh_hant 的 opencc 写的是
     * t2s（复制错误），switches reset 也写死简体，所以繁体开关对九键无效。
     * 这里按开关改写影子文件（不依赖 assets 版本升级，已装机也能生效）。
     */
    private fun writeT9Shadow(sharedDir: File, userDir: File, traditional: Boolean): Boolean {
        val name = "${RimeRuntime.T9_SCHEMA}.schema.yaml"
        val source = File(sharedDir, name)
        if (!source.isFile) {
            Log.w(TAG, "缺少九键方案 $name，跳过繁体影子生成")
            return false
        }
        val text = runCatching { source.readText() }.getOrNull() ?: return false
        return writeShadow(userDir, name, patchT9Schema(text, traditional))
    }

    private fun patchT9Schema(text: String, traditional: Boolean): String {
        val lines = text.lines().toMutableList()
        // switches 里 zh_hant/zh_hans 选项的 reset：0 = 繁体，1 = 简体
        val optionsIndex = lines.indexOfFirst { it.trim() == "- options:" }
        if (optionsIndex >= 0) {
            for (i in optionsIndex + 1 until minOf(optionsIndex + 8, lines.size)) {
                if (lines[i].trim().startsWith("reset:")) {
                    lines[i] = "    reset: ${if (traditional) 0 else 1}"
                    break
                }
            }
        }
        // filters 里补 simplifier@zh_hant（繁体时把简体候选转繁体）
        if (lines.none { it.contains("simplifier@zh_hant") }) {
            val uniquifier = lines.indexOfFirst { it.trim() == "- uniquifier" }
            if (uniquifier >= 0) lines.add(uniquifier, "    - simplifier@zh_hant")
        }
        // zh_hant 段的 opencc 必须是 s2t（简→繁），原文件误写 t2s
        val zhHant = lines.indexOfFirst { it.trimEnd() == "zh_hant:" }
        if (zhHant >= 0) {
            for (i in zhHant + 1 until minOf(zhHant + 6, lines.size)) {
                if (lines[i].contains("opencc_config:")) {
                    lines[i] = lines[i].replace("t2s.json", "s2t.json")
                    break
                }
            }
        }
        return lines.joinToString("\n")
    }

    // ------------------------------------------------------------ 双拼自定义词

    /** 本模块追加进 custom_phrase.txt 的双拼编码行清单（切回全拼 / 换方案时据此清理） */
    private const val DOUBLE_CUSTOM_SIDECAR = "board_double_custom_codes.txt"

    /**
     * 双拼下让自定义词生效：custom_phrase.txt 里存的是全拼编码（如 beijing），
     * 双拼实际敲的是键位编码（自然码 bwjy），table_translator 按输入串匹配，
     * 全拼编码永远命中不了。这里按当前双拼方案的 algebra 键位链把每个
     * 可切分全拼编码转换成双拼编码，**追加**为同一词条的别名行。
     *
     * - 追加行记录在 [DOUBLE_CUSTOM_SIDECAR]，换方案 / 切回全拼时先按清单
     *   精确移除旧追加行，再按新方案重算，不污染全拼编码表；
     * - 数字 / @ 等特殊编码、切不开的编码（简拼别名、英文词）原样不动；
     * - custom_phrase.txt 被词库同步重写后追加行会暂时消失，下次方案同步
     *   （重启输入法 / 改双拼或模糊音 / 设置页重新部署）时自动补回。
     */
    private fun syncDoublePinyinCustomCodes(
        sharedDir: File,
        userDir: File,
        options: RimeSchemaOptions,
    ): Boolean {
        val phraseFile = File(userDir, "${RimeRuntime.CUSTOM_PHRASE_DICT}.txt")
        val sidecar = File(userDir, DOUBLE_CUSTOM_SIDECAR)
        // 读失败必须中止：把 sidecar 读成空会让旧别名变永久条目，
        // 把 custom_phrase 读成空再写回会清空用户自定义词
        val previous = if (sidecar.isFile) {
            runCatching { sidecar.readLines() }.getOrNull()?.toSet() ?: return false
        } else {
            emptySet()
        }
        val current = if (phraseFile.isFile) {
            runCatching { phraseFile.readLines() }.getOrNull() ?: return false
        } else {
            emptyList()
        }
        val base = current.filter { it.isNotBlank() && it !in previous }

        if (!options.shuangpin.isDoublePinyin) {
            // 切回全拼：只清理旧追加行
            if (base != current.filter { it.isNotBlank() }) {
                runCatching {
                    RimeDictionaryBridge.writeTextAtomic(
                        phraseFile,
                        base.joinToString("\n", postfix = "\n"),
                    )
                }.onFailure { Log.e(TAG, "清理双拼自定义编码失败：${it.message}", it) }
            }
            runCatching { sidecar.delete() }
            return true
        }
        if (base.isEmpty()) return true

        val schemeFile = File(sharedDir, "${options.shuangpin.schemaId}.schema.yaml")
        val schemeText = runCatching { schemeFile.readText() }.getOrNull() ?: return false
        val rules = readAlgebraKeyRules(schemeText)
        if (rules.isEmpty()) return false

        val additions = ArrayList<String>()
        val seen = base.toHashSet()
        base.forEach { line ->
            val parts = line.split('\t')
            if (parts.size < 2) return@forEach
            val word = parts[0]
            val code = parts[1].trim().lowercase()
            if (code.isEmpty() || code.any { it < 'a' || it > 'z' }) return@forEach
            val syllables = PinyinSyllables.segment(code).split(' ')
                .filter { it.isNotEmpty() }
            if (syllables.isEmpty() || syllables.any { it !in PinyinSyllables.all }) {
                return@forEach
            }
            val converted = syllables.joinToString("") { applyKeyRules(it, rules) }
            if (converted.isEmpty() || converted == code) return@forEach
            if (converted.any { (it < 'a' || it > 'z') && it != ';' }) return@forEach
            val alias = "$word\t$converted"
            if (seen.add(alias)) additions += alias
        }

        return try {
            // 先写 sidecar 再写正文：崩溃在中间时下次同步能按清单清理/重算，
            // 反过来别名行进了正文却不在清单里，会变永久条目
            RimeDictionaryBridge.writeTextAtomic(
                sidecar,
                if (additions.isEmpty()) "" else additions.joinToString("\n", postfix = "\n"),
            )
            RimeDictionaryBridge.writeTextAtomic(
                phraseFile,
                (base + additions).joinToString("\n", postfix = "\n"),
            )
            Log.i(
                TAG,
                "双拼自定义词编码：${options.shuangpin.label} 追加 ${additions.size} 条别名",
            )
            true
        } catch (throwable: Throwable) {
            Log.e(TAG, "写双拼自定义编码失败：${throwable.message}", throwable)
            false
        }
    }

    /** 双拼方案 algebra 里的键位转换规则（只取 xform / xlit，derive 是别名拼法不参与主编码） */
    private fun readAlgebraKeyRules(schemaText: String): List<String> {
        val (_, start, end) = algebraRange(schemaText) ?: return emptyList()
        val lines = schemaText.lines()
        return lines.subList(start, end)
            .map { it.trim().removePrefix("- ").trim() }
            .filter { it.startsWith("xform/") || it.startsWith("xlit/") }
    }

    /** 把一个全拼音节按双拼键位链转换成键位编码（与 librime 建 prism 时同一套规则） */
    private fun applyKeyRules(syllable: String, rules: List<String>): String {
        var result = syllable
        rules.forEach { rule ->
            val parts = rule.split('/')
            if (parts.size < 4) return@forEach
            when (parts[0]) {
                "xform" -> {
                    val regex = runCatching { Regex(parts[1]) }.getOrNull()
                        ?: return@forEach
                    result = regex.replace(result, parts[2])
                }
                "xlit" -> {
                    val from = parts[1]
                    val to = parts[2]
                    result = result.map { char ->
                        val index = from.indexOf(char)
                        if (index >= 0 && index < to.length) to[index] else char
                    }.joinToString("")
                }
            }
        }
        return result
    }

    // ------------------------------------------------------------ schema list

    /**
     * 写 `default.custom.yaml`：只声明实际打包 + 当前启用的方案。
     *
     * schema_list 决定部署哪些方案；把 7 个双拼全部列进去会让首次部署多编译 7 份 prism，
     * 所以只列当前选中的那一个（切换方案时重写并重新部署）。
     */
    private fun writeDefaultSchemaList(userDir: File, options: RimeSchemaOptions): Boolean {
        val body = buildString {
            append(MARKER).append('\n')
            append("patch:\n")
            append("  schema_list:\n")
            append("    - schema: ").append(RimeRuntime.DEFAULT_SCHEMA).append('\n')
            append("    - schema: luna_pinyin\n")
            // 九键 / 日语方案常驻列表：deploy 会预编译它们的词典（board_t9 / board_jp）
            append("    - schema: ").append(RimeRuntime.T9_SCHEMA).append('\n')
            append("    - schema: ").append(RimeRuntime.JP_SCHEMA).append('\n')
            if (options.shuangpin.isDoublePinyin) {
                append("    - schema: ").append(options.shuangpin.schemaId).append('\n')
            }
        }
        val file = File(userDir, "default.custom.yaml")
        if (file.isFile) {
            val existing = runCatching { file.readText() }.getOrNull() ?: return false
            val firstLine = existing.lineSequence().firstOrNull().orEmpty()
            // 随包资产的 default.custom.yaml 也是 Board 自己的文件，允许接管；
            // 真正用户手写的文件才不覆盖
            if (!firstLine.contains(MARKER) &&
                !firstLine.startsWith("# default.custom.yaml")
            ) {
                Log.w(TAG, "default.custom.yaml 是用户自己的文件，不覆盖")
                return false
            }
        }
        return try {
            RimeDictionaryBridge.writeTextAtomic(file, body)
            true
        } catch (throwable: Throwable) {
            Log.e(TAG, "写 default.custom.yaml 失败：${throwable.message}", throwable)
            false
        }
    }
}
