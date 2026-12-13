package com.board.ime.dictionary

import android.util.Log
import com.board.ime.database.entity.DictionaryCodes
import com.board.ime.engine.rime.RimeRuntime
import com.board.ime.engine.rime.RimeSchemaOptions
import com.board.ime.engine.rime.ShuangpinScheme
import java.io.BufferedWriter
import java.io.File
import java.util.zip.GZIPInputStream

/**
 * 大型词库与 Rime 之间的桥。
 *
 * ## 三段式
 * 1. **长期存储**：`imported/<sha256>.dict.yaml.gz`（见 [DictionaryStore]）
 * 2. **部署**：解压成 `<user_dir>/imported/<逻辑名>.dict.yaml` —— 注意部署时会**重写头部**，
 *    把 `name:` 改成逻辑 dictionary 名，这样 schema 里的 `dictionary: <逻辑名>` 才能对上
 * 3. **schema 挂接**：写 `luna_pinyin_simp.custom.yaml`（Rime 官方 patch 机制），
 *    把大型词典作为**额外词源**追加进 translators，不替换任何原有内容
 *
 * ## 目录约定
 * 逻辑 dictionary 名和物理文件是两个概念：
 * - 逻辑名：`board_import_<hash前12>`（喂给 Rime 的 `dictionary:`）
 * - 物理文件：`<hash>.dict.yaml.gz`（长期存储）；部署时生成 `<逻辑名>.dict.yaml`（临时）
 *
 * ## 安全
 * - 部署成功 **且 `table.bin` 已生成** 才删临时文件、才把 `ready` 置 1
 * - 任何一步失败：gz 不动、`build/` 不动、userdb 不动、原有 schema 不被覆盖
 * - `custom.yaml` 只在不存在（或就是 Board 生成的）时才写，绝不覆盖用户自己的 patch
 */
object RimeDictionaryBridge {

    private const val TAG = "BoardDictRime"

    /** Board 的 patch 文件标记：用于判断这个 custom.yaml 是不是我们写的 */
    const val PATCH_MARKER = "# Managed by Board (auto-generated, do not edit)"

    /** 默认方案（当前唯一启用） */
    const val DEFAULT_SCHEMA = "luna_pinyin_simp"

    /**
     * 自动部署的条目上限。
     *
     * 60 万条让 librime 构建索引时内存与耗时都不可控，所以超过这个规模
     * 不在「同步/启动」路径里自动部署，由用户点「部署到 Rime」显式触发。
     */
    const val AUTO_DEPLOY_MAX_ENTRIES = 120_000

    /**
     * **仅用于显式部署**的规模上限（比自动部署宽松得多）。
     *
     * 超过它时仍然允许尝试，但会在日志里给出明确提示 —— 60 万条属于这个区间。
     */
    const val MANUAL_DEPLOY_WARN_ENTRIES = 1_000_000

    fun directory(userDir: File): File = File(userDir, "imported")

    /**
     * 逻辑 dictionary 名：由内容 SHA-256 派生，稳定且合法
     * （只含小写字母 / 数字 / 下划线，符合 Rime 命名规则）。
     */
    fun logicalDictionaryName(source: DictionarySource): String {
        // hash / remoteId 可能来自远端清单：只留字母数字，防路径穿越与 YAML 注入
        val suffix = source.hash.filter { it.isLetterOrDigit() }.take(12)
            .ifBlank { source.remoteId.filter { it.isLetterOrDigit() }.take(24) }
            .ifBlank { source.id.toString() }
        return "board_import_${suffix.lowercase()}"
    }

    /** 部署时生成的物理文件名（临时；名字必须与逻辑名一致，Rime 靠它找词典） */
    fun rimeDictName(source: DictionarySource): String = logicalDictionaryName(source) + ".dict.yaml"

