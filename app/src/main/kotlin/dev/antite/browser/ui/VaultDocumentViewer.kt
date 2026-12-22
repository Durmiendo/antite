package dev.antite.browser.ui

import android.graphics.Typeface
import android.widget.TextView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.antite.browser.data.ReviewToggle
import dev.antite.browser.Browser
import dev.antite.browser.data.FORMATTING_LIMIT
import dev.antite.browser.data.MediaVault
import dev.antite.browser.data.VaultDocument
import dev.antite.browser.data.formatJson
import dev.antite.browser.data.readText
import dev.antite.browser.l10n.T
import dev.antite.browser.lang.catching
import dev.antite.browser.platform.DocumentPdf
import dev.antite.browser.platform.highlightJson
import dev.antite.browser.platform.markdown
import dev.antite.browser.platform.staticHtml
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext
import me.saket.telephoto.zoomable.rememberZoomableState
import me.saket.telephoto.zoomable.zoomable

@Composable
internal fun VaultDocumentViewer(b: Browser, item: MediaVault.Item, kind: VaultDocument, close: () -> Unit) {
    val p = LocalPalette.current
    var source by remember(item.id) { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().background(p.background).pointerInput(Unit) {}.systemBarsPadding()) {
        Row(Modifier.fillMaxWidth().background(p.toolbar), verticalAlignment = Alignment.CenterVertically) {
            Text(T.actionBack, color = p.accent, modifier = Modifier.clickable(onClick = close).padding(16.dp))
            Text(item.name, color = p.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            if (kind != VaultDocument.PDF && kind != VaultDocument.TXT && item.size <= FORMATTING_LIMIT) {
                Text(if (source) T.vaultPreview else T.vaultSource, color = p.accent,
                    modifier = Modifier.clickable { source = !source }.padding(16.dp))
            }
        }
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            key(item.id, source) {
                if (kind == VaultDocument.PDF) PdfPages(b, item)
                else TextDocument(b, item, kind, source)
            }
        }
    }
}

@Composable
private fun TextDocument(b: Browser, item: MediaVault.Item, kind: VaultDocument, source: Boolean) {
    val p = LocalPalette.current
    var text by remember { mutableStateOf<CharSequence?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(p) {
        catching {
            withContext(Dispatchers.IO) {
                val raw = b.mediaVault.readText(item) ?: return@withContext null
                when {
                    source || item.size > FORMATTING_LIMIT || raw.length > FORMATTING_LIMIT -> raw
                    kind == VaultDocument.JSON -> highlightJson(formatJson(raw), p.accent.toArgb(), p.secure.toArgb())
                    kind == VaultDocument.MD -> markdown(raw)
                    kind == VaultDocument.HTML -> staticHtml(raw)
                    else -> raw
                }
            }
        }.onSuccess {
            if (it == null) error = T.vaultTextLimit else text = it
        }.onFailure { error = T.vaultDocumentError }
    }
    val content = text
    val wrap = kind != VaultDocument.TXT || b.prefs.bool(ReviewToggle.Wrap.key, ReviewToggle.Wrap.default)
    when {
        error != null -> Text(error.orEmpty(), color = p.text)
        content == null -> CircularProgressIndicator(color = p.accent)
        else -> AndroidView(modifier = Modifier.fillMaxSize().padding(16.dp), factory = { context ->
            TextView(context).apply {
                setTextIsSelectable(true)
                isSaveEnabled = false
                textSize = 16f
                if (source || kind == VaultDocument.JSON) typeface = Typeface.MONOSPACE
                setHorizontallyScrolling(!wrap)
                isVerticalScrollBarEnabled = true
                isHorizontalScrollBarEnabled = !wrap
            }
        }, update = {
            it.setTextColor(p.text.toArgb())
            it.text = content
        })
    }
}

@Composable
private fun PdfPages(b: Browser, item: MediaVault.Item) {
    val p = LocalPalette.current
    var pdf by remember { mutableStateOf<DocumentPdf?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(item.id) {
        var document: DocumentPdf? = null
        try {
            catching {
                withContext(Dispatchers.IO) {
                    document = DocumentPdf(b.activity, b.mediaVault.reader(item))
                }
            }.onFailure { failed = true }
            pdf = document
            if (document != null) awaitCancellation()
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { document?.close() }
        }
    }
    val doc = pdf
    when {
        failed || doc?.count == 0 -> Text(T.vaultDocumentError, color = p.text)
        doc == null -> CircularProgressIndicator(color = p.accent)
        else -> BoxWithConstraints(Modifier.fillMaxSize()) {
            val width = constraints.maxWidth
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(doc.count) { i -> PdfPage(doc, i, width) }
            }
        }
    }
}

@Composable
private fun PdfPage(doc: DocumentPdf, index: Int, width: Int) {
    val p = LocalPalette.current
    var image by remember(width) { mutableStateOf<ImageBitmap?>(null) }
    var failed by remember(width) { mutableStateOf(false) }
    LaunchedEffect(width) {
        catching { withContext(Dispatchers.IO) { doc.page(index, width).asImageBitmap() } }
            .onSuccess { image = it }.onFailure { failed = true }
    }
    val bitmap = image
    if (bitmap == null) {
        Box(Modifier.fillMaxWidth().height(360.dp), contentAlignment = Alignment.Center) {
            if (failed) Text(T.vaultDocumentError, color = p.text) else CircularProgressIndicator(color = p.accent)
        }
    } else {
        Image(bitmap, null, modifier = Modifier.fillMaxWidth().zoomable(rememberZoomableState()))
    }
}
