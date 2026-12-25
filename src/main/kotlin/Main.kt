package search

import search.importer.MultiWikiImporter
import search.indexlogic.DiskDocumentStore
import search.indexlogic.SegmentedIndex
import search.ui.SearchUI
import search.ranking.SearchEngine
import search.ranking.YetiRank
import java.io.File
import javax.swing.SwingUtilities

fun main(args: Array<String>) {
    if (args.firstOrNull() == "export-relevance") {
        search.evaluation.RelevanceExport.run()
        return
    }
    val dataRoot = File(
        System.getProperty("finewiki.data")
            ?: System.getenv("FINEWIKI_DATA")
            ?: "data/finewiki_data/data"
    )
    val indexDir = File("index")
    val buildingFlag = File(indexDir, ".building")

    if (buildingFlag.exists()) {
        println("Обнаружена незавершённая сборка, очищаю $indexDir")
        indexDir.deleteRecursively()
    }

    val ready = File(indexDir, "seg_0").isDirectory &&
            File(indexDir, "documents.bin").exists() &&
            File(indexDir, "documents.bin.idx").exists()

    val maxHeapMb = Runtime.getRuntime().maxMemory() / (1024 * 1024)
    println("Доступно heap: $maxHeapMb MB")

    val index = SegmentedIndex(indexDir, maxDocsPerSegment = 250_000)
    val store = DiskDocumentStore(File(indexDir, "documents.bin"))

    if (ready) {
        println("Загружаю индекс из ${indexDir.absolutePath} ...")
        index.load()
        store.openForRead()

        println("Готово: ${index.documentCount()} документов")
    } else {
        require(dataRoot.isDirectory) {
            "Нет директории с данными: ${dataRoot.absolutePath}"
        }
        println("Строю индекс из ${dataRoot.absolutePath} ...")

        indexDir.mkdirs()
        buildingFlag.createNewFile()

        store.openForWrite()

        MultiWikiImporter.import(dataRoot, index, store)

        index.flush()
        index.printCompressionReport()
        store.closeForWrite()
        store.openForRead()

        buildingFlag.delete()

        println("Сборка завершена: ${index.documentCount()} документов")
    }

    if (args.firstOrNull() == "evaluate-l1") {
        store.use { search.evaluation.EvaluationRunner.run(index, it) }
        return
    }
    val model = try {
        YetiRank.load()
    } catch (e: Exception) {
        System.err.println("Доступен только L1: ${e.message}")
        null
    }
    val engine = SearchEngine(index, store, model)
    SwingUtilities.invokeLater { SearchUI(engine, index.documentCount(), model != null).show() }
}