    /**
     * **占位方案**文件名：`<逻辑名>.schema.yaml`。
     *
     * librime 的 `schema/dependencies` 里列的名字，deployer 会当作**方案**去找
     * `<名字>.schema.yaml`；找到就把该方案的 `translator.dictionary` 预编译成
     * `build/<名字>.table.bin`（官方 `stroke` 就是这么被编译出来的），
     * 找不到只打印 `missing input schema; skipped unsatisfied dependency`。
     *
     * 真机 + librime INFO 日志实测：只给 `.dict.yaml` 时 3 个导入词库全部被 skip，
     * deploy 里**没有任何** `board_import_*.table.bin`。所以这个占位方案是必需的。
     *
     * 它**不会**出现在方案列表里（列表由 `schema_list` 决定），只是词典的挂载点。
     */
    fun rimeSchemaName(source: DictionarySource): String = logicalDictionaryName(source) + ".schema.yaml"

    fun rimeSchemaFile(userDir: File, source: DictionarySource): File =
        File(userDir, rimeSchemaName(source))

    /**
     * 临时工作文件放在**用户目录根**（与 luna_pinyin.dict.yaml 同级）。
     *
     * 放在 `imported/` 子目录里时 librime 没有为它建表（实测），
     * 根目录是 Rime 词典的传统位置，最保险。
     */
    fun rimeDictFile(userDir: File, source: DictionarySource): File =
        File(userDir, rimeDictName(source))

    /** Rime 的部署产物路径（用于确认 table.bin 真的生成了） */
    fun tableFile(userDir: File, source: DictionarySource): File =
        File(File(userDir, "build"), logicalDictionaryName(source) + ".table.bin")

    /**
     * 部署前准备：把 gz 解压成 Rime 能读的 `<逻辑名>.dict.yaml`。
     *
     * **头部会被重写**：用逻辑 dictionary 名作为 `name:`，正文（词条）从 gz 里流式拷贝，
     * 跳过 gz 自己的旧头部。全程流式，不把 20MB 文本读进内存。
     *
     * @return 解压出的文件；失败返回 null（gz 不动）
     */
    fun stageForDeploy(userDir: File, source: DictionarySource, importedDir: File): File? {
        val stored = File(source.path)
        if (!stored.isFile) {
            Log.w(TAG, "数据源文件不存在：${stored.absolutePath}")
            return null
        }
        val target = rimeDictFile(userDir, source)
        target.parentFile?.mkdirs()
        val logical = logicalDictionaryName(source)

        return try {
            // gz 与未迁移的旧文件走同一条过滤管线：旧文件直接拷贝会把
            // 屏蔽词 / 停用词 / 无编码死词原样喂给 Rime 变成候选，
            // 头部 name 也对不上逻辑词典名。
            val input = if (DictionaryStore.isCompressedStore(stored)) {
                GZIPInputStream(stored.inputStream().buffered(), BUFFER)
            } else {
                stored.inputStream().buffered()
            }
            var entries = 0
            input.bufferedReader().use { reader ->
                BufferedWriter(target.writer(), BUFFER).use { writer ->
                    writer.write(header(logical, source))
                    var inBody = false
                    var sawHeaderEnd = false
                    reader.forEachLine { line ->
                        if (!inBody) {
                            when {
                                line.trim() == "..." -> {
                                    inBody = true
                                    sawHeaderEnd = true
                                }
                                // 无 YAML 头的旧文件：首个制表符行即词条
                                line.contains('\t') -> inBody = true
                                else -> return@forEachLine
                            }
                            if (sawHeaderEnd) return@forEachLine
                        }
                        if (line.isNotBlank()) {
                            val normalized = normalizeEntry(line) ?: return@forEachLine
                            writer.write(normalized)
                            writer.write("\n")
                            entries++
                            // 条目上限：gzip 炸弹 / 异常大文件不能把磁盘与部署拖死
                            if (entries > MAX_STAGED_ENTRIES) {
                                throw IllegalStateException("词条数超过部署上限")
                            }
                        }
                    }
                }
            }
            Log.i(TAG, "已解压待部署：${target.name}（$entries 条，${target.length()} B）")
            if (entries == 0 || target.length() <= 0L) {
                // 一条有效词都没有：部署了也是空词典，不能标记 ready 假装接入
                Log.w(TAG, "数据源无有效词条，跳过部署：${source.name}")
                target.delete()
                return null
            }
            // 占位方案必须一起就位，否则 deployer 会把词典当成「缺失的方案」跳过
            writePlaceholderSchema(userDir, source)
            target
        } catch (throwable: Throwable) {
            Log.e(TAG, "解压失败：${throwable.message}", throwable)
            runCatching { target.delete() }
            null
        }
    }

