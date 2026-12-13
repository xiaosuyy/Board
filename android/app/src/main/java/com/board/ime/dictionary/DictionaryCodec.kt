package com.board.ime.dictionary

import com.board.ime.database.entity.DictionaryCodes
import com.board.ime.database.entity.DictionaryEntry
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

/** 支持导入 / 导出的格式 */
enum class DictionaryFormat(
    val label: String,
    val extension: String,
    val mimeType: String,
) {
    TXT("TXT（每行 词条[制表符]编码[制表符]词频[制表符]类型[制表符]启用）", "txt", "text/plain"),
    CSV("CSV（word,code,frequency,type,enabled）", "csv", "text/csv"),
    JSON("JSON（数组，字段 word/code/frequency/type/enabled）", "json", "application/json"),
    RIME_DICT("Rime 词库（词条[制表符]编码[制表符]权重）", "dict.yaml", "text/plain"),
    ;

    companion object {
        fun fromFileName(name: String?): DictionaryFormat? {
            val lower = name?.lowercase() ?: return null
            return when {
                lower.endsWith(".json") -> JSON
                lower.endsWith(".csv") -> CSV
                lower.endsWith(".dict.yaml") || lower.endsWith(".yaml") || lower.endsWith(".yml") -> RIME_DICT
                lower.endsWith(".txt") -> TXT
                else -> null
            }
        }

        fun fromMimeType(mime: String?): DictionaryFormat? = when {
            mime == null -> null
            mime.contains("json", ignoreCase = true) -> JSON
            mime.contains("csv", ignoreCase = true) -> CSV
            mime.startsWith("text/", ignoreCase = true) -> TXT
            else -> null
        }
    }
}

/**
 * 解析出来的一条词。
 *
 * [weight] 是文件里写的原始权重（可为浮点 / 百分比，如 `12.5`、`0.85%`），
 * 大词库写入 Rime 词典时用它保住相对排序；[frequency] 是落进 Room 的
 * 整数词频（由 [weight] 四舍五入，负数只出现在学习词墓碑里）。
 * [enabled] 缺省为 true，导出时四种格式都会写出来，导入时读回来，
 * 保证「导出 → 导入」不丢类型与启用状态。
 */
data class ParsedWord(
    val word: String,
    val code: String?,
    val frequency: Int,
    val type: WordType?,
    val enabled: Boolean = true,
    val weight: Double = frequency.toDouble(),
)

/** 解析结果：[entries] 能用的，[failed] 没解析出来的行数 */
data class ParseOutcome(
    val entries: List<ParsedWord>,
    val failed: Int,
)

/** 文件内容不符合所选格式 */
class DictionaryFormatException(message: String) : Exception(message)

/**
 * 词库文件解析 / 生成。
 *
 * 只做「格式 → 词条」和「词条 → 格式」的转换，不碰数据库。
 * 程度上尽量宽容（空行、注释、多余列都跳过并计入 failed）。
 *
 * 闭环约定（导出什么、导入就读回什么）：
 * - JSON / CSV / TXT 都带 `type` + `enabled`；TXT 是第 4 / 5 列，
 *   老文件只有前 3 列时 type 取默认、enabled 取 true，不受影响
 * - RIME_DICT 是给 librime 的词典格式，只有 词条/编码/权重 三列，
 *   不承载 type / enabled（屏蔽词 / 停用词不会被写进它，见 serialize）
 * - 同词多编码在文件里是一行一个编码，导出时展开、导入时由仓库合并
 * - 编码统一过 [DictionaryCodes.normalize]（ü→v、撇号→空格、去 tab/换行污染）
 */
object DictionaryCodec {

    // ---------------------------------------------------------------- 解析

    /** 根据文件名 / MIME / 内容自动判断格式 */
    fun detect(content: String, fileName: String?, mimeType: String?): DictionaryFormat {
        DictionaryFormat.fromFileName(fileName)?.let { return it }
        DictionaryFormat.fromMimeType(mimeType)?.let { return it }
        val trimmed = content.trimStart()
        return when {
            trimmed.startsWith("[") || trimmed.startsWith("{") -> DictionaryFormat.JSON
            trimmed.lineSequence().firstOrNull()?.contains(',') == true -> DictionaryFormat.CSV
            trimmed.startsWith("---") -> DictionaryFormat.RIME_DICT
            else -> DictionaryFormat.TXT
        }
    }

    fun parse(content: String, format: DictionaryFormat): ParseOutcome = when (format) {
        DictionaryFormat.TXT -> parseDelimited(content, '\t', null, MAX_PHRASE_LENGTH)
        DictionaryFormat.CSV -> parseCsv(content)
        DictionaryFormat.JSON -> parseJson(content)
        DictionaryFormat.RIME_DICT -> parseDelimited(content, '\t', "---", MAX_WORD_LENGTH)
    }

