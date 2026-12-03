package search.indexlogic

import search.query.Query
import java.io.*
import kotlin.math.ln

class SegmentedIndex(
    private val dir: File,
    private val maxDocsPerSegment: Int = 250_000
) : SearchableIndex {

    companion object {
        const val K1 = 1.2
        const val B = 0.75
    }

    private class TermBuffer(val h2: Long) {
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
        val offsets: LongArray,
        val docFreqs: IntArray,
        val docCount: Int,
        val totalTokens: Long,
        val docLengths: IntArray
    ) {
        fun findHash(hash: Long): Int {
            var lo = 0
            var hi = hashes.size - 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val h = hashes[mid]
                when {
                    h < hash -> lo = mid + 1
                    h > hash -> hi = mid - 1
                    else -> return mid
                }
            }
            return -1
        }
    }

    private var buf = HashMap<Long, TermBuffer>(65_536)
    private var bufDocLengths = IntArrayList(minOf(maxDocsPerSegment, 65_536))
    private var bufTotalTokens = 0L
    private var bufNextDocId = 0
    private var segId = 0

    private val segments = ArrayList<Segment>()
    private var nextDocId = 0

    init { dir.mkdirs() }

    override fun addDocument(text: String): Int {
        val docId = bufNextDocId++
        var tokenCount = 0

        Tokenizer.forEachToken(text) { term, pos ->
            tokenCount++
            val hash = Hash128.h1(term)
            var tb = buf[hash]
            if (tb == null) {
                tb = TermBuffer(Hash128.h2(term))
                buf[hash] = tb
            }
            tb.addPosition(docId, pos)
        }

        bufDocLengths.add(tokenCount)
        bufTotalTokens += tokenCount

        val globalId = nextDocId + docId
        if (bufDocLengths.size >= maxDocsPerSegment) {
            println("  [auto-flush] буфер достиг $maxDocsPerSegment документов, пишем сегмент...")
            flush()
        }
        return globalId
    }

    override fun flush() {
        if (buf.isEmpty()) return

        val currentDocCount = bufDocLengths.size
        val currentTotalTokens = bufTotalTokens
        val currentDocLengths = bufDocLengths.toArray()

        val segDir = File(dir, "seg_$segId")
        if (segDir.exists()) segDir.deleteRecursively()
        segDir.mkdirs()

        val numTerms = buf.size
        val sortedHashes = LongArray(numTerms)
        var idx = 0
        for (k in buf.keys) sortedHashes[idx++] = k
        sortedHashes.sort()

        val offsets = LongArray(numTerms)
        val docFreqs = IntArray(numTerms)
        val postingsFile = File(segDir, "postings.bin")
        val dictFile = File(segDir, "dict.bin")

        DataOutputStream(BufferedOutputStream(FileOutputStream(dictFile), 1 shl 16)).use { dictOut ->
            dictOut.writeInt(numTerms)
            FileOutputStream(postingsFile).use { fos ->
                CountingOutputStream(BufferedOutputStream(fos, 1 shl 17)).use { bos ->
                    for (ti in 0 until numTerms) {
                        val h1 = sortedHashes[ti]
                        val tb = buf.remove(h1)!!
                        tb.commit()

                        val off = bos.count
                        val df = tb.docIds.size
                        offsets[ti] = off
                        docFreqs[ti] = df

                        dictOut.writeLong(h1)
                        dictOut.writeLong(tb.h2)
                        dictOut.writeLong(off)
                        dictOut.writeInt(df)

                        var prevDocId = 0
                        var posOffset = 0
                        for (pi in 0 until df) {
                            val docId = tb.docIds[pi]
                            val tf = tb.tfs[pi]
                            VbCodec.writeInt(bos, docId - prevDocId); prevDocId = docId
                            VbCodec.writeInt(bos, tf)
                            VbCodec.writeInt(bos, tf)
                            var prevPos = 0
                            for (j in 0 until tf) {
                                val pos = tb.positions[posOffset + j]
                                VbCodec.writeInt(bos, pos - prevPos)
                                prevPos = pos
                            }
                            posOffset += tf
                        }
                    }
                }
            }
        }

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
            val offsets: LongArray
            val docFreqs: IntArray
            DataInputStream(BufferedInputStream(FileInputStream(File(segDir, "dict.bin")), 1 shl 16)).use { inp ->
                numTerms = inp.readInt()
                hashes = LongArray(numTerms)
                offsets = LongArray(numTerms)
                docFreqs = IntArray(numTerms)
                for (i in 0 until numTerms) {
                    hashes[i] = inp.readLong()
                    inp.readLong()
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
        var df = 0
        for (seg in segments) {
            val i = seg.findHash(hash)
            if (i >= 0) df += seg.docFreqs[i]
        }
        df += buf[hash]?.docIds?.size ?: 0
        return df
    }

    override fun postingList(term: String): IntArray {
        val hash = Hash128.h1(term)
        val out = IntArrayList(64)
        for (seg in segments) {
            val i = seg.findHash(hash)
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
        buf[hash]?.let { tb ->
            for (i in 0 until tb.docIds.size) out.add(tb.docIds[i] + nextDocId)
        }
        return out.toSortedArray()
    }

    override fun searchPhrase(terms: List<String>): Set<Int> {
        if (terms.isEmpty()) return emptySet()
        val postingsLists = terms.map { term ->
            val hash = Hash128.h1(term)
            val list = ArrayList<Posting>()
            for (seg in segments) {
                val i = seg.findHash(hash)
                if (i < 0) continue
                val offset = seg.offsets[i]
                val df = seg.docFreqs[i]
                withPostingsStream(seg, offset) { input ->
                    var prevDocId = 0
                    repeat(df) {
                        prevDocId += VbCodec.readInt(input)
                        val docId = prevDocId + seg.docOffset
                        val tf = VbCodec.readInt(input)
                        val plen = VbCodec.readInt(input)
                        val pos = IntArray(plen)
                        var prev = 0
                        for (j in 0 until plen) {
                            prev += VbCodec.readInt(input)
                            pos[j] = prev
                        }
                        list.add(Posting(docId, tf, pos))
                    }
                }
            }
            buf[hash]?.let { tb ->
                var posOffset = 0
                for (i in 0 until tb.docIds.size) {
                    val tf = tb.tfs[i]
                    val pos = IntArray(tf)
                    for (j in 0 until tf) pos[j] = tb.positions[posOffset + j]
                    posOffset += tf
                    list.add(Posting(tb.docIds[i] + nextDocId, tf, pos))
                }
            }
            list
        }
        if (postingsLists.any { it.isEmpty() }) return emptySet()
        var candidates = postingsLists[0].map { it.docId }.toSet()
        for (i in 1 until postingsLists.size) {
            candidates = candidates intersect postingsLists[i].map { it.docId }.toSet()
        }
        val result = HashSet<Int>()
        for (docId in candidates) {
            val posLists = postingsLists.map { pl -> pl.firstOrNull { it.docId == docId }!!.positions }
            if (hasPhrase(posLists)) result.add(docId)
        }
        return result
    }

    private fun hasPhrase(positions: List<IntArray>): Boolean {
        outer@ for (start in positions[0]) {
            for (i in 1 until positions.size) {
                if (!positions[i].contains(start + i)) continue@outer
            }
            return true
        }
        return false
    }

    override fun searchRanked(query: Query, topK: Int): List<Pair<Int, Double>> {
        val terms = extractTerms(query)
        val evaluator = search.query.QueryEvaluator(this)

        val candidatesArray = evaluator.eval(query)
        if (candidatesArray.isEmpty()) return emptyList()
        val candidateSet = candidatesArray.toHashSet()

        val n = documentCount()
        val avgdl = totalTokens().toDouble() / n

        val idfs = terms.associateWith { term ->
            val df = docFreq(term)
            ln(1.0 + (n - df + 0.5) / (df + 0.5))
        }

        val scores = HashMap<Int, Double>()

        for (term in terms) {
            val hash = Hash128.h1(term)
            val idf = idfs[term] ?: 0.0
            for (seg in segments) {
                val i = seg.findHash(hash)
                if (i < 0) continue
                val offset = seg.offsets[i]
                val df = seg.docFreqs[i]
                withPostingsStream(seg, offset) { input ->
                    var prevDocId = 0
                    repeat(df) {
                        prevDocId += VbCodec.readInt(input)
                        val docId = prevDocId + seg.docOffset
                        val tf = VbCodec.readInt(input).toDouble()
                        val plen = VbCodec.readInt(input)
                        repeat(plen) { VbCodec.readInt(input) }
                        if (docId in candidateSet) {
                            val dl = docLength(docId).toDouble()
                            val termScore = idf * (tf * (K1 + 1)) / (tf + K1 * (1 - B + B * dl / avgdl))
                            scores[docId] = (scores[docId] ?: 0.0) + termScore
                        }
                    }
                }
            }
        }

        if (buf.isNotEmpty()) {
            val hashToTerm = HashMap<Long, String>(terms.size * 2)
            for (t in terms) hashToTerm[Hash128.h1(t)] = t
            for ((hash, tb) in buf) {
                val term = hashToTerm[hash] ?: continue
                val idf = idfs[term] ?: 0.0
                for (i in 0 until tb.docIds.size) {
                    val docId = tb.docIds[i] + nextDocId
                    if (docId !in candidateSet) continue
                    val dl = docLength(docId).toDouble()
                    val tf = tb.tfs[i].toDouble()
                    val termScore = idf * (tf * (K1 + 1)) / (tf + K1 * (1 - B + B * dl / avgdl))
                    scores[docId] = (scores[docId] ?: 0.0) + termScore
                }
            }
        }

        return scores.map { (docId, score) -> docId to score }
            .sortedByDescending { it.second }
            .take(topK)
    }

    private fun totalTokens(): Long = segments.sumOf { it.totalTokens } + bufTotalTokens

    private fun docLength(docId: Int): Int {
        var off = 0
        for (seg in segments) {
            if (docId < off + seg.docCount) return seg.docLengths[docId - off]
            off += seg.docCount
        }
        return bufDocLengths[docId - off]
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