    /**
     * 写「占位方案」`<逻辑名>.schema.yaml`，只为让 librime 在部署阶段预编译它的词典。
     *
     * 内容刻意做成一具备最小可用结构的方案（speller + segmentors + script_translator），
     * 万一被 Rime 当成真方案编译也不会报错；但它**不在** `schema_list` 里，用户看不到。
     */
    private fun writePlaceholderSchema(userDir: File, source: DictionarySource) {
        val logical = logicalDictionaryName(source)
        val body = buildString {
            append("---\n")
            append("# Board 自动生成：仅是导入词库的挂载点，用于在部署阶段预编译词典。\n")
            append("# 它不在 schema_list 里，不会出现在方案列表中；请不要手工修改。\n")
            // 注意：Rime 方案文件要求 schema_id / name / version / dependencies 都放在 `schema:` 段里
            // （真机实测：写在顶层会被 deployer 判为 invalid schema definition 而整个编译失败）
            append("schema:\n")
            append("  schema_id: ").append(logical).append('\n')
            append("  name: \"导入词库 ").append(logical).append("\"\n")
            append("  version: \"").append(source.version).append("\"\n")
            append("  author:\n    - Board\n")
            append("  description: |\n    Board 导入词库的挂载点，不用于日常输入。\n")
            append("  dependencies: []\n")
            append("translator:\n")
            append("  dictionary: ").append(logical).append('\n')
            append("  enable_completion: false\n")
            append("  enable_sentence: false\n")
            append("  enable_encoder: false\n")
            append("  enable_user_dict: false\n")
            append("speller:\n")
            append("  alphabet: zyxwvutsrqponmlkjihgfedcba\n")
            append("  delimiter: \" '\"\n")
            append("engine:\n")
            append("  processors:\n")
            append("    - ascii_composer\n")
            append("    - recognizer\n")
            append("    - key_binder\n")
            append("    - speller\n")
            append("    - punctuator\n")
            append("    - selector\n")
            append("    - navigator\n")
            append("    - express_editor\n")
            append("  segmentors:\n")
            append("    - ascii_segmentor\n")
            append("    - matcher\n")
            append("    - abc_segmentor\n")
            append("    - punct_segmentor\n")
            append("    - fallback_segmentor\n")
            append("  translators:\n")
            append("    - punct_translator\n")
            append("    - script_translator\n")
            append("...\n")
        }
        val file = rimeSchemaFile(userDir, source)
        runCatching { file.writeText(body) }
            .onFailure { Log.w(TAG, "写占位方案失败：${file.name}（${it.message}）") }
    }

