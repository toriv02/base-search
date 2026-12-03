package search.indexlogic

import java.io.InputStream
import java.io.OutputStream

object VbCodec {
    fun writeInt(out: OutputStream, value: Int) {
        require(value >= 0) { "VB supports non-negative ints only" }
        var v = value
        while (v >= 0x80) {
            out.write((v and 0x7F) or 0x80)
            v = v ushr 7
        }
        out.write(v)
    }

    fun readInt(input: InputStream): Int {
        var shift = 0
        var result = 0
        while (true) {
            val b = input.read()
            require(b >= 0) { "Unexpected EOF in VB stream" }
            result = result or ((b and 0x7F) shl shift)
            if (b and 0x80 == 0) return result
            shift += 7
        }
    }
}