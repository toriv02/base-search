package search.ranking

import search.indexlogic.*
import search.query.Query
import search.query.QueryParser

data class SearchHit(
    val l1: RankedDocument,
    val rank: Int,
    val doc: DiskDocumentStore.Doc,
    val score: Double? = null,
    val features: Map<String, Double> = emptyMap()
)

data class SearchResult(
    val hits: List<SearchHit>,
    val l1Ms: Double,
    val readMs: Double,
    val l2Ms: Double,
    val message: String? = null
)

class SearchEngine(
    private val index: SegmentedIndex,
    private val store: DiskDocumentStore,
    private val model: YetiRank?
) {
    fun search(text: String, rerank: Boolean): SearchResult {
        val query = parseInput(text)
        val start = System.nanoTime()
        val candidates = index.searchRankedDetailed(query, 100)
        val ranked = System.nanoTime()
        val hits = candidates.mapIndexed { i, hit ->
            SearchHit(hit, i + 1, requireNotNull(store.get(hit.docId)) { "Нет документа ${hit.docId}" })
        }
        val loaded = System.nanoTime()
        val l1 = SearchResult(hits, (ranked-start)/1e6, (loaded-ranked)/1e6, 0.0)
        if (!rerank || hits.isEmpty()) return l1
        if (model == null) return l1.copy(message = "Модель недоступна")
        val terms = index.extractTerms(query)
        if (terms.isEmpty()) return l1.copy(message = "Нет положительных терминов")
        return try {
            val extractor = FeatureExtractor(terms, index::inverseDocumentFrequency)
            val result = hits.map { hit ->
                val features = extractor.extract(hit.l1, hit.rank, hit.doc)
                hit.copy(score = model.predict(features), features = features)
            }.sortedWith(compareByDescending<SearchHit> { it.score }.thenBy { it.rank })
            l1.copy(hits = result, l2Ms = (System.nanoTime()-loaded)/1e6)
        } catch (e: Exception) {
            e.printStackTrace()
            l1.copy(message = "Ошибка L2: ${e.message}")
        }
    }

    companion object {
        private val syntax = Regex("""(?i)\b(?:AND|OR|NOT)\b|["()]""")

        internal fun parseInput(text: String): Query {
            if (syntax.containsMatchIn(text)) return QueryParser(text).parse()
            val terms = Tokenizer.tokenize(text)
            require(terms.isNotEmpty()) { "Введите слова для поиска" }
            return terms.drop(1).fold<String, Query>(Query.Term(terms.first())) { q, t ->
                Query.Or(q, Query.Term(t))
            }
        }
    }
}
