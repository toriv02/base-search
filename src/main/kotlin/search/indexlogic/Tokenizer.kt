package search.indexlogic

object Tokenizer {
    inline fun forEachToken(text: String, crossinline action: (term: String, position: Int) -> Unit) {
        if (text.isEmpty()) return
        val sb = StringBuilder(32)
        var pos = 0
        for (i in 0 until text.length) {
            val ch = text[i]
            if (Character.isLetterOrDigit(ch)) {
                sb.append(Character.toLowerCase(ch))
            } else if (sb.isNotEmpty()) {
                action(sb.toString(), pos++)
                sb.setLength(0)
            }
        }
        if (sb.isNotEmpty()) {
            action(sb.toString(), pos)
        }
    }

    fun tokenize(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        val out = ArrayList<String>()
        forEachToken(text) { term, _ -> out.add(term) }
        return out
    }
}