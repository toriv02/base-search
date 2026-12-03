package search.indexlogic

data class Posting(
    val docId: Int,
    val tf: Int,
    val positions: IntArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Posting) return false
        return docId == other.docId && tf == other.tf && positions.contentEquals(other.positions)
    }
    override fun hashCode(): Int {
        var result = docId
        result = 31 * result + tf
        result = 31 * result + positions.contentHashCode()
        return result
    }
}