package dev.antite.browser.data

import dev.antite.browser.testing.MapPrefs
import org.junit.Assert.*
import org.junit.Test

class PageProxiesTest {
    @Test
    fun categoriesCanInheritOverrideOrOptOut() {
        val p = Prefs(MapPrefs()) { false }
        val id = CategoryId("work")
        val own = PageProxies.key(id)
        val global = PageProxies.key(null)
        assertFalse(PageProxies.configured(p))
        p.edit { putString(global, "sealed") }
        assertTrue(PageProxies.enabled(p, null))
        assertEquals(global, PageProxies.source(p, id))
        p.edit { putString(own, PageProxies.DIRECT) }
        assertFalse(PageProxies.enabled(p, id))
        assertTrue(PageProxies.enabled(p, null))
        p.edit { putString(own, "different") }
        assertEquals(own, PageProxies.source(p, id))
        p.edit { remove(own) }
        assertEquals(global, PageProxies.source(p, id))
    }

    @Test
    fun validatesEndpointAndCredentials() {
        fun parse(host: String, port: String = "1080", user: String = "", password: String = "") =
            PageProxies.parse("socks", host, port, user, password)
        assertEquals("::1", parse("[::1]")?.host)
        assertEquals("name", parse("example.com", "65535", "name", "pass")?.user)
        for (host in listOf("", "http://example.com", "example.com/path", "example.com:80", "a@b", "a b")) {
            assertNull(host, parse(host))
        }
        for (port in listOf("-1", "0", "65536", "no")) assertNull(parse("example.com", port))
        assertNull(parse("example.com", password = "pass"))
        assertNull(parse("example.com", user = "a".repeat(256)))
        assertNotNull(PageProxies.parse("http", "example.com", "80", "user", "pass"))
    }

    @Test
    fun startpageDoesNotSendSuggestionsElsewhere() {
        val prefs = Prefs(MapPrefs()) { false }
        prefs.edit { putInt("engine", 4) }
        assertNull(prefs.suggestUrl)
    }
}
