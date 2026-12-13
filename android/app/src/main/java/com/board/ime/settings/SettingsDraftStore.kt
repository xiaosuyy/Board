package com.board.ime.settings

/**
 * 设置页未保存文本输入的草稿表（纯逻辑，便于单测）。
 *
 * 背景：[SettingsSectionActivity] 的内容全部代码生成、每次 `render()`
 * 整页重建，且键盘内切主题会改 AppCompat 夜间模式触发 Activity 重建；
 * 文本框没有稳定 id 时框架的 view 状态保存也救不回来，未保存输入
 * （WebDAV 地址 / 密码、翻译凭据等）直接丢失。
 *
 * 口径：
 * - 只保留「脏」草稿：文本与该字段构建时的初始值不同才存。干净字段
 *   不存，重建 / 回到页面时照常显示最新落盘值（同步拉回的新配置、
 *   保存后的 trim 结果不会被旧草稿盖住）。
 * - 草稿按字段 key 保存，字段暂时不在页面上（翻译服务切换百度 /
 *   OpenAI 两组字段互斥）时草稿保留，切回来仍在。
 * - 显式清除（清空凭据）必须调用 [clear]，否则已删的密钥会被草稿
 *   复活回输入框。
 * - Activity 重建时整表进 `onSaveInstanceState`（[snapshot] / [restore]），
 *   页内 `render()` 重建时由 Activity 先 [capture] 当前字段再重建、
 *   构建字段时用 [draftFor] 取回。
 */
class SettingsDraftStore {

    data class Draft(
        val text: String,
        val selectionStart: Int = -1,
        val selectionEnd: Int = -1,
    )

    private val drafts = LinkedHashMap<String, Draft>()

    /**
     * 记录字段当前值：与 [initial] 相同视为干净（删草稿），
     * 不同则存为草稿（含选区，重建后光标位置接着上次）。
     */
    fun capture(
        key: String,
        initial: String,
        text: String,
        selectionStart: Int = -1,
        selectionEnd: Int = -1,
    ) {
        if (text == initial) {
            drafts.remove(key)
        } else {
            drafts[key] = Draft(text, selectionStart, selectionEnd)
        }
    }

    /**
     * 字段构建时取草稿：无草稿返回 null（显示初始值）；
     * 草稿恰与新初始值相同（已保存落盘）则删草稿并返回 null，
     * 之后该字段恢复干净口径。
     */
    fun draftFor(key: String, initial: String): Draft? {
        val draft = drafts[key] ?: return null
        if (draft.text == initial) {
            drafts.remove(key)
            return null
        }
        return draft
    }

    /** 显式清除指定字段草稿（清空凭据等破坏性动作后调用，防复活） */
    fun clear(vararg keys: String) {
        keys.forEach { drafts.remove(it) }
    }

    fun isEmpty(): Boolean = drafts.isEmpty()

    /** 全部草稿快照（进 Bundle 前取一份拷贝） */
    fun snapshot(): Map<String, Draft> = LinkedHashMap(drafts)

    /** 从快照恢复（Activity 重建）；同 key 以快照为准 */
    fun restore(snapshot: Map<String, Draft>) {
        drafts.clear()
        drafts.putAll(snapshot)
    }
}
