package com.board.ime.ime

import java.io.File
import org.junit.Assert.assertEquals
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
        assertEquals(listOf("想", "要", "们", "是"), store.predict("我"))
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
