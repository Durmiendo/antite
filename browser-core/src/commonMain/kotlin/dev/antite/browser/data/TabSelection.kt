package dev.antite.browser.data

interface SelectableTab {
    val id: TabId
    val incognito: Boolean
    val parentId: TabId?
    val lastUsed: Long
}

// The tab shown after the current one at index is closed (tabs no longer hold it): the one that opened it, else the
// nearest of the same kind before it, then after it; from incognito the last used normal tab when no incognito is left.
fun <T : SelectableTab> nextAfterClose(tabs: List<T>, closed: T, index: Int, available: (T) -> Boolean = { true }): T? {
    fun sameKind(tab: T) = tab.incognito == closed.incognito && available(tab)
    tabs.firstOrNull { it.id == closed.parentId && sameKind(it) }?.let { return it }
    for (k in (minOf(index, tabs.size) - 1) downTo 0) if (sameKind(tabs[k])) return tabs[k]
    for (k in index until tabs.size) if (sameKind(tabs[k])) return tabs[k]
    return fallbackTab(tabs, alwaysNew = false, available)
}

fun <T : SelectableTab> fallbackTab(tabs: List<T>, alwaysNew: Boolean, available: (T) -> Boolean): T? =
    if (alwaysNew) null else tabs.filter { !it.incognito && available(it) }.maxByOrNull { it.lastUsed }
