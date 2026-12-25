package search.ranking

import search.indexlogic.DiskDocumentStore
import search.indexlogic.SegmentedIndex
import java.nio.file.Files
import kotlin.test.*

class SearchEngineTest {
    @Test fun matchesCatBoost() {
        val x = mapOf(
            "bm25_raw" to 25.59905184204564, "proximity" to 1.0,
            "l1_score" to 0.9887214024852651, "l1_rank" to 1.0,
            "title_bm25" to 14.86623045913121, "title_match" to 1.0,
            "exact_title" to 0.0, "title_length" to 5.0, "document_length" to 629.0,
            "query_coverage" to 1.0, "tf_sum" to 7.0, "idf_coverage" to 1.0,
            "min_distance" to 1.0, "first_match_position" to 2.0,
            "exact_phrase" to 1.0, "first_100_coverage" to 1.0
        )
        val model = YetiRank.load()
        assertEquals(1.8024121620068372, model.predict(x.toSortedMap()), 1e-12)
        assertFailsWith<IllegalArgumentException> { model.predict(x - "tf_sum") }
    }

    @Test fun searchWithAndWithoutModel() {
        val root = Files.createTempDirectory("search-engine-test").toFile()
        try {
            val index = SegmentedIndex(root)
            DiskDocumentStore(root.resolve("documents.bin")).use { store ->
                store.openForWrite()
                val docs = listOf("магнитное поле", "поле пшеницы", "магнитное действие", "луна")
                for ((id, text) in docs.withIndex()) {
                    val docId = index.addDocument("$text\n$text")
                    store.append(docId, DiskDocumentStore.Doc("$id", text, text, text, "ru"))
                }
                index.flush()
                store.closeForWrite()
                store.openForRead()
                val engine = SearchEngine(index, store, YetiRank.load())
                val q = "Магнитное поле"
                assertEquals(SearchEngine.parseInput("магнитное OR поле"), SearchEngine.parseInput(q))
                val original = engine.search(q, false).hits
                val reranked = engine.search(q, true).hits
                assertEquals(setOf(0,1,2), reranked.map { it.l1.docId }.toSet())
                assertEquals(original.map { it.l1 }, reranked.sortedBy { it.rank }.map { it.l1 })
                assertTrue(reranked.all { it.score != null && it.features["l1_rank"] == it.rank.toDouble() })
                assertTrue(reranked.zipWithNext().all { (a,b) -> a.score!! >= b.score!! })
                assertEquals(0, engine.search("\"магнитное поле\"", true).hits.single().l1.docId)
                assertEquals(1, engine.search("поле AND NOT магнитное", true).hits.single().l1.docId)
                assertTrue(engine.search("NOT поле", true).hits.all { it.score == null })
                assertEquals(original, SearchEngine(index,store,null).search(q,true).hits)
                assertTrue(engine.search("туманность",true).hits.isEmpty())
            }
        } finally {
            root.deleteRecursively()
        }
    }
}
