package dev.antite.browser

import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import androidx.lifecycle.lifecycleScope
import dev.antite.browser.data.Secure
import dev.antite.browser.lang.catching
import dev.antite.browser.l10n.T
import dev.antite.browser.transfer.BackupNotes
import dev.antite.browser.transfer.TransferActivity
import dev.antite.keys.BackupCipher
import dev.antite.keys.KeyRing
import dev.antite.keys.SyllablePhrase
import dev.antite.keys.WrongPasswordException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream

// Export and import of all the data (TransferActivity does the work). The file's password is the user's own or one of
// syllables made here; QA.md, how to open the file without the browser, can be saved next to it.

private const val PHRASE_LENGTH = 12

private fun Browser.startTransfer(export: Boolean, uri: Uri, password: CharArray) {
    captureThumb(current)
    val secret = password.copyOf()
    password.fill(' ')
    saveBeforeLeaving {
        activity.startActivity(TransferActivity.intent(activity, export, uri, secret))
        main.postDelayed({ System.exit(0) }, 300)
    }.invokeOnCompletion { secret.fill(' ') }
}

internal fun exportAll(b: Browser) {
    val name = "antite-" + java.time.LocalDate.now() + ".antite"
    b.activity.createDocument(name, "application/octet-stream") { uri ->
        if (uri == null) return@createDocument
        var started = false
        fun drop() {
            if (!started) try { DocumentsContract.deleteDocument(b.activity.contentResolver, uri) } catch (e: IOException) { false }
        }
        fun start(password: CharArray) {
            started = true
            saveNotes(b) { b.startTransfer(true, uri, password) }
        }
        // A button's dialog is dismissed after its action: only leaving without a choice drops the file.
        var chosen = false
        b.show(UiDialog.Message(T.transferFilePassword, T.transferPasswordKindNote, buttons = listOf(
            DialogButton(T.transferPasswordOwn) {
                chosen = true
                ownPassword(b, ::start, ::drop)
            },
            DialogButton(T.transferPasswordSyllables) {
                chosen = true
                syllablePassword(b, ::start, ::drop)
            },
        ), onDismiss = { if (!chosen) drop() }))
    }
}

private fun ownPassword(b: Browser, start: (CharArray) -> Unit, drop: () -> Unit) {
    var started = false
    b.show(UiDialog.Form(T.transferFilePassword, T.transferFilePasswordNote, listOf(
        FormField(T.promptPassword, kind = FormField.Kind.PASSWORD),
        FormField(T.transferRepeatPassword, kind = FormField.Kind.PASSWORD),
    ), T.transferExportAction, { v ->
        when {
            v[0].isEmpty() -> b.toast(T.transferEnterPassword).let { false }
            v[0] != v[1] -> b.toast(T.transferPasswordsDiffer).let { false }
            else -> {
                started = true
                start(v[0].toCharArray())
                true
            }
        }
    }, onDismiss = { if (!started) drop() }))
}

private fun syllablePassword(b: Browser, start: (CharArray) -> Unit, drop: () -> Unit) {
    val phrase = SyllablePhrase.generate(PHRASE_LENGTH).joinToString(" ")
    var picked = false
    b.show(UiDialog.Message(T.transferPhraseTitle, phrase + "\n\n" + T.transferPhraseNote, buttons = listOf(
        DialogButton(T.transferPhraseOther) {
            picked = true
            syllablePassword(b, start, drop)
        },
        DialogButton(T.transferPhraseDone) {
            picked = true
            start(phrase.toCharArray())
        },
    ), onDismiss = { if (!picked) drop() }))
}

// The notes into a file of the user's choosing; then, saved or not, the export.
private fun saveNotes(b: Browser, then: () -> Unit) = b.activity.createDocument("QA.md", "text/markdown") { uri: Uri? ->
    if (uri == null) return@createDocument then()
    b.activity.lifecycleScope.launch {
        withContext(Dispatchers.IO) {
            try {
                b.activity.contentResolver.openOutputStream(uri)?.use { it.write(BackupNotes.text(b.activity).toByteArray()) }
            } catch (e: IOException) {
                Log.w("Antite", "QA.md not written", e)
            }
        }
        then()
    }
}

// A syllable password is the one it was made as, whatever the case and the signs between its syllables, with one
// wrong syllable put right; any other password is taken as typed.
internal fun backupPassword(typed: String): CharArray =
    when (val r = SyllablePhrase.read(typed)) {
        is SyllablePhrase.Read.Ok -> try {
            SyllablePhrase.encode(r.secret).joinToString(" ").toCharArray()
        } finally {
            r.secret.fill(0)
        }
        else -> typed.toCharArray()
    }

internal fun checkBackupPassword(input: InputStream, password: CharArray, kdf: KeyRing.Kdf) {
    input.use { source -> BackupCipher.decrypt(source, password, kdf).use { it.read() } }
}

internal fun verifiedPassword(typed: String, kdf: KeyRing.Kdf, open: () -> InputStream): CharArray {
    var candidate = typed.toCharArray()
    var accepted = false
    try {
        try {
            checkBackupPassword(open(), candidate, kdf)
        } catch (wrong: WrongPasswordException) {
            val normalized = backupPassword(typed)
            val same = normalized.contentEquals(candidate)
            candidate.fill(' ')
            candidate = normalized
            if (same) throw wrong
            checkBackupPassword(open(), candidate, kdf)
        }
        accepted = true
        return candidate
    } finally {
        if (!accepted) candidate.fill(' ')
    }
}

internal fun importAll(b: Browser) = b.activity.openDocument(listOf("application/octet-stream")) { uri ->
    if (uri == null) return@openDocument
    b.show(UiDialog.Form(T.transferPasswordOfFile, null, listOf(FormField(T.promptPassword, kind = FormField.Kind.PASSWORD)), T.actionNext, { v ->
        val typed = v[0]
        b.activity.lifecycleScope.launch {
            val result = withContext(Dispatchers.Default) {
                catching {
                    verifiedPassword(typed, Secure.Argon2) {
                        b.activity.contentResolver.openInputStream(uri) ?: throw IOException("backup unavailable")
                    }
                }
            }
            val password = result.getOrElse {
                return@launch b.toast(if (it is WrongPasswordException) T.transferWrongPassword else T.transferNotABackup)
            }
            b.show(UiDialog.Message(T.transferReplaceTitle,
                T.transferReplaceText,
                buttons = listOf(DialogButton(T.actionCancel) { password.fill(' ') },
                    DialogButton(T.transferImportAction) { b.startTransfer(false, uri, password) }),
                onDismiss = { password.fill(' ') }))
        }
        true
    }))
}
