package dev.antite.browser.data

enum class ReviewGroup(val flag: String) {
    New("reviewNewSettings"), Recommendations("reviewRecommendations");

    val since = "$flag.since"
    val through = "$flag.through"
}

enum class ReviewToggle(
    val key: String, val default: Boolean, val introduced: Int?,
    val recommended: Boolean, val revised: Int?, val engine: Boolean,
) {
    Wrap("vaultWrap", true, 21, true, null, false),
    Https("httpsOnly", false, null, true, 21, true),
}

data class ReviewItem(val toggle: ReviewToggle, val current: Boolean, val explicit: Boolean)

object ReviewPolicy {
    inline fun pending(
        group: ReviewGroup, through: Int, version: Int,
        enabledSince: Int? = null, value: (ReviewToggle) -> Boolean?,
    ): List<ReviewItem> {
        val since = maxOf(through, enabledSince ?: 0)
        if (since >= version) return emptyList()
        return ReviewToggle.entries.mapNotNull { item ->
            val added = item.introduced
            if (added != null && added > version) return@mapNotNull null
            val saved = try {
                value(item)
            } catch (_: ClassCastException) {
                return@mapNotNull null
            }
            val explicit = saved != null
            val current = saved ?: item.default
            val fresh = added != null && added > since && !explicit
            val revised = item.revised
            val include = when (group) {
                ReviewGroup.New -> fresh
                ReviewGroup.Recommendations -> !fresh && revised != null && revised > since &&
                    revised <= version && current != item.recommended
            }
            if (include) ReviewItem(item, current, explicit) else null
        }
    }

    fun changes(items: List<ReviewItem>, choices: Map<ReviewToggle, Boolean>): List<ReviewItem> =
        items.filter { choices[it.toggle] != null && choices[it.toggle] != it.current }
}