    /**
     * 把原始词库行规整成 Rime 需要的 `词条 <TAB> 编码 <TAB> 词频`。
     *
     * 真机实测：导入进来的词库有两种排布
     *   · `词条\t编码\t词频`（Board 自己导出的）
     *   · `编码\t词条\tzh-CN\t\t词频`（外部词库：编码在前，还多一个语言列）
     * 如果部署时只改头部、正文照抄，Rime 会把拉丁拼音当成"词条"、中文当成"编码"，
     * 整份词典作废 —— 表现为 deploy 报成功但 build/ 里**没有任何产物**。
     * 所以这里按内容判断列序并归一化（已存的 gz 因此不用重新导入即可生效）。
     */
    internal fun normalizeEntry(line: String): String? {
        val fields = line.split('\t')
        if (fields.size < 2) return null
        val first = fields[0].trim()
        val second = fields[1].trim()
        fun isCjkLike(s: String): Boolean = s.any {
            it.code in 0x4E00..0x9FFF || it.code in 0x3400..0x4DBF ||
                it.code in 0x3040..0x30FF || it.code in 0xAC00..0xD7AF ||
                it.code in 0xF900..0xFAFF
        }
        val firstIsCjk = isCjkLike(first)
        val secondIsCjk = isCjkLike(second)
        // 编码在前（第一个字段不是汉字、第二个是汉字）→ 交换
        val swapped = !firstIsCjk && secondIsCjk
        val text = DictionaryCodes.sanitizeWordForLine(if (swapped) second else first)
        val rawCode = if (swapped) first else second
        if (text.isEmpty() || text.length > DictionaryCodec.MAX_WORD_LENGTH) return null
        if (rawCode.length > 128) return null

        // Board 导出的带类型列文件（词条\t编码\t词频\t类型\t启用）：
        // 屏蔽词 / 学习词 / 停用词绝不能进 Rime 词典变成候选
        val typeField = fields.getOrNull(3)?.trim()
        if (!swapped && typeField != null) {
            val type = WordType.entries.firstOrNull {
                it.name.equals(typeField, ignoreCase = true) || it.label == typeField
            }
            if (type == WordType.BLOCKED || type == WordType.LEARNED ||
                type == WordType.SYSTEM
            ) {
                return null
            }
            // 启用列明确写了停用就丢弃，哪怕类型列认不出来
            if (!DictionaryCodec.parseEnabled(fields.getOrNull(4))) {
                return null
            }
        }

        // 编码归一化：ü→v、撇号→空格、去 tab/换行污染；无编码是死词，不计数不部署
        val code = PinyinSyllables.segment(DictionaryCodes.normalize(rawCode))
        if (code.isBlank()) return null

        // 权重：标准排布在第 3 列（可为浮点 / 百分比，保住相对排序）；
        // 外部排布（编码\t词条\tzh-CN\t\t词频）取最后一个能解析的字段。
        val rawWeight = if (swapped) {
            fields.drop(2).lastOrNull { DictionaryCodec.parseWeight(it) != 0.0 }
                ?.let { DictionaryCodec.parseWeight(it) } ?: 0.0
        } else {
            DictionaryCodec.parseWeight(fields.getOrNull(2))
        }
        // 负权重是学习词墓碑：绝不能被补成正权重重新变成候选
        if (rawWeight < 0) return null
        val weight = if (rawWeight > 0) {
            // 封顶到与 board_ext 同量级：导入词只补覆盖面，
            // 自带的大词频不能压过基础常用词（见 EXTRA_QUALITY 说明）
            minOf(rawWeight, MAX_EXTRA_WEIGHT)
        } else {
            weightForEntry(code).toDouble()
        }
        return "$text\t$code\t${DictionaryCodec.formatWeight(weight)}"
    }

    /**
     * 外部词库普遍不给词频（整列都是 0）。原样写 0 的话，扩展词库内部就完全没有排序依据，
     * 专名 / 古籍 / 生僻长词会和日常词平起平坐地被随机排在一起。
     *
     * 这里用**音节数**做一个很轻的近似：短词通常是日常词，长词多是专名 / 古语 / 书名，
     * 正好对应「常用扩展词 > 低频扩展词」。真实词频存在时（> 0）优先用真实值。
     */
    private fun weightForEntry(code: String): Int =
        ExtraDictWeighting.weightForSyllables(code.count { it == ' ' } + 1)

    /** 清理临时解压出来的工作文件（**gz 保留**）：词典本体 + 占位方案 */
    fun removeStaged(userDir: File, source: DictionarySource) {
        runCatching { rimeDictFile(userDir, source).takeIf { it.exists() }?.delete() }
        runCatching { rimeSchemaFile(userDir, source).takeIf { it.exists() }?.delete() }
    }

    /** 逻辑词典的 YAML 头 */
    private fun header(logicalName: String, source: DictionarySource): String = buildString {
        append("---\n")
        append("name: ").append(logicalName).append('\n')
        append("version: \"").append(source.version).append("\"\n")
        append("sort: by_weight\n")
        append("use_preset_vocabulary: false\n")
        append("columns:\n  - text\n  - code\n  - weight\n")
        append("...\n")
    }

    fun canAutoDeploy(source: DictionarySource): Boolean =
        source.enabled && source.entryCount in 1..AUTO_DEPLOY_MAX_ENTRIES

    fun isRimeReady(): Boolean = RimeRuntime.userDataDir() != null

