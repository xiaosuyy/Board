package com.board.ime.ime

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AssociationStoreTest {

    private fun store(file: File? = null, seeds: Map<String, List<String>> = emptyMap()) =
        AssociationStore(file, seeds)

    @Test
    fun `seeds are suggested before any learning`() {
        val store = store(seeds = mapOf("今天" to listOf("天气", "晚上", "要")))
        assertEquals(listOf("天气", "晚上", "要"), store.predict("今天"))
    }

    @Test
    fun `personal frequency outranks seeds and sorts by count`() {
        val store = store(seeds = mapOf("我" to listOf("们", "是", "想")))
        store.learn("我", "想")
        store.learn("我", "想")
        store.learn("我", "要")
        // 计数 2 的「想」置顶；计数 1 的「要」只补位，不压种子
        assertEquals(listOf("想", "们", "是", "要"), store.predict("我"))
    }

    @Test
    fun `count one personal words do not squeeze out seeds`() {
        val seeds = (1..12).map { "种子$it" }
        val store = store(seeds = mapOf("我" to seeds))
        repeat(12) { store.learn("我", "个人$it") }
        assertEquals(seeds, store.predict("我"))
    }

    @Test
    fun `full bucket still learns a new word and evicts least recent low count`() {
        val store = store()
        // 填满 24 个、每个计数 2
        for (i in 0 until AssociationStore.MAX_PER_KEY) {
            store.learn("前", "词$i")
            store.learn("前", "词$i")
        }
        store.learn("前", "词0") // 最近使用，计数 3
        store.learn("前", "新词") // 计数 1，旧实现会被自己挤掉
        val predicted = store.predict("前", limit = 30)
        assertEquals(AssociationStore.MAX_PER_KEY, store.personalPairCount())
        assertTrue("新词应学进去", "新词" in predicted)
        assertTrue("最近用的词0应保留", "词0" in predicted)
        assertFalse("最久未用的低计数词1应被淘汰", "词1" in predicted)
    }

    @Test
    fun `case is normalized for keys and dedupe`() {
        val store = store(seeds = mapOf("Hello" to listOf("World")))
        assertEquals(listOf("World"), store.predict("hello"))
        store.learn("HELLO", "There")
        store.learn("hello", "there") // 与上一行同词合并，计数 2
        assertEquals(listOf("there", "World"), store.predict("HeLLo"))
        assertEquals(1, store.personalPairCount())
        store.learn("Foo", "foo") // 大小写不同也是同词，不学
        assertEquals(1, store.personalPairCount())
    }

    @Test
    fun `global eviction is per pair by recency not whole bucket`() {
        val store = store()
        for (i in 0 until AssociationStore.MAX_PAIRS) store.learn("p$i", "next")
        store.learn("p0", "next") // p0 最近使用、计数 2
        store.learn("pnew", "next")
        assertEquals(AssociationStore.MAX_PAIRS, store.personalPairCount())
        assertEquals(listOf("next"), store.predict("p0"))
        assertTrue("最久未用的 p1 应被逐条淘汰", store.predict("p1").isEmpty())
        assertEquals(listOf("next"), store.predict("pnew"))
    }

    @Test
    fun `load enforces per key limit and caps huge counts`() {
        val file = File.createTempFile("association-load", ".tsv")
        try {
            val lines = StringBuilder()
            for (i in 1..30) lines.append("前\t词$i\t$i\n")
            lines.append("b\tx\t99999999999999\n")
            lines.append("c\ty\t3\nc\ty\t4\n") // 重复行合并计数
            file.writeText(lines.toString())
            val store = store(file)
            assertEquals(AssociationStore.MAX_PER_KEY + 2, store.personalPairCount())
            val predicted = store.predict("前", limit = 30)
            assertTrue("词30" in predicted)
            assertFalse("低计数词1应在加载时被淘汰", "词1" in predicted)
            // 超大计数封顶后再学不溢出
            store.learn("b", "x")
            assertEquals(listOf("x"), store.predict("b"))
            assertEquals(listOf("y"), store.predict("c"))
        } finally {
            file.delete()
        }
    }

    @Test
    fun `load enforces global pair limit`() {
        val file = File.createTempFile("association-global", ".tsv")
        try {
            file.bufferedWriter().use { writer ->
                for (i in 0 until AssociationStore.MAX_PAIRS + 100) {
                    writer.write("p$i\tnext\t1\n")
                }
            }
            val store = store(file)
            assertEquals(AssociationStore.MAX_PAIRS, store.personalPairCount())
            assertTrue(store.predict("p0").isEmpty())
            assertEquals(listOf("next"), store.predict("p${AssociationStore.MAX_PAIRS + 99}"))
        } finally {
            file.delete()
        }
    }

    @Test
    fun `save is debounced until flush and leaves no temp file`() {
        val dir = Files.createTempDirectory("association-debounce").toFile()
        try {
            val file = File(dir, "personal.tsv")
            val store = AssociationStore(file, emptyMap(), saveDelayMs = 60_000)
            repeat(5) { store.learn("时间", "了") }
            assertFalse("防抖窗口内不应每词同步全量写", file.exists())
            assertTrue(store.hasUnsavedChanges())
            assertTrue(store.flush())
            assertTrue(file.isFile)
            assertFalse(store.hasUnsavedChanges())
            assertTrue(dir.listFiles().orEmpty().none { it.name.contains(".tmp.") })
            assertEquals(listOf("了"), store(file).predict("时间"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `save failure is reported not swallowed`() {
        val blocker = File.createTempFile("association-blocker", ".tmp")
        try {
            // 父路径是普通文件，mkdirs / 写临时文件必失败
            val store = store(File(blocker, "personal.tsv"))
            store.learn("时间", "了")
            assertFalse(store.flush())
            assertNotNull(store.lastSaveError)
            assertTrue(store.saveFailureCount >= 1)
        } finally {
            blocker.delete()
        }
    }

    @Test
    fun `same word is never suggested or learned`() {
        val store = store()
        store.learn("好", "好")
        assertTrue(store.predict("好").isEmpty())
        assertEquals(0, store.personalPairCount())
    }

    @Test
    fun `personal pairs persist across instances`() {
        val file = File.createTempFile("association", ".tsv")
        try {
            val first = store(file)
            first.learn("时间", "了")
            first.learn("时间", "了")
            first.learn("时间", "问题")
            assertTrue(first.flush())
            val second = store(file)
            assertEquals(listOf("了", "问题"), second.predict("时间"))
            assertEquals(2, second.personalPairCount())
        } finally {
            file.delete()
        }
    }

    @Test
    fun `parseSeeds merges duplicate keys and drops blanks`() {
        val seeds = AssociationStore.parseSeeds(
            "今天\t天气\t晚上\n\n今天\t要\t天气\n# comment\n坏行\n",
        )
        assertEquals(listOf("天气", "晚上", "要"), seeds["今天"])
        assertEquals(null, seeds["坏行"])
    }

    @Test
    fun `predict respects the limit`() {
        val store = store(seeds = mapOf("我" to (1..30).map { "词$it" }))
        assertEquals(AssociationStore.MAX_PREDICTIONS, store.predict("我").size)
        assertEquals(3, store.predict("我", limit = 3).size)
    }
}
