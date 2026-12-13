package dev.antite.browser.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.BufferedReader
import java.io.StringReader

class CsvTest {
    private fun reader(s: String) = BufferedReader(StringReader(s))

    @Test
    fun exportCountsUnreadableRowsAndPropagatesWriteFailures() {
        val out = java.io.ByteArrayOutputStream()
        val writer = Csv.PasswordWriter(out)
        writer.add("example.com", "https://example.com/", "first", null)
        writer.add("example.com", "https://example.com/", "second", "a,b")
        assertEquals(Csv.Exported(1, 1), writer.finish())
        assertEquals("name,url,username,password,note\nexample.com,https://example.com/,second,\"a,b\",\n", out.toString("UTF-8"))
        val broken = Csv.PasswordWriter(object : java.io.OutputStream() {
            override fun write(b: Int) = throw java.io.IOException("disk full")
        })
        assertThrows(java.io.IOException::class.java) { broken.finish() }
    }

    @Test
    fun readsChromeExport() {
        val r = reader("name,url,username,password,note\r\nexample.com,https://example.com/,user,\"p,a\"\"ss\",\r\n")
        assertEquals(listOf("name", "url", "username", "password", "note"), Csv.readRow(r))
        assertEquals(listOf("example.com", "https://example.com/", "user", "p,a\"ss", ""), Csv.readRow(r))
        assertNull(Csv.readRow(r))
    }

    @Test
    fun keepsNewlineInsideQuotes() {
        assertEquals(listOf("a", "line1\nline2", "c"), Csv.readRow(reader("a,\"line1\nline2\",c\n")))
    }

    @Test
    fun lastRowWithoutNewline() {
        val r = reader("x,пароль")
        assertEquals(listOf("x", "пароль"), Csv.readRow(r))
        assertNull(Csv.readRow(r))
    }

    @Test
    fun rowRoundTrips() {
        val cells = arrayOf("host", "https://h/", "u,ser", "pa\"ss\nword", "")
        assertEquals(cells.toList(), Csv.readRow(reader(Csv.row(*cells))))
    }

    @Test
    fun unterminatedPasswordDoesNotConsumeTheNextRowAsAValidPassword() {
        val rows = Csv.Rows(reader("url,username,password\nhttps://example.com,alice,\"unfinished\nhttps://example.org,bob,other\n"))
        assertEquals(listOf("url", "username", "password"), rows.read())
        val error = assertThrows(Csv.Malformed::class.java) { rows.read() }
        assertEquals(4, error.line)
    }

    @Test
    fun textAfterAClosingQuoteFailsAtItsColumn() {
        val error = assertThrows(Csv.Malformed::class.java) { Csv.readRow(reader("a,\"b\"c")) }
        assertEquals(1, error.line)
        assertEquals(6, error.column)
    }

    @Test
    fun importNormalizesInternationalHostsWithoutDroppingThePort() {
        val records = ArrayList<dev.antite.engine.Login>()
        val result = Csv.importPasswords("url,password\nhttps://café.example:8443/path,pass\n".byteInputStream(), records::add)
        assertEquals(Csv.Imported(1, 0), result)
        assertEquals("https://xn--caf-dma.example:8443", records.single().origin)
    }
}
