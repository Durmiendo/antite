package dev.antite.browser.platform

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.os.CancellationSignal
import dev.antite.keys.VaultFile
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException

internal object PickerPreview {
    fun render(context: Context, type: String, size: Int, signal: CancellationSignal?,
               reader: () -> VaultFile.Reader): ByteArray {
        signal?.throwIfCanceled()
        val target = size.coerceIn(96, 512)
        val bitmap = when {
            type.startsWith("image/") -> image(target, signal, reader)
            type.startsWith("video/") -> reader().use { video(it, target) }
            type == "application/pdf" -> DocumentPdf(context, reader()).use { it.page(0, target) }
            else -> null
        } ?: throw FileNotFoundException("no preview")
        try {
            signal?.throwIfCanceled()
            val out = ByteArrayOutputStream()
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out)) throw FileNotFoundException("cannot encode preview")
            return out.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    private fun image(target: Int, signal: CancellationSignal?, reader: () -> VaultFile.Reader): Bitmap? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        reader().stream().use { BitmapFactory.decodeStream(it, null, options) }
        if (options.outWidth <= 0 || options.outHeight <= 0) return null
        signal?.throwIfCanceled()
        val edge = maxOf(options.outWidth, options.outHeight)
        options.inJustDecodeBounds = false
        options.inSampleSize = Integer.highestOneBit((edge / target).coerceAtLeast(1))
        return reader().stream().use { BitmapFactory.decodeStream(it, null, options) }
    }

    private fun video(reader: VaultFile.Reader, target: Int) = MediaMetadataRetriever().use { video ->
        video.setDataSource(object : MediaDataSource() {
            override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int) = reader.read(position, buffer, offset, size)
            override fun getSize() = reader.length
            override fun close() = Unit
        })
        video.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, target, target)
    }
}
