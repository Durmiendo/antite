package dev.antite.browser.platform

import android.content.Context
import android.icu.text.PluralRules
import android.util.Log
import dev.antite.browser.l10n.LanguageSource
import dev.antite.browser.l10n.L10n
import java.util.Locale

internal class AndroidLanguage(context: Context, useSavedLanguage: Boolean = true) : LanguageSource {
    private val app = context.applicationContext
    override val system = Locale.getDefault().language
    override val chosen = if (useSavedLanguage) {
        app.getSharedPreferences("antite", Context.MODE_PRIVATE).getString(L10n.PREF, "").orEmpty()
    } else ""

    override fun text(code: String): String {
        val assets = app.assets
        return assets.list("l10n/$code").orEmpty().sorted().filter { it.endsWith(".ftl") }
            .joinToString("\n") { assets.open("l10n/$code/$it").bufferedReader().use { r -> r.readText() } }
    }

    override fun plural(code: String): (Number) -> String {
        val rules = PluralRules.forLocale(Locale.forLanguageTag(code))
        return { rules.select(it.toDouble()) }
    }

    override fun error(code: String, message: String) {
        Log.w("Antite", "l10n $code: $message")
    }
}
