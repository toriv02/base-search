package search.evaluation

import search.query.Query
import search.query.QueryEvaluator
import search.indexlogic.SearchableIndex
import java.io.File

data class QRel(val queryId: String, val docId: Int, val relevance: Int)
data class EvalResult(val config: String, val ndcg: Double, val mrr: Double, val map: Double, val queries: Int)

class Evaluator(private val index: SearchableIndex) {

    fun loadQrels(path: String): Map<String, Map<Int, Int>> {
        return File(path).readLines()
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .map {
                val parts = it.split("\t")
                QRel(parts[0], parts[1].toInt(), parts[2].toInt())
            }.groupBy { it.queryId }
            .mapValues { (_, qrels) -> qrels.associate { it.docId to it.relevance } }
    }

    fun runEvaluation(
        configName: String,
        queries: Map<String, Query>,
        qrels: Map<String, Map<Int, Int>>,
        ranked: Boolean = true,
        k: Int = 10,
        useProximity: Boolean = true
    ): EvalResult {
        val evaluator = QueryEvaluator(index)
        var ndcgSum = 0.0; var mrrSum = 0.0; var mapSum = 0.0; var count = 0

        for ((qId, query) in queries) {
            val results = if (ranked) {
                index.searchRankedDetailed(query, k, useProximity).map { it.docId }
            } else {
                evaluator.eval(query).take(k).toList()
            }

            val relMap = qrels[qId] ?: emptyMap()
            val rels = results.map { relMap[it] ?: 0 }

            ndcgSum += Metrics.ndcg(rels, relMap.values.toList(), k)
            mrrSum += Metrics.mrr(rels, k)
            mapSum += Metrics.averagePrecision(rels, relMap.values.count { it > 0 }, k)
            count++
        }

        return if (count > 0) EvalResult(configName, ndcgSum / count, mrrSum / count, mapSum / count, count)
        else EvalResult(configName, 0.0, 0.0, 0.0, 0)
    }

    fun printReport(results: List<EvalResult>) {
        println("\n--- Результаты оценки ---")
        println("Конфигурация\t\t\tnDCG@10\t\tMRR@10\t\tMAP@10\t\tЗапросов")
        println("-".repeat(80))
        for (r in results) {
            println("%-25s\t%.4f\t\t%.4f\t\t%.4f\t\t%d".format(r.config, r.ndcg, r.mrr, r.map, r.queries))
        }
    }
}