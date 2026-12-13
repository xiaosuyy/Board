package com.board.ime.dictionary

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `RimeDictionaryBridge` 生成的 Rime 补丁内容回归测试。
 *
 * 导入词源 `initial_quality` 为 0（负值会让导入词在候选页选举阶段被挤掉，
 * 与 board_ext 同策略），靠权重封顶保证不压基础常用词；
 * 且显式开启用户词典学习。
 */
class RimeDictionaryBridgePatchTest {

    @Test
    fun `extra dictionary patch keeps quality zero and enables user learning`() {
        val dir = java.nio.file.Files.createTempDirectory("board-rime-patch").toFile()
        val source = DictionarySource(
            id = 1L,
            sourceId = "abcdef1234567890",
            name = "test.dict.txt",
            path = "/tmp/does-not-matter",
            hash = "abcdef1234567890abcdef1234567890abcdef1234567890abcdef1234567890",
            entryCount = 100,
            ready = true,
        )

        assertTrue("写出补丁失败", RimeDictionaryBridge.applySchemaPatch(dir, listOf(source)))
        val text = java.io.File(dir, "luna_pinyin_simp.custom.yaml").readText()

        assertTrue("必须与 UI 候选上限一致", text.contains("menu/page_size: 100"))
        assertTrue("必须显式开启用户词典学习", text.contains("\"translator/enable_user_dict\": true"))
        // 用户导入的大词库必须为负，排在基础常用词之后（board_modern 是内置补充词库，
        // 语义与 board_common 同类，允许同权竞争，不在此约束内）。
        assertTrue("导入词质量为0不被分页挤掉", !text.contains("initial_quality: -1000"))
    }

    @Test
    fun `patch keeps custom code alphabet and recognizer`() {
        val dir = java.nio.file.Files.createTempDirectory("board-rime-patch2").toFile()
        RimeDictionaryBridge.applySchemaPatch(dir, emptyList())
        val text = java.io.File(dir, "luna_pinyin_simp.custom.yaml").readText()
        assertTrue(text.contains("\"speller/alphabet\""))
        assertTrue(text.contains("recognizer/patterns/custom_code"))
    }

    @Test
    fun `patch enables completion and sentence`() {
        val dir = java.nio.file.Files.createTempDirectory("board-rime-patch3").toFile()
        RimeDictionaryBridge.applySchemaPatch(dir, emptyList())
        val text = java.io.File(dir, "luna_pinyin_simp.custom.yaml").readText()

        assertTrue("需要前缀补全", text.contains("\"translator/enable_completion\": true"))
        assertTrue("需要整句候选", text.contains("\"translator/enable_sentence\": true"))
        // 模糊音 / 简拼 / 纠错自 v10 起由 RimeSchemaBuilder 写入影子 base schema
        // （用户目录 luna_pinyin.schema.yaml），不再由本 patch 写 speller/algebra。
    }

    @Test
    fun `patch enables spelling correction`() {
        val dir = java.nio.file.Files.createTempDirectory("board-rime-patch-correction").toFile()
        RimeDictionaryBridge.applySchemaPatch(dir, emptyList())
        val text = java.io.File(dir, "luna_pinyin_simp.custom.yaml").readText()

        assertTrue("主 translator 需要开启纠错", text.contains("\"translator/enable_correction\": true"))
        assertTrue("board_common 需要开启纠错", text.contains("board_common:\n    dictionary: board_common\n    enable_correction: true"))
        assertTrue("board_modern 需要开启纠错", text.contains("board_modern:\n    dictionary: board_modern\n    enable_correction: true"))
    }

    @Test
    fun `patch sets spelling hints so candidate comments are generated`() {
        val dir = java.nio.file.Files.createTempDirectory("board-rime-patch-hints").toFile()
        RimeDictionaryBridge.applySchemaPatch(dir, emptyList())
        val text = java.io.File(dir, "luna_pinyin_simp.custom.yaml").readText()

        // librime: 编码长度 > spelling_hints（默认 0）时 comment 永不生成，
        // 精确优先重排就拿不到候选真实编码。三个词源都必须给足。
        assertTrue("主 translator 需要 spelling_hints", text.contains("\"translator/spelling_hints\": 100"))
        assertEquals(
            "board_common / board_modern / board_ext 都需要 spelling_hints",
            3,
            text.split("    spelling_hints: 100").size - 1,
        )
        // 跨词库纯按词频融合：initial_quality 统一为 0，扩展词库压到 -1
        assertTrue("主 translator initial_quality 归零", text.contains("\"translator/initial_quality\": 0"))
        assertTrue("扩展词库已挂载", text.contains("script_translator@board_ext"))
        assertTrue("扩展词库不取负质量（否则进不了候选页）", !text.contains("initial_quality: -1"))
    }

    @Test
    fun `patch makes user phrases rank above base dictionary`() {
        val dir = java.nio.file.Files.createTempDirectory("board-rime-patch4").toFile()
        RimeDictionaryBridge.applySchemaPatch(dir, emptyList())
        val text = java.io.File(dir, "luna_pinyin_simp.custom.yaml").readText()
        // 基础词库词频来自 essay.txt（最大约 4.8e6），用户自定义词 / 常用语必须排在它之前
        assertTrue(
            "用户词必须优先于基础词库",
            text.contains("\"custom_phrase/initial_quality\": 10000000"),
        )
    }

