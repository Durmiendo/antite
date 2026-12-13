package dev.antite.browser.data

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.DocumentsContract
import dev.antite.browser.lang.catching
import dev.antite.browser.platform.ReadDescriptor
import dev.antite.keys.KeyRing
import dev.antite.keys.VaultFile
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID

internal class PickerSession(private val app: Context) : AutoCloseable {
    private val epoch = generation
    private val off = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF) expire(this@PickerSession)
        }
    }
    private val dir = File(app.filesDir, "vault")
    private val disk = Secure.disk(app)
    private val keys = Secure.pickerKeys(app)
    val mode = keys.mode
    private var deadline = 0L
    private val screen = app.getSystemService(KeyguardManager::class.java)
    private val readers = mutableSetOf<ReadDescriptor>()
    private val ids = mutableMapOf<VaultEntryId, String>()
    private val index = File(dir, "index.box")
    @Volatile private var closed = false

    @Synchronized
    fun password(bytes: ByteArray) {
        try {
            check(!closed)
            keys.unlock(bytes)
        } finally {
            bytes.fill(0)
        }
    }

    private fun valid() = !closed && current === this && SystemClock.elapsedRealtime() < deadline &&
        screen?.isDeviceLocked == false && enabled(app) && mode == Secure.ring(app).mode

    @Synchronized
    fun entries(): Map<String, VaultEntry> {
        if (!valid()) return emptyMap()
        if (!disk.exists(index)) return emptyMap()
        val contents = readIndex()
        return (contents.folders + contents.items.filter { it.id in contents.keys }).associateBy {
            ids.getOrPut(it.id) { UUID.randomUUID().toString() }
        }
    }

    private fun readIndex() = keys.withKey(KeyRing.VAULT) {
        VaultIndex.read(disk, index, it).also { contents ->
            if (contents.raw) {
                contents.keys.values.forEach { bytes -> bytes.fill(0) }
                throw FileNotFoundException("vault upgrade required")
            }
        }
    }

    @Synchronized
    fun open(id: String): android.os.ParcelFileDescriptor {
        if (!valid()) throw FileNotFoundException()
        val contents = readIndex()
        val item = contents.items.firstOrNull { ids[it.id] == id } ?: throw FileNotFoundException()
        val key = keys.withKey(KeyRing.VAULT) { VaultIndex.fileKey(it, item.id, contents.keys[item.id]) }
        val descriptor = ReadDescriptor(VaultFile.Reader(disk, File(dir, "${item.id}.enc"), key), ::valid)
        readers.removeAll { it.released }
        readers.add(descriptor)
        return descriptor.open(app)
    }

    @Synchronized
    override fun close() {
        closed = true
        keys.lock()
        readers.forEach { catching { it.close() } }
        readers.clear()
        ids.clear()
    }

    companion object {
        const val PREF = "vaultPicker"
        private const val TTL = 300_000L
        @Volatile private var generation = 0L
        @Volatile private var current: PickerSession? = null
        fun enabled(context: Context) = context.getSharedPreferences("antite", Context.MODE_PRIVATE).getBoolean(PREF, false)
        fun active() = current?.takeIf { it.valid() }

        @Synchronized
        fun grant(session: PickerSession): Boolean {
            if (session.closed || session.epoch != generation || !enabled(session.app) ||
                !session.keys.unlocked || session.mode != Secure.ring(session.app).mode) return false
            revoke()
            session.app.registerReceiver(session.off, IntentFilter(Intent.ACTION_SCREEN_OFF))
            session.deadline = SystemClock.elapsedRealtime() + TTL
            current = session
            Handler(Looper.getMainLooper()).postDelayed({ expire(session) }, TTL)
            notify(session.app)
            return true
        }

        @Synchronized
        private fun expire(session: PickerSession) {
            if (current === session) revoke()
        }

        @Synchronized
        fun revoke() {
            generation++
            val old = current ?: return
            current = null
            old.app.unregisterReceiver(old.off)
            old.close()
            notify(old.app)
        }

        fun notify(context: Context) {
            val authority = "${context.packageName}.vaultdocs"
            context.contentResolver.notifyChange(DocumentsContract.buildRootsUri(authority), null)
            context.contentResolver.notifyChange(DocumentsContract.buildChildDocumentsUri(authority, "root"), null)
        }
    }
}
