package dev.antite.engine.gecko

import android.net.Uri
import android.os.Handler
import android.util.Base64
import android.util.Log
import dev.antite.engine.DownloadRequest
import dev.antite.engine.TabCallbacks
import org.json.JSONObject
import org.mozilla.gecko.util.GeckoBundle
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebExtensionController
import org.mozilla.geckoview.queryImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

internal fun installPageMessages(controller: WebExtensionController, url: String, id: String, done: (WebExtension) -> Unit) {
    controller.ensureBuiltIn(url, id).accept({ installed ->
        val extension = installed ?: return@accept
        if (extension.metaData.allowedInPrivateBrowsing) done(extension)
        else controller.setAllowedInPrivateBrowsing(extension, true).accept({ done(it ?: extension) }, {
            Log.w("Antite", "images extension private access failed", it)
            done(extension)
        })
    }, { Log.w("Antite", "page messages installation failed", it) })
}

internal class GeckoPageMessages(private val callbacks: TabCallbacks, private val main: Handler) :
    WebExtension.MessageDelegate {
    private class Transfer(val id: Int, val session: GeckoSession, val url: String, val done: (DownloadRequest?) -> Unit) {
        val bytes = ByteArrayOutputStream()
        var type = ""
        var length = 0
        var timeout: Runnable? = null
    }

    private var transfer: Transfer? = null
    private var nextId = 0

    fun attach(session: GeckoSession, extension: WebExtension) {
        if (!session.settings.usePrivateMode) session.webExtensionController.setMessageDelegate(extension, this, "antite")
    }

    override fun onMessage(app: String, message: Any, sender: WebExtension.MessageSender): GeckoResult<Any>? {
        val m = message as? JSONObject ?: return null
        if (app != "antite" || !callbacks.active()) return null
        val page = m.optString("page")
        if (Uri.parse(page).host == null) return null
        val theme = m.optJSONArray("theme")
        val color = if (theme == null || theme.length() < 3) null
        else android.graphics.Color.rgb(theme.optInt(0), theme.optInt(1), theme.optInt(2))
        callbacks.onPageMeta(page, m.optString("icon").ifEmpty { null }, color)
        return null
    }

    fun save(session: GeckoSession, url: String?, done: (DownloadRequest?) -> Unit) {
        if (!callbacks.active()) {
            done(null)
            return
        }
        url?.let(::dataImage)?.let { image ->
            done(image)
            return
        }
        close()
        val r = Transfer(++nextId, session, url.orEmpty(), done)
        transfer = r
        r.timeout = Runnable { if (transfer === r) complete(r, null) }.also { main.postDelayed(it, 30_000) }
        val open = message(r, "open").apply { putString("key", url?.let { "${it.length}:${it.hashCode()}" }) }
        query(r, open) { header ->
            r.type = header.getString("type").orEmpty()
            r.length = header.getInt("size")
            if (!r.type.startsWith("image/") || r.length !in 1..MAX_BYTES) complete(r, null)
            else next(r)
        }
    }

    private fun next(r: Transfer) {
        query(r, message(r, "next")) { result ->
            val chunk = result.getString("chunk").orEmpty()
            if (chunk.isEmpty()) return@query complete(r, r.bytes.toByteArray().takeIf { it.size == r.length })
            if (chunk.length > 65536) return@query complete(r, null)
            val bytes = try { Base64.decode(chunk, Base64.NO_WRAP) } catch (_: IllegalArgumentException) { return@query complete(r, null) }
            if (r.bytes.size() + bytes.size > r.length) return@query complete(r, null)
            r.bytes.write(bytes)
            next(r)
        }
    }

    private fun query(r: Transfer, message: GeckoBundle, accept: (GeckoBundle) -> Unit) {
        r.session.queryImage(message).accept({ result ->
            if (transfer === r) {
                if (result != null && callbacks.active()) accept(result)
                else complete(r, null)
            }
        }, { if (transfer === r) complete(r, null) })
    }

    private fun message(r: Transfer, kind: String) = GeckoBundle(3).apply {
        putInt("id", r.id)
        putString("kind", kind)
    }

    private fun complete(r: Transfer, bytes: ByteArray?) {
        transfer = null
        r.timeout?.let(main::removeCallbacks)
        r.session.queryImage(message(r, "close")).accept({}, {})
        r.done(bytes?.let { DownloadRequest(r.url, null, r.type, ByteArrayInputStream(it), it.size.toLong()) })
    }

    fun close() {
        transfer?.let { complete(it, null) }
    }

    companion object {
        private const val MAX_BYTES = 48 * 1024 * 1024
    }
}