    @Test
    fun `patch wires board_common supplementary dictionary`() {
        val dir = java.nio.file.Files.createTempDirectory("board-rime-patch5").toFile()
        RimeDictionaryBridge.applySchemaPatch(dir, emptyList())
        val text = java.io.File(dir, "luna_pinyin_simp.custom.yaml").readText()
        assertTrue("必须挂接 board_common 词源", text.contains("script_translator@board_common"))
        assertTrue("board_common 必须指向 board_common 词典", text.contains("dictionary: board_common"))
        assertTrue("board_common 必须列入 schema/dependencies（否则不编译 table.bin）", text.contains("- board_common"))
        assertTrue("必须挂接 board_modern 词源", text.contains("script_translator@board_modern"))
        assertTrue("board_modern 必须指向 board_modern 词典", text.contains("dictionary: board_modern"))
        assertTrue("board_modern 必须列入 schema/dependencies（否则不编译 table.bin）", text.contains("- board_modern"))
    }

    @Test
    fun `disabled source is not wired into patch`() {
        val dir = java.nio.file.Files.createTempDirectory("board-rime-patch-disabled").toFile()
        val source = DictionarySource(
            id = 2L,
            sourceId = "0123456789abcdef",
            name = "disabled.dict.txt",
            path = "/tmp/does-not-matter",
            hash = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
            entryCount = 100,
            enabled = false,
            ready = true,
        )
        assertTrue(RimeDictionaryBridge.applySchemaPatch(dir, listOf(source)))
        val text = java.io.File(dir, "luna_pinyin_simp.custom.yaml").readText()
        assertFalse("停用数据源不能挂 translator", text.contains("board_extra_"))
        assertFalse(RimeDictionaryBridge.canAutoDeploy(source))
    }

    @Test
    fun `normalize entry filters blocked disabled and codeless lines`() {
        assertNull(RimeDictionaryBridge.normalizeEntry("屏蔽词\tping bi ci\t0\tBLOCKED\t1"))
        assertNull(RimeDictionaryBridge.normalizeEntry("停用词\tting yong ci\t0\tCUSTOM\t0"))
        assertNull(RimeDictionaryBridge.normalizeEntry("学习词\txue xi ci\t9\tLEARNED\t1"))
        assertNull(RimeDictionaryBridge.normalizeEntry("无编码\t\t10"))
        assertNull(RimeDictionaryBridge.normalizeEntry("只有词"))
    }

    @Test
    fun `normalize entry keeps float weight capped and normalizes code`() {
        // 浮点权重保住，超大权重封顶到 MAX_EXTRA_WEIGHT
        assertEquals(
            "甲\tjia\t12.6",
            RimeDictionaryBridge.normalizeEntry("甲\tjia\t12.6"),
        )
        assertEquals(
            "乙\tyi\t100",
            RimeDictionaryBridge.normalizeEntry("乙\tyi\t99999"),
        )
        assertEquals(
            "吕\tlv\t10",
            RimeDictionaryBridge.normalizeEntry("吕\tlü\t10"),
        )
        assertEquals(
            "西安\txi an\t10",
            RimeDictionaryBridge.normalizeEntry("西安\txi'an\t10"),
        )
    }

    @Test
    fun `patch completion split common on modern off and ext correction on`() {
        val dir = java.nio.file.Files.createTempDirectory("board-rime-patch-completion").toFile()
        RimeDictionaryBridge.applySchemaPatch(dir, emptyList())
        val text = java.io.File(dir, "luna_pinyin_simp.custom.yaml").readText()
        assertTrue(
            "board_common 保留 completion",
            text.contains("board_common:\n    dictionary: board_common\n    enable_correction: true\n    enable_completion: true"),
        )
        assertTrue(
            "board_modern 55万条关 completion（性能），纠错保留",
            text.contains("board_modern:\n    dictionary: board_modern\n    enable_correction: true\n    enable_completion: false"),
        )
        assertTrue(
            "board_ext 开纠错",
            text.contains("board_ext:\n    dictionary: board_ext\n    enable_correction: true\n    enable_completion: false"),
        )
    }

    @Test
    fun `assets patch stays in sync with generated patch`() {
        // assets 版与生成版 translator 配置必须一致（completion/correction/
        // spelling_hints=100），否则无生成 patch 时行为漂移。
        val assets = generateSequence(java.io.File(System.getProperty("user.dir"))) { it.parentFile }
            .take(6)
            .map { java.io.File(it, "src/main/assets/rime/luna_pinyin_simp.custom.yaml") }
            .firstOrNull { it.isFile }
            ?: generateSequence(java.io.File(System.getProperty("user.dir"))) { it.parentFile }
                .take(6)
                .map { java.io.File(it, "android/app/src/main/assets/rime/luna_pinyin_simp.custom.yaml") }
                .firstOrNull { it.isFile }
        assertTrue("找不到 assets patch", assets != null)
        val text = assets!!.readText()
        assertTrue(text.contains("translator/spelling_hints: 100"))
        assertEquals(3, text.split("    spelling_hints: 100").size - 1)
        assertTrue(!text.contains("spelling_hints: 30"))
        assertTrue(text.contains("dictionary: board_common\n    enable_correction: true"))
        // common completion 开、modern/ext 关，与生成版一致
        assertEquals(1, text.split("    enable_completion: true").size - 1)
        assertEquals(2, text.split("    enable_completion: false").size - 1)
        assertEquals(3, text.split("    enable_correction: true").size - 1)
    }
}
