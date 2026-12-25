package search.ranking

import search.indexlogic.DiskDocumentStore
import search.indexlogic.RankedDocument
import search.indexlogic.SegmentedIndex
import search.indexlogic.Tokenizer

class FeatureExtractor(tokens: List<String>, idf: (String) -> Double) {
    private val phrase = tokens.toList()
    private val weights = phrase.distinct().associateWith(idf)
    private val totalWeight = weights.values.sum()

    init {
        require(phrase.isNotEmpty() && weights.values.all { it.isFinite() && it > 0 })
    }

    fun extract(hit: RankedDocument, rank: Int, doc: DiskDocumentStore.Doc): Map<String, Double> {
        require(rank > 0)
        val title = Tokenizer.tokenize(doc.title)
        val titleCounts = title.filter { it in weights }.groupingBy { it }.eachCount()
        val titleScore = titleCounts.entries.sumOf { (term, tf) ->
            weights.getValue(term) * tf * (SegmentedIndex.K1 + 1) / (tf + SegmentedIndex.K1)
        }
        val body = Tokenizer.tokenize(doc.fullText)
        val matched = mutableSetOf<String>()
        val early = mutableSetOf<String>()
        var first = -1
        var last = -1
        var distance = Int.MAX_VALUE
        var frequency = 0
        var exact = false
        for ((i, token) in body.withIndex()) {
            if (token !in weights) continue
            matched.add(token)
            if (i < 100) early.add(token)
            frequency++
            if (first < 0) first = i
            if (last >= 0 && body[last] != token) distance = minOf(distance, i - last)
            last = i
            if (!exact && token == phrase.first() && i + phrase.size <= body.size) {
                exact = phrase.indices.all { body[i + it] == phrase[it] }
            }
        }
        val count = weights.size.toDouble()
        return linkedMapOf(
            "bm25_raw" to hit.bm25Raw,
            "proximity" to hit.proximity,
            "l1_score" to hit.finalScore,
            "l1_rank" to rank.toDouble(),
            "title_bm25" to titleScore,
            "title_match" to titleCounts.size / count,
            "exact_title" to if (title == phrase) 1.0 else 0.0,
            "title_length" to title.size.toDouble(),
            "document_length" to body.size.toDouble(),
            "query_coverage" to matched.size / count,
            "tf_sum" to frequency.toDouble(),
            "idf_coverage" to matched.sumOf { weights.getValue(it) } / totalWeight,
            "min_distance" to if (distance == Int.MAX_VALUE) -1.0 else distance.toDouble(),
            "first_match_position" to first.toDouble(),
            "exact_phrase" to if (exact) 1.0 else 0.0,
            "first_100_coverage" to early.size / count
        )
    }
}