    /**
     * Rime 用户词典导出文件。
     *
     * 注意列顺序：librime 的 `TableDb` 写出时会做一次 `row[0].swap(row[1])`，
     * 所以导出文件是 `词条 \t 编码 \t 次数`（导入时同一份格式也成立）。
     * 次数为负数表示墓碑（已删除 / 已衰减），原样保留给调用方判断，
     * 不在这里过滤 —— 镜像刷新会跳过它，同步则靠它传播删除。
     */
    fun parseRimeUserDict(content: String): ParseOutcome {
        var failed = 0
        val entries = ArrayList<ParsedWord>()
        content.lineSequence().forEach { rawLine ->
            val line = rawLine.trimEnd()
            if (line.isBlank() || line.startsWith("#")) return@forEach
            val columns = line.split('\t')
            if (columns.size < 2) {
                failed++
                return@forEach
            }
            val word = DictionaryCodes.sanitizeWord(columns[0])
            val code = DictionaryCodes.normalize(columns[1])
            if (word.isEmpty() || word.length > MAX_PHRASE_LENGTH) {
                failed++
                return@forEach
            }
            val weight = parseWeight(columns.getOrNull(2))
            entries += ParsedWord(
                word = word,
                code = code.takeIf { it.isNotEmpty() },
                frequency = weight.roundToInt(),
                type = WordType.LEARNED,
                weight = weight,
            )
        }
        return ParseOutcome(entries, failed)
    }

