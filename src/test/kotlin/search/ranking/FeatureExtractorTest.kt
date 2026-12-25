package search.ranking

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import search.indexlogic.*

class FeatureExtractorTest {
    private val hit = RankedDocument(7, 2.0, 2.0 / 3, 0.5, 0.55, true)
    private fun features(query: String, title: String, body: String) =
        FeatureExtractor(Tokenizer.tokenize(query)) { if (it == "поле") 3.0 else 1.0 }
            .extract(hit, 9, DiskDocumentStore.Doc("7", title, "", body, "ru"))

    @Test fun allFields() {
        val f = features("магнитное поле", "Магнитное поле!", "Это поле, поле.")
        assertEquals(16, f.size)
        assertEquals(listOf(2.0,0.5,0.55,9.0,4.0,1.0,1.0,2.0,3.0,0.5,2.0,0.75,-1.0,1.0,0.0,0.5), f.values.toList())
    }

    @Test fun repeatedTerms() {
        val f = features("а б а", "а б", "а а б а")
        assertEquals(1.0, f["min_distance"])
        assertEquals(1.0, f["exact_phrase"])
        assertEquals(0.0, f["exact_title"])
        assertEquals(0.0, features("а б а", "", "а б")["exact_phrase"])
    }

    @Test fun earlyBoundary() {
        val f = features("а б", "", "в ".repeat(99) + "а б")
        assertEquals(0.5, f["first_100_coverage"])
        assertEquals(99.0, f["first_match_position"])
        assertEquals(1.0, f["query_coverage"])
    }

    @Test fun emptyBody() {
        val f = features("поле", "Поле", "")
        assertEquals(-1.0, f["first_match_position"])
        assertEquals(0.0, f["idf_coverage"])
        assertEquals(1.0, f["exact_title"])
        assertFailsWith<IllegalArgumentException> { features("", "", "") }
    }
}
