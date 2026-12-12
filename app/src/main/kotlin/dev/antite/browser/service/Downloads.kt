package dev.antite.browser.service

import android.Manifest
import android.content.pm.PackageManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.webkit.URLUtil
import androidx.compose.runtime.mutableIntStateOf
import androidx.lifecycle.lifecycleScope
import dev.antite.browser.Browser
import dev.antite.browser.DialogButton
import dev.antite.browser.UiDialog
import dev.antite.browser.Urls
import dev.antite.browser.data.CategoryCloseMode
import dev.antite.browser.data.CategoryId
import dev.antite.browser.data.DownloadSubfolder
import dev.antite.browser.data.Entry
import dev.antite.browser.data.Tab
import dev.antite.browser.data.TabCategory
import dev.antite.browser.l10n.T
import dev.antite.browser.lang.catching
import dev.antite.browser.showForCategory
import dev.antite.engine.DownloadRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.InputStream

class Downloads(private val b: Browser) {
    val revision = mutableIntStateOf(0)
    private var askedNotifications = false
    private val pending = mutableSetOf<Transfer>()

    private class Transfer(val category: CategoryId?, val version: Int, val folder: DownloadSubfolder?, val body: InputStream)

    private fun abandon(t: Transfer) {
        if (pending.remove(t)) closeBody(t.body)
    }

    internal fun closeBody(body: InputStream) {
        b.activity.lifecycleScope.launch(Dispatchers.IO) { catching { body.close() } }
    }

    private fun handOff(t: Transfer): Boolean = b.locks.categoryAccess(t.category, t.version) && pending.remove(t)

    init {
        DownloadService.onFinished = { revision.intValue++ }
        b.activity.lifecycleScope.launch {
            b.db.io { failStaleDownloads(DownloadService.activeIds()) }
            revision.intValue++
        }
    }

    // A file from incognito stays in the list, as in Chrome, but without the site it came from.
    fun start(r: DownloadRequest, t: Tab) {
        val mime = r.contentType?.substringBefore(';')?.trim()?.ifEmpty { null } ?: "application/octet-stream"
        val uri = r.url.takeIf { it.startsWith("https://", true) || it.startsWith("http://", true) }
        val name = downloadName(URLUtil.guessFileName(uri?.substringBefore('?')?.substringBefore('#')?.takeLast(4096) ?: "download",
            r.contentDisposition?.take(4096), mime))
        val source = if (t.incognito) "" else Urls.host(uri ?: t.url)
        receive(t, r.body, name, mime, r.contentLength, source)
    }

    fun savePdf(t: Tab) {
        val category = t.category
        val version = b.locks.categoryVersion(category)
        if (!b.locks.categoryAccess(category, version)) return
        val session = b.ensureSession(t)
        val source = if (t.incognito) "" else Urls.host(t.url)
        val base = (t.title.ifEmpty { Urls.host(t.url) }).replace(Regex("[\\\\/:*?\"<>|]"), "_").take(80)
        session.saveAsPdf { input ->
            if (t.engineTab !== session || t.category != category || !b.locks.categoryAccess(category, version)) {
                input?.let(::closeBody)
                return@saveAsPdf
            }
            if (input == null) return@saveAsPdf b.toast(T.downloadPdfFailed)
            receive(t, input, downloadName("$base.pdf"), "application/pdf", -1, source)
        }
    }

    private fun receive(tab: Tab, body: InputStream, name: String, mime: String, total: Long, source: String) {
        val category = tab.category
        val t = Transfer(category, b.locks.categoryVersion(category), b.categories.byId(category)?.downloadSubfolder, body)
        pending.add(t)
        if (b.categoryLocked(category)) return abandon(t)
        whereTo(tab, name) { vault ->
            when {
                t !in pending -> Unit
                vault == null -> abandon(t)
                vault -> toVault(t, name, mime, total, source)
                else -> toDownloads(t, name, mime, total, source)
            }
        }
    }

