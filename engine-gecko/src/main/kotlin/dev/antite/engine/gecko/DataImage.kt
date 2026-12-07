package dev.antite.engine.gecko

import android.util.Base64
import android.util.Base64InputStream
import dev.antite.engine.DownloadRequest
import java.io.InputStream

internal fun dataImage(url: String): DownloadRequest? {
    if (!url.startsWith("data:", ignoreCase = true)) return null
    val comma = url.indexOf(',', startIndex = 5)
    if (comma !in 6..1024) return null
    val header = url.substring(5, comma)
    val type = header.substringBefore(';').lowercase()
    if (!type.startsWith("image/")) return null
    val end = url.indexOf('#', startIndex = comma + 1).takeIf { it >= 0 } ?: url.length
    val bytes = DataUrlBytes(url, comma + 1, end)
    val body = if (header.endsWith(";base64", ignoreCase = true)) Base64InputStream(bytes, Base64.DEFAULT) else bytes
    return DownloadRequest("", null, type, body)
}

private class DataUrlBytes(private val url: String, private var position: Int, private val end: Int) : InputStream() {
    private var utf8 = ByteArray(0)
    private var next = 0

    override fun read(): Int {
        if (next < utf8.size) return utf8[next++].toInt() and 0xff
        if (position == end) return -1
        val c = url[position++]
        if (c == '%' && position + 1 < end) {
            val high = url[position].digitToIntOrNull(16)
            val low = url[position + 1].digitToIntOrNull(16)
            if (high != null && low != null) {
                position += 2
                return high * 16 + low
            }
        }
        if (c.code < 128) return c.code
        val first = position - 1
        if (c.isHighSurrogate() && position < end && url[position].isLowSurrogate()) position++
        utf8 = url.substring(first, position).toByteArray()
        next = 1
        return utf8[0].toInt() and 0xff
    }
}
