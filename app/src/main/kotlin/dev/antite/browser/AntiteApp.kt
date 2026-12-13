package dev.antite.browser

import android.app.Application
import android.util.Log
import dev.antite.browser.engine.Engines
import dev.antite.browser.l10n.L10n
import dev.antite.browser.platform.AndroidLanguage
import dev.antite.browser.lang.catching
import dev.antite.browser.transfer.DataTransfer

class AntiteApp : Application() {
    @Volatile
    var recoveryFailure: Throwable? = null
        private set

    private val engineResources: String? by lazy {
        val store = Engines.store(this)
        store.active()?.let { store.resources(it).path }
    }

    override fun onCreate() {
        super.onCreate()
        val process = getProcessName()
        if (process == packageName) TabTiming.stage("app.recovery") {
            recoverTransfer()
        }
        if (process == packageName || process == "$packageName:transfer") TabTiming.stage("app.locales") {
            L10n.init(AndroidLanguage(this, useSavedLanguage = recoveryFailure == null))
        }
    }

    @Synchronized
    fun recoverTransfer() {
        recoveryFailure = catching { DataTransfer.recover(this) }
            .onFailure { Log.e("Antite", "transfer not recovered", it) }.exceptionOrNull()
        if (recoveryFailure == null) Uploads.wipe(this)
    }

    // Gecko reads omni.ja and built-in extensions from the package resource path.
    override fun getPackageResourcePath(): String = engineResources ?: super.getPackageResourcePath()
}
