package com.board.ime.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 设置页未保存输入草稿：键盘切主题重建 Activity / 页内 render 重建
 * 都不丢输入；干净字段不存草稿，落盘新值不被旧草稿盖住；
 * 清空凭据后草稿不复活。
 */
class SettingsDraftStoreTest {

    @Test
    fun `dirty draft survives rebuild`() {
        val store = SettingsDraftStore()
        store.capture("webdav_url", "https://old.example.com", "https://new.example.com", 5, 5)
        val draft = store.draftFor("webdav_url", "https://old.example.com")
        assertEquals("https://new.example.com", draft?.text)
        assertEquals(5, draft?.selectionStart)
    }

    @Test
    fun `clean field keeps no draft and shows latest saved value`() {
        val store = SettingsDraftStore()
        store.capture("webdav_url", "https://a.example.com", "https://a.example.com")
        assertTrue(store.isEmpty())
        // 同步拉回新配置后字段显示新值，不被草稿盖住
        assertNull(store.draftFor("webdav_url", "https://b.example.com"))
    }

    @Test
    fun `draft equal to new initial is dropped after save`() {
        val store = SettingsDraftStore()
        store.capture("baidu_secret", "old", "new-secret")
        // 保存落盘后 initial 变为草稿值：不再算未保存输入
        assertNull(store.draftFor("baidu_secret", "new-secret"))
        assertTrue(store.isEmpty())
    }

    @Test
    fun `editing back to initial clears draft`() {
        val store = SettingsDraftStore()
        store.capture("openai_model", "gpt-x", "gpt-y")
        store.capture("openai_model", "gpt-x", "gpt-x")
        assertTrue(store.isEmpty())
    }

    @Test
    fun `draft retained while field absent`() {
        val store = SettingsDraftStore()
        // 百度组字段编辑后切到 OpenAI 组（字段不在页面上），切回来仍在
        store.capture("baidu_app_id", "", "123456")
        store.capture("openai_model", "", "model-a")
        assertEquals("123456", store.draftFor("baidu_app_id", "")?.text)
        assertEquals("model-a", store.draftFor("openai_model", "")?.text)
    }

    @Test
    fun `clear removes drafts so cleared secrets do not resurrect`() {
        val store = SettingsDraftStore()
        store.capture("baidu_secret", "old", "typed-secret")
        store.capture("openai_api_key", "old", "typed-key")
        store.clear("baidu_secret", "openai_api_key")
        assertNull(store.draftFor("baidu_secret", ""))
        assertNull(store.draftFor("openai_api_key", ""))
        assertTrue(store.isEmpty())
    }

    @Test
    fun `snapshot and restore round trip for activity recreation`() {
        val store = SettingsDraftStore()
        store.capture("webdav_password", "old", "new-pass", 3, 3)
        store.capture("webdav_user", "alice", "alice2", 6, 6)
        val restored = SettingsDraftStore()
        restored.restore(store.snapshot())
        assertEquals("new-pass", restored.draftFor("webdav_password", "old")?.text)
        assertEquals(3, restored.draftFor("webdav_password", "old")?.selectionStart)
        assertEquals("alice2", restored.draftFor("webdav_user", "alice")?.text)
    }
}
