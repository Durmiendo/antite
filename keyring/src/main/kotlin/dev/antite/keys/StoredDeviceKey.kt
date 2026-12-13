package dev.antite.keys

import org.json.JSONObject
import java.io.File

internal fun deviceKeyAlias(prefix: String, domain: KeyDomain, generation: Int) = "$prefix-$domain-$generation"

data class StoredKey(val deviceAlias: String?)

fun storedKey(disk: Disk, directory: File, prefix: String, domain: KeyDomain): StoredKey? {
    val staged = File(directory, "$domain.mode.json")
    val record = if (disk.exists(File(directory, "mode.commit")) && disk.exists(staged)) staged else File(directory, "$domain.json")
    if (!disk.exists(record)) return null
    val metadata = JSONObject(disk.readAll(record).decodeToString())
    val mode = KeyMode.of(metadata.getInt("mode"))
    return StoredKey(if (mode.usesDevice) deviceKeyAlias(prefix, domain, metadata.getInt("gen")) else null)
}
