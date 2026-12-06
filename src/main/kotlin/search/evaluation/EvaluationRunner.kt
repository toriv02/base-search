package search.evaluation

import search.indexlogic.DiskDocumentStore
import search.indexlogic.SegmentedIndex
import search.indexlogic.Tokenizer
import search.query.Query
import java.util.Random

object EvaluationRunner {

    fun run(index: SegmentedIndex, store: DiskDocumentStore, verbose: Boolean = true) {
        println("Генерация тестового набора (known-item search) из finewiki...")

        val totalDocs = index.documentCount()
        if (totalDocs == 0) { println("Индекс пуст!"); return }

        val queries = mutableMapOf<String, Query>()
        val qrelsMap = mutableMapOf<String, MutableMap<Int, Int>>()
        val targetQueries = 100

        val random = Random(42)
        var attempts = 0

        while (queries.size < targetQueries && attempts < totalDocs * 5) {
            attempts++
            val docId = random.nextInt(totalDocs)
            val doc = store.get(docId) ?: continue
            if (doc.lang != "ru" || doc.title.isBlank()) continue

            val terms = Tokenizer.tokenize(doc.title)
            if (terms.isEmpty() || terms.size > 3) continue

            val queryId = "ru_q_$docId"
            if (queries.containsKey(queryId)) continue

            val query: Query = if (terms.size == 1) {
                Query.Term(terms[0])
            } else {
                terms.drop(1).fold(Query.Term(terms[0]) as Query) { acc, t ->
                    Query.Or(acc, Query.Term(t))
                }
            }

            queries[queryId] = query

            val relevantDocs = mutableMapOf(docId to 3)
            for (neighborId in maxOf(0, docId - 1000)..minOf(totalDocs - 1, docId + 1000)) {
                if (neighborId == docId) continue
                val neighbor = store.get(neighborId) ?: continue
                if (neighbor.lang == "ru" && neighbor.title == doc.title) {
                    relevantDocs[neighborId] = 3
                }
            }
            qrelsMap[queryId] = relevantDocs

            if (verbose) {
                val queryString = terms.joinToString(" OR ") { "\"$it\"" }
                println("  [$queryId] \"${doc.title}\"")
                println("           -> $queryString")
                println("           -> релевантных: ${relevantDocs.size} (осн. docId=$docId)")
            }
        }

        println("\nСгенерировано ${queries.size} запросов.\n")
        if (queries.isEmpty()) return

        val evaluator = Evaluator(index)

        val baseline = evaluator.runEvaluation(
            "Boolean Baseline (docId order)",
            queries, qrelsMap.mapValues { it.value.toMap() },
            ranked = false, k = 10
        )
        val qrels = qrelsMap.mapValues { it.value.toMap() }
        val bm25 = evaluator.runEvaluation(
            "BM25 only",
            queries, qrels,
            ranked = true, k = 10, useProximity = false
        )
        val hybrid = evaluator.runEvaluation(
            "BM25 + proximity (0.8/0.2)",
            queries, qrels,
            ranked = true, k = 10, useProximity = true
        )

        evaluator.printReport(listOf(baseline, bm25, hybrid))

        println()
        println("Примечание: задача = known-item search (найти статью по её заголовку).")
        println("Запросы используют OR — Baseline возвращает документы в порядке docId,")
        println("BM25 учитывает TF/IDF и длину документа; гибрид дополнительно учитывает близость соседних термов.")
    }
}