package dev.antite.browser.l10n

internal interface LanguageSource {
    val system: String
    val chosen: String
    fun text(code: String): String
    fun plural(code: String): (Number) -> String
    fun error(code: String, message: String)
}

internal class Catalog(val code: String, source: LanguageSource) {
    private class Bundle(val fluent: Fluent, val plural: (Number) -> String)

    private val chain = listOf(code, "en", "ru").distinct().map { language ->
        lazy {
            val fluent = Fluent(source.text(language))
            fluent.errors.forEach { source.error(language, it) }
            Bundle(fluent, source.plural(language))
        }
    }

    init {
        chain.first().value
    }

    private fun lookup(ref: String) = chain.firstNotNullOfOrNull { it.value.fluent.messages[ref] }

    fun format(id: String, args: Map<String, Any?>): String {
        for (entry in chain) {
            val bundle = entry.value
            bundle.fluent.format(id, args, bundle.plural) { ref ->
                bundle.fluent.messages[ref] ?: lookup(ref)
            }?.let { return it }
        }
        return id
    }
}
