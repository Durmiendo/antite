package dev.antite.browser

import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import dev.antite.browser.data.PickerSession
import dev.antite.browser.data.Prefs
import dev.antite.browser.l10n.T
import dev.antite.browser.lang.catching
import dev.antite.browser.ui.AntiteTheme
import dev.antite.browser.ui.PasswordDialog

class PickerUnlockActivity : ComponentActivity() {
    private var pending: PickerSession? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (!PickerSession.enabled(this) || (application as AntiteApp).recoveryFailure != null) return finish()
        val session = catching { PickerSession(applicationContext) }.getOrElse { return finish() }
        pending = session
        val prefs = Prefs(this)
        confirmStorageAccess(session.mode, password = { next ->
            var accepted = false
            val dialog = UiDialog.Password(T.vaultPickerUnlock, onSubmit = { chars, done ->
                val bytes = chars.toSecretBytes()
                keyWork({ session.password(bytes) }) { error ->
                    if (isFinishing || isDestroyed) return@keyWork
                    accepted = error == null
                    done(error)
                    if (accepted) {
                        setContent {}
                        next()
                    }
                }
            })
            setContent {
                AntiteTheme(prefs.isDark(), prefs.isOled()) {
                    PasswordDialog(dialog) { if (!accepted) finish() }
                }
            }
        }, device = { next ->
            Auth.require(this, T.vaultPickerUnlock, next, {
                if (getSystemService(android.app.KeyguardManager::class.java)?.isDeviceSecure != true)
                    Toast.makeText(this, T.authNeedScreenLock, Toast.LENGTH_LONG).show()
                finish()
            }, strict = true)
        }) {
            if (!isFinishing && !isDestroyed && PickerSession.grant(session)) {
                pending = null
                setResult(RESULT_OK)
            }
            finish()
        }
    }

    override fun onDestroy() {
        pending?.close()
        super.onDestroy()
    }
}
