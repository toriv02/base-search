package search.importer

import search.indexlogic.DiskDocumentStore
import search.indexlogic.SegmentedIndex
import java.io.File
import java.sql.Connection
import java.sql.DriverManager

object MultiWikiImporter {

    fun import(rootDir: File, index: SegmentedIndex, store: DiskDocumentStore) {
        val wikiDirs = if (rootDir.name.endsWith("wiki")) {
            listOf(rootDir)
        } else {
            listOf("ruwiki", "enwiki", "dewiki")
                .map { File(rootDir, it) }
                .filter { it.isDirectory }
        }

        require(wikiDirs.isNotEmpty()) {
            "Не найдено ни одной из директорий ruwiki/enwiki/dewiki в ${rootDir.absolutePath}"
        }

        Class.forName("org.duckdb.DuckDBDriver")
        val url = "jdbc:duckdb:;memory_limit=1GB;threads=2"

        DriverManager.getConnection(url).use { conn ->
            for (wikiDir in wikiDirs) {
                val lang = wikiDir.name.removeSuffix("wiki")
                println("=== Импорт ${wikiDir.name} (lang=$lang) ===")
                importOne(conn, wikiDir, lang, index, store)
            }
        }
    }

    private fun importOne(
        conn: Connection,
        dir: File,
        lang: String,
        index: SegmentedIndex,
        store: DiskDocumentStore
    ) {
        val parquetFiles = dir.listFiles { f -> f.isFile && f.extension.equals("parquet", ignoreCase = true) }
            ?.sortedBy { it.name }
            .orEmpty()

        require(parquetFiles.isNotEmpty()) {
            "Нет .parquet файлов в ${dir.absolutePath}"
        }

        var totalImported = 0
        for (file in parquetFiles) {
            val path = file.absolutePath.replace("\\", "/").replace("'", "''")
            val sql = "SELECT id, title, text FROM read_parquet('$path')"
            var fileRows = 0

            conn.createStatement().use { st ->
                st.executeQuery(sql).use { rs ->
                    while (rs.next()) {
                        val extId = rs.getString(1) ?: ""
                        val title = rs.getString(2) ?: ""
                        val body = rs.getString(3) ?: ""

                        val docId = if (title.isEmpty()) {
                            index.addDocument(body)
                        } else {
                            index.addDocument("$title\n$body")
                        }

                        store.append(
                            docId,
                            DiskDocumentStore.Doc(
                                externalId = extId,
                                title = title,
                                snippet = buildSnippet(body),
                                fullText = body,
                                lang = lang
                            )
                        )

                        fileRows++
                        totalImported++
                        if (totalImported % 50_000 == 0) {
                            println("  $totalImported документов в ${dir.name} (глобальный docId=$docId)")
                        }
                    }
                }
            }
            println("  файл ${file.name}: +$fileRows строк (итого $totalImported)")
        }
        println("  Готово: $totalImported документов в ${dir.name}")
    }

    private fun buildSnippet(body: String, maxLen: Int = 300): String {
        val limit = minOf(body.length, maxLen)
        val sb = StringBuilder(limit)
        for (i in 0 until limit) {
            val c = body[i]
            sb.append(if (c == '\n' || c == '\r') ' ' else c)
        }
        return sb.toString()
    }
}