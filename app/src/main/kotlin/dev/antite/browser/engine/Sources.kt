package dev.antite.browser.engine

import android.content.Context
import dev.antite.browser.BuildConfig
import dev.antite.browser.l10n.T
import java.net.URISyntaxException
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.security.MessageDigest
import java.security.interfaces.ECPublicKey
import java.util.Base64

class Source(
    val id: String,
    val name: String,
    val url: String,
    val key: String,
    val enabled: Boolean,
    val builtin: Boolean = false,
) {
    val fingerprint: String get() = Sources.fingerprint(key)
}

class SourceException(message: String) : Exception(message)

object Sources {
    const val BUILTIN = "builtin"
    private const val STABLE = "builtin-stable"
    private const val UPDATE = "updateSource"

    private fun official(primary: String, stable: String): List<Source> {
        val beta = primary != stable
        val builtin = Source(BUILTIN, if (beta) T.engineSourceAntiteBeta else "Antite", primary, BuildConfig.PUBLISHER_KEY, true, builtin = true)
        return if (!beta) listOf(builtin)
        else listOf(builtin, Source(STABLE, "Antite", stable, BuildConfig.PUBLISHER_KEY, true, builtin = true))
    }

    fun fingerprint(key: String): String = MessageDigest.getInstance("SHA-256")
        .digest(Base64.getDecoder().decode(key))
        .joinToString(":") { "%02X".format(it) }

    // Accepts a PEM block or bare base64 of an EC P-256 public key, returns bare base64 of its DER.
    fun parseKey(text: String): String {
        val b64 = text.replace(Regex("-----[A-Z ]+-----"), "").filterNot(Char::isWhitespace)
        try {
            val key = EngineIndex.publicKey(b64)
            if (key.algorithm != "EC") throw SourceException(T.sourceErrorNotEc)
            if ((key as ECPublicKey).params.curve.field.fieldSize != 256) throw SourceException(T.sourceErrorNotP256)
        } catch (e: SourceException) {
            throw e
        } catch (e: Exception) {
            throw SourceException(T.sourceErrorNotP256)
        }
        return b64
    }

    private fun state(context: Context) = EngineUpdates.state(context)

    fun list(context: Context) = read(state(context).getString("sources", null), BuildConfig.ENGINE_INDEX_URL, BuildConfig.ENGINE_STABLE_INDEX_URL)

    internal fun read(raw: String?, primary: String, stable: String): List<Source> {
        val builtin = official(primary, stable).associateBy { it.id }
        if (raw == null) return builtin.values.toList()
        val arr = JSONArray(raw)
        val saved = buildList {
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val id = o.getString("id")
                val enabled = o.optBoolean("enabled", true)
                val source = builtin[id]?.copy(enabled)
                if (source != null) add(source)
                else if (id != STABLE) add(Source(id, o.getString("name"), o.getString("url"), o.getString("key"), enabled))
            }
        }
        val addedEnabled = saved.firstOrNull { it.id == BUILTIN }?.enabled ?: true
        val all = saved + builtin.values.filter { source -> saved.none { it.id == source.id } }.map { it.copy(addedEnabled) }
        return if (all.any { it.enabled }) all else all.map { if (it.id == BUILTIN) it.copy(true) else it }
    }

    fun enabled(context: Context) = list(context).filter { it.enabled }

    fun find(context: Context, id: String?) = list(context).firstOrNull { it.id == id }

    // The only source asked for updates; any other source could otherwise win them with a bigger version.
    fun updateSource(context: Context): Source {
        val enabled = enabled(context)
        val id = state(context).getString(UPDATE, BUILTIN)
        return enabled.firstOrNull { it.id == id } ?: enabled.first()
    }

    fun setUpdateSource(context: Context, id: String) {
        if (enabled(context).none { it.id == id }) throw SourceException(T.sourceErrorDisabled)
        state(context).edit().putString(UPDATE, id).remove("available").remove("shellAvailable").remove(EngineUpdates.EXPIRED).commit()
    }

    @Synchronized
    fun save(context: Context, sources: List<Source>) {
        if (sources.none { it.enabled }) throw SourceException(T.sourceErrorLast)
        val arr = JSONArray()
        for (s in sources) {
            val o = JSONObject().put("id", s.id).put("enabled", s.enabled)
            if (!s.builtin) o.put("name", s.name).put("url", s.url).put("key", s.key)
            arr.put(o)
        }
        state(context).edit().putString("sources", arr.toString()).commit()
    }

    // HTTPS, or plain HTTP only to this device (a local publishing server).
    fun acceptsUrl(url: String): Boolean {
        val u = try {
            URI(url)
        } catch (e: URISyntaxException) {
            return false
        }
        if (u.rawUserInfo != null || u.host.isNullOrEmpty()) return false
        return when (u.scheme?.lowercase()) {
            "https" -> true
            "http" -> u.host == "localhost" || u.host == "127.0.0.1"
            else -> false
        }
    }

    fun add(context: Context, name: String, url: String, key: String, onlyThis: Boolean = false): Source {
        if (!acceptsUrl(url)) throw SourceException(T.sourceErrorHttps)
        val current = list(context)
        val s = Source("s" + System.currentTimeMillis(), name.ifBlank { android.net.Uri.parse(url).host ?: url }, url, parseKey(key), true)
        save(context, current.map { if (onlyThis) it.copy(enabled = false) else it } + s)
        if (onlyThis) setUpdateSource(context, s.id)
        return s
    }

    fun setEnabled(context: Context, id: String, enabled: Boolean) {
        if (!enabled) requireNotUpdateSource(context, id)
        save(context, list(context).map { if (it.id == id) it.copy(enabled = enabled) else it })
    }

    fun remove(context: Context, id: String) {
        requireNotUpdateSource(context, id)
        save(context, list(context).filter { it.id != id || it.builtin })
        state(context).edit().remove("serial.$id").commit()
    }

    private fun requireNotUpdateSource(context: Context, id: String) {
        if (updateSource(context).id == id) throw SourceException(T.sourceErrorIsUpdateSource)
    }

    private fun Source.copy(enabled: Boolean) = Source(id, name, url, key, enabled, builtin)
}