    /**
     * 写 schema patch：把大型词典作为**额外词源**追加到 translators。
     *
     * 使用 Rime 官方机制 —— `luna_pinyin_simp.schema.yaml` 里本来就有
     * `__patch: - luna_pinyin_simp.custom:/patch?`，所以我们只写这个 custom 文件，
     * **不动原始 schema**，升级 Rime / 重新释放资源后修改依然有效。
     *
     * 模糊音分组与简体 / 繁体由 [options] 决定（12 组单独开关）。
     * 注意：模糊音规则本身由用户目录的 `luna_pinyin.schema.yaml` 影子文件注入
     * （见 [RimeSchemaBuilder]），这里不再写 `speller/algebra`。
     *
     * @return true = patch 已就位（或本来就是我们写的）；false = 存在用户自己的同文件，未覆盖
     */
    fun applySchemaPatch(
        userDir: File,
        sources: List<DictionarySource>,
        options: RimeSchemaOptions = RimeSchemaOptions(),
        extraQuality: Double = EXTRA_QUALITY,
    ): Boolean {
        // 数据源 enabled 必须被消费：停用的词库不挂 translator，
        // 重新写 patch 后它的候选就消失（而不是只改个标志位没人看）
        val sources = sources.filter { it.enabled }
            .distinctBy { logicalDictionaryName(it) }
        val file = File(userDir, "$DEFAULT_SCHEMA.custom.yaml")
        if (file.isFile) {
            // 读失败 ≠ 没有标记：读不出来就绝不覆盖用户文件
            val existing = runCatching { file.readText() }.getOrNull() ?: return false
            if (!existing.lineSequence().firstOrNull().orEmpty().contains(PATCH_MARKER)) {
                Log.w(TAG, "已存在用户自己的 ${file.name}，不覆盖（请手动加入词典引用）")
                return false
            }
        }
        val body = buildString {
            append(PATCH_MARKER).append('\n')
            append("patch:\n")
            // 单页候选数（Rime 一次生成多少候选，≠ UI 一屏可见数量）。
            // ⚠️ 用户目录里的同名文件会**顶掉**资产目录里的那一份（Rime 不会把两份 patch 合并），
            // 资产版 luna_pinyin_simp.custom.yaml 里写的也是 menu/page_size: 100；
            // 这里必须显式重复这个设置，否则会掉回 default.yaml 的默认值 5。
            // 取 100：候选栏横向滑动看前 50（CandidateBar.MAX_CANDIDATES），
            // 点 ∨ 展开后 CandidateGridPanel 铺出全部 100 个。页大小减半后
            // 靠候选层质量控制（精确优先 + 派生候选封顶）保证不凑数。
            append("  menu/page_size: 100\n")
            // 简体 / 繁体：luna_pinyin.schema 的开关 2 是字形选择（0=傳統漢字，1=简化字）。
            append("  switches/@2/reset: ").append(if (options.traditional) 0 else 1).append('\n')
            appendTranslatorSettings()
            // 模糊音 + 简拼 + 纠错：由影子 base schema 注入，这里只保留说明
            // （见 RimeSchemaBuilder.replaceAlgebra）。
            // 特殊自定义编码（`@` 等）需要能进入 composing，见下方 alphabet / recognizer。
            // ------------------------------------------------------------------
            append("  \"speller/alphabet\": \"zyxwvutsrqponmlkjihgfedcba@0123456789._-\"\n")
            append("  \"recognizer/patterns/custom_code\": \"^[0-9@][0-9A-Za-z@._-]*$\"\n")
            appendBoardTranslators(sources, extraQuality = extraQuality)
        }
        return try {
            writeTextAtomic(file, body)
            Log.i(TAG, "已写入 schema patch：${file.name}（${sources.size} 个额外词源）")
            true
        } catch (throwable: Throwable) {
            Log.e(TAG, "写 schema patch 失败：${throwable.message}", throwable)
            false
        }
    }

