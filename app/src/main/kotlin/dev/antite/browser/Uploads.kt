package dev.antite.browser

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import dev.antite.browser.data.CategoryId
import dev.antite.browser.data.MediaVault
import dev.antite.browser.data.Secure
import dev.antite.browser.lang.catching
import dev.antite.keys.VaultFile
import dev.antite.keys.deleteTree
import dev.antite.keys.output
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

// GeckoView turns a picked content:// file into a storage path the app may not read (scoped storage), so the site
// gets no file; like Fenix, the picked files are copied into the app cache and handed over as file:// instead.
object Uploads {
    private const val KEEP_MS = 24 * 60 * 60 * 1000L
    @OptIn(ExperimentalCoroutinesApi::class)
    private val vaultIo = Dispatchers.IO.limitedParallelism(1)
    private val cleanupScope = CoroutineScope(SupervisorJob() + vaultIo)
    @Volatile
    private var cleanup: Job? = null

    suspend fun copy(context: Context, uris: List<Uri>): List<Uri> = withContext(Dispatchers.IO) {
        val disk = Secure.disk(context)
        val root = File(context.cacheDir, "uploads")
        val now = System.currentTimeMillis()
        catching { disk.children(root).filter { now - disk.modified(it) > KEEP_MS }.forEach { disk.deleteTree(it) } }
            .onFailure { Log.w("Antite", "old upload copies not deleted", it) }
        uris.mapIndexedNotNull { i, uri ->
            catching {
                val dir = File(root, "$now-$i").also { disk.mkdirs(it) }
                val file = File(dir, name(context, uri))
                context.contentResolver.openInputStream(uri)!!.use { input ->
                    disk.output(file, sync = false).use { input.copyTo(it) }
                }
                Uri.fromFile(file)
            }.getOrNull()
        }
    }

    // A storage file given to a site: decrypted into the cache only for as long as the app is on screen; wipe()
    // overwrites and deletes these copies when it leaves.
    suspend fun fromVault(context: Context, vault: MediaVault, items: List<MediaVault.Item>, category: CategoryId?): List<Uri> = withContext(vaultIo) {
        cleanup?.join()
        val disk = Secure.disk(context)
        items.mapNotNull { item ->
            ensureActive()
            val dir = File(vaultDirectory(context, category), UUID.randomUUID().toString())
            val leaf = item.name.substringAfterLast('/').takeUnless { it.isBlank() || it == "." || it == ".." } ?: "file"
            val file = File(dir, leaf)
            var complete = false
            try {
                catching {
                    disk.mkdirs(dir)
                    vault.reader(item).stream().use { input ->
                        disk.output(file, sync = false).use { output ->
                            val buffer = ByteArray(64 * 1024)
                            try {
                                while (true) {
                                    ensureActive()
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    output.write(buffer, 0, count)
                                }
                            } finally {
                                buffer.fill(0)
                            }
                        }
                    }
                    complete = true
                    Uri.fromFile(file)
                }.getOrNull()
            } finally {
                if (!complete) wipeTree(context, dir)
            }
        }
    }

    fun wipe(context: Context): Job {
        val app = context.applicationContext
        return cleanupScope.launch { wipeTree(app, File(app.cacheDir, VAULT_DIR)) }.also { cleanup = it }
    }

    fun wipeCategory(context: Context, category: CategoryId) {
        val app = context.applicationContext
        cleanup = cleanupScope.launch { wipeTree(app, vaultDirectory(app, category)) }
    }

    private fun vaultDirectory(context: Context, category: CategoryId?) =
        File(File(context.cacheDir, VAULT_DIR), category?.let { "category-${it.value}" } ?: "unscoped")

    private fun wipeTree(context: Context, root: File) {
        val disk = Secure.disk(context)
        fun walk(f: File) {
            if (disk.isDirectory(f)) {
                disk.children(f).forEach(::walk)
                catching { disk.delete(f) }.onFailure { Log.w("Antite", "upload folder not deleted", it) }
            } else catching { VaultFile.wipe(disk, f) }.onFailure { e ->
                Log.w("Antite", "upload copy not wiped", e)
                catching { disk.delete(f) }
            }
        }
        catching { if (disk.exists(root)) walk(root) }.onFailure { Log.w("Antite", "upload copies not cleaned", it) }
    }

    private const val VAULT_DIR = "uploads-vault"

    private fun name(context: Context, uri: Uri): String {
        val shown = catching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment
        return shown?.substringAfterLast('/')?.takeIf { it.isNotBlank() && it != "." && it != ".." } ?: "file"
    }
}
