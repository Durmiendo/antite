package dev.antite.browser.data

import dev.antite.browser.service.Downloads
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CategoryDownloadsTest {
    @Test
    fun subfolderIsRelativeAndKeepsItsLevels() {
        assertEquals("books/manga", DownloadSubfolder.parse(" books/manga ").toString())
        for (invalid in listOf("", "/manga", "books/../manga", "books/./manga", "books//manga", "books\\manga")) {
            assertNull(invalid, DownloadSubfolder.parse(invalid))
        }
    }

    @Test
    fun longFileNameKeepsAnExtensionAndFitsInAnAndroidFileName() {
        val name = Downloads.downloadName("🐦".repeat(5000) + ".png")
        assertTrue(name.endsWith(".png"))
        assertTrue(name.toByteArray().size <= 255)
        assertEquals("safe_name.png", Downloads.downloadName("safe/name.png"))
    }
}
