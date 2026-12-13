package com.board.ime.engine.rime

import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 所有 Rime 部署 / 方案切换 / 关会话路径的统一串行点。
 *
 * - 同一把 [mutex] 串行，部署之间不并发；
 * - 拿到锁之后才通知门控监听关门（排队等锁的部署不锁键盘，
 *   旧会话在真正部署前仍可正常打字）；
 * - 关门 / 开门带部署 token 身份配对，不靠 FIFO 猜；
 * - 监听按 owner 注册 / 注销，旧输入法实例销毁不会抹掉新实例的监听；
 *   注册重放与关门 / 开门通知在同一把 [listenerLock] 内串行：
 *   部署结束通知要么在注册重放之前（重放快照已不含该 token），
 *   要么在之后（新监听先收到关门再收到开门），不存在开门先到、
 *   重放后补关门导致门泄漏到绝对上限的竞态；
 * - 心跳在拿到锁后才启动、且带 token 身份，只续持有者自己的门，
 *   等锁的部署不能掩盖持锁部署的挂死；
 * - 重入检测绑「锁仍被本部署持有」：上下文元素带 token + 部署 Job，
 *   调用方 Job 是部署 Job 本身或其子孙（部署内 launch 子协程再调
 *   withDeploy 并 join）都判重入直执，不自锁死；token 已结束
 *   （子协程逃逸到部署之后）不算重入，正常拿锁排队。子孙协程 /
 *   同步子线程的直执经 [reentrantMutex] 串行，彼此不并发关会话；
 *   同步路径用可继承 ThreadLocal 识别子线程。
 */
object RimeDeployCoordinator {

    /**
     * 门控监听。任意线程调用，实现方需自行切主线程做 UI。
     * 回调在 [listenerLock] 内同步执行：实现方不得阻塞、不得在回调内
     * 同步等待部署锁或重入协调器（withDeploy/withDeployBlocking），
     * 否则会在 listenerLock 内自锁、卡住全部关门/开门通知链。
     */
    interface GateListener {
        /** 部署真正开始（已持锁）：关门排队按键。[token] 为本次部署身份。 */
        fun onGateClosed(token: Long)

        /** 部署结束：按 [token] 开门。[success] 为部署块是否正常完成。 */
        fun onGateOpened(token: Long, success: Boolean, cancelled: Boolean = false)

        /**
         * 持锁部署仍在推进：只续 [token] 这一扇门的期。
         * [external] 为 true 时 [token] 是协调器部署 token；
         * 为 false 时是调用方自有门控 token（gate=false 的内部切换，
         * 经 withDeploy 的 heartbeatToken 传入）。
         */
        fun onGateHeartbeat(token: Long, external: Boolean)
    }

    private class DeployContextElement(
        val token: Long,
        val heartbeatToken: Long,
        val heartbeatExternal: Boolean,
    ) : AbstractCoroutineContextElement(Key), ThreadContextElement<ThreadDeploy?> {
        /** 部署块实际执行的 Job（进入块后填），重入判定认其子孙链 */
        @Volatile var deployJob: Job? = null

        // ThreadContextElement：协程在线程间迁移（withContext(IO) 等）时
        // 标记随协程走、离开线程即还原，不再手动 set/restore 留在原线程
        // 泄漏——旧写法部署挂起期间原线程跑的无关代码会被误判重入直执，
        // 与部署并发关会话；恢复时还可能写到另一条线程上 clobber 标记。
        override fun updateThreadContext(context: CoroutineContext): ThreadDeploy? {
            // 线程标记必须记「当前」线程：协程迁移后仍记起始线程，
            // 同步嵌套会被误判成子线程去抢 reentrantMutex，可能自锁
            val old = threadDeploy.get()
            threadDeploy.set(
                ThreadDeploy(token, Thread.currentThread().id, heartbeatToken, heartbeatExternal),
            )
            return old
        }

        override fun restoreThreadContext(context: CoroutineContext, oldState: ThreadDeploy?) {
            threadDeploy.set(oldState)
        }

        companion object Key : CoroutineContext.Key<DeployContextElement>
    }

    /** 重入子协程的线程标记元素：同样随协程迁移、不泄漏到原线程 */
    private class ThreadMarkElement(
        private val mark: ThreadDeploy,
    ) : AbstractCoroutineContextElement(Key), ThreadContextElement<ThreadDeploy?> {
        override fun updateThreadContext(context: CoroutineContext): ThreadDeploy? {
            val old = threadDeploy.get()
            threadDeploy.set(mark)
            return old
        }

        override fun restoreThreadContext(context: CoroutineContext, oldState: ThreadDeploy?) {
            threadDeploy.set(oldState)
        }

        companion object Key : CoroutineContext.Key<ThreadMarkElement>
    }

    /** 同步路径的部署标记：token + 标记线程，子线程继承后可分辨 */
    private class ThreadDeploy(
        val token: Long,
        val threadId: Long,
        val heartbeatToken: Long = token,
        val heartbeatExternal: Boolean = true,
    )

    private val mutex = Mutex()
    private val nextToken = AtomicLong(0L)

