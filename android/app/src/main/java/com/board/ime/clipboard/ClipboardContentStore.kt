package com.board.ime.clipboard

import android.util.Log
import java.io.File

/**
 * 超长剪贴板内容的文件仓库。
 *
 * 目录：`<app files>/clipboard/<前 2 位>/<sha256>.txt`
 * （按 hash 分桶，避免所有文件挤在一个目录里）
 *
 * 设计要点：
 * - 文件名就是内容哈希 → **同一段内容天然只存一份**
 * - 写入是**分块**的：不把整段内容再复制成一份 byte[]（10MB 文本会瞬间多占 30MB）
 * - 删记录时同步删文件；文件缺失时读取返回 null，由上层给出「文件缺失」而不是崩
 */
class ClipboardContentStore(val rootDir: File) {

    /** 一条内容对应的文件（不保证存在） */
    fun fileFor(hash: String): File {
        val safe = SyncClipboardMapper.safeHash(hash)
        val bucket = safe.take(2).ifBlank { "00" }
        return File(File(rootDir, bucket), "$safe.txt")
    }

    /**
     * 写入内容（分块，避免整段复制）。
     * @return 文件路径；写入失败返回 null（调用方应退回 INLINE 或放弃）
     */
    fun write(hash: String, content: String): File? {
        val file = fileFor(hash)
        // 原子写：先写同目录临时文件再 rename。直接覆盖写时进程被杀/写失败
        // 会把同 hash 已有完好文件截断甚至删掉（旧实现失败即 delete 目标文件）。
        val tmp = File(file.parentFile, file.name + ".tmp-" + System.nanoTime())
        return try {
            file.parentFile?.mkdirs()
            tmp.bufferedWriter().use { writer ->
                var start = 0
                while (start < content.length) {
                    val end = minOf(start + CHUNK_CHARS, content.length)
                    writer.write(content, start, end - start)
                    start = end
                }
            }
            if (!tmp.renameTo(file)) {
                // 个别文件系统 rename 不能覆盖：退回复制，仍不先删目标
                tmp.inputStream().use { input ->
                    file.outputStream().use { output -> input.copyTo(output) }
                }
                tmp.delete()
            }
            file
        } catch (throwable: Throwable) {
            Log.e(TAG, "写入剪贴板文件失败（hash=${hash.take(8)}）：${throwable.message}")
            runCatching { tmp.delete() }
            null
        }
    }

    /** 读回完整内容；文件不存在 / 读失败返回 null */
    fun read(path: String?): String? {
        if (path.isNullOrBlank()) return null
        val file = File(path)
        if (!file.isFile) return null
        return runCatching { file.readText() }
            .onFailure { Log.w(TAG, "读取剪贴板文件失败：${it.message}") }
            .getOrNull()
    }

    fun readByHash(hash: String): String? = read(fileFor(hash).absolutePath)

    /**
     * 只读文件开头一小段（用于给文件型条目补搜索索引）。
     *
     * **不会**把整份内容读进内存 —— 这正是「轻量索引」的意义。
     */
    fun readHead(path: String?, chars: Int): String? {
        if (path.isNullOrBlank()) return null
        val file = File(path)
        if (!file.isFile) return null
        return runCatching {
            file.bufferedReader().use { reader ->
                val buffer = CharArray(chars)
                var filled = 0
                while (filled < chars) {
                    val read = reader.read(buffer, filled, chars - filled)
                    if (read <= 0) break
                    filled += read
                }
                if (filled <= 0) "" else String(buffer, 0, filled)
            }
        }.onFailure { Log.w(TAG, "读取剪贴板文件头部失败：${it.message}") }.getOrNull()
    }

    fun exists(path: String?): Boolean = !path.isNullOrBlank() && File(path).isFile

    fun sizeOf(path: String?): Long = if (path.isNullOrBlank()) 0L else File(path).length()

    /** 删除某个 hash 对应的文件（不存在的文件不算失败） */
    fun deleteByHash(hash: String): Boolean =
        runCatching { fileFor(hash).delete() || !fileFor(hash).exists() }.getOrDefault(false)

    fun delete(path: String?): Boolean {
        if (path.isNullOrBlank()) return false
        return runCatching { File(path).delete() }.getOrDefault(false)
    }

    /**
     * 回收没有任何记录引用的文件（历史遗留 / 删除失败留下的孤儿）。
     * @return 删除的文件数
     */
    fun collectOrphans(referenced: Set<String>): Int {
        var removed = 0
        runCatching {
            rootDir.listFiles()?.forEach { bucket ->
                if (!bucket.isDirectory) return@forEach
                bucket.listFiles()?.forEach { file ->
                    // 正在原子写的临时文件不回收（并发 purge 不能打断写入）
                    if (".tmp-" in file.name &&
                        System.currentTimeMillis() - file.lastModified() < 3_600_000L
                    ) {
                        return@forEach
                    }
                    // referenced 是 dao.allFilePaths() 的**完整路径**集合；
                    // 旧实现拿 file.name 去比，永远不命中 → 引用中的文件也被删。
                    // 同时兼容传文件名的调用方。
                    if (file.absolutePath !in referenced && file.name !in referenced) {
                        if (file.delete()) removed++
                    }
                }
            }
        }.onFailure { Log.w(TAG, "回收孤儿剪贴板文件失败：${it.message}") }
        return removed
    }

    private companion object {
        const val TAG = "BoardClipboardStore"

        /** 分块写入的字符数（与读取块保持一致） */
        const val CHUNK_CHARS = 64 * 1024
    }
}
