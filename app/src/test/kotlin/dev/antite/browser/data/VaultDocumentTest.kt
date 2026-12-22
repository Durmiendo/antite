package dev.antite.browser.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VaultDocumentTest {
    private fun kind(name: String, mime: String = "application/octet-stream") =
        MediaVault.Item(VaultFileId(1), name, mime, 0, 0, "").document()

    @Test fun recognizesDocumentsWithoutTrustingTheDefaultMime() {
        assertEquals(VaultDocument.PDF, kind("paper.PDF"))
        assertEquals(VaultDocument.TXT, kind("readme", "text/plain; charset=UTF-8"))
        assertEquals(VaultDocument.MD, kind("notes.md", "text/plain"))
        assertEquals(VaultDocument.HTML, kind("page.htm"))
        assertEquals(VaultDocument.JSON, kind("data", "application/json"))
        assertNull(kind("movie.mp4", "video/mp4"))
        assertNull(kind("file.js", "application/javascript"))
    }

    @Test fun pickerOnlyAdvertisesMediaAndPdfPreviews() {
        fun preview(name: String, mime: String = "application/octet-stream") =
            MediaVault.Item(VaultFileId(1), name, mime, 0, 0, "").hasPickerPreview()
        listOf("photo.JPG", "clip.webm", "paper.pdf").forEach { assertEquals(true, preview(it)) }
        assertEquals(true, preview("photo", "image/png"))
        assertEquals(true, preview("clip", "video/mp4"))
        assertEquals(true, preview("paper", "application/pdf"))
        listOf("notes.txt", "data.json", "page.html", "file.bin", "sound.mp3").forEach { assertEquals(false, preview(it)) }
    }

    @Test fun jsonFormattingKeepsEscapesDuplicatesAndNumericPrecision() {
        val raw = """{"x":"a, b\"c","x":[1234567890123456789012345,{}]}"""
        assertEquals("""
            {
              "x": "a, b\"c",
              "x": [
                1234567890123456789012345,
                {}
              ]
            }
        """.trimIndent(), formatJson(raw))
    }

    @Test fun excessiveNestingAndTruncatedInputFallBackToOriginal() {
        val nested = "[".repeat(5000) + "]".repeat(5000)
        assertEquals(nested, formatJson(nested))
        assertEquals("{  ", formatJson("{  "))
    }
}