    fun closeCategory(category: TabCategory) {
        pending.filter { it.category == category.id }.forEach(::abandon)
        val ids = DownloadService.conceal(b.activity, category.id)
        if (ids.isEmpty()) return
        if (category.closeMode == CategoryCloseMode.STRICT) return ids.forEach(DownloadService::cancel)
        DownloadService.finishWithin(ids, 60_000)
        if (category.closeMode != CategoryCloseMode.EXPLICIT) return
        val status = UiDialog.Message(T.categoryCloseMode, T.categoryCloseWorking(count = ids.size), buttons = listOf(
            DialogButton(T.categoryCloseInterrupt) { ids.forEach(DownloadService::cancel) },
        ))
        b.show(status)
        b.activity.lifecycleScope.launch {
            repeat(60) {
                if (ids.none(DownloadService::isActive)) {
                    b.dialogs.remove(status)
                    return@launch
                }
                delay(1000)
            }
            b.dialogs.remove(status)
        }
    }

    // A protected category (or incognito, if asked) always sends files to the secure storage, without asking.
    fun protects(t: Tab): Boolean =
        if (t.incognito) b.prefs.bool("incognitoProtectDownloads", false)
        else b.categories.byId(t.category)?.protectDownloads == true

    // true: the secure storage, false: downloads, null: the user dismissed the question.
    private fun whereTo(t: Tab, name: String, done: (Boolean?) -> Unit) {
        if (protects(t)) return done(true)
        when (b.prefs.int("dlTarget", 0)) {
            TARGET_VAULT -> done(true)
            TARGET_ASK -> {
                // The dialog reports a dismissal after an item too, so only the first answer counts.
                var answered = false
                fun answer(v: Boolean?) {
                    if (answered) return
                    answered = true
                    done(v)
                }
                b.showForCategory(t.category, UiDialog.Items(T.dlTargetQuestion(name = name), listOf(
                    DialogButton(T.dlToDownloads) { answer(false) },
                    DialogButton(T.dlToVault) { answer(true) },
                ), onDismiss = { answer(null) }))
            }
            else -> done(false)
        }
    }

    private fun toDownloads(t: Transfer, name: String, mime: String, total: Long, source: String) {
        if (!b.prefs.bool("dlAsk", false)) return save(t, name, mime, null, total, source)
        b.activity.createDocument(name, mime) { uri ->
            if (uri == null) abandon(t) else save(t, name, mime, uri, total, source)
        }
    }

