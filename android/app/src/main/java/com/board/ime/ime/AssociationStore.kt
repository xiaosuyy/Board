package com.board.ime.ime

import java.io.File

/**
 * 联想词存储：上屏一个词之后，预测接下来最可能输入的词。
 *
 * 两层数据，与大厂输入法的通行做法一致：
 * - **L1 内置搭配**：随包发布的常用词对种子表（assets/association_seeds.tsv），开箱即用；
 * - **L2 个人词频**：本地学习的相邻词对计数（prev → next → 次数），越用越贴合个人习惯。
 *
 * 隐私边界：只在本地记「词 → 词」的计数对，**不保存句子原文、不联网**；
 * 是否学习由 [InputController] 按输入框属性拦截（密码 / 邮箱 / 网址 /
 * 声明不要联想或禁止个性化学习的输入框既不学习也不展示）。
 *
 * 个人数据用 TSV 文本存私有目录（prev \t next \t count 一行一条），
 * 规模有上限，超限时淘汰最旧 / 最低频的条目。
 */
class AssociationStore(
    private val personalFile: File?,
    private val seeds: Map<String, List<String>>,
) {

    private val personal = LinkedHashMap<String, LinkedHashMap<String, Int>>()
    private var personalPairs = 0

    init {
        loadPersonal()
    }

    /** 记录一次相邻上屏：prev 之后输入了 next */
    fun learn(prev: String, next: String) {
        if (prev.isEmpty() || next.isEmpty() || prev == next) return
        val bucket = personal.getOrPut(prev) { LinkedHashMap() }
        if (!bucket.containsKey(next)) personalPairs++
        bucket[next] = (bucket[next] ?: 0) + 1
        if (bucket.size > MAX_PER_KEY) {
            bucket.entries.minByOrNull { it.value }?.let { bucket.remove(it.key); personalPairs-- }
        }
        if (personalPairs > MAX_PAIRS) pruneOldest()
        savePersonal()
    }

    /** 预测 prev 之后的候选：个人高频在前，内置搭配补齐，去重后最多 [MAX_PREDICTIONS] 个 */
    fun predict(prev: String, limit: Int = MAX_PREDICTIONS): List<String> {
        if (prev.isEmpty() || limit <= 0) return emptyList()
        val out = ArrayList<String>(limit)
        personal[prev]?.entries
            ?.sortedByDescending { it.value }
            ?.forEach { entry ->
                if (out.size >= limit) return@forEach
                if (entry.key != prev) out += entry.key
            }
        seeds[prev]?.forEach { word ->
            if (out.size >= limit) return@forEach
            if (word != prev && word !in out) out += word
        }
        return out
    }

    /** 个人词对总数（测试 / 诊断用） */
    fun personalPairCount(): Int = personalPairs

    private fun pruneOldest() {
        val iterator = personal.entries.iterator()
        while (personalPairs > MAX_PAIRS && iterator.hasNext()) {
            val entry = iterator.next()
            personalPairs -= entry.value.size
            iterator.remove()
        }
    }

    private fun loadPersonal() {
        val file = personalFile ?: return
        runCatching {
            if (!file.isFile) return
            file.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    val parts = line.split('\t')
                    if (parts.size != 3) return@forEach
                    val count = parts[2].toIntOrNull() ?: return@forEach
                    if (parts[0].isEmpty() || parts[1].isEmpty() || count <= 0) return@forEach
                    val bucket = personal.getOrPut(parts[0]) { LinkedHashMap() }
                    if (!bucket.containsKey(parts[1])) personalPairs++
                    bucket[parts[1]] = count
                }
            }
        }
    }

    private fun savePersonal() {
        val file = personalFile ?: return
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.bufferedWriter().use { writer ->
                personal.forEach { (prev, bucket) ->
                    bucket.forEach { (next, count) ->
                        writer.write(prev)
                        writer.write("\t")
                        writer.write(next)
                        writer.write("\t")
                        writer.write(count.toString())
                        writer.newLine()
                    }
                }
            }
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        }
    }

    companion object {
        const val MAX_PREDICTIONS = 12
        const val MAX_PER_KEY = 24
        const val MAX_PAIRS = 6000

        /** 解析种子表：每行 prev \t next1 \t next2 …；同 prev 多行时合并去重 */
        fun parseSeeds(text: String): Map<String, List<String>> {
            val map = LinkedHashMap<String, MutableList<String>>()
            text.lineSequence().forEach { line ->
                val trimmed = line.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) return@forEach
                val parts = trimmed.split('\t').map { it.trim() }.filter { it.isNotEmpty() }
                if (parts.size < 2) return@forEach
                val bucket = map.getOrPut(parts[0]) { mutableListOf() }
                parts.drop(1).forEach { word ->
                    if (word != parts[0] && word !in bucket) bucket += word
                }
            }
            return map
        }
    }
}
