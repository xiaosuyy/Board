package com.board.ime.ui

import android.content.Context
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper

/**
 * 粉白胶囊皮肤的手写字体：站酷快乐体（ZCOOL KuaiLe，SIL OFL 1.1 开源可商用），
 * 子集化到一级常用字 + 界面/联想用字 + 字母数字标点（约 4200 字形，804KB），
 * 生僻字由系统字体回退补齐。许可见 assets/fonts/ZCOOL_KuaiLe_OFL.txt。
 *
 * 加载在后台线程做并全局缓存：首次切到该皮肤时先用系统字体画首帧，
 * 字体就绪后回调刷新，不卡首帧；之后切换直接命中缓存。
 */
object CapsuleFont {

    private const val ASSET_PATH = "fonts/zcool_kuaile_subset.ttf"

    @Volatile
    private var cached: Typeface? = null

    @Volatile
    private var loading = false

    /** 加载失败后不再重试，避免每次 applyTheme 都起线程反复失败。 */
    @Volatile
    private var failed = false

    private val mainHandler = Handler(Looper.getMainLooper())

    /** 按 owner 去重：同一视图多次 applyTheme / 逐格绑定只保留最新回调，不堆积。 */
    private val listeners = LinkedHashMap<Any, () -> Unit>()

    /** 已缓存的字体；未就绪返回 null 并触发后台加载，就绪后回调 [onReady]（主线程）。 */
    fun get(context: Context, owner: Any? = null, onReady: (() -> Unit)? = null): Typeface? {
        cached?.let { return it }
        if (failed) return null
        synchronized(this) {
            cached?.let { return it }
            if (failed) return null
            if (onReady != null) {
                listeners[owner ?: onReady] = onReady
            } else if (owner != null) {
                // 明确不要回调时注销旧登记，不留悬空引用
                listeners.remove(owner)
            }
            if (loading) return null
            loading = true
        }
        val appContext = context.applicationContext
        Thread {
            val typeface = runCatching {
                Typeface.createFromAsset(appContext.assets, ASSET_PATH)
            }.getOrNull()
            val callbacks: List<() -> Unit>
            synchronized(this) {
                cached = typeface
                if (typeface == null) failed = true
                loading = false
                callbacks = listeners.values.toList()
                listeners.clear()
            }
            if (typeface != null && callbacks.isNotEmpty()) {
                mainHandler.post { callbacks.forEach { it() } }
            }
        }.apply {
            name = "capsule-font-loader"
            isDaemon = true
            start()
        }
        return null
    }

    /** 主题是否启用手写字体时取字体，未就绪/未启用回退 [fallback]。 */
    fun resolve(
        context: Context,
        enabled: Boolean,
        fallback: Typeface,
        owner: Any? = null,
        onReady: (() -> Unit)? = null,
    ): Typeface {
        if (!enabled) {
            // 切走粉白（如换白胶囊）后注销待回调：字体就绪不再回头
            // 刷新已换主题的视图，也不长期持有已销毁的设置页预览
            if (owner != null) synchronized(this) { listeners.remove(owner) }
            return fallback
        }
        return get(context, owner, onReady) ?: fallback
    }

    /** 只取已缓存字体、不触发加载不登记回调（逐格绑定等高频路径用）。 */
    fun cachedOrNull(): Typeface? = cached
}