    // Straight into the secure storage: no row in downloads, and the notification does not name the file.
    private fun toVault(t: Transfer, name: String, mime: String, total: Long, source: String) = b.activity.lifecycleScope.launch {
        val vault = b.mediaVault
        val item = catching { vault.reserveDownload(name, mime, source, t.folder) }
            .onFailure { android.util.Log.w("Antite", "vault download not reserved", it) }.getOrNull()
        if (item == null) {
            if (t in pending) b.toast(T.downloadVaultNotReserved)
            abandon(t)
            return@launch
        }
        if (!handOff(t)) {
            vault.discard(item)
            abandon(t)
            return@launch
        }
        var done = 0L
        val task = DownloadService.job(T.dlVaultJob, t.body, t.category) { task ->
            t.body.use { input ->
                vault.output(item).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = try { input.read(buf) } catch (e: java.io.EOFException) {
                            throw DownloadOutput.Failure(DownloadOutput.Stage.LENGTH, e)
                        }
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        task.report(done, total)
                    }
                }
            }
            if (t.body is java.io.ByteArrayInputStream) DownloadOutput.checkLength(done, total)
            catching { vault.finishDownload(item) }.onFailure { throw DownloadOutput.Failure(DownloadOutput.Stage.VAULT, it) }
        }
        task.total = total
        task.onDone = { status, error ->
            if (status == DownloadService.DONE) {
                vault.receive(item) { result ->
                    if (!task.confidential) b.toast(when (result.getOrNull()) {
                        true -> T.dlVaultDone
                        false -> T.dlVaultDeferred
                        null -> T.dlVaultIndexFailed
                    })
                }
            } else {
                vault.discard(item)
                if (!task.confidential && status == DownloadService.FAILED) b.toast(DownloadOutput.message(error))
            }
        }
        b.toast(T.dlVaultStarted)
        askNotifications()
        DownloadService.enqueue(b.activity, task)
    }

    private fun askNotifications() {
        if (askedNotifications || Build.VERSION.SDK_INT < 33) return
        askedNotifications = true
        if (b.activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            b.activity.requestPermissions(listOf(Manifest.permission.POST_NOTIFICATIONS)) {}
        }
    }

    private fun save(t: Transfer, name: String, mime: String, chosen: Uri?, total: Long, source: String) {
        if (t !in pending) return
        // Without it "Open" stops working for a file saved where the user chose once the device restarts.
        if (chosen != null) catching {
            b.activity.contentResolver.takePersistableUriPermission(chosen,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
        b.activity.lifecycleScope.launch {
            val id = catching { b.db.io { addDownload(name, mime, source, t.category) } }.getOrElse {
                android.util.Log.w("Antite", "download not added to the list", it)
                if (t in pending) b.toast(T.downloadFailureStart)
                abandon(t)
                return@launch
            }
            if (!handOff(t)) {
                catching { b.db.io { deleteDownload(id) } }.onFailure { android.util.Log.w("Antite", "unused download row not removed", it) }
                abandon(t)
                return@launch
            }
            val path = t.folder?.let { "${Environment.DIRECTORY_DOWNLOADS}/$it" }
            val task = DownloadService.Task(id, name, mime, total, chosen, t.body, category = t.category, relativePath = path,
                expectedLength = if (t.body is java.io.ByteArrayInputStream) total else -1)
            task.onDone = { status, error ->
                if (!task.confidential && status == DownloadService.FAILED) b.toast(DownloadOutput.message(error))
            }
            DownloadService.enqueue(b.activity, task)
            b.toast(T.downloadStarted(name = name))
            askNotifications()
            revision.intValue++
        }
    }

    fun cancel(e: Entry) = DownloadService.cancel(e.id)

    fun open(e: Entry) {
        val url = e.url ?: return b.toast(T.downloadNotReady)
        try {
            b.activity.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(url), mime(e))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (ex: Exception) {
            b.toast(T.downloadNoApp)
        }
    }

    fun share(e: Entry) {
        val url = e.url ?: return
        b.activity.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND)
            .setType(mime(e))
            .putExtra(Intent.EXTRA_STREAM, Uri.parse(url))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null))
    }

    companion object {
        internal fun downloadName(name: String): String {
            val clean = name.map { if (it.isISOControl() || it in "\\/:*?\"<>|") '_' else it }.joinToString("").trim().trim('.')
            if (clean.isBlank()) return "download"
            if (clean.codePointCount(0, clean.length) <= 60 && clean.length <= 100) return clean
            val suffix = clean.substringAfterLast('.', "").takeIf { it.length in 1..16 && it.all(Char::isLetterOrDigit) }
            val extension = suffix?.let { ".$it" }.orEmpty()
            val points = minOf(clean.codePointCount(0, clean.length), 60 - extension.length)
            val end = minOf(clean.offsetByCodePoints(0, points), 100 - extension.length)
            val safeEnd = if (clean[end - 1].isHighSurrogate()) end - 1 else end
            return clean.substring(0, safeEnd) + extension
        }
        fun status(e: Entry): String {
            DownloadService.indexFailures[e.id]?.let { return DownloadOutput.message(it) }
            return when (e.extra?.split('|')?.firstOrNull()) {
                DownloadService.DONE -> T.downloadStatusDone
                DownloadService.FAILED -> e.extra?.split('|')?.getOrNull(4)?.takeIf(String::isNotEmpty)
                    ?.let { DownloadOutput.message(it) } ?: T.downloadStatusFailed
                DownloadService.CANCELLED -> T.downloadStatusCancelled
                else -> when (val p = DownloadService.progress[e.id]) {
                    null -> if (DownloadService.isActive(e.id)) T.downloadStatusLoading else T.downloadStatusFailed
                    -1f -> T.downloadStatusLoading
                    else -> T.downloadStatusPercent(percent = (p * 100).toInt())
                }
            }
        }

        fun loading(e: Entry) = DownloadService.isActive(e.id)

        fun mime(e: Entry): String = e.extra?.split('|')?.getOrNull(1)?.ifEmpty { null } ?: "*/*"

        fun source(e: Entry): String = e.extra?.split('|')?.getOrNull(2) ?: ""

        fun size(e: Entry): Long = e.extra?.split('|')?.getOrNull(3)?.toLongOrNull() ?: -1

        fun done(e: Entry) = e.extra?.split('|')?.firstOrNull() == DownloadService.DONE && e.url != null

        const val TARGET_VAULT = 1
        const val TARGET_ASK = 2

        fun media(e: Entry) = mime(e).let { it.startsWith("image/") || it.startsWith("video/") }
    }
}
