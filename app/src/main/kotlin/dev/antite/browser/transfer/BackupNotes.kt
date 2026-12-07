package dev.antite.browser.transfer

import android.content.Context

// How to open a backup without the browser: QA.md with the script in it, from the app's assets. It goes into the
// backup in the open and, if the user wants, into a file of its own next to it.
object BackupNotes {
    fun text(context: Context): String {
        fun asset(name: String) = context.assets.open("backup/$name").use { String(it.readBytes()) }
        return asset("QA.md").replace("{{SCRIPT}}", asset("open_antite.py").trimEnd())
    }
}
