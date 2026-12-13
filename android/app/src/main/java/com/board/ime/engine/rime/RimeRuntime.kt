package com.board.ime.engine.rime

import android.content.Context
import android.util.Log
import java.io.File
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * librime 运行时。
 *
 * 负责「一次性」的全局流程：释放数据 → RimeSetup / RimeInitialize → 部署 → 创建会话。
 * 部署很慢（要构建词库索引），必须在后台线程调用，因此这里只提供阻塞式步骤，
 * 由调用方（输入法服务）放到 IO 协程里执行。
 *
 * 会话数量：本阶段一个输入法实例只用一个会话，切换输入框时复用。
 */
object RimeRuntime {

    private const val TAG = "BoardRime"

    /** 第一版默认方案：朙月拼音 · 简化字（简体输出） */
    const val DEFAULT_SCHEMA = "luna_pinyin_simp"

    /** 九键（T9）拼音方案 */
    const val T9_SCHEMA = "board_t9"

    /** 日语罗马字方案 */
    const val JP_SCHEMA = "board_jp"

    /**
     * 用户词典名（学习记录写在这里）。
     * 由 schema 的 `translator/dictionary` 决定：luna_pinyin(_simp) 都是 `luna_pinyin`，
     * 因此两种方案共享同一份学习记录。数据落在 `<user_data_dir>/luna_pinyin.userdb/`。
     */
    const val USER_DICT_NAME = "luna_pinyin"

    /**
     * 全部会产生学习记录的用户词典。
     *
     * 主词库与 board_common / board_modern / board_ext 在 luna 方案里
     * 都开了 `enable_user_dict`，九键（board_t9）与日语（board_jp）
     * 方案的 translator 也开了 —— 学习记录因此散落在六个 userdb 里。
     * 导出 / 导入 / 清空 / 衰减必须**全部覆盖**，只处理 luna_pinyin
     * 会让其余五个里的学习加成永远清不掉、也同步不过去。
     */
    val USER_DICT_NAMES: List<String> = listOf(
        USER_DICT_NAME,
        "board_common",
        "board_modern",
        "board_ext",
        "board_t9",
        "board_jp",
    )

    /** 九键 userdb：编码是纯数字序列，与拼音 / 罗马字编码分开分发 */
    const val T9_USER_DICT_NAME = "board_t9"

    /**
     * 自定义短语词典（schema 里的 `table_translator@custom_phrase`，`user_dict: custom_phrase`）。
     * 文件是 `<user_data_dir>/custom_phrase.txt`，每行 `词条<TAB>编码`，优先级高于普通词库。
     */
    const val CUSTOM_PHRASE_DICT = "custom_phrase"

    private val lock = ReentrantLock()

    @Volatile
    private var initialized = false

    @Volatile
    private var sessionId = 0L

    @Volatile
    var librimeVersion: String = ""
        private set

    @Volatile
    var lastError: String? = null
        private set

    @Volatile
    var isDeploying: Boolean = false
        private set

    /** 上一次 [initialize] 是否重新释放了 assets 数据 */
    @Volatile
    var dataWasReinstalled: Boolean = false
        private set

    /** 用户数据目录（学习记录 / 自定义短语） */
    @Volatile
    private var userDirPath: String? = null

    /** 首次 [initialize] 时保存的 Context / 版本，用于「重建引擎」时重新 setup */
    @Volatile
    private var storedContext: Context? = null

    @Volatile
    private var storedVersion: String = ""

    /** 最近一次「按键/组词」活动时间，用来避免同步任务打断正在进行的输入 */
    @Volatile
    private var lastActivityAt: Long = 0L

    /** 当前期望使用的方案（全拼 / 双拼由设置决定）；开会话时按它选择 */
    @Volatile
    private var preferredSchema: String = DEFAULT_SCHEMA

    val isNativeAvailable: Boolean
        get() = RimeNative.isAvailable

    /** 会话是否可用（部署完成之后才为 true） */
    val isReady: Boolean
        get() = sessionId != 0L

    /** 当前会话 id，0 表示不可用 */
    val session: Long
        get() = sessionId

