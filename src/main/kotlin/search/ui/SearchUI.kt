package search.ui

import search.indexlogic.DiskDocumentStore
import search.ranking.SearchEngine
import search.ranking.SearchHit
import search.ranking.SearchResult
import java.awt.*
import java.net.URI
import javax.swing.*
import javax.swing.border.EmptyBorder

class SearchUI(
    private val engine: SearchEngine,
    private val documentCount: Int,
    private val hasModel: Boolean
) {
    private val frame = JFrame("Поиск по Wikipedia · $documentCount документов")
    private val input = JTextField()
    private val search = JButton("Найти")
    private val useL2 = JCheckBox("L2 · YetiRank", hasModel).apply { isEnabled = hasModel }
    private val status = JLabel(if (hasModel) "Поиск по любому слову. Для точной фразы используйте кавычки."
                                else "Модель недоступна. Поиск L1.")
    private val cards = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS) }
    private val scroll = JScrollPane(cards)
    private val prev = JButton("Назад")
    private val next = JButton("Вперёд")
    private val page = JLabel()
    private var hits = emptyList<SearchHit>()
    private var start = 0
    private val size = 20
    private var cached: SearchResult? = null
    private var lastQuery = ""

    fun show() {
        frame.defaultCloseOperation = JFrame.EXIT_ON_CLOSE
        val controls = JPanel(BorderLayout(8, 0)).apply {
            add(input, BorderLayout.CENTER)
            add(JPanel(FlowLayout(FlowLayout.RIGHT, 5, 0)).apply {
                add(useL2)
                add(search)
            }, BorderLayout.EAST)
        }
        frame.add(JPanel(BorderLayout(0, 9)).apply {
            border = EmptyBorder(14, 16, 10, 16)
            add(controls, BorderLayout.NORTH)
            add(status, BorderLayout.SOUTH)
        }, BorderLayout.NORTH)
        scroll.verticalScrollBar.unitIncrement = 24
        scroll.horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
        frame.add(scroll)
        frame.add(JPanel().apply { add(prev); add(page); add(next) }, BorderLayout.SOUTH)
        prev.addActionListener { start -= size; render() }
        next.addActionListener { start += size; render() }
        input.addActionListener { runQuery() }
        search.addActionListener { runQuery() }
        useL2.addActionListener {
            if (lastQuery.isNotEmpty()) {
                val saved = cached
                if (saved?.hits?.firstOrNull()?.score != null) display(saved)
                else if (lastQuery == input.text.trim()) runQuery()
                else clearResults()
            }
        }
        clearResults()
        frame.minimumSize = Dimension(760, 480)
        frame.setSize(1000, 740)
        frame.setLocationRelativeTo(null)
        frame.isVisible = true
        input.requestFocusInWindow()
    }

    private fun clearResults() {
        lastQuery = ""
        cached = null
        hits = emptyList()
        start = 0
        render()
    }

    private fun runQuery() {
        if (!search.isEnabled) return
        val text = input.text.trim()
        val rerank = useL2.isSelected
        clearResults()
        if (text.isEmpty()) {
            status.text = "Введите запрос"
            return
        }
        status.text = "Поиск…"
        input.isEnabled = false
        search.isEnabled = false
        useL2.isEnabled = false
        object : SwingWorker<SearchResult, Unit>() {
            override fun doInBackground() = engine.search(text, rerank)
            override fun done() {
                try {
                    val result = get()
                    cached = result
                    lastQuery = text
                    display(result)
                } catch (e: Exception) {
                    status.text = "Ошибка поиска: " + (e.cause?.message ?: e.message)
                } finally {
                    input.isEnabled = true
                    search.isEnabled = true
                    useL2.isEnabled = hasModel
                    input.requestFocusInWindow()
                }
            }
        }.execute()
    }

    private fun display(result: SearchResult) {
        val active = useL2.isSelected && result.hits.firstOrNull()?.score != null
        hits = if (active) result.hits else result.hits.sortedBy { it.rank }
        val mode = if (active) "L1 + L2" else "L1"
        val second = if (active) result.l2Ms else 0.0
        status.text = if (hits.isEmpty()) "Ничего не найдено" else
            "%s   ·   L1 %.1f мс   ·   чтение %.1f мс   ·   L2 %.1f мс   ·   всего %.1f мс".format(
                mode, result.l1Ms, result.readMs, second, result.l1Ms + result.readMs + second
            ) + (result.message?.let { "   ·   $it" } ?: "")
        start = 0
        render()
    }

    private fun render() {
        cards.removeAll()
        val end = minOf(start + size, hits.size)
        for (i in start until end) {
            cards.add(card(hits[i], i + 1))
            cards.add(Box.createVerticalStrut(7))
        }
        prev.isEnabled = start > 0
        next.isEnabled = end < hits.size
        page.text = if (hits.isEmpty()) "—" else "${start + 1}–$end из ${hits.size}"
        cards.revalidate()
        cards.repaint()
        SwingUtilities.invokeLater { scroll.viewport.viewPosition = Point(0, 0) }
    }

    private fun area(value: String) = JTextArea(value).apply {
        isEditable = false
        lineWrap = true
        wrapStyleWord = true
        background = Color.WHITE
        border = null
        columns = 48
    }

    private fun card(item: SearchHit, position: Int): JPanel {
        val doc = item.doc
        val hit = item.l1
        val active = useL2.isSelected && item.score != null
        val heading = if (active) "L1 #${item.rank} → L2 #$position   ·   YetiRank %.5f".format(item.score)
                      else "L1 #$position"
        val proximity = if (hit.hybridApplied) "%.4f".format(hit.proximity) else "—"
        val details = "L1 %.4f   ·   BM25 %.4f   ·   BM25 норм. %.4f   ·   Proximity $proximity".format(
            hit.finalScore, hit.bm25Raw, hit.bm25Normalized)
        val header = JPanel(GridLayout(0,1,0,3)).apply {
            background = Color.WHITE
            add(area("[${doc.lang}] ${doc.title}  (#${hit.docId})").apply {
                font = Font("SansSerif",Font.BOLD,16)
            })
            add(JLabel(heading).apply { foreground = Color(0, 105, 98) })
            add(JLabel(details))
        }
        val buttons = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
            background = Color.WHITE
            add(JButton("Читать полностью").apply { addActionListener { read(doc) } })
            if (active) add(JButton("16 признаков").apply { addActionListener { features(item) } })
            if (doc.externalId.isNotBlank()) add(JButton("Wikipedia ↗").apply {
                addActionListener {
                    try {
                        Desktop.getDesktop().browse(URI("https://${doc.lang}.wikipedia.org/?curid=${doc.externalId}"))
                    } catch (e: Exception) {
                        JOptionPane.showMessageDialog(frame, e.message)
                    }
                }
            })
        }
        return JPanel(BorderLayout(0,8)).apply {
            background = Color.WHITE
            border = EmptyBorder(12,16,12,16)
            add(header,BorderLayout.NORTH)
            add(area(doc.snippet).apply { rows = 4 })
            add(buttons,BorderLayout.SOUTH)
        }
    }

    private fun features(item: SearchHit) {
        val values = item.features.map { (key,v) -> arrayOf(key,"%.6f".format(v)) }.toTypedArray()
        val table = JTable(values, arrayOf("Признак","Значение")).apply {
            setDefaultEditor(Any::class.java, null)
            rowHeight = 22
            preferredScrollableViewportSize = Dimension(440, rowHeight * values.size)
        }
        JOptionPane.showMessageDialog(frame,JScrollPane(table),"Признаки · #${item.l1.docId}",JOptionPane.PLAIN_MESSAGE)
    }

    private fun read(doc: DiskDocumentStore.Doc) {
        val text = area(doc.fullText).apply {
            font = Font("SansSerif", Font.PLAIN, 15)
            margin = Insets(15,15,15,15)
            caretPosition = 0
        }
        JDialog(frame,doc.title).apply {
            defaultCloseOperation = WindowConstants.DISPOSE_ON_CLOSE
            add(JScrollPane(text))
            setSize(900,700)
            setLocationRelativeTo(frame)
            isVisible = true
        }
    }
}
