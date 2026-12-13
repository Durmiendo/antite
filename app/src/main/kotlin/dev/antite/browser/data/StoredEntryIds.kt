package dev.antite.browser.data

internal class StoredEntryIds(private val now: () -> Long) {
    private var last = 0L

    fun next(used: Collection<Long>): Long {
        val greatest = maxOf(last, used.maxOrNull() ?: 0L)
        var id = if (greatest == Long.MAX_VALUE) 1L else maxOf(now(), greatest + 1)
        while (id in used) id = if (id == Long.MAX_VALUE) 1L else id + 1
        last = id
        return id
    }
}