    /** 同步路径的重入标记：当前线程所属部署，子线程可继承 */
    private val threadDeploy = InheritableThreadLocal<ThreadDeploy?>()

    /**
     * 子孙协程 / 同步子线程直执的串行锁：它们不拿部署 [mutex]
     * （父部署持锁 join 它们，拿锁即死锁），但彼此之间串行，
     * 不并发关会话。同 Job / 同线程的直接嵌套不走此锁。
     */
    private val reentrantMutex = Mutex()

    // 外部部署失败冷却：自动重试入口（自动接入词库 / 自定义短语同步）
    // 查此冷却跳过，手动部署不查。单调时钟，墙钟回拨不影响。
    private var externalFailureCount = 0
    private var externalCooldownUntilNanos = 0L

    private val listenerLock = Any()
    private var listenerOwner: Any? = null
    private var listener: GateListener? = null

    /** 当前已关门（持锁部署中）的外部 token 集合，注册监听时重放 */
    private val activeGateTokens = mutableSetOf<Long>()

    /** 当前持锁部署的全部 token（含 gate=false），重入判定绑活跃状态 */
    private val activeDeployTokens = mutableSetOf<Long>()

    fun registerGateListener(owner: Any, gateListener: GateListener) {
        synchronized(listenerLock) {
            listenerOwner = owner
            listener = gateListener
            // 服务实例替换 / 部署先于服务启动：新监听补关已活跃部署的门。
            // 重放在锁内与开门通知串行，已结束的 token 不会被补关。
            activeGateTokens.forEach { token ->
                runCatching { gateListener.onGateClosed(token) }
            }
        }
    }

    /** 只注销自己注册的监听，旧实例销毁不抹新实例的 */
    fun unregisterGateListener(owner: Any) {
        synchronized(listenerLock) {
            if (listenerOwner === owner) {
                listenerOwner = null
                listener = null
            }
        }
    }

    private fun currentListener(): GateListener? =
        synchronized(listenerLock) { listener }

    private fun isActiveDeploy(token: Long): Boolean =
        token != 0L && synchronized(listenerLock) { token in activeDeployTokens }

    /**
     * 在串行锁 + 门控内执行部署类操作。
     * [gate] 为 false 时只串行不关门（调用方已自行关门，如种类切换
     * 布局先行；或首次初始化用户还没开始打字）；此时若调用方持有
     * 自有门控 token，传 [heartbeatToken]，心跳只续那一扇门。
     */
    suspend fun <T> withDeploy(
        gate: Boolean = true,
        heartbeatToken: Long = 0L,
        block: suspend () -> T,
    ): T {
        val context = currentCoroutineContext()
        val element = context[DeployContextElement.Key]
        if (element != null && isActiveDeploy(element.token)) {
            val deployJob = element.deployJob
            val callerJob = context[Job]
            if (deployJob != null && callerJob != null &&
                isJobDescendantOrSelf(callerJob, deployJob)
            ) {
                // 本部署内（含 launch 子协程 join 场景）：直执不自锁死；
                // 子孙协程经 reentrantMutex 串行，不并发关会话
                return if (callerJob === deployJob) {
                    block()
                } else {
                    reentrantMutex.withLock {
                        withThreadMarkSuspend(element.token, element.heartbeatToken, element.heartbeatExternal) { block() }
                    }
                }
            }
        }
        val threadMark = threadDeploy.get()
        if (threadMark != null && isActiveDeploy(threadMark.token)) {
            return if (threadMark.threadId == Thread.currentThread().id) {
                block()
            } else {
                // 同步子线程：直执防父线程 join 死锁，子线程间串行
                reentrantMutex.withLock {
                    withThreadMark(threadMark.token, threadMark.heartbeatToken, threadMark.heartbeatExternal) { block() }
                }
            }
        }
        return mutex.withLock {
            val token = nextToken.incrementAndGet()
            synchronized(listenerLock) {
                activeDeployTokens.add(token)
                if (gate) {
                    activeGateTokens.add(token)
                    // 监听抛异常不取消部署、不泄漏活跃 token（finally 照常开门）
                    runCatching { listener?.onGateClosed(token) }
                }
            }
            var success = false
            var cancelled = false
            try {
                val result = coroutineScope {
                    // 心跳拿到锁后才启动、带身份：只续持有者自己的门
                    val heartbeat = launch {
                        while (isActive) {
                            delay(HEARTBEAT_INTERVAL_MS)
                            val (hbToken, external) = when {
                                gate -> token to true
                                heartbeatToken != 0L -> heartbeatToken to false
                                else -> 0L to false
                            }
                            if (hbToken != 0L) {
                                // 与关门/开门同一把锁内通知：监听替换瞬间
                                // 心跳不能发给已注销的旧监听而漏掉新监听
                                synchronized(listenerLock) {
                                    runCatching { listener?.onGateHeartbeat(hbToken, external) }
                                }
                            }
                        }
                    }
                    try {
                        withDeployContext(token, gate, heartbeatToken) { block() }
                    } finally {
                        heartbeat.cancel()
                    }
                }
                // 部署块返回 false（如 deploy()/applySchemaChange 失败）记失败，不清冷却
                success = result != false
                result
            } catch (throwable: CancellationException) {
                // 取消不是部署失败：不记退避、不清冷却，透传取消语义
                cancelled = true
                throw throwable
            } finally {
                if (gate && !cancelled) recordExternalResult(success)
                synchronized(listenerLock) {
                    activeDeployTokens.remove(token)
                    if (gate) {
                        activeGateTokens.remove(token)
                        runCatching { listener?.onGateOpened(token, success, cancelled) }
                    }
                }
            }
        }
    }