    /**
     * 双拼方案的 patch：与全拚共用 board_common / 导入词库 / 用户词，
     * 并切换简体开关。拼写运算（键位 + 模糊音）由影子 schema 提供。
     */
    fun applyDoublePinyinPatch(
        userDir: File,
        scheme: ShuangpinScheme,
        sources: List<DictionarySource>,
        options: RimeSchemaOptions,
        extraQuality: Double = EXTRA_QUALITY,
    ): Boolean {
        if (!scheme.isDoublePinyin) return true
        val sources = sources.filter { it.enabled }
            .distinctBy { logicalDictionaryName(it) }
        val file = File(userDir, "${scheme.schemaId}.custom.yaml")
        if (file.isFile) {
            val existing = runCatching { file.readText() }.getOrNull() ?: return false
            if (!existing.lineSequence().firstOrNull().orEmpty().contains(PATCH_MARKER)) {
                Log.w(TAG, "已存在用户自己的 ${file.name}，不覆盖")
                return false
            }
        }
        val body = buildString {
            append(PATCH_MARKER).append('\n')
            append("patch:\n")
            append("  menu/page_size: 100\n")
            // 双拼方案的开关 2 是 simplification（0=漢字，1=汉字）
            append("  switches/@2/reset: ").append(if (options.traditional) 0 else 1).append('\n')
            appendTranslatorSettings()
            // 字母表保留方案自己的分号（微软 / 搜狗 / 紫光用 ; 表示 ing），再并入自定义编码字符
            append("  \"speller/alphabet\": \"zyxwvutsrqponmlkjihgfedcba;@0123456789._-\"\n")
            append("  \"recognizer/patterns/custom_code\": \"^[0-9@][0-9A-Za-z@._-]*$\"\n")
            append("  custom_phrase:\n")
            append("    dictionary: \"\"\n")
            append("    user_dict: custom_phrase\n")
            append("    db_class: stabledb\n")
            append("    enable_completion: false\n")
            append("    enable_sentence: false\n")
            // initial_quality 由 appendTranslatorSettings 统一写
            // custom_phrase/initial_quality: 10000000，这里不再重复写 1，
            // 避免同一配置两个值、谁生效看合并顺序。
            // 只写一个 `engine/translators/+` 列表：custom_phrase + board_common + board_modern + 导入词库
            // （YAML 里重复的同一个 key 会互相覆盖）
            append("  \"engine/translators/+\":\n")
            append("    - table_translator@custom_phrase\n")
            append("    - script_translator@board_common\n")
            append("    - script_translator@board_modern\n")
            append("    - script_translator@board_ext\n")
            sources.forEach { source ->
                append("    - script_translator@").append(translatorName(source)).append('\n')
            }
            appendBoardTranslators(sources, includeTranslatorList = false, extraQuality = extraQuality)
        }
        return try {
            writeTextAtomic(file, body)
            Log.i(TAG, "已写入双拼 patch：${file.name}")
            true
        } catch (throwable: Throwable) {
            Log.e(TAG, "写双拼 patch 失败：${throwable.message}", throwable)
            false
        }
    }

    /** 用户词优先 / 学习 / 整句 / 前缀补全 —— 两种方案共用。 */
    private fun StringBuilder.appendTranslatorSettings() {
        // 显式开启用户词典学习：选过的候选会被记录并加权，越用越靠前。
        append("  \"translator/enable_user_dict\": true\n")
        // 整句候选：xiangquzijieshangban → 想去字节上班。
        append("  \"translator/enable_sentence\": true\n")
        // 前缀补全：输入前缀即可给出更长的词 / 词组。
        append("  \"translator/enable_completion\": true\n")
        // 拼写纠错：librime 原生 corrector（编辑距离近似搜索），打错个别字母也出正确候选。
        append("  \"translator/enable_correction\": true\n")
        // comment = 候选真实编码，供候选层精确优先重排（见 CandidateRanking）。
        // librime 1.16.1 源码（script_translator.cc GetOriginalSpelling）：
        // 只有候选编码长度 <= spelling_hints 时才生成 comment，默认值 0
        // 意味着永远不生成——这是重排此前一直拿不到数据的原因，必须显式给足。
        append("  \"translator/spelling_hints\": 100\n")
        // 精确候选默认不带 comment（拼写与预编辑相同就不生成），展开面板
        // 按音节拆解选词需要每个候选的真实编码，强制全部生成。
        append("  \"translator/always_show_comments\": true\n")
        append("  \"translator/comment_format\":\n")
        append("    - xform/^(.+)$/$1/\n")
        // 候选质量 = 词频/1e8 + initial_quality（librime script_translator）。
        // 主词库 / board_common / board_modern 的 initial_quality 统一为 0，
        // 跨词库纯按词频融合排序；此前主词库与 board_common 为 1、board_modern
        // 为 0，等于一道硬分层：常用词库的低频词永远压过现代词库的高频词。
        append("  \"translator/initial_quality\": 0\n")
        // 用户词优先：custom_phrase 的权重明显高于基础词频。
        append("  \"custom_phrase/initial_quality\": 10000000\n")
    }

