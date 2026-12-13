package dev.antite.engine

interface PageNetwork {
    fun proxyStatus(configured: () -> Boolean)
    fun privateFetch(url: String, maxBytes: Int, done: (ByteArray?) -> Unit)
}

interface PageRoute {
    fun proxy(): PageProxy?
    fun proxyUnavailable()
}

class PageProxy(val type: String, val host: String, val port: Int, val user: String, val password: String) {
    companion object {
        val DIRECT = PageProxy("direct", "", 0, "", "")
        val BLOCK = PageProxy("block", "", 0, "", "")
    }
}
