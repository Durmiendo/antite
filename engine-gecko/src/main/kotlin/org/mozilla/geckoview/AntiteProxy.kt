package org.mozilla.geckoview

import android.util.Base64
import dev.antite.engine.PageProxy
import dev.antite.engine.PageRoute
import org.mozilla.gecko.EventDispatcher
import org.mozilla.gecko.util.BundleEventListener
import org.mozilla.gecko.util.GeckoBundle
import java.util.UUID

internal class ProxyFilter {
    var configured: () -> Boolean = { false }
    private val pending = mutableListOf<() -> Unit>()
    var ready = false
        private set

    init {
        EventDispatcher.getInstance().registerUiThreadListener({ _, _, callback ->
            callback.sendSuccess(configured())
        }, "Antite:ProxyConfigured")
        EventDispatcher.getInstance().registerUiThreadListener({ _, message, _ ->
            ready = message.getBoolean("ready")
            if (ready) {
                val actions = pending.toList()
                pending.clear()
                actions.forEach { it() }
            }
        }, "Antite:ProxyReady")
    }

    fun await(action: () -> Unit) {
        if (ready) action() else pending.add(action)
    }

    fun cancel(action: () -> Unit) {
        pending.remove(action)
    }
}

internal class SessionProxy(private val session: GeckoSession, private val route: PageRoute?,
    private val filter: ProxyFilter, private val main: android.os.Handler) {
    private var pending: (() -> Unit)? = null

    fun navigate(action: () -> Unit) {
        pending?.let(filter::cancel)
        pending = null
        if (route?.proxy() == null || filter.ready) return action()
        val wait = {
            pending = null
            action()
        }
        pending = wait
        filter.await(wait)
        main.postDelayed({
            if (pending === wait) {
                filter.cancel(wait)
                pending = null
                route.proxyUnavailable()
            }
        }, 10000)
    }

    private var last: PageProxy? = null
    private var isolation = ""
    private val listener = BundleEventListener { _, _, callback ->
        val proxy = route?.proxy()
        if (last !== proxy) {
            last = proxy
            isolation = UUID.randomUUID().toString()
        }
        val result = GeckoBundle()
        result.putString("type", proxy?.type ?: "system")
        if (proxy != null && proxy !== PageProxy.BLOCK && proxy !== PageProxy.DIRECT) {
            result.putString("host", proxy.host)
            result.putInt("port", proxy.port)
            result.putString("isolation", isolation)
            if (proxy.type == "http" && proxy.user.isNotEmpty()) {
                val bytes = "${proxy.user}:${proxy.password}".toByteArray()
                result.putString("authorization", "Basic " + Base64.encodeToString(bytes, Base64.NO_WRAP))
                bytes.fill(0)
            } else if (proxy.type == "socks") {
                result.putString("user", proxy.user)
                result.putString("password", proxy.password)
            }
        }
        callback.sendSuccess(result)
    }

    init {
        session.getEventDispatcher().registerUiThreadListener(listener, "Antite:Proxy")
    }

    fun stop() {
        pending?.let(filter::cancel)
        pending = null
    }

    fun close() {
        stop()
        session.getEventDispatcher().unregisterUiThreadListener(listener, "Antite:Proxy")
        last = null
    }
}
