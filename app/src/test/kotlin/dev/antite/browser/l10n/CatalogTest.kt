package dev.antite.browser.l10n

import org.junit.Assert.assertEquals
import org.junit.Test

class CatalogTest {
    @Test
    fun loadsFallbackOnlyForMissingMessagesAndReferences() {
        val loaded = mutableListOf<String>()
        val source = object : LanguageSource {
            override val chosen = "ru"
            override val system = "en"
            override fun text(code: String): String {
                loaded += code
                return if (code == "ru") "hello = Hello\nlink = See { other }" else "other = details"
            }
            override fun plural(code: String): (Number) -> String = { "other" }
            override fun error(code: String, message: String) = error(message)
        }
        val catalog = Catalog(source.chosen, source)
        assertEquals("Hello", catalog.format("hello", emptyMap()))
        assertEquals(listOf("ru"), loaded)
        assertEquals("See details", catalog.format("link", emptyMap()))
        assertEquals("details", catalog.format("other", emptyMap()))
        assertEquals("unknown", catalog.format("unknown", emptyMap()))
        assertEquals(listOf("ru", "en"), loaded)
    }
}
