package dev.antite.browser

import android.app.KeyguardManager
import android.content.Intent
import androidx.lifecycle.lifecycleScope
import dev.antite.browser.data.CategoryId
import dev.antite.browser.data.Entry
import dev.antite.browser.l10n.T
import dev.antite.browser.service.Downloads
import dev.antite.browser.ui.vaultImported
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

// The secure storage behind its lock: the device unlock or the key ring password, its closing on return, and files
// coming into it from downloads and other apps.
class VaultAccess(private val b: Browser) {
    private var entering = false
    private val uploads = mutableMapOf<CategoryId?, Job>()

    fun upload(category: CategoryId?, work: suspend () -> Unit) {
        uploads.remove(category)?.cancel()
        uploads[category] = b.activity.lifecycleScope.launch { work() }
    }

    fun stopUploads() {
        uploads.values.forEach { it.cancel() }
        uploads.clear()
        Uploads.wipe(b.activity)
    }

    fun stopUploads(category: CategoryId) {
        uploads.remove(category)?.cancel()
        Uploads.wipeCategory(b.activity, category)
    }

    fun enter(cancelled: () -> Unit, show: () -> Unit) {
        if (entering) return
        entering = true
        unlock(cancelled = { entering = false; cancelled() }) {
            entering = false
            show()
        }
    }

    fun relock() {
        if (b.locks.returned()) b.lockKeys()
    }

    // A device without a screen lock has nothing to authenticate against; the vault opens and the pages warn about it.
    fun needsAuth(): Boolean =
        b.prefs.bool("vaultAuth", true) && b.activity.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true

    // Open for the interface: unlocked, or there is nothing to unlock with, so no locked screen is shown. With a
    // password key mode only the password opens it.
    val open: Boolean get() = if (b.ring.mode.usesPassword) b.mediaVault.opened else b.locks.vaultUnlocked || !needsAuth()

    fun unlock(cancelled: () -> Unit = {}, then: () -> Unit = {}) {
        val locks = b.locks
        if (b.ring.mode.usesPassword) {
            if (b.mediaVault.opened) return then()
            return b.askPassword(T.keysUnlock, { locks.vaultUnlocked = true; then() }, cancelled)
        }
        if (locks.vaultUnlocked) return then()
        if (!needsAuth()) {
            locks.vaultUnlocked = true
            return then()
        }
        Auth.require(b.activity, T.vaultUnlockReason, { locks.vaultUnlocked = true; then() }, cancelled, reuseRecent = false)
    }

    fun add(e: Entry) {
        if (!Downloads.done(e)) return
        b.mediaVault.add(e, b.prefs.bool("vaultDeleteOriginal", true)) { result ->
            b.downloads.revision.intValue++
            b.toast(when {
                result == null -> T.vaultMoveFailed
                result.moved -> T.vaultMovedIn
                else -> T.vaultAdded(count = 1)
            })
        }
    }

    // Files shared by another app go into the secure storage. Only content: addresses: a file: one could name the
    // browser's own files.
    fun takeShared(intent: Intent) {
        val clip = intent.clipData
        // The typed getters need Android 13; one file comes as a single value, several as a list.
        @Suppress("DEPRECATION")
        val extra = when (val v = intent.extras?.get(Intent.EXTRA_STREAM)) {
            is android.net.Uri -> listOf(v)
            is List<*> -> v.filterIsInstance<android.net.Uri>()
            else -> emptyList()
        }
        val uris = ((0 until (clip?.itemCount ?: 0)).mapNotNull { clip?.getItemAt(it)?.uri } + extra)
            .filter { it.scheme == "content" }.distinct()
        if (uris.isEmpty()) return b.toast(T.vaultNothingShared)
        b.toast(T.vaultAdding(count = uris.size))
        b.mediaVault.import(uris, null, false) { added, failed -> b.vaultImported(added, failed) }
    }
}

fun Browser.showVault() {
    vaultAccess.relock()
    vaultAccess.enter(cancelled = ::resumeLockedCategory) {
        overlay = Overlay.VAULT
        setToolbarHidden(0f)
    }
}