    private suspend fun <T> withDeployContext(
        token: Long,
        gate: Boolean,
        heartbeatToken: Long,
        block: suspend () -> T,
    ): T {
        // 主动 heartbeat() 续的门：外部部署续协调器 token，
        // gate=false 的内部切换续调用方自有 token（旧写法一律按外部
        // token 续，内部切换查不到映射变 no-op）
        val element = DeployContextElement(
            token,
            heartbeatToken = if (gate) token else heartbeatToken,
            heartbeatExternal = gate,
        )
        return withContext(element) {
            element.deployJob = currentCoroutineContext()[Job]
            block()
        }
    }

    /** 在当前线程刷新部署标记后执行，块内同步嵌套按同线程识别 */
    private inline fun <T> withThreadMark(
        token: Long,
        heartbeatToken: Long = token,
        heartbeatExternal: Boolean = true,
        block: () -> T,
    ): T {
        val previous = threadDeploy.get()
        // 心跳目标必须透传：gate=false 的内部切换续的是调用方自有门，
        // 重置成协调器 token 会让 heartbeat() 续错门（变 no-op）
        threadDeploy.set(ThreadDeploy(token, Thread.currentThread().id, heartbeatToken, heartbeatExternal))
        try {
            return block()
        } finally {
            threadDeploy.set(previous)
        }
    }

    private suspend fun <T> withThreadMarkSuspend(
        token: Long,
        heartbeatToken: Long = token,
        heartbeatExternal: Boolean = true,
        block: suspend () -> T,
    ): T = withContext(
        ThreadMarkElement(
            ThreadDeploy(token, Thread.currentThread().id, heartbeatToken, heartbeatExternal),
        ),
    ) { block() }

    /** [job] 是否为 [ancestor] 本身或其子孙（沿 parent 链上溯） */
    private fun isJobDescendantOrSelf(job: Job, ancestor: Job): Boolean {
        var current: Job? = job
        while (current != null) {
            if (current === ancestor) return true
            current = current.parent
        }
        return false
    }

    /** 是否有部署正持锁（onDestroy finalize 竞态判定用） */
    fun isDeployActive(): Boolean = synchronized(listenerLock) { activeDeployTokens.isNotEmpty() }

    /** 外部部署失败冷却是否生效：自动重试入口查此跳过，手动不查 */
    fun externalDeployCooldownActive(): Boolean = synchronized(listenerLock) {
        System.nanoTime() < externalCooldownUntilNanos
    }

    private fun recordExternalResult(success: Boolean) {
        synchronized(listenerLock) {
            if (success) {
                externalFailureCount = 0
                externalCooldownUntilNanos = 0L
            } else {
                externalFailureCount++
                val shift = (externalFailureCount - 1).coerceAtMost(4)
                val cooldownMs = (5_000L shl shift).coerceAtMost(60_000L)
                externalCooldownUntilNanos =
                    System.nanoTime() + cooldownMs * 1_000_000L
            }
        }
    }

    /**
     * 同步路径的部署入口（关会话操作 userdb 等非 suspend 调用方）：
     * 同样串行 + 门控。已在部署内（同线程 / 继承子线程）直接执行防自锁死。
     * 注意：不要在主线程等长部署时调用，会冻 UI 直至 ANR——
     * 主线程调用方应改异步（见设置页导出学习词）。
     */
    fun <T> withDeployBlocking(gate: Boolean = true, block: () -> T): T {
        val mark = threadDeploy.get()
        if (mark != null && isActiveDeploy(mark.token)) {
            // 同线程直接嵌套直执；子线程直执防父线程 join 死锁，
            // 子线程间经 reentrantMutex 串行不并发关会话
            return if (mark.threadId == Thread.currentThread().id) {
                block()
            } else {
                runBlocking {
                    reentrantMutex.withLock {
                        withThreadMark(mark.token, mark.heartbeatToken, mark.heartbeatExternal) { block() }
                    }
                }
            }
        }
        return runBlocking { withDeploy(gate) { block() } }
    }

    /**
     * 部署轮询等长耗时循环可主动心跳（与周期心跳互补）。
     * 只续当前线程所属部署的门；不在部署内调用是 no-op，
     * 不会给别人的门续期掩盖挂死。
     */
    fun heartbeat() {
        val mark = threadDeploy.get() ?: return
        if (mark.heartbeatToken != 0L && isActiveDeploy(mark.token)) {
            synchronized(listenerLock) {
                runCatching { listener?.onGateHeartbeat(mark.heartbeatToken, mark.heartbeatExternal) }
            }
        }
    }

    private const val HEARTBEAT_INTERVAL_MS = 5_000L
}