    private fun parseDelimited(
        content: String,
        delimiter: Char,
        headerMarker: String?,
        maxWordLength: Int,
    ): ParseOutcome {
        var failed = 0
        val entries = ArrayList<ParsedWord>()
        var inHeader = headerMarker != null
        content.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty()) return@forEach
            if (line.startsWith("#")) return@forEach
            if (inHeader) {
                // Rime YAML 头以 --- 开头、... 结束；头内行（含 name:/columns: 等）全跳过
                if (line == "...") {
                    inHeader = false
                    return@forEach
                }
                if (line.contains('\t')) {
                    inHeader = false // 无 ... 的旧文件：首个制表符行即词条
                } else {
                    return@forEach
                }
            }
            // 保留空列：词条\t\t词频 时词频不能错位成编码
            val columns = line.split(delimiter).map { it.trim() }
            if (columns.isEmpty()) {
                failed++
                return@forEach
            }
            val word = DictionaryCodes.sanitizeWord(columns[0])
            if (word.isEmpty() || word.length > maxWordLength) {
                failed++
                return@forEach
            }
            val weight = parseWeight(columns.getOrNull(2))
            entries += ParsedWord(
                word = word,
                code = DictionaryCodes.normalize(columns.getOrNull(1)).takeIf { it.isNotEmpty() },
                frequency = weight.roundToInt(),
                // 第 4 列是类型（Board 导出的 TXT / 带类型列的外部文件）；
                // 认不出的类型名不猜，留 null 让仓库用默认类型
                type = columns.getOrNull(3)?.takeIf { it.isNotEmpty() }?.let { parseType(it) },
                enabled = parseEnabled(columns.getOrNull(4)),
                weight = weight,
            )
        }
        return ParseOutcome(entries, failed)
    }

    private fun parseCsv(content: String): ParseOutcome {
        var failed = 0
        val entries = ArrayList<ParsedWord>()
        // 引号内的换行是多行词条本体的一部分（导出时 csvEscape 会加引号），
        // 必须按 CSV 记录切分，不能按物理行切，否则多行词会被拆成两条坏数据
        splitCsvRecords(content).forEach { rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEach
            val columns = splitCsvLine(line)
            if (columns.isEmpty()) return@forEach
            val word = DictionaryCodes.sanitizeWord(columns[0])
            if (word.equals("word", ignoreCase = true)) return@forEach // 表头
            if (word.isEmpty() || word.length > MAX_PHRASE_LENGTH) {
                failed++
                return@forEach
            }
            val weight = parseWeight(columns.getOrNull(2))
            entries += ParsedWord(
                word = word,
                code = DictionaryCodes.normalize(columns.getOrNull(1)).takeIf { it.isNotEmpty() },
                frequency = weight.roundToInt(),
                type = columns.getOrNull(3)?.trim()?.takeIf { it.isNotEmpty() }?.let { parseType(it) },
                enabled = parseEnabled(columns.getOrNull(4)),
                weight = weight,
            )
        }
        return ParseOutcome(entries, failed)
    }

    private fun parseJson(content: String): ParseOutcome {
        val array = try {
            val trimmed = content.trim()
            if (trimmed.startsWith("{")) {
                JSONObject(trimmed).optJSONArray("words") ?: JSONArray(trimmed)
            } else {
                JSONArray(trimmed)
            }
        } catch (throwable: Throwable) {
            throw DictionaryFormatException("JSON 解析失败：${throwable.message}")
        }

        var failed = 0
        val entries = ArrayList<ParsedWord>(array.length())
        for (index in 0 until array.length()) {
            val item = array.opt(index)
            val word = DictionaryCodes.sanitizeWord(
                when (item) {
                    is JSONObject -> item.optString("word")
                    is String -> item
                    else -> ""
                },
            )
            if (word.isEmpty() || word.length > MAX_PHRASE_LENGTH) {
                failed++
                continue
            }
            val obj = item as? JSONObject
            // frequency 可能是浮点（12.5）或百分比字符串（"0.85%"），都保住
            val weight = when {
                obj == null -> 0.0
                obj.has("frequency") && !obj.isNull("frequency") ->
                    parseWeight(obj.opt("frequency")?.toString())
                obj.has("weight") && !obj.isNull("weight") ->
                    parseWeight(obj.opt("weight")?.toString())
                else -> 0.0
            }
            entries += ParsedWord(
                word = word,
                code = DictionaryCodes.normalize(obj?.optString("code"))
                    .takeIf { it.isNotEmpty() },
                frequency = weight.roundToInt(),
                type = obj?.optString("type")?.takeIf { it.isNotEmpty() }?.let { parseType(it) },
                enabled = when {
                    obj == null || !obj.has("enabled") || obj.isNull("enabled") -> true
                    obj.opt("enabled") is Boolean -> obj.optBoolean("enabled", true)
                    else -> parseEnabled(obj.opt("enabled")?.toString())
                },
                weight = weight,
            )
        }
        return ParseOutcome(entries, failed)
    }

    /** 类型名 / 中文标签都认；认不出返回 null（不默认成 CUSTOM，避免把屏蔽词猜成候选词） */
    private fun parseType(value: String): WordType? {
        val trimmed = value.trim()
        return WordType.entries.firstOrNull {
            it.name.equals(trimmed, ignoreCase = true) || it.label == trimmed
        }
    }

    /** enabled 列的宽容解析：1/true/yes/启用 为真，0/false/no/停用 为假，缺省为真 */
    fun parseEnabled(value: String?): Boolean = when (value?.trim()?.lowercase()) {
        null, "" -> true
        "0", "false", "no", "off", "停用", "禁用", "否" -> false
        else -> true
    }

    /** 按 CSV 记录切分：引号内的换行不切（多行词条），引号外的 \r\n / \n 才是记录边界 */
    private fun splitCsvRecords(content: String): List<String> {
        val records = ArrayList<String>()
        val current = StringBuilder()
        var inQuotes = false
        var index = 0
        while (index < content.length) {
            val ch = content[index]
            when {
                ch == '"' && inQuotes && content.getOrNull(index + 1) == '"' -> {
                    current.append("\"\"")
                    index++
                }
                ch == '"' -> {
                    inQuotes = !inQuotes
                    current.append(ch)
                }
                (ch == '\n' || ch == '\r') && !inQuotes -> {
                    if (ch == '\r' && content.getOrNull(index + 1) == '\n') index++
                    records += current.toString()
                    current.setLength(0)
                }
                else -> current.append(ch)
            }
            index++
        }
        if (current.isNotEmpty()) records += current.toString()
        return records
    }

    private fun splitCsvLine(line: String): List<String> {
        val result = ArrayList<String>()
        val current = StringBuilder()
        var inQuotes = false
        var index = 0
        while (index < line.length) {
            val ch = line[index]
            when {
                ch == '"' && inQuotes && line.getOrNull(index + 1) == '"' -> {
                    current.append('"')
                    index++
                }
                ch == '"' -> inQuotes = !inQuotes
                ch == ',' && !inQuotes -> {
                    result += current.toString()
                    current.setLength(0)
                }
                else -> current.append(ch)
            }
            index++
        }
        result += current.toString()
        return result
    }

    /**
     * 权重解析：整数 / 浮点 / 百分比 / `c=次数` 都认。
     *
     * 百分比保留数值本身（`0.85%` → 0.85）：同一份词库里相对顺序不变，
     * 写回 Rime 词典时仍是合法权重；若除以 100，整份词库权重会被压到
     * 接近 0、内部排序全丢。解析不了返回 0（由部署侧按音节数补权重）。
     */
    fun parseWeight(value: String?): Double {
        val raw = value?.trim()?.removePrefix("c=")?.trim()?.removeSuffix("%")?.trim()
            ?: return 0.0
        if (raw.isEmpty()) return 0.0
        return raw.toDoubleOrNull()?.takeIf { it.isFinite() } ?: 0.0
    }

    /** 权重写回文本：整数不带小数点，浮点保留原精度（去掉无意义的尾零） */
    fun formatWeight(weight: Double): String = when {
        !weight.isFinite() -> "0"
        weight == weight.roundToInt().toDouble() -> weight.roundToInt().toString()
        else -> weight.toString()
    }

    // ---------------------------------------------------------------- 生成

    /**
     * 词条 → 文件文本。同词多编码展开成多行（一行一个编码）。
     *
     * RIME_DICT 只有三列且是给 librime 当候选词典用的：屏蔽词、停用词、
     * 无编码死词一律不写进去 —— 否则屏蔽词会反过来变成候选。
     * 其余格式带 type + enabled，导入时原样读回。
     * 多行词条：JSON / CSV（引号包裹）无损保留换行；TXT 是逐行格式，
     * 换行只能合并成空格（要无损备份多行词请用 JSON / CSV）。
     */
    fun serialize(entries: List<DictionaryEntry>, format: DictionaryFormat): String {
        val rows = expandRows(entries, format)
        return when (format) {
            DictionaryFormat.JSON -> JSONArray().apply {
                rows.forEach { row ->
                    put(
                        JSONObject().apply {
                            put("word", row.word)
                            row.code?.takeIf { it.isNotEmpty() }?.let { put("code", it) }
                            put("frequency", row.frequency)
                            put("type", row.type.name)
                            put("enabled", row.enabled)
                        },
                    )
                }
            }.toString(2)

            DictionaryFormat.CSV -> buildString {
                appendLine("word,code,frequency,type,enabled")
                rows.forEach { row ->
                    appendLine(
                        listOf(
                            csvEscape(DictionaryCodes.sanitizeWord(row.word)),
                            csvEscape(row.code.orEmpty()),
                            row.frequency.toString(),
                            row.type.name,
                            if (row.enabled) "1" else "0",
                        ).joinToString(","),
                    )
                }
            }

            DictionaryFormat.TXT -> buildString {
                rows.forEach { row ->
                    append(DictionaryCodes.sanitizeWordForLine(row.word))
                    append('\t')
                    append(row.code.orEmpty())
                    append('\t')
                    append(row.frequency)
                    append('\t')
                    append(row.type.name)
                    append('\t')
                    append(if (row.enabled) "1" else "0")
                    append('\n')
                }
            }

            DictionaryFormat.RIME_DICT -> buildString {
                append("---\n")
                append("name: board_export\n")
                append("version: \"1\"\n")
                append("sort: by_weight\n")
                append("use_preset_vocabulary: false\n")
                append("columns:\n  - text\n  - code\n  - weight\n")
                append("...\n")
                rows.forEach { row ->
                    append(DictionaryCodes.sanitizeWordForLine(row.word))
                    append('\t')
                    append(row.code.orEmpty())
                    append('\t')
                    append(row.frequency)
                    append('\n')
                }
            }
        }
    }

    /** 展开成「一行一个编码」；[format] 决定哪些行能写出去 */
    private fun expandRows(
        entries: List<DictionaryEntry>,
        format: DictionaryFormat,
    ): List<DictionaryEntry> {
        val rows = ArrayList<DictionaryEntry>()
        entries.forEach { entry ->
            if (entry.isDeleted || entry.word.isBlank()) return@forEach
            if (format == DictionaryFormat.RIME_DICT) {
                // 屏蔽词 / 停用词 / 无编码词写进 Rime 词典就会变成候选，绝不写
                if (!entry.enabled || entry.type == WordType.BLOCKED) return@forEach
                entry.codes.forEach { code -> rows += entry.copy(code = code) }
            } else {
                if (entry.codes.isEmpty()) {
                    // 无编码：只有屏蔽词有效，其余是死词，不导出也不计数
                    if (entry.type == WordType.BLOCKED) rows += entry.copy(code = null)
                } else {
                    entry.codes.forEach { code -> rows += entry.copy(code = code) }
                }
            }
        }
        return rows
    }

    /** 导出行数（与 [serialize] 实际写出的行数一致，供计数如实展示） */
    fun serializedRowCount(entries: List<DictionaryEntry>, format: DictionaryFormat): Int =
        expandRows(entries, format).size

    private fun csvEscape(value: String): String =
        if (value.contains(',') || value.contains('"') || value.contains('\n')) {
            "\"${value.replace("\"", "\"\"")}\""
        } else {
            value
        }

    /** Rime 候选词典的单行词条上限：超过基本是垃圾行，不进候选词库 */
    const val MAX_WORD_LENGTH = 64

    /**
     * 用户词条（自定义 / 固定 / 常用语 / 屏蔽 / 学习）上限。
     * 多行长句 / 地址可以远超 64 字：手动添加、JSON / CSV / TXT 导出再导入
     * 必须同一上限，否则「能加、能导出、导不回来」。超过此值按坏数据拒绝并计数。
     */
    const val MAX_PHRASE_LENGTH = 512
}
