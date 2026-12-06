package search.indexlogic

import search.query.Query
import java.io.*
import kotlin.math.ln
import kotlin.math.abs

private data class TermKey(val h1: Long, val h2: Long)

data class RankedDocument(
    val docId: Int,
    val bm25Raw: Double,
    val bm25Normalized: Double,
    val proximity: Double,
    val finalScore: Double,
    val hybridApplied: Boolean
)

/** Compression statistics for postings only; baseline assumes 4 bytes per Int. */
data class CompressionReport(
    val uncompressedBytes: Long,
    val compressedBytes: Long,
    val segmentCount: Int
) {
    // Keep the value signed: for unusually large integers VB can be larger than raw Ints.
    // A negative value means compression introduced overhead instead of saving space.
    val savedBytes: Long get() = uncompressedBytes - compressedBytes
    val savedPercent: Double
        get() = if (uncompressedBytes == 0L) 0.0 else savedBytes * 100.0 / uncompressedBytes
    val compressionRatioPercent: Double
        get() = if (uncompressedBytes == 0L) 0.0 else compressedBytes * 100.0 / uncompressedBytes
}

class SegmentedIndex(
    private val dir: File,
    private val maxDocsPerSegment: Int = 250_000
) : SearchableIndex {

    companion object {
        // Standard BM25 defaults (Robertson/Sparck Jones): moderate TF saturation,
        // and 75% normalization by document length.
        const val K1 = 1.2
        const val B = 0.75
        // BM25 is mapped to [0,1] before mixing with proximity (also [0,1]).
        const val BM25_WEIGHT = 0.8
        const val PROXIMITY_WEIGHT = 0.2
    }

    private class TermBuffer {
        val docIds = IntArrayList(4)
        val tfs = IntArrayList(4)
        val positions = IntArrayList(4)
        private var lastDocId = -1
        private var currentTf = 0

        fun addPosition(docId: Int, pos: Int) {
            if (docId != lastDocId) {
                if (lastDocId >= 0) tfs.add(currentTf)
                docIds.add(docId)
                currentTf = 0
                lastDocId = docId
            }
            positions.add(pos)
            currentTf++
        }

        fun commit() {
            if (lastDocId >= 0 && tfs.size < docIds.size) tfs.add(currentTf)
        }
    }

    private class Segment(
        val id: Int,
        val docOffset: Int,
        val postingsFile: File,
        val hashes: LongArray,
        val hashes2: LongArray,
        val offsets: LongArray,
        val docFreqs: IntArray,
        val docCount: Int,
        val totalTokens: Long,
        val docLengths: IntArray
    ) {
        fun findHash(hash: Long, hash2: Long): Int {
            var lo = 0
            var hi = hashes.size - 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val firstComparison = java.lang.Long.compare(hashes[mid], hash)
                val secondComparison = if (firstComparison == 0)
                    java.lang.Long.compare(hashes2[mid], hash2) else firstComparison
                when {
                    secondComparison < 0 -> lo = mid + 1
                    secondComparison > 0 -> hi = mid - 1
                    else -> return mid
                }
            }
            return -1
        }
    }

    private var buf = HashMap<TermKey, TermBuffer>(65_536)
    private var bufDocLengths = IntArrayList(minOf(maxDocsPerSegment, 65_536))
    private var bufTotalTokens = 0L
    private var bufNextDocId = 0
    private var segId = 0

    private val segments = ArrayList<Segment>()
    private var nextDocId = 0

    // Accumulated during this indexing run; counters measure postings.bin only.
    private var totalUncompressedPostingsBytes = 0L
    private var totalCompressedPostingsBytes = 0L
    private var compressionSegments = 0

    init { dir.mkdirs() }

    override fun addDocument(text: String): Int {
        val docId = bufNextDocId++
        var tokenCount = 0

        Tokenizer.forEachToken(text) { term, pos ->
            tokenCount++
            val key = TermKey(Hash128.h1(term), Hash128.h2(term))
            var tb = buf[key]
            if (tb == null) {
                tb = TermBuffer()
                buf[key] = tb
            }
            tb.addPosition(docId, pos)
        }

        bufDocLengths.add(tokenCount)
        bufTotalTokens += tokenCount

        val globalId = nextDocId + docId
        // Segment size is controlled strictly by document count. A token-based
        // threshold caused segments to flush much earlier for long Wikipedia pages.
        if (bufDocLengths.size >= maxDocsPerSegment) {
            println("  [auto-flush] буфер достиг $maxDocsPerSegment документов, пишем сегмент...")
            flush()
        }
        return globalId
    }

    override fun flush() {
        if (buf.isEmpty() && bufDocLengths.size == 0) return

        val currentDocCount = bufDocLengths.size
        val currentTotalTokens = bufTotalTokens
        val currentDocLengths = bufDocLengths.toArray()

        val segDir = File(dir, "seg_$segId")
        if (segDir.exists()) segDir.deleteRecursively()
        segDir.mkdirs()

        val numTerms = buf.size
        val sortedKeys = buf.keys.sortedWith(compareBy<TermKey> { it.h1 }.thenBy { it.h2 })
        val sortedHashes = LongArray(numTerms) { sortedKeys[it].h1 }
        val sortedHashes2 = LongArray(numTerms) { sortedKeys[it].h2 }

        val offsets = LongArray(numTerms)
        val docFreqs = IntArray(numTerms)
        val postingsFile = File(segDir, "postings.bin")
        val dictFile = File(segDir, "dict.bin")
        var uncompressedPostingsBytes = 0L
        var compressedPostingsBytes: Long

        DataOutputStream(BufferedOutputStream(FileOutputStream(dictFile), 1 shl 16)).use { dictOut ->
            dictOut.writeInt(numTerms)
            FileOutputStream(postingsFile).use { fos ->
                CountingOutputStream(BufferedOutputStream(fos, 1 shl 17)).use { bos ->
                    fun writePostingInt(value: Int) {
                        // Raw Int representation: 4 bytes per value.
                        uncompressedPostingsBytes += Int.SIZE_BYTES.toLong()
                        VbCodec.writeInt(bos, value)
                    }

                    for (ti in 0 until numTerms) {
                        val key = sortedKeys[ti]
                        val h1 = key.h1
                        val tb = buf.remove(key)!!
                        tb.commit()

                        val off = bos.count
                        val df = tb.docIds.size
                        offsets[ti] = off
                        docFreqs[ti] = df

                        dictOut.writeLong(h1)
                        dictOut.writeLong(key.h2)
                        dictOut.writeLong(off)
                        dictOut.writeInt(df)

                        var prevDocId = 0
                        var posOffset = 0
                        for (pi in 0 until df) {
                            val docId = tb.docIds[pi]
                            val tf = tb.tfs[pi]
                            writePostingInt(docId - prevDocId); prevDocId = docId
                            writePostingInt(tf)
                            writePostingInt(tf)
                            var prevPos = 0
                            for (j in 0 until tf) {
                                val pos = tb.positions[posOffset + j]
                                writePostingInt(pos - prevPos)
                                prevPos = pos
                            }
                            posOffset += tf
                        }
                    }
                    bos.flush()
                }
            }
        }

        // File length is the authoritative physical size on disk. It should match
        // the byte counter; use it in the report so the result reflects the file.
        compressedPostingsBytes = postingsFile.length()
        totalUncompressedPostingsBytes += uncompressedPostingsBytes
        totalCompressedPostingsBytes += compressedPostingsBytes
        compressionSegments++
        val segmentSavedBytes = uncompressedPostingsBytes - compressedPostingsBytes
        val segmentSavedPercent = if (uncompressedPostingsBytes == 0L) 0.0
        else segmentSavedBytes * 100.0 / uncompressedPostingsBytes
        val segmentResult = if (segmentSavedBytes >= 0L) "saved" else "overhead"
        println(
            "  compression seg_$segId (postings.bin): " +
                    "raw=${formatBytes(uncompressedPostingsBytes)}, " +
                    "compressed=${formatBytes(compressedPostingsBytes)}, " +
                    "$segmentResult=${formatBytes(kotlin.math.abs(segmentSavedBytes))} " +
                    "(${"%.2f".format(java.util.Locale.ROOT, segmentSavedPercent)}%)"
        )

        buf = HashMap(16_384)
        bufDocLengths = IntArrayList(0)
        bufTotalTokens = 0L
        bufNextDocId = 0

        DataOutputStream(BufferedOutputStream(FileOutputStream(File(segDir, "meta.bin")), 1 shl 16)).use { out ->
            out.writeInt(currentDocCount)
            out.writeLong(currentTotalTokens)
            for (len in currentDocLengths) out.writeInt(len)
        }

        segments.add(
            Segment(
                id = segId,
                docOffset = nextDocId,
                postingsFile = postingsFile,
                hashes = sortedHashes,
                hashes2 = sortedHashes2,
                offsets = offsets,
                docFreqs = docFreqs,
                docCount = currentDocCount,
                totalTokens = currentTotalTokens,
                docLengths = currentDocLengths
            )
        )
        nextDocId += currentDocCount
        println("  segment $segId: $currentDocCount docs, $numTerms terms")
        segId++
    }

    fun compressionReport(): CompressionReport = CompressionReport(
        uncompressedBytes = totalUncompressedPostingsBytes,
        compressedBytes = totalCompressedPostingsBytes,
        segmentCount = compressionSegments
    )

    /** Print total savings achieved by Variable Byte Encoding after index construction. */
    fun printCompressionReport() {
        val report = compressionReport()
        println()
        println("================ COMPRESSION REPORT ================")
        println("Measured data: postings.bin across all completed segments")
        println("Segments:                    ${report.segmentCount}")
        println("Baseline (4 bytes per Int):  ${formatBytes(report.uncompressedBytes)}")
        println("Actual compressed files:    ${formatBytes(report.compressedBytes)}")
        println("Compressed / baseline:      ${"%.2f".format(java.util.Locale.ROOT, report.compressionRatioPercent)}%")
        if (report.savedBytes >= 0L) {
            println("Space saved:                 ${formatBytes(report.savedBytes)}")
            println("Space saved:                 ${"%.2f".format(java.util.Locale.ROOT, report.savedPercent)}%")
        } else {
            println("Compression overhead:        ${formatBytes(-report.savedBytes)}")
            println("Size increase:               ${"%.2f".format(java.util.Locale.ROOT, -report.savedPercent)}%")
        }
        println("=====================================================")
        println("Note: this measures Delta + Variable Byte encoding of postings only.")
        println("dict.bin, meta.bin and documents.bin are not included.")
        println()
    }

    private fun formatBytes(bytes: Long): String {
        val mib = bytes / (1024.0 * 1024.0)
        val gib = bytes / (1024.0 * 1024.0 * 1024.0)
        return when {
            gib >= 1.0 -> "%.2f GiB".format(java.util.Locale.ROOT, gib)
            mib >= 1.0 -> "%.2f MiB".format(java.util.Locale.ROOT, mib)
            else -> "%.2f KiB".format(java.util.Locale.ROOT, bytes / 1024.0)
        }
    }

    fun load() {
        segments.clear()
        var id = 0
        var currentDocOffset = 0
        while (true) {
            val segDir = File(dir, "seg_$id")
            if (!segDir.isDirectory) break
            val metaFile = File(segDir, "meta.bin")
            if (!metaFile.exists()) { id++; continue }

            val docCount: Int
            val totalTokens: Long
            val docLengths: IntArray
            DataInputStream(BufferedInputStream(FileInputStream(metaFile))).use { inp ->
                docCount = inp.readInt()
                totalTokens = inp.readLong()
                docLengths = IntArray(docCount) { inp.readInt() }
            }

            val numTerms: Int
            val hashes: LongArray
            val hashes2: LongArray
            val offsets: LongArray
            val docFreqs: IntArray
            DataInputStream(BufferedInputStream(FileInputStream(File(segDir, "dict.bin")), 1 shl 16)).use { inp ->
                numTerms = inp.readInt()
                hashes = LongArray(numTerms)
                hashes2 = LongArray(numTerms)
                offsets = LongArray(numTerms)
                docFreqs = IntArray(numTerms)
                for (i in 0 until numTerms) {
                    hashes[i] = inp.readLong()
                    hashes2[i] = inp.readLong()
                    offsets[i] = inp.readLong()
                    docFreqs[i] = inp.readInt()
                }
            }

            segments.add(
                Segment(
                    id = id,
                    docOffset = currentDocOffset,
                    postingsFile = File(segDir, "postings.bin"),
                    hashes = hashes,
                    hashes2 = hashes2,
                    offsets = offsets,
                    docFreqs = docFreqs,
                    docCount = docCount,
                    totalTokens = totalTokens,
                    docLengths = docLengths
                )
            )
            println("  loaded segment $id: $docCount docs, $numTerms terms")
            currentDocOffset += docCount
            id++
        }
        nextDocId = currentDocOffset
        println("Loaded ${segments.size} segments, $nextDocId docs total")
    }

    private inline fun <T> withPostingsStream(seg: Segment, offset: Long, crossinline block: (InputStream) -> T): T {
        RandomAccessFile(seg.postingsFile, "r").use { raf ->
            raf.seek(offset)
            val fis = FileInputStream(raf.fd)
            return BufferedInputStream(fis, 8192).use(block)
        }
    }

    override fun documentCount(): Int = nextDocId + bufDocLengths.size
    override fun universe(): IntArray = IntArray(documentCount()) { it }

    private fun docFreq(term: String): Int {
        val hash = Hash128.h1(term)
        val hash2 = Hash128.h2(term)
        val key = TermKey(hash, hash2)
        var df = 0
        for (seg in segments) {
            val i = seg.findHash(hash, hash2)
            if (i >= 0) df += seg.docFreqs[i]
        }
        df += buf[key]?.docIds?.size ?: 0
        return df
    }

    override fun postingList(term: String): IntArray {
        val hash = Hash128.h1(term)
        val hash2 = Hash128.h2(term)
        val key = TermKey(hash, hash2)
        val out = IntArrayList(64)
        for (seg in segments) {
            val i = seg.findHash(hash, hash2)
            if (i < 0) continue
            val offset = seg.offsets[i]
            val df = seg.docFreqs[i]
            withPostingsStream(seg, offset) { input ->
                var prevDocId = 0
                repeat(df) {
                    prevDocId += VbCodec.readInt(input)
                    out.add(prevDocId + seg.docOffset)
                    VbCodec.readInt(input)
                    val plen = VbCodec.readInt(input)
                    repeat(plen) { VbCodec.readInt(input) }
                }
            }
        }
        buf[key]?.let { tb ->
            for (i in 0 until tb.docIds.size) out.add(tb.docIds[i] + nextDocId)
        }
        return out.toSortedArray()
    }

    override fun searchPhrase(terms: List<String>): Set<Int> {
        if (terms.isEmpty()) return emptySet()
        val byTerm = terms.map { term ->
            val hash = Hash128.h1(term)
            val hash2 = Hash128.h2(term)
            val key = TermKey(hash, hash2)
            val docs = HashMap<Int, IntArray>()
            for (seg in segments) {
                val i = seg.findHash(hash, hash2)
                if (i < 0) continue
                withPostingsStream(seg, seg.offsets[i]) { input ->
                    var prevDocId = 0
                    repeat(seg.docFreqs[i]) {
                        prevDocId += VbCodec.readInt(input)
                        val docId = prevDocId + seg.docOffset
                        VbCodec.readInt(input) // tf
                        val plen = VbCodec.readInt(input)
                        val pos = IntArray(plen)
                        var prev = 0
                        for (j in 0 until plen) {
                            prev += VbCodec.readInt(input)
                            pos[j] = prev
                        }
                        docs[docId] = pos
                    }
                }
            }
            buf[key]?.let { tb ->
                var posOffset = 0
                for (i in 0 until tb.docIds.size) {
                    val tf = tb.tfs[i]
                    docs[tb.docIds[i] + nextDocId] =
                        IntArray(tf) { j -> tb.positions[posOffset + j] }
                    posOffset += tf
                }
            }
            docs
        }
        if (byTerm.any { it.isEmpty() }) return emptySet()

        // Iterate the smallest posting map; avoid constructing multiple document-id sets
        // and the previous O(numberOfCandidates * postingLength) firstOrNull scans.
        val smallest = byTerm.minBy { it.size }
        val result = HashSet<Int>()
        for (docId in smallest.keys) {
            val positionLists = ArrayList<IntArray>(terms.size)
            var present = true
            for (map in byTerm) {
                val positions = map[docId]
                if (positions == null) { present = false; break }
                positionLists.add(positions)
            }
            if (present && hasPhrase(positionLists)) result.add(docId)
        }
        return result
    }

    private fun hasPhrase(positions: List<IntArray>): Boolean {
        if (positions.isEmpty()) return false
        for (start in positions[0]) {
            var found = true
            for (i in 1 until positions.size) {
                if (positions[i].binarySearch(start + i) < 0) {
                    found = false
                    break
                }
            }
            if (found) return true
        }
        return false
    }

    override fun searchRanked(query: Query, topK: Int): List<Pair<Int, Double>> =
        searchRankedDetailed(query, topK).map { it.docId to it.finalScore }

    override fun searchRankedDetailed(query: Query, topK: Int, useProximity: Boolean): List<RankedDocument> {
        if (topK <= 0) return emptyList()
        val terms = extractTerms(query).distinct()
        val candidatesArray = search.query.QueryEvaluator(this).eval(query)
        if (candidatesArray.isEmpty()) return emptyList()

        val n = documentCount()
        if (n == 0) return emptyList()
        val avgdl = (totalTokens().toDouble() / n).coerceAtLeast(1.0)
        val candidateSet = candidatesArray.toHashSet()
        val idfs = terms.associateWith { term ->
            val df = docFreq(term)
            ln(1.0 + (n - df + 0.5) / (df + 0.5))
        }

        val bm25 = HashMap<Int, Double>(candidateSet.size)
        // Positions are retained only for matching candidates and only for query terms.
        val positionsByDoc = HashMap<Int, MutableMap<String, IntArray>>()
        val needPositions = useProximity && terms.size >= 2

        for (term in terms) {
            val hash = Hash128.h1(term)
            val hash2 = Hash128.h2(term)
            val key = TermKey(hash, hash2)
            val idf = idfs[term] ?: 0.0
            for (seg in segments) {
                val i = seg.findHash(hash, hash2)
                if (i < 0) continue
                withPostingsStream(seg, seg.offsets[i]) { input ->
                    var prevDocId = 0
                    repeat(seg.docFreqs[i]) {
                        prevDocId += VbCodec.readInt(input)
                        val docId = prevDocId + seg.docOffset
                        val tf = VbCodec.readInt(input)
                        val plen = VbCodec.readInt(input)
                        val positions = if (needPositions && docId in candidateSet) IntArray(plen) else null
                        var prevPos = 0
                        for (j in 0 until plen) {
                            prevPos += VbCodec.readInt(input)
                            if (positions != null) positions[j] = prevPos
                        }
                        if (docId in candidateSet) {
                            val dl = docLength(docId).toDouble()
                            val denom = tf + K1 * (1.0 - B + B * dl / avgdl)
                            val contribution = idf * (tf * (K1 + 1.0)) / denom
                            bm25[docId] = (bm25[docId] ?: 0.0) + contribution
                            if (positions != null) positionsByDoc.getOrPut(docId) { HashMap() }[term] = positions
                        }
                    }
                }
            }
            buf[key]?.let { tb ->
                var posOffset = 0
                for (i in 0 until tb.docIds.size) {
                    val tf = tb.tfs[i]
                    val docId = tb.docIds[i] + nextDocId
                    val positions = if (needPositions && docId in candidateSet)
                        IntArray(tf) { j -> tb.positions[posOffset + j] } else null
                    posOffset += tf
                    if (docId in candidateSet) {
                        val dl = docLength(docId).toDouble()
                        val denom = tf + K1 * (1.0 - B + B * dl / avgdl)
                        val contribution = idf * (tf * (K1 + 1.0)) / denom
                        bm25[docId] = (bm25[docId] ?: 0.0) + contribution
                        if (positions != null) positionsByDoc.getOrPut(docId) { HashMap() }[term] = positions
                    }
                }
            }
        }

        return candidatesArray.map { docId ->
            val rawBm25 = bm25[docId] ?: 0.0
            val normalizedBm25 = rawBm25 / (rawBm25 + 1.0)
            val proximity = if (!useProximity || terms.size < 2) 0.0
            else proximityScore(terms, positionsByDoc[docId].orEmpty())
            val hybridApplied = useProximity && terms.size >= 2
            val finalScore = if (!hybridApplied) normalizedBm25
            else BM25_WEIGHT * normalizedBm25 + PROXIMITY_WEIGHT * proximity
            RankedDocument(docId, rawBm25, normalizedBm25, proximity, finalScore, hybridApplied)
        }.sortedWith(compareByDescending<RankedDocument> { it.finalScore }
            .thenByDescending { it.bm25Raw })
            .take(topK)
    }

    private fun proximityScore(terms: List<String>, positions: Map<String, IntArray>): Double {
        var sum = 0.0
        var pairs = 0
        for (i in 0 until terms.lastIndex) {
            val left = positions[terms[i]] ?: continue
            val right = positions[terms[i + 1]] ?: continue
            if (left.isEmpty() || right.isEmpty()) continue
            var bestDistance = Int.MAX_VALUE
            // Sorted positions allow an efficient two-pointer nearest-neighbour scan.
            var a = 0
            var b = 0
            while (a < left.size && b < right.size) {
                bestDistance = minOf(bestDistance, abs(left[a] - right[b]))
                if (left[a] < right[b]) a++ else b++
            }
            if (bestDistance != Int.MAX_VALUE) {
                // Adjacent words => 1.0; every intervening token lowers the score.
                sum += 1.0 / bestDistance.coerceAtLeast(1)
                pairs++
            }
        }
        return if (pairs == 0) 0.0 else sum / (terms.size - 1).coerceAtLeast(1)
    }

    private fun totalTokens(): Long = segments.sumOf { it.totalTokens } + bufTotalTokens

    private fun docLength(docId: Int): Int {
        var lo = 0
        var hi = segments.lastIndex
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val seg = segments[mid]
            when {
                docId < seg.docOffset -> hi = mid - 1
                docId >= seg.docOffset + seg.docCount -> lo = mid + 1
                else -> return seg.docLengths[docId - seg.docOffset]
            }
        }
        val bufferLocalId = docId - nextDocId
        return if (bufferLocalId in 0 until bufDocLengths.size) bufDocLengths[bufferLocalId] else 0
    }

    private fun extractTerms(q: Query): List<String> = when (q) {
        is Query.Term -> listOf(q.term)
        is Query.Phrase -> q.terms
        is Query.And -> extractTerms(q.left) + extractTerms(q.right)
        is Query.Or -> extractTerms(q.left) + extractTerms(q.right)
        is Query.Not -> emptyList()
    }

    private class CountingOutputStream(private val out: OutputStream) : OutputStream() {
        var count = 0L; private set
        override fun write(b: Int) { out.write(b); count++ }
        override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len); count += len }
        override fun flush() = out.flush()
        override fun close() = out.close()
    }
}