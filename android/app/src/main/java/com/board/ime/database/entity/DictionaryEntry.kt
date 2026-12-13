package com.board.ime.database.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.board.ime.dictionary.WordType

/**
 * 词库条目（「我的词库」的统一存储）。
 *
 * 一份表承载四类词：
 * - 学习词：librime 用户词典的镜像（可从 userdb 同步，可清空）
 * - 自定义词 / 固定词：会同步到 librime 的 `custom_phrase`，输入时优先出现
 * - 屏蔽词：由 Board 在候选层过滤掉
 *
 * [code] 是编码（拼音，音节用空格分隔，如 `ni hao`）。
 *
 * ## 同词多编码
 * `word` 是唯一索引（一行一个词），同词的多个编码（多音字 / 多种读法）
 * 用 [DictionaryCodes.SEPARATOR] 拼在同一行的 [code] 里保存，读写两侧
 * （导入 / 导出 / 同步 / custom_phrase）一律展开成「词 + 单编码」再处理，
 * 不会因为唯一索引把第二个编码吞掉。
 * 之所以不改成 `(word, code)` 复合唯一索引：那需要同步改
 * `BoardDatabase` 的版本号并写迁移，否则 Room identity hash 不一致会
 * 触发整库重建（用户词库全丢）。迁移落地后可再拆行，届时展开逻辑不变。
 * 代价：一行内的多个编码共享 type / enabled / frequency。
 */
@Entity(
    tableName = "dictionary_entry",
    indices = [
        Index(value = ["word"], unique = true),
        Index(value = ["language"]),
        Index(value = ["frequency"]),
        Index(value = ["type"]),
        Index(value = ["isDeleted"]),
    ],
)
data class DictionaryEntry(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val word: String,
    val code: String? = null,
    val language: String = "zh",
    val frequency: Int = 0,
    val enabled: Boolean = true,
    /** 词条类型，见 [WordType]；默认值必须与迁移脚本保持一致 */
    @ColumnInfo(defaultValue = "CUSTOM")
    val type: WordType = WordType.CUSTOM,
    /** local / seeded / imported / rime / remote / synced */
    val source: String = "local",
    /** 同步来源设备（远端词条带回来时记录） */
    val sourceDeviceId: String? = null,
    /**
     * 软删除（墓碑）。删除不立刻物理删，而是留一条墓碑，
     * 这样同步时「删除」也能传播出去，不会又被另一台设备恢复回来。
     */
    @ColumnInfo(defaultValue = "0")
    val isDeleted: Boolean = false,
    val deletedAt: Long? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
) {
    /** 本行保存的全部编码（已归一化、去重；无编码时为空表） */
    val codes: List<String> get() = DictionaryCodes.split(code)

    /**
     * 是否真的能生效（能进候选 / 能屏蔽）。
     * 无编码的自定义 / 固定 / 常用语 / 学习词是「死词」：永远不会被打出来，
     * 计数、导出、同步都不应把它算进去。屏蔽词按词本身过滤，无编码也有效。
     */
    val isEffective: Boolean
        get() = word.isNotBlank() && (type == WordType.BLOCKED || codes.isNotEmpty())

    /** 有效的「词 + 编码」对数（屏蔽词按 1 计；死词为 0） */
    val effectivePairCount: Int
        get() = when {
            word.isBlank() -> 0
            type == WordType.BLOCKED -> 1
            else -> codes.size
        }
}

/**
 * 编码的归一化与多编码拼拆（纯逻辑，无 Android 依赖）。
 *
 * 归一化规则（存储、导入、同步、写 custom_phrase 全部共用这一份，
 * 避免「存的时候一种写法、匹配的时候另一种」）：
 * - `ü / Ü / u: / v` 统一成 `v`（Rime 拼音音节表用 `lv / nve`）；
 *   带声调的 `ǖǘǚǜ` 同样归一到 `v`
 * - 撇号（`'` / `’` / `` ` ``）是音节分隔符，统一成空格（`xi'an` → `xi an`）
 * - 制表符 / 换行是文件格式的列 / 行分隔符，出现在编码里会污染整行，
 *   一律替换成空格并折叠连续空白
 * - 转小写（Rime 编码与 Board 侧匹配都按小写）
 */
object DictionaryCodes {

    /** 同一行内多个编码的分隔符（不会出现在归一化后的编码里） */
    const val SEPARATOR = " | "

    private val WHITESPACE = Regex("\\s+")

    /** 归一化单个编码；归一化后为空返回空串 */
    fun normalize(code: String?): String {
        if (code.isNullOrEmpty()) return ""
        val mapped = buildString(code.length) {
            code.forEach { ch ->
                when (ch) {
                    'ü', 'Ü', 'ǖ', 'Ǘ', 'ǘ', 'Ǚ', 'ǚ', 'Ǜ', 'ǜ' -> append('v')
                    '\'', '’', '‘', '`', '´' -> append(' ')
                    '\t', '\n', '\r', '　' -> append(' ')
                    else -> append(ch)
                }
            }
        }
        // u: 是 ü 的 ASCII 写法（部分词库用 lu: 表示吕）
        return mapped.replace("u:", "v").replace("U:", "v")
            .lowercase()
            .replace(WHITESPACE, " ")
            .trim()
    }

    /** 拆一行里保存的多个编码（逐个归一化、去重、保序） */
    fun split(code: String?): List<String> {
        if (code.isNullOrBlank()) return emptyList()
        return code.split('|')
            .map { normalize(it) }
            .filter { it.isNotEmpty() }
            .distinct()
    }

    /** 把多个编码拼回一行存储；没有有效编码时返回 null */
    fun join(codes: Collection<String>): String? =
        codes.map { normalize(it) }
            .filter { it.isNotEmpty() }
            .distinct()
            .takeIf { it.isNotEmpty() }
            ?.joinToString(SEPARATOR)

    /**
     * 清洗词条本体里的格式污染：制表符会把 TSV 的列错位，一律换成空格。
     * 换行保留 —— 多行自定义词（长句 / 地址）靠它由 Board 侧直接上屏；
     * 写逐行文件（custom_phrase / 词典文件）时由写入方再处理。
     */
    fun sanitizeWord(word: String): String =
        word.replace('\t', ' ').replace("　", " ").trim()

    /** 写逐行文本文件时的词条清洗（换行 / 制表符都不能留） */
    fun sanitizeWordForLine(word: String): String =
        sanitizeWord(word).replace(Regex("[\\r\\n]+"), " ").replace(WHITESPACE, " ").trim()
}
