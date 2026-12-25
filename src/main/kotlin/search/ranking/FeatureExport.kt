package search.ranking

import search.indexlogic.*
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.*
import kotlin.math.abs

private data class Group(val split: String, val query: String, val grades: MutableMap<Int, Int> = mutableMapOf())

private fun rows(file: File, header: String): List<List<String>> {
    val lines = file.readLines()
    require(lines.firstOrNull() == header) { "Invalid header: $file" }
    val width = header.split('\t').size
    return lines.drop(1).mapIndexed { i, line ->
        line.split('\t').also { require(it.size == width) { "$file line ${i + 2}" } }
    }
}

fun main() = exportFeatures(File("evaluation/l2"), File("index"))

internal fun exportFeatures(root: File, dir: File, topK: Int = 100, graded: Int = 30) {
    val work = root.resolve("work")
    val groups = linkedMapOf<String, Group>()
    for ((qid, split, _, query) in rows(root.resolve("queries.tsv"), "qid\tsplit\ttopic\tquery")) {
        require(qid.matches(Regex("l2_[0-9]+")) && qid !in groups) { "Invalid or duplicate query $qid" }
        require(split in setOf("train", "validation", "test") && query.isNotBlank()) { qid }
        groups[qid] = Group(split, query)
    }
    require(groups.isNotEmpty() && groups.values.map { it.query.lowercase() }.distinct().size == groups.size)
    for ((qid, id, grade, split) in rows(work.resolve("qrels.tsv"), "qid\tdocid\trelevance\tsplit")) {
        val group = groups.getValue(qid)
        require(split == group.split && grade.toInt() in 0..3) { "Invalid label $qid/$id" }
        require(group.grades.put(id.toInt(), grade.toInt()) == null) { "Duplicate label $qid/$id" }
    }
    for ((qid, group) in groups) {
        require(group.grades.size == graded) { "Expected $graded judgments for $qid" }
    }

    require(!dir.resolve(".building").exists() && dir.resolve("seg_0/meta.bin").isFile) { "Index not ready" }
    val index = SegmentedIndex(dir)
    index.load()
    val output = work.resolve("features.tsv").toPath()
    val tmp = Files.createTempFile(work.toPath(), "features-", ".tmp")
    var count = 0
    var labeled = 0
    try {
        DiskDocumentStore(dir.resolve("documents.bin")).use { store ->
            store.openForRead()
            require(store.size() == index.documentCount()) { "Index and document store differ" }
            tmp.toFile().bufferedWriter().use { writer ->
                var columns = emptyList<String>()
                for ((qid, group) in groups) {
                    val candidates = rows(work.resolve("top/$qid.tsv"),
                        "qid\trank\tdocid\tbm25\tproximity\tl1_score\tquery")
                    require(candidates.size == topK) { "Expected $topK candidates for $qid" }
                    val tokens = Tokenizer.tokenize(group.query)
                    val hybrid = tokens.distinct().size > 1
                    val extractor = FeatureExtractor(tokens, index::inverseDocumentFrequency)
                    val seen = mutableSetOf<Int>()
                    var previous = Double.POSITIVE_INFINITY
                    for ((i, row) in candidates.withIndex()) {
                        val rank = i + 1
                        val id = row[2].toInt()
                        require(row[0] == qid && row[6] == group.query && row[1].toInt() == rank && seen.add(id)) {
                            "Invalid candidate $qid/$id at rank $rank"
                        }
                        val raw = row[3].toDouble()
                        val norm = raw / (raw + 1)
                        val proximity = row[4].toDouble()
                        val score = row[5].toDouble()
                        val expected = if (hybrid) SegmentedIndex.BM25_WEIGHT * norm +
                            SegmentedIndex.PROXIMITY_WEIGHT * proximity else norm
                        require(raw >= 0 && proximity in 0.0..1.0 && score <= previous && abs(score - expected) < 1e-9) {
                            "Invalid L1 scores $qid/$id"
                        }
                        previous = score
                        val hit = RankedDocument(id, raw, norm, proximity, score, hybrid)
                        val doc = requireNotNull(store.get(id)) { "Missing document $id" }
                        val values = extractor.extract(hit, rank, doc)
                        if (count == 0) {
                            columns = values.keys.toList()
                            writer.write("qid\tdocid\tsplit\trelevance\t${columns.joinToString("\t")}\n")
                        }
                        check(values.size == 16 && values.keys.toList() == columns && values.values.all { it.isFinite() })
                        val grade = group.grades[id]
                        if (grade != null) labeled++
                        writer.write("$qid\t$id\t${group.split}\t${grade ?: ""}\t${values.values.joinToString("\t")}\n")
                        count++
                    }
                    require(seen.containsAll(group.grades.keys)) { "Judgment outside top $topK: $qid" }
                    println("$qid: $count/${groups.size * topK} candidates, $labeled labeled")
                }
            }
        }
        Files.move(tmp, output, ATOMIC_MOVE, REPLACE_EXISTING)
        println("Saved $output ($count rows, $labeled labeled)")
    } finally {
        Files.deleteIfExists(tmp)
    }
}
