package search.evaluation

import search.indexlogic.*
import search.query.Query
import java.io.File
import java.util.Base64

object RelevanceExport {
    private fun enc(s: String) = Base64.getEncoder().encodeToString(s.toByteArray(Charsets.UTF_8))
    fun run() {
        val dir = File("index")
        require(!File(dir, ".building").exists() && File(dir, "seg_0").isDirectory && File(dir, "documents.bin").isFile && File(dir, "documents.bin.idx").isFile) { "Нужен готовый индекс" }
        val index = SegmentedIndex(dir)
        index.load()
        val store = DiskDocumentStore(File(dir, "documents.bin"))
        store.openForRead()
        val out = File("evaluation")
        val queries = File(out, "queries.tsv").readLines().drop(1).filter { it.isNotBlank() }.map { it.split('\t') }
        require(queries.size == 50 && queries.map { it[0] }.distinct().size == 50)
        File(out, "runs.tsv").bufferedWriter().use { runs ->
            File(out, "candidates_encoded.tsv").bufferedWriter().use { docs ->
                runs.write("qid\tweight\trank\tdocid\n")
                docs.write("qid\tdocid\tlang\ttitle_b64\ttext_b64\n")
                for ((qid, split, text) in queries) {
                    val terms = Tokenizer.tokenize(text)
                    val query = terms.drop(1).fold(Query.Term(terms.first()) as Query) { a, t -> Query.Or(a, Query.Term(t)) }
                    val scores = index.scoreCandidates(query)
                    val pool = sortedSetOf<Int>()
                    for (w in 0..10) {
                        val alpha = w / 10.0
                        val top = scores.sortedWith(compareByDescending<RankedDocument> {
                            if (it.hybridApplied) alpha * it.bm25Normalized + (1-alpha) * it.proximity else it.bm25Normalized
                        }.thenByDescending { it.bm25Raw }).take(10)
                        top.forEachIndexed { i, d -> runs.write("$qid\t$w\t${i+1}\t${d.docId}\n"); pool.add(d.docId) }
                    }
                    for (id in pool) {
                        val d = requireNotNull(store.get(id))
                        docs.write("$qid\t$id\t${d.lang}\t${enc(d.title)}\t${enc(d.fullText)}\n")
                    }
                    println("$qid ($split): ${scores.size} candidates, ${pool.size} pooled")
                }
            }
        }
        println("Export complete. Run python evaluation/experiment.py prepare")
    }
}
