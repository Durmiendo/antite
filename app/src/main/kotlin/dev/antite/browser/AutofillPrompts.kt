package dev.antite.browser

import androidx.lifecycle.lifecycleScope
import dev.antite.browser.data.CategoryId
import dev.antite.browser.lang.catching
import dev.antite.browser.l10n.T
import dev.antite.engine.Prompt
import kotlinx.coroutines.launch

object AutofillPrompts {
    fun saveLogin(b: Browser, category: CategoryId?, p: Prompt.SaveLogin, valid: () -> Boolean) {
        if (!valid() || !b.prefs.bool("passwordsSave", true)) return p.dismiss()
        val e = p.login
        b.activity.lifecycleScope.launch {
            val (never, existing) = catching { b.vault.io { isNever(e.origin) to existing(e.origin, e.username) } }
                .getOrElse { if (valid()) b.toast(T.autofillSaveFailed); return@launch p.dismiss() }
            if (!valid() || never) return@launch p.dismiss()
            val update = existing != null
            val user = e.username.ifEmpty { T.passwordNoUsername }
            var answer: String? = null
            val buttons = buildList {
                add(DialogButton(if (update) T.actionUpdate else T.actionSave) { answer = "save" })
                if (!update) add(DialogButton(T.passwordNeverForSite) { answer = "never" })
                add(DialogButton(T.actionNotNow))
            }
            b.showForCategory(category, UiDialog.Message(
                title = if (update) T.passwordUpdateTitle else T.passwordSaveTitle,
                message = Urls.host(e.origin) + "\n" + user + "\n" + "•".repeat(e.password.length.coerceIn(6, 12)),
                icon = R.drawable.ic_key,
                stacked = true,
                buttons = buttons,
                onDismiss = {
                    when (answer.takeIf { valid() }) {
                        "save" -> p.save()
                        "never" -> {
                            b.activity.lifecycleScope.launch { catching { b.vault.io { addNever(e.origin) } }.onFailure { b.toast(T.autofillSaveFailed) } }
                            p.dismiss()
                        }
                        else -> p.dismiss()
                    }
                },
            ))
        }
    }
}
