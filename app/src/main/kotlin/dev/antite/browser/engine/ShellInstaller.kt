package dev.antite.browser.engine

import android.app.ActivityManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import androidx.core.content.IntentCompat
import dev.antite.browser.l10n.T
import dev.antite.browser.lang.catching
import java.io.File

object ShellInstaller {
    internal class Pending(val id: Int, val confirmation: Intent? = null)
    internal val session = MutableStateFlow<Pending?>(null)

    internal fun finish(id: Int) {
        val old = session.value ?: return
        if (old.id == id) session.compareAndSet(old, null)
    }

    internal fun confirm(context: Context) {
        val pending = session.value ?: return
        val intent = pending.confirmation ?: return
        catching { context.startActivity(Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { Log.w("Antite", "could not resume package installer", it) }
    }

    internal fun restoreSession(context: Context) {
        if (UpdateDownloads.shellState.busy) return
        val old = session.value
        val pending = context.packageManager.packageInstaller.mySessions.firstOrNull {
            it.appPackageName == context.packageName && it.isCommitted
        }
        if (!UpdateDownloads.shellState.busy && old?.id != pending?.sessionId) {
            session.compareAndSet(old, pending?.let { Pending(it.sessionId) })
        }
    }

    private fun apkFile(context: Context, version: Int) =
        File(context.cacheDir, "shell").apply { mkdirs() }.resolve("antite-$version.apk")

    internal fun cached(context: Context, version: Int): Boolean {
        val state = EngineUpdates.state(context)
        val hash = state.getString("shellHash", null) ?: return false
        return verifiedFile(apkFile(context, version), Artifact(emptyList(), state.getLong("shellSize", -1), hash))
    }

    // Downloads and verifies the APK, then hands it to the system installer, which asks the user to confirm.
    fun install(context: Context, offer: ShellOffer, progress: (done: Long, total: Long) -> Unit = { _, _ -> }) {
        val apk = apkFile(context, offer.version)
        File(context.cacheDir, "shell").listFiles()?.filter { it != apk }?.forEach { it.delete() }
        downloadVerified(EngineUpdates.fetcher, offer.apk, apk) { progress(it, offer.apk.size) }
        val pi = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(apk.length())
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
        }
        val id = pi.createSession(params)
        try {
            pi.openSession(id).use { session ->
                session.openWrite("base.apk", 0, apk.length()).use { out ->
                    apk.inputStream().use { it.copyTo(out) }
                    session.fsync(out)
                }
                val status = PendingIntent.getBroadcast(
                    context, id, Intent(context, ShellInstallReceiver::class.java),
                    PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                this.session.value = Pending(id)
                session.commit(status.intentSender)
            }
        } catch (e: Exception) {
            finish(id)
            catching { pi.abandonSession(id) }
            throw e
        }
    }
}

class ShellInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val id = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        if (status != PackageInstaller.STATUS_PENDING_USER_ACTION) ShellInstaller.finish(id)
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java) ?: return
                if (id < 0 || ShellInstaller.session.value?.let { it.id != id } == true) return
                ShellInstaller.session.value = ShellInstaller.Pending(id, confirm)
                // Android 10+ silently blocks starting the system confirmation while the browser is not on screen.
                val shown = ActivityManager.RunningAppProcessInfo().also { ActivityManager.getMyMemoryState(it) }
                    .importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
                if (shown) ShellInstaller.confirm(context)
                else EngineUpdates.notify(context, EngineUpdates.NOTIFY_SHELL, T.updatesShellReady, T.updatesShellReadyText, confirm)
            }
            PackageInstaller.STATUS_SUCCESS -> Unit
            else -> {
                val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                Log.w("Antite", "shell update failed: $status $message")
                EngineUpdates.state(context).edit()
                    .putString("lastError", T.shellInstallFailed(reason = message ?: status)).apply()
            }
        }
    }
}
