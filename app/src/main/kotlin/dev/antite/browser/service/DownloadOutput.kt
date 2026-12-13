package dev.antite.browser.service

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import dev.antite.browser.data.Db
import dev.antite.browser.l10n.T
import dev.antite.browser.lang.catching
import java.io.IOException

internal class DownloadOutput(
    private val context: Context,
    private val record: (DownloadService.Task, Uri?, String) -> Unit = { task, uri, status ->
        Db.get(context).finishDownload(task.id, uri?.toString(), status, task.done, code(task.error))
    },
) {
    enum class Stage { CREATE, COPY, LENGTH, PUBLISH, INDEX, VAULT, PARTIAL_FILE }

    class Failure(val stage: Stage, cause: Throwable) : IOException(stage.name, cause)

    data class Completion(val status: String, val uri: Uri?, val error: Throwable?)

    fun finish(task: DownloadService.Task): Completion {
        var target = task.target
        val copy = catching {
            if (!task.cancelled) {
                val work = task.work
                if (work != null) work(task) else {
                    if (target == null) target = at(Stage.CREATE) { create(task) }
                    val uri = checkNotNull(target)
                    at(Stage.COPY) { write(task, uri) }
                    if (!task.cancelled && task.target == null) at(Stage.PUBLISH) { publish(uri) }
                }
            }
        }
        var error = copy.exceptionOrNull()
        var status = when {
            task.cancelled -> DownloadService.CANCELLED
            error != null -> DownloadService.FAILED
            else -> DownloadService.DONE
        }
        if (status != DownloadService.DONE) {
            catching { task.body?.close() }
            if (target != null && !removeUnfinished(target, task) && task.target != null) {
                error = Failure(Stage.PARTIAL_FILE, error ?: IOException("download cancelled"))
                status = DownloadService.FAILED
            }
        }
        task.error = error
        val uri = target.takeIf { status == DownloadService.DONE }
        val index = catching {
            if (task.id >= 0) record(task, uri, status)
        }
        if (index.isFailure && status == DownloadService.DONE) error = Failure(Stage.INDEX, checkNotNull(index.exceptionOrNull()))
        if (error != null && !task.confidential && status == DownloadService.FAILED) Log.w("Antite", "download failed", error)
        val finalStatus = if (index.isFailure && status == DownloadService.DONE) DownloadService.FAILED else status
        return Completion(finalStatus, uri, error)
    }

    private fun removeUnfinished(uri: Uri, task: DownloadService.Task): Boolean = catching {
        val resolver = context.contentResolver
        if (task.target != null && DocumentsContract.isDocumentUri(context, uri)) {
            DocumentsContract.deleteDocument(resolver, uri)
        } else {
            resolver.delete(uri, null, null) > 0
        }
    }.onFailure { if (!task.confidential) Log.w("Antite", "unfinished download not removed", it) }.getOrDefault(false)

    private fun create(task: DownloadService.Task): Uri = context.contentResolver.insert(
        MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, task.name)
            put(MediaStore.Downloads.MIME_TYPE, task.mime)
            put(MediaStore.Downloads.IS_PENDING, 1)
            task.relativePath?.let { put(MediaStore.Downloads.RELATIVE_PATH, it) }
        },
    ) ?: throw IOException("download destination unavailable")

    private fun publish(uri: Uri) {
        val values = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
        if (context.contentResolver.update(uri, values, null, null) != 1) throw IOException("download destination disappeared")
    }

    private fun write(task: DownloadService.Task, target: Uri) {
        val body = task.body ?: throw IOException("download body missing")
        body.use { input ->
            val output = context.contentResolver.openOutputStream(target) ?: throw IOException("download output unavailable")
            output.use { out ->
                val buf = ByteArray(64 * 1024)
                while (!task.cancelled) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    task.done += n
                    task.tick()
                }
            }
        }
        if (!task.cancelled) checkLength(task.done, task.expectedLength)
    }

    private inline fun <T> at(stage: Stage, block: () -> T): T =
        catching(block).getOrElse {
            throw when (it) {
                is Failure -> it
                is java.io.EOFException -> Failure(Stage.LENGTH, it)
                else -> Failure(stage, it)
            }
        }

    companion object {
        fun checkLength(done: Long, total: Long) {
            if (total >= 0 && done != total) throw Failure(Stage.LENGTH, IOException("received $done bytes of $total"))
        }

        fun code(error: Throwable?) = (error as? Failure)?.stage?.name

        fun message(error: Throwable?): String = message(code(error))

        fun message(code: String?): String = when (Stage.entries.firstOrNull { it.name == code }) {
            Stage.CREATE -> T.downloadFailureCreate
            Stage.COPY -> T.downloadFailureCopy
            Stage.LENGTH -> T.downloadFailureLength
            Stage.PUBLISH -> T.downloadFailurePublish
            Stage.INDEX -> T.downloadFailureIndex
            Stage.VAULT -> T.downloadFailureVault
            Stage.PARTIAL_FILE -> T.downloadFailurePartialFile
            null -> T.downloadFailed
        }
    }
}
