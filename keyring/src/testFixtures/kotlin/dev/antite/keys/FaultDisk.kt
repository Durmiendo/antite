package dev.antite.keys

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException

class FaultDisk(private val delegate: Disk) : Disk {
    enum class Failure { IO, FULL, DENIED, TIMEOUT, ALLOCATION }
    data class Point(val action: String, val file: File, val after: Boolean)

    val trace = mutableListOf<Point>()
    var at = -1
    var persistent = false
    var failure = Failure.IO
    var failures = 0
        private set
    var handles = 0
        private set

    private fun hit(action: String, file: File, after: Boolean) {
        val n = trace.size
        trace.add(Point(action, file, after))
        if (at < 0 || n < at || n != at && !persistent) return
        failures++
        throw when (failure) {
            Failure.IO -> IOException(action)
            Failure.FULL -> FileSystemException(file.path, null, "No space left on device")
            Failure.DENIED -> AccessDeniedException(file.path)
            Failure.TIMEOUT -> java.io.InterruptedIOException(action)
            Failure.ALLOCATION -> OutOfMemoryError("simulated allocation failure at $action")
        }
    }

    private inline fun <T> call(action: String, file: File, work: () -> T): T {
        hit(action, file, false)
        val result = work()
        hit(action, file, true)
        return result
    }

    private inline fun <T : Closeable?> acquire(action: String, file: File, work: () -> T): T {
        hit(action, file, false)
        val result = work()
        try {
            hit(action, file, true)
        } catch (e: Throwable) {
            result.use { throw e }
        }
        return result
    }

    override fun exists(f: File) = call("exists", f) { delegate.exists(f) }
    override fun isDirectory(f: File) = call("isDirectory", f) { delegate.isDirectory(f) }
    override fun isLink(f: File) = call("isLink", f) { delegate.isLink(f) }
    override fun length(f: File) = call("length", f) { delegate.length(f) }
    override fun modified(f: File) = call("modified", f) { delegate.modified(f) }
    override fun list(dir: File) = call("list", dir) { delegate.list(dir) }
    override fun children(dir: File) = call("children", dir) { delegate.children(dir) }
    override fun mkdirs(dir: File) = call("mkdirs", dir) { delegate.mkdirs(dir) }
    override fun rename(from: File, to: File) = call("rename", to) { delegate.rename(from, to) }
    override fun delete(f: File) = call("delete", f) { delegate.delete(f) }
    override fun syncFolder(dir: File) = call("syncFolder", dir) { delegate.syncFolder(dir) }
    override fun tryLock(f: File) = acquire("tryLock", f) { delegate.tryLock(f) }

    override fun open(f: File, mode: Disk.Open): Disk.Handle {
        val h = acquire("open", f) { delegate.open(f, mode) }
        handles++
        return object : Disk.Handle {
            private var closed = false
            override val length get() = call("handle.length", f) { h.length }
            override fun read(pos: Long, b: ByteArray, off: Int, len: Int) = call("read", f) { h.read(pos, b, off, len) }
            override fun write(pos: Long, b: ByteArray, off: Int, len: Int) = call("write", f) { h.write(pos, b, off, len) }
            override fun truncate(size: Long) = call("truncate", f) { h.truncate(size) }
            override fun sync() = call("sync", f) { h.sync() }
            override fun close() {
                if (closed) return
                closed = true
                handles--
                h.use { hit("close", f, false) }
                hit("close", f, true)
            }
        }
    }
}
