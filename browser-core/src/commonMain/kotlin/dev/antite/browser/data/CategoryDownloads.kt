package dev.antite.browser.data

enum class CategoryCloseMode { STRICT, QUIET, EXPLICIT }

@ConsistentCopyVisibility
data class DownloadSubfolder private constructor(val parts: List<String>) {
    override fun toString() = parts.joinToString("/")

    companion object {
        fun parse(input: String): DownloadSubfolder? {
            val parts = input.trim().split('/').map(String::trim)
            if (parts.size > 12 || parts.any { part ->
                    part.isEmpty() || part == "." || part == ".." || part.length > 100 || part.encodeToByteArray().size > 240 ||
                        part.any { it.isISOControl() || it in "\\:*?\"<>|" }
                }) return null
            return DownloadSubfolder(parts)
        }
    }
}
