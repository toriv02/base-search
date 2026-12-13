package search.ui

import search.indexlogic.DiskDocumentStore
import search.indexlogic.SearchableIndex
import search.query.QueryParser
import search.query.QueryEvaluator
import java.awt.*
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.net.URI
import javax.swing.*
import javax.swing.border.EmptyBorder

class SearchUI(
    private val index: SearchableIndex,
    private val store: DiskDocumentStore
) {
    private val queryField = JTextField("")
    private val searchButton = JButton("Найти")

    private val btnPrev = JButton("<< Назад")
    private val btnNext = JButton("Вперед >>")
    private val pageLabel = JLabel("Стр. 0 из 0")

    private val resultsPanel = JPanel()

    private var allHits: List<search.indexlogic.RankedDocument> = emptyList()
    private var currentPage = 0
    private val pageSize = 20

    fun show() {
        val frame = JFrame("Поиск, всего ${index.documentCount()} документов")
        frame.defaultCloseOperation = JFrame.EXIT_ON_CLOSE
        frame.layout = BorderLayout(8, 8)

        val top = JPanel(FlowLayout(FlowLayout.LEFT, 8, 8))
        queryField.preferredSize = Dimension(560, 28)
        top.add(JLabel("Запрос:"))
        top.add(queryField)
        top.add(searchButton)
        frame.add(top, BorderLayout.NORTH)

        resultsPanel.layout = BoxLayout(resultsPanel, BoxLayout.Y_AXIS)
        resultsPanel.background = Color.WHITE

        val scrollPane = JScrollPane(resultsPanel)
        scrollPane.verticalScrollBar.unitIncrement = 16
        scrollPane.horizontalScrollBarPolicy = JScrollPane.HORIZONTAL_SCROLLBAR_NEVER
        frame.add(scrollPane, BorderLayout.CENTER)

        val bottom = JPanel(BorderLayout())
        val paginationPanel = JPanel(FlowLayout(FlowLayout.CENTER, 10, 5))
        btnPrev.isEnabled = false
        btnNext.isEnabled = false
        paginationPanel.add(btnPrev)
        paginationPanel.add(pageLabel)
        paginationPanel.add(btnNext)
        bottom.add(paginationPanel, BorderLayout.CENTER)
        frame.add(bottom, BorderLayout.SOUTH)

        searchButton.addActionListener { runQuery() }
        queryField.addActionListener { runQuery() }

        btnPrev.addActionListener {
            if (currentPage > 0) { currentPage--; renderPage() }
        }
        btnNext.addActionListener {
            val totalPages = getTotalPages()
            if (currentPage < totalPages - 1) { currentPage++; renderPage() }
        }

        frame.setSize(1000, 700)
        frame.setLocationRelativeTo(null)
        frame.isVisible = true
    }

    private fun runQuery() {
        val raw = queryField.text.trim()
        if (raw.isEmpty()) {
            showMessage("нет термов")
            allHits = emptyList()
            updatePaginationUI()
            return
        }
        try {
            val ast = QueryParser(raw).parse()
            allHits = index.searchRankedDetailed(ast, 100)
            currentPage = 0
            renderPage()
        } catch (e: Exception) {
            allHits = emptyList()
            updatePaginationUI()
            showMessage("Ошибка разбора запроса: ${e.message}\n")
        }
    }

    private fun getTotalPages(): Int = if (allHits.isEmpty()) 1 else (allHits.size + pageSize - 1) / pageSize

    private fun renderPage() {
        resultsPanel.removeAll()
        val totalPages = getTotalPages()
        val start = currentPage * pageSize
        val end = minOf(start + pageSize, allHits.size)

        if (allHits.isEmpty()) {
            val lbl = JLabel("Ничего не найдено.")
            lbl.border = EmptyBorder(20, 20, 20, 20)
            resultsPanel.add(lbl)
            resultsPanel.add(Box.createVerticalGlue())
        } else {
            for (i in start until end) {
                val hit = allHits[i]
                val id = hit.docId
                val d = store.get(id)
                if (d != null) {
                    resultsPanel.add(createResultCard(hit, d))
                    resultsPanel.add(Box.createVerticalStrut(5))
                    resultsPanel.add(JSeparator())
                    resultsPanel.add(Box.createVerticalStrut(5))
                }
            }
            resultsPanel.add(Box.createVerticalGlue())
        }

        resultsPanel.revalidate()
        resultsPanel.repaint()
        updatePaginationUI()
    }

    private fun updatePaginationUI() {
        val totalPages = getTotalPages()
        pageLabel.text = "Страница ${currentPage + 1} из $totalPages (Всего найдено: ${allHits.size})"
        btnPrev.isEnabled = currentPage > 0
        btnNext.isEnabled = currentPage < totalPages - 1
        SwingUtilities.invokeLater {
            val parent = resultsPanel.parent
            if (parent is JViewport) parent.viewPosition = Point(0, 0)
        }
    }

    private fun createResultCard(hit: search.indexlogic.RankedDocument, d: DiskDocumentStore.Doc): JPanel {
        val id = hit.docId
        val card = JPanel()
        card.layout = BoxLayout(card, BoxLayout.Y_AXIS)
        card.background = Color.WHITE
        card.border = EmptyBorder(10, 10, 10, 10)

        val safeTitle = "[${d.lang}] ${d.title.ifBlank { "(без названия)" }} (#$id)"

        val titleArea = JTextArea(safeTitle)
        titleArea.isEditable = false
        titleArea.lineWrap = true
        titleArea.wrapStyleWord = true
        titleArea.background = Color.WHITE
        titleArea.font = Font("SansSerif", Font.BOLD, 14)
        titleArea.border = null
        titleArea.alignmentX = Component.LEFT_ALIGNMENT
        card.add(titleArea)

        val scoreDetails = if (!hit.hybridApplied) {
            "<html><div style='font-family: monospace; font-size: 12px; color: #444444;'>" +
                    "Итоговый балл: <b>%.4f</b><br>".format(hit.finalScore) +
                    "BM25 (нормализованный): %.4f<br>".format(hit.bm25Normalized) +
                    "BM25 (сырой): %.4f<br>".format(hit.bm25Raw) +
                    "Proximity: не применяется (однотермовый запрос)" +
                    "</div></html>"
        } else {
            "<html><div style='font-family: monospace; font-size: 12px; color: #444444;'>" +
                    "Итоговый балл: <b>%.4f</b><br>".format(hit.finalScore) +
                    "BM25 (нормализованный): %.4f<br>".format(hit.bm25Normalized) +
                    "BM25 (сырой): %.4f<br>".format(hit.bm25Raw) +
                    "Proximity: %.4f<br>".format(hit.proximity) +
                    "<b>Формула:</b> 0.3 × %.4f + 0.7 × %.4f = %.4f".format(
                        hit.bm25Normalized, hit.proximity, hit.finalScore
                    ) +
                    "</div></html>"
        }
        val scoreLabel = JLabel(scoreDetails)
        scoreLabel.border = EmptyBorder(2, 0, 5, 0)
        scoreLabel.alignmentX = Component.LEFT_ALIGNMENT
        card.add(scoreLabel)

        if (d.externalId.isNotBlank()) {
            val url = "https://${d.lang}.wikipedia.org/?curid=${d.externalId}"
            val linkLabel = JLabel("<html><a href=''>$url</a></html>")
            linkLabel.cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            linkLabel.border = EmptyBorder(2, 0, 5, 0)
            linkLabel.alignmentX = Component.LEFT_ALIGNMENT
            linkLabel.addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent?) {
                    try { Desktop.getDesktop().browse(URI(url)) } catch (ex: Exception) {}
                }
            })
            card.add(linkLabel)
        }

        val snippetArea = JTextArea(d.snippet)
        snippetArea.isEditable = false
        snippetArea.lineWrap = true
        snippetArea.wrapStyleWord = true
        snippetArea.background = Color.WHITE
        snippetArea.border = EmptyBorder(5, 0, 10, 0)
        snippetArea.font = Font("SansSerif", Font.PLAIN, 14)
        snippetArea.alignmentX = Component.LEFT_ALIGNMENT
        card.add(snippetArea)

        val buttonPanel = JPanel(FlowLayout(FlowLayout.LEFT, 0, 0))
        buttonPanel.background = Color.WHITE
        buttonPanel.alignmentX = Component.LEFT_ALIGNMENT
        val readButton = JButton("Читать полностью")
        readButton.cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        readButton.addActionListener { showFullTextWindow(d) }
        buttonPanel.add(readButton)
        card.add(buttonPanel)

        return card
    }

    private fun showFullTextWindow(doc: DiskDocumentStore.Doc) {
        val dialog = JDialog()
        dialog.title = "[${doc.lang}] ${doc.title}"
        dialog.setSize(900, 700)
        dialog.setLocationRelativeTo(null)
        dialog.layout = BorderLayout()
        val textArea = JTextArea(doc.fullText)
        textArea.isEditable = false
        textArea.lineWrap = true
        textArea.wrapStyleWord = true
        textArea.caretPosition = 0
        textArea.font = Font("SansSerif", Font.PLAIN, 15)
        textArea.margin = Insets(15, 15, 15, 15)
        dialog.add(JScrollPane(textArea), BorderLayout.CENTER)
        dialog.isVisible = true
    }

    private fun showMessage(msg: String) {
        resultsPanel.removeAll()
        val lbl = JLabel("<html><body style='width: 600px;'>$msg</body></html>")
        lbl.border = EmptyBorder(20, 20, 20, 20)
        resultsPanel.add(lbl)
        resultsPanel.add(Box.createVerticalGlue())
        resultsPanel.revalidate()
        resultsPanel.repaint()
    }
}