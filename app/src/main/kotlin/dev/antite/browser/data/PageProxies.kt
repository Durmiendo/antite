package dev.antite.browser.data

import dev.antite.browser.lang.catching
import dev.antite.engine.PageProxy
import dev.antite.keys.KeyRing
import org.json.JSONObject
import java.net.URI
import java.net.URISyntaxException

internal object PageProxies {
    const val DIRECT = "direct"
    private const val DEFAULT = "proxy.default"
    fun key(id: CategoryId?) = if (id == null) DEFAULT else "proxy.category.${id.value}"

    fun configured(prefs: Prefs) = prefs.sp.all.any { (key, value) ->
        key.startsWith("proxy.") && value != DIRECT && value != ""
    }

    fun source(prefs: Prefs, id: CategoryId?) =
        if (id != null && prefs.string(key(id), "").isNotEmpty()) key(id) else DEFAULT

    fun enabled(prefs: Prefs, id: CategoryId?) = prefs.string(source(prefs, id), "").let { it != "" && it != DIRECT }

    fun parse(type: String, address: String, port: String, user: String, password: String): PageProxy? {
        if (type != "http" && type != "socks") return null
        val number = port.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        val host = address.trim().removeSurrounding("[", "]")
        if (host.isEmpty() || host.any { it in "/?#@[]%" || it.isWhitespace() }) return null
        val authority = if (':' in host) "[$host]" else host
        try {
            if (URI("http://$authority").host == null) return null
        } catch (_: URISyntaxException) {
            return null
        }
        if (user.isEmpty() && password.isNotEmpty() || ':' in user || (user + password).any { it.isISOControl() }) return null
        if (type == "socks" && (user.toByteArray().size > 255 || password.toByteArray().size > 255)) return null
        return PageProxy(type, host, number, user, password)
    }

    fun read(prefs: Prefs, key: String, ring: KeyRing): PageProxy? {
        val stored = prefs.string(key, "")
        if (stored.isEmpty() || stored == DIRECT) return null
        return catching {
            val obj = ring.withKey(KeyRing.SECRETS) { JSONObject(SecretBox.open(it, stored)) }
            require(obj.getString("key") == key)
            parse(obj.getString("type"), obj.getString("host"), obj.getString("port"),
                obj.getString("user"), obj.getString("password"))
        }.getOrNull() ?: PageProxy.BLOCK
    }

    @Synchronized
    fun recrypt(prefs: Prefs, context: android.content.Context) {
        for ((key, value) in prefs.sp.all) {
            if (!key.startsWith("proxy.") || value == DIRECT || value == "") continue
            val proxy = checkNotNull(read(prefs, key, Secure.ring(context)))
            save(prefs, key, proxy, false, context)
        }
    }

    @Synchronized
    fun save(prefs: Prefs, key: String, proxy: PageProxy?, direct: Boolean, context: android.content.Context) {
        val value = when {
            proxy != null -> {
                require(proxy !== PageProxy.BLOCK)
                val json = JSONObject().put("key", key).put("type", proxy.type).put("host", proxy.host)
                    .put("port", proxy.port.toString()).put("user", proxy.user).put("password", proxy.password)
                Secure.ring(context).withKey(KeyRing.SECRETS) { SecretBox.seal(it, Secure.cipher(context), json.toString()) }
            }
            direct -> DIRECT
            else -> null
        }
        prefs.edit { putString(key, value) }
    }
}
