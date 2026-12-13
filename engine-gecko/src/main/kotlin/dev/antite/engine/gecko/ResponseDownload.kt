package dev.antite.engine.gecko

import dev.antite.engine.DownloadRequest
import java.io.EOFException
import java.io.InputStream

internal fun responseDownload(url: String, body: InputStream, header: (String) -> String?): DownloadRequest {
    val length = header("content-length")?.trim()?.toLongOrNull()?.takeIf { it >= 0 } ?: -1
    val encoding = header("content-encoding")?.trim()
    val exact = length >= 0 && (encoding.isNullOrEmpty() || encoding.equals("identity", true)) &&
        header("transfer-encoding").isNullOrBlank()
    return DownloadRequest(url, header("content-disposition"), header("content-type"),
        if (exact) SizedResponse(body, length) else body, if (exact) length else -1)
}

private class SizedResponse(private val body: InputStream, private val length: Long) : InputStream() {
    private var remaining = length

    override fun read(): Int {
        val value = body.read()
        checkRead(if (value < 0) -1 else 1)
        return value
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int = body.read(b, off, len).also(::checkRead)

    private fun checkRead(count: Int) {
        if (count < 0) {
            if (remaining != 0L) throw EOFException("received ${length - remaining} bytes of $length")
        } else {
            remaining -= count
            if (remaining < 0) throw EOFException("received more than $length bytes")
        }
    }

    override fun close() = body.close()
}