    /**
     * 在**持有会话锁**的前提下使用当前会话。
     *
     * 为什么需要：同步任务（导出/导入学习词、重写 custom_phrase）会先销毁会话再重开；
     * 如果按键路径先用 [session] 取到 id、随后同步线程把会话销毁了，就会拿一个**已销毁的
     * session 去调 native** —— 真机上表现为「用着用着输入法自己退出/键盘消失」。
     * 这里把「取 id」和「调用」放进同一把锁，保证两者严格互斥：
     * 键处理要么完整跑在旧会话上，要么完整跑在新会话上。
     *
     * @param fallback 会话不可用时的返回值
     */
    fun <T> withSession(fallback: T, block: (Long) -> T): T {
        // tryLock 降级：部署持锁时按键路径（主线程）只等一小会儿，
        // 等不到就降级返回 fallback，不把主线程冻在持锁会话上
        // （门控绝对超时放行后重放按键正是这条路径）。
        val acquired = try {
            lock.tryLock(30, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!acquired) return fallback
        return try {
            val id = sessionId
            if (id == 0L) {
                fallback
            } else {
                lastActivityAt = System.currentTimeMillis()
                block(id)
            }
        } finally {
            lock.unlock()
        }
    }

    /**
     * 最近有没有在输入。
     *
     * 同步任务导出/导入学习词时需要**先销毁会话**；如果用户正在打字，这一步会把
     * 组词打断（真机上表现为「打一半突然没了」）。所以同步侧先用这个判断，最近有输入
     * 就跳过一次学习词同步，等下一次机会再传——数据不会丢，只是延后。
     */
    fun isRecentlyActive(windowMs: Long): Boolean =
        System.currentTimeMillis() - lastActivityAt < windowMs

    /** 初始化 RimeSetup + RimeInitialize；可重复调用 */
    fun initialize(context: Context, appVersion: String): Boolean {
        lock.withLock {
            if (initialized) return true
            lastError = null
            storedContext = context.applicationContext
            storedVersion = appVersion

            if (!RimeNative.isAvailable) {
                lastError = "board_rime.so 未加载"
                Log.e(TAG, lastError!!)
                return false
            }

            val installer = RimeDataInstaller(context)
            val reCopied = try {
                installer.install()
            } catch (throwable: Throwable) {
                lastError = "释放 Rime 数据失败：${throwable.message}"
                Log.e(TAG, "释放 Rime 数据失败", throwable)
                return false
            }
            dataWasReinstalled = reCopied
            userDirPath = installer.userDir().absolutePath

            val ok = try {
                RimeNative.nativeSetup(
                    installer.sharedDir().absolutePath,
                    installer.userDir().absolutePath,
                    APP_NAME,
                    appVersion,
                    installer.logDir().absolutePath,
                )
            } catch (throwable: Throwable) {
                Log.e(TAG, "RimeSetup 失败", throwable)
                false
            }

            if (!ok) {
                lastError = "RimeSetup 失败"
                return false
            }

            librimeVersion = RimeNative.nativeVersion().orEmpty()
            initialized = true
            Log.i(TAG, "librime $librimeVersion 初始化完成，assets 重新释放=$reCopied")
            return true
        }
    }

    /** 阻塞式部署（构建词库索引），必须放在后台线程 */
    fun deploy(fullCheck: Boolean): Boolean {
        if (!initialized) {
            lastError = "尚未初始化"
            return false
        }
        lock.withLock {
            isDeploying = true
            try {
                val started = RimeNative.nativeStartMaintenance(fullCheck)
                Log.i(TAG, "开始部署 Rime 数据，fullCheck=$fullCheck started=$started")
                // start_maintenance 返回 false 有两种情况：没有需要处理的任务，
                // 或者已经处于维护状态。后者需要 join 等待，否则会在部署中途开会话。
                if (started || RimeNative.nativeIsMaintenanceMode()) {
                    RimeNative.nativeJoinMaintenance()
                }
                Log.i(TAG, "Rime 部署结束")
                return true
            } catch (throwable: Throwable) {
                lastError = "部署失败：${throwable.message}"
                Log.e(TAG, "Rime 部署失败", throwable)
                return false
            } finally {
                isDeploying = false
            }
        }
    }

    /** 部署完成后创建会话并选中默认方案（或设置里选的双拼方案） */
    fun openSession(schemaId: String = preferredSchema): Boolean {
        if (!initialized) {
            lastError = "尚未初始化"
            return false
        }
        lock.withLock {
            preferredSchema = schemaId
            return openSessionLocked()
        }
    }

    private fun openSessionLocked(): Boolean {
        if (sessionId != 0L) return true
        val id = try {
            RimeNative.nativeCreateSession()
        } catch (throwable: Throwable) {
            Log.e(TAG, "创建会话失败", throwable)
            0L
        }
        if (id == 0L) {
            lastError = "创建 Rime 会话失败"
            return false
        }
        var schema = preferredSchema
        var selected = RimeNative.nativeSelectSchema(id, schema)
        if (!selected && schema != DEFAULT_SCHEMA) {
            // 双拼方案没部署成功时退回全拼，保证键盘可用
            Log.w(TAG, "选中方案 $schema 失败，回退 $DEFAULT_SCHEMA")
            schema = DEFAULT_SCHEMA
            selected = RimeNative.nativeSelectSchema(id, schema)
        }
        Log.i(TAG, "创建 Rime 会话 $id，选中方案 $schema = $selected")
        sessionId = id
        return true
    }

    /**
     * 设置变更后重新部署并切到指定方案。
     *
     * 方案变更会改动 schema（拼写运算 / 开关），必须 fullCheck 重建；
     * 部署前先关会话，避免在维护期间继续用旧会话。
     */
    fun applySchemaChange(schemaId: String): Boolean {
        if (!initialized) {
            if (!initialize(storedContext ?: return false, storedVersion)) return false
        }
        lock.withLock { closeSessionLocked() }
        val deployed = deploy(fullCheck = true)
        if (!deployed) Log.w(TAG, "方案变更部署失败：${lastError.orEmpty()}")
        return lock.withLock {
            preferredSchema = schemaId
            if (initialized) openSessionLocked() else false
        }
    }

    /** 关闭会话：leveldb 的用户词典只允许一个句柄，操作 userdb 前必须先释放 */
    private fun closeSessionLocked() {
        if (sessionId != 0L) {
            RimeNative.nativeDestroySession(sessionId)
            sessionId = 0L
        }
    }

    fun currentSchema(): String = lock.withLock {
        // 与 selectSchema/closeSessionLocked 同锁：无锁读会读到 sessionId 后
        // 会话已被后台销毁，nativeGetCurrentSchema(已销毁 id) 是未定义行为
        val id = sessionId
        if (id == 0L) "" else RimeNative.nativeGetCurrentSchema(id).orEmpty()
    }

    /**
     * 在**当前会话**里直接切换方案（不重新部署、不重建会话）。
     *
     * 用于键盘种类切换（全键盘 / 九键 / 日语）：board_t9 / board_jp 已在首次部署时
     * 常驻 schema_list 并编译好 prism，切换只是 `select_schema`，毫秒级、可同步调用。
     * 失败（方案尚未部署）时返回 false，由调用方兜底走 [applySchemaChange] 重新部署。
     */
    fun selectSchema(schemaId: String): Boolean {
        lock.withLock {
            val id = sessionId
            if (id == 0L) return false
            val ok = RimeNative.nativeSelectSchema(id, schemaId)
            if (ok) preferredSchema = schemaId
            return ok
        }
    }

    /** 重启会话（写了自定义短语、清空学习记录之后调用） */
    fun restartSession(): Boolean = RimeDeployCoordinator.withDeployBlocking {
        restartSessionLocked()
    }

    private fun restartSessionLocked(): Boolean {
        lock.withLock {
            closeSessionLocked()
            return if (initialized) openSessionLocked() else false
        }
    }

    /** 用户数据目录：学习记录（userdb）与自定义短语都在这里 */
    fun userDataDir(): File? = userDirPath?.let { File(it) }

    /** 自定义短语文件（Rime 标准格式：每行 `词条<TAB>编码`） */
    fun customPhraseFile(): File? = userDataDir()?.let { File(it, "$CUSTOM_PHRASE_DICT.txt") }

    /**
     * 导出学习记录（**全部**用户词典合并）到文本文件。
     *
     * 六个 userdb 各导出一份再按「词 + 编码」合并（次数取最大，
     * 墓碑负数只在全部为负时保留），调用方拿到的是完整学习记录：
     * 镜像刷新、同步、衰减扫除都以这一份为准。
     * @return 合并后的条目数；Rime 未初始化或全部导出失败返回 -1
     */
    fun exportUserDict(destination: File): Int =
        // 关会话操作统一经协调器串行 + 门控，不与部署并发清组词
        RimeDeployCoordinator.withDeployBlocking { exportUserDictLocked(destination) }

    private fun exportUserDictLocked(destination: File): Int = withSessionReleased {
        val dir = destination.parentFile ?: userDataDir()
        val texts = ArrayList<String>()
        var anyOk = false
        USER_DICT_NAMES.forEach { name ->
            val tmp = File(dir, ".board_export_$name.tmp")
            try {
                val count = RimeNative.nativeExportUserDict(name, tmp.absolutePath)
                if (count >= 0) {
                    anyOk = true
                    if (tmp.isFile) texts += tmp.readText()
                }
            } catch (throwable: Throwable) {
                Log.w(TAG, "导出用户词典 $name 失败：${throwable.message}")
            } finally {
                tmp.delete()
            }
        }
        if (!anyOk) {
            -1
        } else {
            val merged = mergeUserDictTexts(texts)
            destination.parentFile?.mkdirs()
            destination.writeText(merged)
            merged.count { it == '\n' }
        }
    }

    /**
     * 合并多份 userdb 导出文本（纯逻辑）：同「词 + 编码」次数取最大。
     * 某一库里是墓碑（负数）、另一库里还活着时以活着的为准 ——
     * 衰减扫除拿到活记录后会把墓碑写回全部 userdb，不会漏删。
     */
    internal fun mergeUserDictTexts(texts: List<String>): String {
        val best = LinkedHashMap<Pair<String, String>, Int>()
        texts.forEach { text ->
            text.lineSequence().forEach { rawLine ->
                val line = rawLine.trimEnd()
                if (line.isBlank() || line.startsWith("#")) return@forEach
                val columns = line.split('\t')
                if (columns.size < 2) return@forEach
                val word = columns[0].trim()
                val code = columns[1].trim()
                if (word.isEmpty() || code.isEmpty()) return@forEach
                val count = columns.getOrNull(2)?.trim()?.removePrefix("c=")?.trim()
                    ?.toIntOrNull() ?: 0
                val key = word to code
                val existing = best[key]
                if (existing == null || count > existing) best[key] = count
            }
        }
        if (best.isEmpty()) return ""
        return best.entries
            .sortedWith(compareBy({ it.key.first }, { it.key.second }))
            .joinToString(separator = "\n", postfix = "\n") { (key, count) ->
                "${key.first}\t${key.second}\t$count"
            }
    }

    /**
     * 把导入文本按编码形态分发到各 userdb（纯逻辑）：
     * - 纯数字编码是九键学习记录，只进 board_t9（写进拼音 userdb
     *   会在打数字时冒出莫名候选）
     * - 其余（拼音 / 罗马字）进 luna + common + modern + ext + jp，
     *   保证在任何方案里选过的词、衰减墓碑都覆盖到
     */
    internal fun splitImportByDict(text: String): Map<String, String> {
        val digitLines = ArrayList<String>()
        val letterLines = ArrayList<String>()
        text.lineSequence().forEach { rawLine ->
            val line = rawLine.trimEnd()
            if (line.isBlank() || line.startsWith("#")) return@forEach
            val columns = line.split('\t')
            if (columns.size < 2) return@forEach
            val word = columns[0].trim()
            val code = columns[1].trim()
            if (word.isEmpty() || code.isEmpty()) return@forEach
            if (code.all { it.isDigit() }) digitLines += line else letterLines += line
        }
        val result = LinkedHashMap<String, String>()
        if (letterLines.isNotEmpty()) {
            val body = letterLines.joinToString(separator = "\n", postfix = "\n")
            USER_DICT_NAMES.filter { it != T9_USER_DICT_NAME }
                .forEach { result[it] = body }
        }
        if (digitLines.isNotEmpty()) {
            result[T9_USER_DICT_NAME] =
                digitLines.joinToString(separator = "\n", postfix = "\n")
        }
        return result
    }

    /**
     * 从文本文件导入学习记录。
     *
     * 导入只写了磁盘上的 userdb；librime 的翻译器 / 用户词典挂在**进程级 Engine** 上，
     * 内存里的旧词表不会自动重载。因此默认导入后**重建引擎**，让导入的学习词真正参与候选排序
     * （否则会表现为「导入的学习词有时无效」，要等进程重启才生效）。
     *
     * @return 条目数；失败返回 -1
     */
    fun importUserDict(source: File, reload: Boolean = true): Int =
        RimeDeployCoordinator.withDeployBlocking { importUserDictLocked(source, reload) }

    private fun importUserDictLocked(source: File, reload: Boolean): Int {
        if (!initialized) return -1
        val count = lock.withLock {
            closeSessionLocked()
            importToAllUserDicts(source)
        }
        if (reload) {
            reloadEngineLocked()
        } else {
            lock.withLock { if (initialized) openSessionLocked() }
        }
        return count
    }

    /**
     * 把一份学习记录文本导入**全部** userdb（调用方已关会话）。
     * @return 导入的「词 + 编码」条数；全部失败返回 -1
     */
    private fun importToAllUserDicts(source: File): Int {
        val text = runCatching { source.readText() }.getOrElse { return -1 }
        val byDict = splitImportByDict(text)
        if (byDict.isEmpty()) return 0
        val dir = source.parentFile ?: userDataDir() ?: return -1
        var anyOk = false
        byDict.forEach { (name, body) ->
            val tmp = File(dir, ".board_import_$name.tmp")
            try {
                tmp.writeText(body)
                val imported = RimeNative.nativeImportUserDict(name, tmp.absolutePath)
                if (imported >= 0) anyOk = true
                else Log.w(TAG, "导入用户词典 $name 返回 $imported")
            } catch (throwable: Throwable) {
                Log.w(TAG, "导入用户词典 $name 失败：${throwable.message}")
            } finally {
                tmp.delete()
            }
        }
        if (!anyOk) return -1
        return text.lineSequence().count { line ->
            val columns = line.split('\t')
            columns.size >= 2 && columns[0].isNotBlank() && columns[1].isNotBlank()
        }
    }

    /**
     * 重建引擎：finalize 后重新 setup + initialize + 开会话。
     *
     * 用于「导入学习词 / 清空学习记录」等直接改动磁盘 userdb 的场景 —— 只有重建 Engine
     * 才能让内存里的用户词典重新加载。失败返回 false（不抛异常）。
     */
    fun reloadEngine(): Boolean =
        RimeDeployCoordinator.withDeployBlocking { reloadEngineLocked() }

    private fun reloadEngineLocked(): Boolean {
        val context = storedContext ?: return false
        val version = storedVersion
        lock.withLock {
            closeSessionLocked()
            if (initialized) {
                RimeNative.nativeFinalize()
                initialized = false
            }
        }
        val ok = initialize(context, version)
        if (ok) lock.withLock { openSessionLocked() }
        return ok
    }

    /**
     * 清空学习记录：删除**全部** userdb 后**重建引擎**（本地操作，不涉及网络）。
     *
     * 只删 `<词典名>.userdb` 目录与同名快照文本，绝不按前缀删 ——
     * `luna_pinyin.schema.yaml`（影子方案）等同前缀文件不能被误伤。
     * [knownUserDir] 供设置页在 Rime 未初始化时传入目录，此时也能清掉
     * 磁盘上的学习记录（内存里没有引擎，不需要重建）。
     * @return 是否真的删掉了至少一个 userdb
     */
    fun clearUserLearning(knownUserDir: File? = null): Boolean =
        RimeDeployCoordinator.withDeployBlocking { clearUserLearningLocked(knownUserDir) }

    private fun clearUserLearningLocked(knownUserDir: File?): Boolean {
        val removed = lock.withLock {
            closeSessionLocked()
            val dir = userDataDir() ?: knownUserDir
            var r = false
            if (dir != null) {
                USER_DICT_NAMES.forEach { name ->
                    listOf(File(dir, "$name.userdb"), File(dir, "$name.userdb.txt"))
                        .forEach { file ->
                            if (file.exists() && file.deleteRecursively()) r = true
                        }
                }
            }
            Log.i(TAG, "清空学习记录：removed=$r dir=${dir?.absolutePath}")
            r
        }
        // 删除磁盘 userdb 后必须重建引擎，内存里的用户词典才会真正清空并重新加载
        if (initialized) reloadEngineLocked()
        return removed
    }

    /**
     * 操作 userdb 期间先销毁会话，结束后恢复。
     * 因为同一个 leveldb 用户词典不能被两个句柄同时打开。
     */
    private inline fun <T> withSessionReleased(block: () -> T): T {
        if (!initialized) return -1 as T
        lock.withLock {
            val hadSession = sessionId
            closeSessionLocked()
            try {
                return block()
            } catch (throwable: Throwable) {
                Log.e(TAG, "用户词典操作失败", throwable)
                return -1 as T
            } finally {
                if (hadSession != 0L) openSessionLocked()
            }
        }
    }

    fun close() {
        lock.withLock {
            if (sessionId != 0L) {
                RimeNative.nativeDestroySession(sessionId)
                sessionId = 0L
            }
            if (initialized) {
                RimeNative.nativeFinalize()
                initialized = false
            }
        }
    }

    /**
     * 供候选栏展示的状态文案；返回 null 表示一切正常。
     * 只在与中文输入相关时才有意义。
     */
    fun statusText(): String? = when {
        !RimeNative.isAvailable -> "原生库缺失，中文输入不可用"
        lastError != null -> lastError
        !initialized -> "正在初始化中文引擎…"
        isDeploying -> "正在部署中文词库…"
        sessionId == 0L -> "正在启动中文引擎…"
        else -> null
    }

    private const val APP_NAME = "board"
}
