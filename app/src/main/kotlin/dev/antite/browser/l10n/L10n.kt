package dev.antite.browser.l10n

import androidx.compose.runtime.mutableIntStateOf

object L10n {
    const val PREF = "uiLanguage"
    val languages = listOf("ru" to "Русский", "en" to "English")

    @Volatile
    private var catalog: Catalog? = null
    val code: String get() = catalog?.code ?: "ru"
    val revision = mutableIntStateOf(0)

    internal val ready get() = catalog != null

    internal fun init(source: LanguageSource) {
        val first = source.chosen.ifEmpty { source.system.takeIf { code -> languages.any { it.first == code } } ?: "en" }
        catalog = Catalog(first, source)
        revision.intValue++
    }

    fun format(id: String, args: Map<String, Any?> = emptyMap()): String {
        revision.intValue
        return catalog?.format(id, args) ?: id
    }
}
