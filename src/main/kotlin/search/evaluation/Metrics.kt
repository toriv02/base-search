package search.evaluation

import kotlin.math.log2
import kotlin.math.pow

object Metrics {
    fun ndcg(relevances: List<Int>, idealRelevances: List<Int>, k: Int = 10): Double {
        val dcg = dcgAt(relevances, k)
        val idcg = dcgAt(idealRelevances.sortedDescending(), k)
        return if (idcg == 0.0) 0.0 else dcg / idcg
    }

    // Backward-compatible overload for callers without a separate qrels list.
    fun ndcg(relevances: List<Int>, k: Int = 10): Double =
        ndcg(relevances, relevances, k)

    private fun dcgAt(rels: List<Int>, k: Int): Double =
        rels.take(k).withIndex().sumOf { (i, r) -> (2.0.pow(r) - 1.0) / log2(i + 2.0) }

    fun mrr(relevances: List<Int>, k: Int = 10): Double {
        val i = relevances.take(k).indexOfFirst { it > 0 }
        return if (i < 0) 0.0 else 1.0 / (i + 1)
    }

    fun averagePrecision(relevances: List<Int>, totalRelevant: Int, k: Int = 10): Double {
        if (totalRelevant <= 0) return 0.0
        var hits = 0; var sum = 0.0
        relevances.take(k).forEachIndexed { i, r ->
            if (r > 0) { hits++; sum += hits.toDouble() / (i + 1) }
        }
        return sum / minOf(totalRelevant, k)
    }

    fun averagePrecision(relevances: List<Int>, k: Int = 10): Double =
        averagePrecision(relevances, relevances.count { it > 0 }, k)
}