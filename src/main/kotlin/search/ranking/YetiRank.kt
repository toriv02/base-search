package search.ranking

import java.io.DataInputStream
import java.security.MessageDigest
import java.util.HexFormat

class YetiRank private constructor(private val names: List<String>, private val trees: List<Tree>) {
    private class Tree(val indices: IntArray, val borders: FloatArray, val leaves: DoubleArray) {
        fun value(x: FloatArray): Double {
            var leaf = 0
            for (i in indices.indices) {
                if (x[indices[i]] > borders[i]) leaf = leaf or (1 shl i)
            }
            return leaves[leaf]
        }
    }

    fun predict(features: Map<String, Double>): Double {
        require(features.size == names.size)
        val x = FloatArray(names.size) { features.getValue(names[it]).toFloat() }
        require(x.all { it.isFinite() })
        return trees.sumOf { it.value(x) }
    }

    companion object {
        private const val SHA256 = "390097eee9662f0c4b7b419667ffcb3c5e8d98eedca551ec6d51dd34f32f56ba"

        fun load(): YetiRank {
            val bytes = requireNotNull(YetiRank::class.java.getResourceAsStream("/ranking/yetirank.cbtrees")) {
                "Ресурс yetirank.cbtrees не найден"
            }.use { it.readBytes() }
            require(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)) == SHA256) {
                "Контрольная сумма модели не совпадает"
            }
            val input = DataInputStream(bytes.inputStream())
            require(input.readInt() == 0x4c325631 && input.readInt() == 16 && input.readInt() == 399)
            val names = List(16) { input.readUTF() }
            val trees = List(399) {
                val depth = input.readUnsignedByte()
                val features = IntArray(depth)
                val borders = FloatArray(depth)
                for (i in 0 until depth) {
                    features[i] = input.readUnsignedByte()
                    borders[i] = input.readFloat()
                }
                Tree(features, borders, DoubleArray(1 shl depth) { input.readDouble() })
            }
            require(input.read() == -1)
            return YetiRank(names, trees)
        }
    }
}