    /** board_common 现代常用词 + 用户导入的大型词库。 */
    private fun StringBuilder.appendBoardTranslators(
        sources: List<DictionarySource>,
        includeTranslatorList: Boolean = true,
        extraQuality: Double = EXTRA_QUALITY,
    ) {
        // 现代常用词补充词源：board_common（essay.txt 高频 2–4 字词）+ board_modern（现代大词库）
        if (includeTranslatorList) {
            append("  \"engine/translators/+\":\n")
            append("    - script_translator@board_common\n")
            append("    - script_translator@board_modern\n")
            append("    - script_translator@board_ext\n")
            sources.forEach { source ->
                append("    - script_translator@").append(translatorName(source)).append('\n')
            }
        }
        append("  board_common:\n")
        append("    dictionary: board_common\n")
        append("    enable_correction: true\n")
        // 未打完补全覆盖常用词库（4 万条，性能可控）
        append("    enable_completion: true\n")
        append("    enable_sentence: false\n")
        // 用户词典学习：选过的词会被记录并加权，越用越靠前（与主词库一致）。
        // 此前关闭导致现代词库的词永远学不会、排序不随使用改善。
        append("    enable_user_dict: true\n")
        append("    enable_encoder: false\n")
        append("    initial_quality: 0\n")
        // comment 必须是候选真实编码，候选层靠它把精确候选排在纠错派生候选
        // 之前（见 CandidateRanking）；界面不显示 comment。
        // spelling_hints 是生成 comment 的门槛（默认 0 = 永不生成），必须给足。
        append("    spelling_hints: 100\n")
        append("    always_show_comments: true\n")
        append("    comment_format:\n")
        append("      - xform/^(.+)$/$1/\n")
        // board_modern：现代常用词大词库，补齐手机/电脑/快递等日常词；与基础词库同权竞争
        append("  board_modern:\n")
        append("    dictionary: board_modern\n")
        append("    enable_correction: true\n")
        // modern 不开 completion（性能评估后只关它、保留 common）：
        // board_modern 55.5 万条，是 board_common（4.0 万条）的约 14 倍；
        // 每键已有主词库/common/modern/ext 四个 translator 且都开纠错，
        // 再让最大词库做前缀补全展开，短前缀（x / xi）时匹配集最大、
        // 恰是每键必经路径。关掉只损失「未打完前缀补出 modern 独有长词」，
        // 精确/简拼/纠错不受影响；想去等高频长词在 common 里有，
        // 主词库与 common 的 completion 仍覆盖日常补全。
        append("    enable_completion: false\n")
        append("    enable_sentence: false\n")
        append("    enable_user_dict: true\n")
        append("    enable_encoder: false\n")
        append("    initial_quality: 0\n")
        append("    spelling_hints: 100\n")
        append("    always_show_comments: true\n")
        append("    comment_format:\n")
        append("      - xform/^(.+)$/$1/\n")
        // board_ext：扩展词库（雾凇拼音 cn_dicts/ext，33.8 万条生僻词/专名，
        // 权重为平坦的 100，质量=100/1e8，天然低于主词库绝大多数精确词）。
        // initial_quality 必须为 0：取负值会让扩展候选在 librime 一页
        // 100 个的选举阶段就被挤掉，覆盖缺口填不上。不开启纠错，
        // 避免生僻词以纠错派生形式污染候选。
        append("  board_ext:\n")
        append("    dictionary: board_ext\n")
        // 纠错开启：生僻词打错也能出；派生候选有封顶+精确优先兜底，不污染首选
        append("    enable_correction: true\n")
        append("    enable_completion: false\n")
        append("    enable_sentence: false\n")
        append("    enable_user_dict: true\n")
        append("    enable_encoder: false\n")
        append("    initial_quality: 0\n")
        append("    spelling_hints: 100\n")
        append("    always_show_comments: true\n")
        append("    comment_format:\n")
        append("      - xform/^(.+)$/$1/\n")
        // 词典必须列入 schema/dependencies，deployer 才会预编译成 table.bin
        append("  \"schema/dependencies/+\":\n")
        append("    - board_common\n")
        append("    - board_modern\n")
        append("    - board_ext\n")
        if (sources.isNotEmpty()) {
            sources.forEach { source ->
                append("    - ").append(logicalDictionaryName(source)).append('\n')
            }
            sources.forEach { source ->
                append("  ").append(translatorName(source)).append(":\n")
                append("    dictionary: ").append(logicalDictionaryName(source)).append('\n')
                append("    enable_correction: true\n")
                append("    enable_completion: true\n")
                append("    enable_sentence: false\n")
                append("    enable_user_dict: false\n")
                append("    enable_encoder: false\n")
                // initial_quality 默认 0 而非 -1000：-1000 会让导入词在 page_size=100
                // 选举阶段被基础候选挤掉、根本进不了候选页；排序靠权重封顶+精确优先。
                // 调用方可经 extraQuality 参数调整（见 EXTRA_QUALITY 说明）。
                append("    initial_quality: ")
                    .append(DictionaryCodec.formatWeight(extraQuality)).append('\n')
                // comment 保留真实编码，供候选层精确优先重排（同 board_modern）
                append("    spelling_hints: 100\n")
        append("    always_show_comments: true\n")
                append("    comment_format:\n")
                append("      - xform/^(.+)$/$1/\n")
            }
        }
    }

