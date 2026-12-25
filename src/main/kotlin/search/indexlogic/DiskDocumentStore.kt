package search.indexlogic

import java.io.*

class DiskDocumentStore(private val file: File) : Closeable {

    data class Doc(
        val externalId: String,
        val title: String,
        val snippet: String,
        val fullText: String,
        val lang: String
    )

    private var writeOut: DataOutputStream? = null
    private var bytesWritten = 0L
    private var count = 0

    private var raf: RandomAccessFile? = null
    private var indexRaf: RandomAccessFile? = null

    fun openForWrite() {
        file.parentFile?.mkdirs()
        writeOut = DataOutputStream(BufferedOutputStream(FileOutputStream(file), 1 shl 16))
        val idxFile = File(file.parentFile, file.name + ".idx")
        indexRaf = RandomAccessFile(idxFile, "rw").also {
            it.setLength(0)
            it.writeInt(0)
        }
        bytesWritten = 0L
        count = 0
    }

    fun append(internalId: Int, doc: Doc) {
        require(internalId == count) { "Expected docId=$count, got $internalId" }
        indexRaf!!.writeLong(bytesWritten)
        val o = writeOut!!
        bytesWritten += writeStr(o, doc.externalId)
        bytesWritten += writeStr(o, doc.title)
        bytesWritten += writeStr(o, doc.snippet)
        bytesWritten += writeStr(o, doc.fullText)
        bytesWritten += writeStr(o, doc.lang)
        count++
    }

    fun closeForWrite() {
        val out = writeOut ?: return
        out.flush()
        out.close()
        writeOut = null
        indexRaf?.let {
            it.seek(0)
            it.writeInt(count)
            it.close()
        }
        indexRaf = null
    }

    private fun writeStr(out: DataOutputStream, s: String): Int {
        val b = s.toByteArray(Charsets.UTF_8)
        out.writeInt(b.size)
        out.write(b)
        return 4 + b.size
    }

    fun openForRead() {
        val idxFile = File(file.parentFile, file.name + ".idx")
        indexRaf = RandomAccessFile(idxFile, "r")
        count = indexRaf!!.readInt()
        raf = RandomAccessFile(file, "r")
    }

    fun size(): Int = count

    override fun close() {
        try {
            if (writeOut != null) closeForWrite()
            raf?.close()
        } finally {
            indexRaf?.close()
            raf = null
            indexRaf = null
        }
    }

    fun get(id: Int): Doc? {
        if (id < 0 || id >= count) return null
        val r = raf ?: return null
        synchronized(r) {
            val idx = indexRaf ?: return null
            idx.seek(4L + id.toLong() * 8L)
            r.seek(idx.readLong())
            val ext = readStr(r)
            val title = readStr(r)
            val snip = readStr(r)
            val full = readStr(r)
            val lang = readStr(r)
            return Doc(ext, title, snip, full, lang)
        }
    }

    private fun readStr(r: RandomAccessFile): String {
        val len = r.readInt()
        val b = ByteArray(len)
        r.readFully(b)
        return String(b, Charsets.UTF_8)
    }
}
