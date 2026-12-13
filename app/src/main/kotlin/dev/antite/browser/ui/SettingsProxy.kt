package dev.antite.browser.ui

import androidx.compose.foundation.lazy.LazyListScope
import dev.antite.browser.Browser
import dev.antite.browser.DialogButton
import dev.antite.browser.FormField
import dev.antite.browser.UiDialog
import dev.antite.browser.data.PageProxies
import dev.antite.browser.data.TabCategory
import dev.antite.browser.l10n.T
import dev.antite.browser.lang.catching
import dev.antite.browser.ring
import dev.antite.browser.showForCategory
import dev.antite.browser.unlockCategory
import dev.antite.browser.confirmStorage
import dev.antite.engine.PageNetwork
import dev.antite.engine.PageProxy

internal fun LazyListScope.proxyRow(b: Browser, category: TabCategory?) {
    val title = if (category == null) T.proxyDefault else T.proxyTitle
    val key = PageProxies.key(category?.id)
    val summary = when (b.prefs.string(key, "")) {
        "" -> if (category == null) T.proxyDirect else T.proxyInherit
        PageProxies.DIRECT -> T.proxyDirect
        else -> T.proxyConfigured
    }
    action(title, summary, "row:$key") {
        when {
            b.engine !is PageNetwork -> b.toast(T.proxyUpdate)
            category != null && b.categoryLocked(category.id) -> b.unlockCategory(category) { proxyChoices(b, category, title) }
            else -> proxyChoices(b, category, title)
        }
    }
}

private fun proxyChoices(b: Browser, category: TabCategory?, title: String) {
    val id = category?.id
    val key = PageProxies.key(id)
    fun save(proxy: PageProxy?, direct: Boolean = false): Boolean {
        if (id != null && b.categoryLocked(id)) return false
        return catching {
            PageProxies.save(b.prefs, key, proxy, direct, b.activity)
        }.onFailure { b.toast(T.proxyFailed) }.isSuccess
    }
    fun edit(type: String, label: String) {
        val old = PageProxies.read(b.prefs, key, b.ring)?.takeIf { it.type == type }
        val fields = listOf(
            FormField(T.proxyHost, old?.host.orEmpty(), FormField.Kind.URL),
            FormField(T.proxyPort, old?.port?.toString() ?: if (type == "http") "8080" else "1080", FormField.Kind.NUMBER),
            FormField(T.proxyUser, old?.user.orEmpty()),
            FormField(T.proxyPassword, old?.password.orEmpty(), FormField.Kind.PASSWORD),
        )
        b.showForCategory(id, UiDialog.Form(label, T.proxyNote, fields, onConfirm = { v ->
            val route = PageProxies.parse(type, v[0], v[1].trim(), v[2], v[3])
            if (route == null) {
                b.toast(T.proxyInvalid)
                false
            } else save(route)
        }))
    }
    fun choose() {
        val current = PageProxies.read(b.prefs, key, b.ring)
        fun option(type: String, name: String): DialogButton {
            val text = if (current?.type == type) "$name · ${current.host}:${current.port}" else name
            return DialogButton(text) { edit(type, name) }
        }
        b.showForCategory(id, UiDialog.Items(title, buildList {
            if (category != null) add(DialogButton(T.proxyInherit) { save(null) })
            add(DialogButton(T.proxyDirect) { save(null, direct = true) })
            add(option("http", "HTTP"))
            add(option("socks", "SOCKS5"))
        }))
    }
    if (b.prefs.string(key, "").let { it.isEmpty() || it == PageProxies.DIRECT }) return choose()
    val version = b.locks.categoryVersion(id)
    b.confirmStorage({ b.locks.categoryAccess(id, version) }, {}, ::choose)
}
