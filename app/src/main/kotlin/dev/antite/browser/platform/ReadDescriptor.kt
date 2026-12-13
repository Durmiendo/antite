package dev.antite.browser.platform

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import dev.antite.browser.lang.catching
import dev.antite.keys.VaultFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.IOException

private val reads by lazy { Handler(HandlerThread("vault-read").apply { start() }.looper) }

internal class ReadDescriptor(private val reader: VaultFile.Reader, private val allowed: () -> Boolean) :
    ProxyFileDescriptorCallback(), AutoCloseable {
    @Volatile private var closed = false
    val released get() = closed

    @Volatile private var output: ParcelFileDescriptor? = null

    fun open(context: Context, pdf: Boolean = false): ParcelFileDescriptor = catching {
        context.getSystemService(StorageManager::class.java)
            .openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, this, reads)
    }.getOrElse {
        catching { if (pdf) memoryFile() else pipe() }.onFailure { close() }.getOrThrow()
    }

    private fun memoryFile(): ParcelFileDescriptor {
        if (reader.length > 64L * 1024 * 1024) throw IOException("PDF too large for memory")
        val fd = Os.memfd_create("vault-pdf", 0)
        try {
            ParcelFileDescriptor.AutoCloseOutputStream(ParcelFileDescriptor.dup(fd)).use { reader.stream().copyTo(it) }
            Os.lseek(fd, 0, OsConstants.SEEK_SET)
            return ParcelFileDescriptor.dup(fd)
        } finally {
            Os.close(fd)
            close()
        }
    }

    private fun pipe(): ParcelFileDescriptor {
        val (read, write) = ParcelFileDescriptor.createReliablePipe()
        output = write
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val stream = ParcelFileDescriptor.AutoCloseOutputStream(write)
                val bytes = ByteArray(32768)
                var position = 0L
                while (position < reader.length) {
                    val n = onRead(position, bytes.size, bytes)
                    if (n <= 0) throw IOException("incomplete document")
                    stream.write(bytes, 0, n)
                    position += n
                }
                write.close()
            } catch (e: IOException) {
                catching { write.closeWithError("read failed") }
            } catch (e: ErrnoException) {
                catching { write.closeWithError("read denied") }
            } finally {
                close()
            }
        }
        return read
    }

    override fun onGetSize() = reader.length

    @Synchronized
    override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
        if (closed || !allowed()) throw ErrnoException("read", OsConstants.EACCES)
        return catching {
            var count = 0
            while (count < size) {
                val n = reader.read(offset + count, data, count, size - count)
                if (n <= 0) break
                count += n
            }
            count
        }.getOrElse { throw ErrnoException("read", OsConstants.EIO, it) }
    }

    override fun onRelease() = close()

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        output?.let { catching { it.closeWithError("storage locked") } }
        reader.close()
    }
}
