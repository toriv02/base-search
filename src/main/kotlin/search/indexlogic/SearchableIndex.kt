package search.indexlogic

import search.query.Query

interface SearchableIndex {
    fun addDocument(text: String): Int
    fun flush()
    fun documentCount(): Int
    fun postingList(term: String): IntArray
    fun universe(): IntArray
    fun searchPhrase(terms: List<String>): Set<Int>
    fun searchRanked(query: Query, topK: Int): List<Pair<Int, Double>>
    fun searchRankedDetailed(query: Query, topK: Int, useProximity: Boolean = true): List<RankedDocument>
}