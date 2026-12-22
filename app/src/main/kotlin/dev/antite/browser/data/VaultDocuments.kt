package dev.antite.browser.data

import android.app.AuthenticationRequiredException
import android.app.PendingIntent
import android.content.Intent
import android.content.res.AssetFileDescriptor
import android.database.MatrixCursor
import android.graphics.Point
import android.os.CancellationSignal
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import dev.antite.browser.PickerUnlockActivity
import dev.antite.browser.l10n.L10n
import dev.antite.browser.l10n.T
import dev.antite.browser.platform.AndroidLanguage
import java.io.FileNotFoundException

class VaultDocuments : DocumentsProvider() {
    private val app get() = requireNotNull(context)
    private val title: String get() {
        if (!L10n.ready) L10n.init(AndroidLanguage(app))
        return "Antite · ${T.vaultTitle}"
    }
    private val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
        Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS)

    override fun onCreate() = true

    override fun queryRoots(projection: Array<out String>?): MatrixCursor {
        val fields = projection ?: arrayOf(Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE,
            Root.COLUMN_FLAGS, Root.COLUMN_ICON, Root.COLUMN_MIME_TYPES)
        return MatrixCursor(fields).apply {
            if (PickerSession.enabled(app)) addRow(fields.map {
                when (it) {
                    Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID -> "root"
                    Root.COLUMN_TITLE -> title
                    Root.COLUMN_FLAGS -> Root.FLAG_LOCAL_ONLY
                    Root.COLUMN_ICON -> app.applicationInfo.icon
                    Root.COLUMN_MIME_TYPES -> "*/*"
                    else -> null
                }
            })
        }
    }

    private fun checkEnabled() {
        if (!PickerSession.enabled(app)) throw FileNotFoundException()
    }

    private fun MatrixCursor.row(id: String, entry: VaultEntry?) {
        val item = entry as? MediaVault.Item
        addRow(columnNames.map {
            when (it) {
                Document.COLUMN_DOCUMENT_ID -> id
                Document.COLUMN_DISPLAY_NAME -> entry?.name ?: title
                Document.COLUMN_MIME_TYPE -> item?.pickerType() ?: Document.MIME_TYPE_DIR
                Document.COLUMN_SIZE -> item?.size
                Document.COLUMN_LAST_MODIFIED -> item?.time
                Document.COLUMN_FLAGS -> when {
                    item == null -> Document.FLAG_DIR_BLOCKS_OPEN_DOCUMENT_TREE
                    item.hasPickerPreview() -> Document.FLAG_SUPPORTS_THUMBNAIL
                    else -> 0
                }
                else -> null
            }
        })
    }

    override fun queryDocument(id: String, projection: Array<out String>?) = MatrixCursor(projection ?: columns).apply {
        checkEnabled()
        if (id == "root") row(id, null)
        else row(id, PickerSession.active()?.entries()?.get(id) ?: throw FileNotFoundException())
    }

    override fun queryChildDocuments(parent: String, projection: Array<out String>?, sort: String?): MatrixCursor {
        checkEnabled()
        val session = PickerSession.active() ?: throw AuthenticationRequiredException(
            SecurityException(T.vaultPickerUnlock),
            PendingIntent.getActivity(app, 0, Intent(app, PickerUnlockActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        )
        val entries = session.entries()
        val folder = if (parent == "root") null else (entries[parent] as? MediaVault.Folder)?.id ?: throw FileNotFoundException()
        return MatrixCursor(projection ?: columns).apply {
            entries.forEach { (id, entry) ->
                val location = when (entry) {
                    is MediaVault.Item -> entry.folder
                    is MediaVault.Folder -> entry.parent
                }
                if (location == folder) row(id, entry)
            }
            setNotificationUri(app.contentResolver, DocumentsContract.buildChildDocumentsUri("${app.packageName}.vaultdocs", "root"))
        }
    }

    override fun openDocumentThumbnail(id: String, sizeHint: Point, signal: CancellationSignal?): AssetFileDescriptor {
        signal?.throwIfCanceled()
        val session = PickerSession.active() ?: throw FileNotFoundException()
        val fd = session.thumbnail(id, maxOf(sizeHint.x, sizeHint.y), signal)
        return AssetFileDescriptor(fd, 0, AssetFileDescriptor.UNKNOWN_LENGTH)
    }

    override fun openDocument(id: String, mode: String, signal: CancellationSignal?): android.os.ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException()
        signal?.throwIfCanceled()
        return PickerSession.active()?.open(id) ?: throw FileNotFoundException()
    }
}