    /** 原子写文本：临时文件 + rename，崩溃不留半截 patch 让 Rime 部署失败 */
    internal fun writeTextAtomic(file: File, body: String) {
        val tmp = File(file.parentFile, file.name + ".tmp." + System.nanoTime())
        try {
            tmp.writeText(body)
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    /** translator 实例名（Rime 里 `table_translator@xxx` 的 xxx） */
    private fun translatorName(source: DictionarySource): String =
        "board_extra_" + source.hash.filter { it.isLetterOrDigit() }.take(12)
            .ifBlank { source.id.toString() }.lowercase()

    /**
     * 额外词源的候选质量（`initial_quality`），可由调用方经
     * [applySchemaPatch] 的 `extraQuality` 参数调整。
     *
     * 曾经取 -1000 想让基础词永远排在导入词前面，但 librime 一页只选举
     * 100 个候选：质量 -1000 的导入词在基础词库候选超过一页时**根本进不了
     * 候选页**，用户专门导入的词打不出来（board_ext 当初正是因此改回 0）。
     * 现在与 board_ext 同策略：`initial_quality` 为 0，靠**权重封顶**
     * （[MAX_EXTRA_WEIGHT]）保证导入词只补覆盖面、不压基础常用词；
     * 进页之后候选层还会把精确候选排到纠错派生候选之前。
     */
    const val EXTRA_QUALITY: Double = 0.0

    /** 导入词权重上限（与 board_ext 的平坦权重同量级） */
    const val MAX_EXTRA_WEIGHT: Double = 100.0

    private const val BUFFER = 64 * 1024

    /** 单源部署条目上限（远高于正常大词库，防异常文件） */
    const val MAX_STAGED_ENTRIES = 2_000_000

    /** 文件名安全化（保留给设置页展示用） */
    fun baseName(source: DictionarySource): String {
        val raw = source.name
            .removeSuffix(".dict.txt")
            .removeSuffix(".dict.yaml")
            .removeSuffix(".dict")
            .substringBeforeLast('.')
        val safe = raw.replace(Regex("[^A-Za-z0-9_-]"), "_").trim('_')
        return safe.ifBlank {
            "board_" + source.remoteId.filter { it.isLetterOrDigit() || it == '-' || it == '_' }
                .ifBlank { source.id.toString() }
        }
    }
}
