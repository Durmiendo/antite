package dev.antite.browser.data

import dev.antite.engine.Login
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.net.IDN
import java.net.URI
import java.net.URISyntaxException
import java.util.Locale

object Csv {
    class Malformed(val line: Int, val column: Int) : IOException("malformed CSV at line $line, column $column")
    class MissingHeader : IOException("missing URL or password column")
    data class Imported(val count: Int, val skipped: Int)

    data class Exported(val count: Int, val skipped: Int)

    internal class PasswordWriter(out: java.io.OutputStream) {
        private val writer = out.bufferedWriter(Charsets.UTF_8)
        private var count = 0
        private var skipped = 0

        init {
            writer.write("name,url,username,password,note\n")
        }

        fun add(host: String?, origin: String?, username: String?, password: String?) {
            if (password == null) {
                skipped++
                return
            }
            writer.write(row(host, origin, username, password, ""))
            count++
        }

        fun finish(): Exported {
            writer.flush()
            return Exported(count, skipped)
        }
    }

    private enum class Field { START, TEXT, QUOTED, CLOSED }

    internal class Rows(private val input: BufferedReader) {
        private var line = 1
        private var column = 0

        fun read(): List<String>? {
            var ch = input.read()
            if (ch < 0) return null
            val out = ArrayList<String>()
            val cell = StringBuilder()
            var state = Field.START
            while (ch >= 0) {
                val c = ch.toChar()
                column++
                if (state == Field.QUOTED) {
                    if (c == '"') state = Field.CLOSED else cell.append(c)
                } else when (c) {
                    '"' -> when (state) {
                        Field.START -> state = Field.QUOTED
                        Field.CLOSED -> { cell.append('"'); state = Field.QUOTED }
                        else -> throw Malformed(line, column)
                    }
                    ',' -> {
                        out += cell.toString()
                        cell.setLength(0)
                        state = Field.START
                    }
                    '\n', '\r' -> {
                        if (c == '\r') {
                            input.mark(1)
                            if (input.read() != '\n'.code) input.reset()
                        }
                        line++
                        column = 0
                        break
                    }
                    else -> {
                        if (state == Field.CLOSED) throw Malformed(line, column)
                        cell.append(c)
                        state = Field.TEXT
                    }
                }
                if (c == '\n') {
                    line++
                    column = 0
                }
                ch = input.read()
            }
            if (state == Field.QUOTED) throw Malformed(line, column + 1)
            out += cell.toString()
            return out
        }
    }

    fun readRow(r: BufferedReader): List<String>? = Rows(r).read()

    internal fun importPasswords(input: InputStream, save: (Login) -> Unit): Imported {
        val reader = InputStreamReader(input, Charsets.UTF_8.newDecoder()).buffered()
        reader.mark(1)
        if (reader.read() != 0xfeff) reader.reset()
        val rows = Rows(reader)
        val header = rows.read() ?: throw MissingHeader()
        fun col(vararg names: String) = header.indexOfFirst { it.trim().lowercase(Locale.ROOT) in names }
        val url = col("url", "origin", "login_uri")
        val user = col("username", "login_username")
        val pass = col("password", "login_password")
        if (url < 0 || pass < 0) throw MissingHeader()
        var count = 0
        var skipped = 0
        while (true) {
            val row = rows.read() ?: break
            val origin = origin(row.getOrNull(url)?.trim().orEmpty())
            val password = row.getOrNull(pass).orEmpty()
            if (origin == null || password.isEmpty()) {
                skipped++
                continue
            }
            save(Login(null, origin, origin, null, row.getOrNull(user).orEmpty(), password))
            count++
        }
        return Imported(count, skipped)
    }

    private fun origin(input: String): String? {
        if (input.isEmpty()) return null
        val parsed = try {
            URI(if ("://" in input) input else "https://$input")
        } catch (e: URISyntaxException) {
            return null
        }
        val scheme = parsed.scheme?.lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") return null
        val authority = parsed.rawAuthority?.substringAfterLast('@') ?: return null
        val (host, port) = if (parsed.host != null) parsed.host to parsed.port else {
            val name = authority.substringBeforeLast(':', authority)
            val suffix = authority.substringAfterLast(':', "")
            val fallbackPort = if (':' in authority) suffix.toIntOrNull() ?: return null else -1
            val ascii = try {
                IDN.toASCII(name, IDN.USE_STD3_ASCII_RULES)
            } catch (e: IllegalArgumentException) {
                return null
            }
            if (ascii.isEmpty() || (':' in authority && fallbackPort < 0)) return null
            ascii to fallbackPort
        }
        if (port > 65535) return null
        return "$scheme://$host" + if (port >= 0) ":$port" else ""
    }

    fun row(vararg cells: String?): String = cells.joinToString(",", postfix = "\n") { raw ->
        val s = raw ?: ""
        if (s.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) "\"" + s.replace("\"", "\"\"") + "\"" else s
    }
}
