package dev.antite.browser.data

internal enum class VaultDocument(val type: String) {
    TXT("text/plain"), MD("text/markdown"), JSON("application/json"), HTML("text/html"), PDF("application/pdf")
}

internal fun MediaVault.Item.pickerType(): String {
    val type = mime.substringBefore(';').trim().lowercase()
    if (type.isEmpty() || type == "application/octet-stream" || type == "text/plain") {
        document()?.let { return it.type }
        if (type != "text/plain") when (name.substringAfterLast('.', "").lowercase()) {
            "jpg", "jpeg" -> return "image/jpeg"
            "png" -> return "image/png"
            "webp" -> return "image/webp"
            "gif" -> return "image/gif"
            "heic" -> return "image/heic"
            "mp4" -> return "video/mp4"
            "webm" -> return "video/webm"
            "mkv" -> return "video/x-matroska"
        }
    }
    return type.takeIf { '/' in it && it != "vnd.android.document/directory" } ?: "application/octet-stream"
}

internal fun MediaVault.Item.hasPickerPreview(): Boolean {
    val type = pickerType()
    return type.startsWith("image/") || type.startsWith("video/") || type == VaultDocument.PDF.type
}

internal fun MediaVault.Item.document(): VaultDocument? {
    val type = mime.substringBefore(';').trim().lowercase()
    return when (name.substringAfterLast('.', "").lowercase()) {
        "txt" -> VaultDocument.TXT
        "md", "markdown" -> VaultDocument.MD
        "json" -> VaultDocument.JSON
        "html", "htm" -> VaultDocument.HTML
        "pdf" -> VaultDocument.PDF
        else -> when (type) {
            "text/plain" -> VaultDocument.TXT
            "text/markdown", "text/x-markdown" -> VaultDocument.MD
            "application/json", "text/json" -> VaultDocument.JSON
            "text/html", "application/xhtml+xml" -> VaultDocument.HTML
            "application/pdf" -> VaultDocument.PDF
            else -> null
        }
    }
}

internal const val FORMATTING_LIMIT = 256 * 1024
internal const val PREVIEW_LIMIT = 2 * 1024 * 1024

internal fun MediaVault.readText(item: MediaVault.Item): String? = reader(item).use { r ->
    if (r.length > PREVIEW_LIMIT) return null
    val bytes = ByteArray(r.length.toInt())
    try {
        java.io.DataInputStream(r.stream()).readFully(bytes)
        val charset = when {
            bytes.size >= 2 && bytes[0] == 0xff.toByte() && bytes[1] == 0xfe.toByte() -> Charsets.UTF_16LE
            bytes.size >= 2 && bytes[0] == 0xfe.toByte() && bytes[1] == 0xff.toByte() -> Charsets.UTF_16BE
            else -> Charsets.UTF_8
        }
        charset.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF")
    } finally {
        bytes.fill(0)
    }
}

internal fun formatJson(text: String): String {
    val out = StringBuilder()
    var depth = 0
    var quoted = false
    var escape = false
    var last = ' '
    fun line() {
        out.append('\n')
        repeat(depth) { out.append("  ") }
    }
    for (c in text) {
        if (out.length > PREVIEW_LIMIT * 2) return text
        if (quoted) {
            out.append(c)
            if (escape) escape = false else if (c == '\\') escape = true else if (c == '"') quoted = false
            continue
        }
        if (c.isWhitespace()) continue
        val closing = c == '}' || c == ']'
        val empty = last == '{' || last == '['
        if (closing) {
            depth--
            if (depth < 0) return text
            if (!empty) line()
        } else if (empty || last == ',') line()
        out.append(c)
        when (c) {
            '{', '[' -> if (++depth > 64) return text
            ':' -> out.append(' ')
            '"' -> quoted = true
        }
        last = c
    }
    return if (depth == 0 && !quoted) out.toString() else text
}
