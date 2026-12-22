package dev.antite.browser.data

interface SessionTab : SelectableTab {
    var savedPosition: Int?
    val url: String
    val title: String
    val state: String?
    val restoredFrom: Long?
    val desktop: Boolean
    val category: CategoryId?
    val container: ContainerId?
}

class PlacedTab<T : SessionTab>(val pos: Int, val tab: T)

fun List<SessionTab>.hasSavedOrder(): Boolean {
    var previous = -1
    for (tab in this) {
        if (tab.incognito) continue
        val pos = tab.savedPosition ?: return false
        if (pos <= previous) return false
        previous = pos
    }
    return true
}

fun <T : SessionTab> restoreTabs(
    tabs: MutableList<T>, placed: List<PlacedTab<T>>, deleted: (ContainerId?) -> Boolean,
): T? {
    val known = tabs.mapTo(HashSet()) { it.id }
    val merge = tabs.isNotEmpty() && tabs.none { it.incognito } && tabs.hasSavedOrder()
    var last: T? = null
    for (entry in placed) {
        val tab = entry.tab
        if (tab.incognito || deleted(tab.container) || !known.add(tab.id)) continue
        tab.savedPosition = entry.pos
        val index = if (merge) {
            val found = tabs.binarySearchBy(entry.pos) { it.savedPosition }
            if (found < 0) -found - 1 else found
        } else entry.pos.coerceIn(0, tabs.size)
        tabs.add(index, tab)
        last = tab
    }
    return last
}

inline fun <T : SessionTab> groupSession(tabs: List<T>, name: (CategoryId?) -> String): Map<String, List<Pair<Int, T>>> {
    val groups = LinkedHashMap<String, MutableList<Pair<Int, T>>>()
    val keep = tabs.hasSavedOrder()
    for ((index, tab) in tabs.withIndex()) {
        if (tab.incognito) continue
        if (!keep) tab.savedPosition = index
        groups.getOrPut(name(tab.category)) { ArrayList() } += checkNotNull(tab.savedPosition) to tab
    }
    return groups
}

interface SessionCategory {
    val id: CategoryId
    val name: String
    val color: Int
    val icon: String?
    val protectDownloads: Boolean
    val locked: Boolean
    val closeMode: CategoryCloseMode
    val downloadSubfolder: DownloadSubfolder?
    val container: ContainerId?
}

fun <T : SessionCategory> MutableList<T>.moveCategory(category: T, delta: Int): Boolean {
    val from = indexOf(category)
    val to = from + delta
    if (from < 0 || to !in indices) return false
    add(to, removeAt(from))
    return true
}
