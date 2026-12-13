package dev.antite.browser.platform

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import dev.antite.browser.lang.catching
import dev.antite.keys.VaultFile

internal class DocumentPdf(context: Context, reader: VaultFile.Reader) : AutoCloseable {
    private val renderer = ReadDescriptor(reader) { true }.open(context, pdf = true).let { fd ->
        catching { PdfRenderer(fd) }.onFailure { fd.close() }.getOrThrow()
    }
    val count = renderer.pageCount

    @Synchronized
    fun page(index: Int, width: Int): Bitmap = renderer.openPage(index).use { page ->
        val scale = minOf(width.coerceIn(1, 1800).toFloat() / page.width, 2400f / page.height)
        val bitmap = Bitmap.createBitmap((page.width * scale).toInt().coerceAtLeast(1),
            (page.height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.WHITE)
        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        bitmap
    }

    @Synchronized
    override fun close() = renderer.close()
}
