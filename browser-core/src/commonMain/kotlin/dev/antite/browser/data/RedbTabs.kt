package dev.antite.browser.data

class SealedTabs private constructor(val bytes: ByteArray) {
    companion object {
        fun fromBox(bytes: ByteArray): SealedTabs {
            require(bytes.size >= 41)
            return SealedTabs(bytes)
        }
    }
}

class RedbTabs(private val call: (ByteArray) -> ByteArray) {
    private fun key(name: String): ByteArray {
        require(CategoryId.parse(name) != null)
        return name.encodeToByteArray()
    }

    fun names(): List<String> = call(byteArrayOf(1)).decodeToString(throwOnInvalidSequence = true)
        .split('\n').filter { it.isNotEmpty() }

    fun read(name: String): SealedTabs? {
        val bytes = call(byteArrayOf(0) + key(name))
        return if (bytes.isEmpty()) null else SealedTabs.fromBox(bytes)
    }

    fun remove(name: String) {
        call(byteArrayOf(2) + key(name))
    }

    fun write(rows: Map<String, SealedTabs>) {
        if (rows.isEmpty()) return
        val size = 1L + rows.entries.sumOf { (name, box) -> 5L + name.length + box.bytes.size }
        require(size <= Int.MAX_VALUE)
        val request = ByteArray(size.toInt())
        request[0] = 3
        var pos = 1
        for ((name, box) in rows) {
            val id = key(name)
            request[pos++] = id.size.toByte()
            id.copyInto(request, pos)
            pos += id.size
            for (shift in 24 downTo 0 step 8) request[pos++] = (box.bytes.size ushr shift).toByte()
            box.bytes.copyInto(request, pos)
            pos += box.bytes.size
        }
        call(request)
    }
}
