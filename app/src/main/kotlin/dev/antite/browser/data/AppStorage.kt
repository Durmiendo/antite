package dev.antite.browser.data

import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.FileVisitResult.CONTINUE
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

internal object AppStorage {
    enum class Group { ENGINE, SITES, TABS, HISTORY, LIBRARY, VAULT, AUTOFILL, KEYS, SETTINGS, CACHE, OTHER }

    data class Usage(val bytes: Map<Group, Long>, val complete: Boolean) {
        val total = bytes.values.sum()
    }

    data class FileUsage(val name: String, val size: Long)

    data class Inventory(val files: List<FileUsage>, val complete: Boolean)

    fun read(root: Path, checkActive: () -> Unit = {}): Usage {
        val sizes = LongArray(Group.entries.size)
        val complete = walk(root, checkActive) { path, size -> sizes[group(path).ordinal] += size }
        return Usage(Group.entries.associateWith { sizes[it.ordinal] }, complete)
    }

    fun files(root: Path, selected: Group, checkActive: () -> Unit = {}): Inventory {
        require(selected == Group.ENGINE || selected == Group.CACHE)
        val sizes = LinkedHashMap<String, Long>()
        val complete = walk(root, checkActive) { path, size ->
            if (group(path) == selected) {
                val name = if (path.startsWith("cache/uploads") || path.startsWith("cache/uploads-vault")) {
                    path.subpath(0, 2).toString()
                } else path.toString()
                sizes[name] = sizes.getOrDefault(name, 0) + size
            }
        }
        return Inventory(sizes.map { FileUsage(it.key, it.value) }.sortedByDescending { it.size }, complete)
    }

    private fun walk(root: Path, checkActive: () -> Unit, record: (Path, Long) -> Unit): Boolean {
        var complete = true
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                checkActive()
                return CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                checkActive()
                if (attrs.isRegularFile) record(root.relativize(file), attrs.size())
                return CONTINUE
            }

            override fun visitFileFailed(file: Path, error: IOException): FileVisitResult {
                checkActive()
                if (file == root) throw error
                if (error !is NoSuchFileException) complete = false
                return CONTINUE
            }

            override fun postVisitDirectory(dir: Path, error: IOException?): FileVisitResult {
                if (error != null) complete = false
                return CONTINUE
            }
        })
        return complete
    }

    private fun group(path: Path): Group {
        val top = path.getName(0).toString()
        val name = if (path.nameCount > 1) path.getName(1).toString() else ""
        return when (top) {
            "cache", "code_cache" -> Group.CACHE
            "shared_prefs" -> Group.SETTINGS
            "app_gecko", "app_mozilla", "app_webview" -> Group.SITES
            "databases" -> when {
                name == "antite.db" || name.startsWith("antite.db-") -> Group.LIBRARY
                name == "vault.db" || name.startsWith("vault.db-") -> Group.AUTOFILL
                else -> Group.OTHER
            }
            "files" -> when {
                name == "history" && path.nameCount > 2 && path.getName(2).toString() == "keys" -> Group.KEYS
                name.startsWith("tabs.json.") -> Group.TABS
                else -> when (name) {
                    "engines" -> Group.ENGINE
                    "gecko", "mozilla" -> Group.SITES
                    "tabs", "tabs.json", "categories", "thumbs", "icons" -> Group.TABS
                    "history", "protected-history" -> Group.HISTORY
                    "vault" -> Group.VAULT
                    "keys" -> Group.KEYS
                    "gecko-config.yaml" -> Group.SETTINGS
                    else -> Group.OTHER
                }
            }
            else -> Group.OTHER
        }
    }
}
