package search.ranking

import search.indexlogic.*
import java.nio.file.Files
import kotlin.test.*

class FeatureExportTest {
    @Test fun exportAndRejectStaleLabels() {
        val root = Files.createTempDirectory("l2-export-test").toFile()
        try {
            val dir = root.resolve("index")
            val index = SegmentedIndex(dir)
            DiskDocumentStore(dir.resolve("documents.bin")).use { store ->
                store.openForWrite()
                for (body in listOf("поле поле", "поле")) {
                    val id = index.addDocument(body)
                    store.append(id, DiskDocumentStore.Doc("$id", "", "", body, "ru"))
                }
                index.flush()
            }
            val work = root.resolve("work")
            work.resolve("top").mkdirs()
            root.resolve("queries.tsv").writeText("qid\tsplit\ttopic\tquery\nl2_001\ttrain\tx\tполе\n")
            val grades = work.resolve("qrels.tsv")
            grades.writeText("qid\tdocid\trelevance\tsplit\nl2_001\t0\t0\ttrain\n")
            work.resolve("top/l2_001.tsv").writeText(
                "qid\trank\tdocid\tbm25\tproximity\tl1_score\tquery\n" +
                "l2_001\t1\t1\t3\t0\t0.75\tполе\nl2_001\t2\t0\t1\t0\t0.5\tполе\n")
            exportFeatures(root, dir, 2, 1)
            val file = work.resolve("features.tsv")
            val lines = file.readLines()
            assertEquals(3, lines.size)
            val names = lines[0].split('\t')
            assertEquals(20, names.size)
            assertEquals("", lines[1].split('\t')[3])
            val row = names.zip(lines[2].split('\t')).toMap()
            assertEquals("0", row["relevance"])
            assertEquals("2.0", row["l1_rank"])
            assertEquals("2.0", row["tf_sum"])
            grades.writeText(grades.readText().replace("\t0\t0\t", "\t99\t0\t"))
            assertFailsWith<IllegalArgumentException> { exportFeatures(root, dir, 2, 1) }
            assertEquals(lines, file.readLines())
        } finally {
            root.deleteRecursively()
        }
    }
}
