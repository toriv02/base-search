package search.indexlogic

class IntArrayList(initialCapacity: Int = 16) {
    private var data: IntArray = if (initialCapacity > 0) IntArray(initialCapacity) else EMPTY
    var size = 0
        private set

    fun add(value: Int) {
        if (size == data.size) grow(size + 1)
        data[size++] = value
    }

    fun addAll(other: IntArray) {
        val need = size + other.size
        if (need > data.size) grow(need)
        System.arraycopy(other, 0, data, size, other.size)
        size += other.size
    }

    fun addAll(other: IntArrayList) {
        val need = size + other.size
        if (need > data.size) grow(need)
        System.arraycopy(other.data, 0, data, size, other.size)
        size += other.size
    }

    operator fun get(i: Int): Int = data[i]
    fun last(): Int = data[size - 1]
    fun set(i: Int, value: Int) { data[i] = value }

    fun toSortedArray(): IntArray {
        val out = data.copyOf(size)
        out.sort()
        return out
    }

    fun toArray(): IntArray = data.copyOf(size)

    fun clear() { size = 0 }

    private fun grow(minCapacity: Int) {
        val newCap = maxOf(minCapacity, data.size + (data.size shr 1) + 1)
        data = data.copyOf(newCap)
    }

    companion object {
        private val EMPTY = IntArray(0)
    }
}