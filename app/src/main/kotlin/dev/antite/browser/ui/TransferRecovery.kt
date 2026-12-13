package dev.antite.browser.ui

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import dev.antite.browser.AntiteApp
import dev.antite.browser.MainActivity
import dev.antite.browser.l10n.L10n
import dev.antite.browser.platform.AndroidLanguage
import dev.antite.browser.l10n.T
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun MainActivity.showTransferRecovery(app: AntiteApp, failure: Throwable) = setContent {
    AntiteTheme(dark = true, oled = false) {
        var reason by remember { mutableStateOf(failure) }
        var retrying by remember { mutableStateOf(false) }
        Column(Modifier.fillMaxSize().padding(32.dp), verticalArrangement = Arrangement.Center) {
            val message = if (reason is dev.antite.browser.transfer.DataTransfer.Busy) T.transferAnotherRunning
                else reason.message ?: reason.javaClass.simpleName
            Text(T.transferRecoveryFailed(reason = message), color = LocalPalette.current.text)
            TextButton(enabled = !retrying, onClick = {
                retrying = true
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { app.recoverTransfer() }
                    val remaining = app.recoveryFailure
                    if (remaining == null) {
                        L10n.init(AndroidLanguage(app))
                        recreate()
                    } else {
                        reason = remaining
                        retrying = false
                    }
                }
            }) { Text(T.actionRetry) }
        }
    }
}
