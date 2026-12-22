package dev.antite.browser.data

import dev.antite.browser.BuildConfig

internal object SettingsReview {
    fun items(prefs: Prefs, group: ReviewGroup, automatic: Boolean): List<ReviewItem> {
        if (automatic && !prefs.bool(group.flag, false)) return emptyList()
        val since = if (automatic) prefs.int(group.since, 0) else null
        return ReviewPolicy.pending(group, prefs.int(group.through, 0), BuildConfig.VERSION_CODE, since) {
            if (prefs.sp.contains(it.key)) prefs.bool(it.key, it.default) else null
        }
    }

    fun enable(prefs: Prefs, group: ReviewGroup, enabled: Boolean) {
        prefs.edit {
            putBoolean(group.flag, enabled)
            if (enabled) putInt(group.since, BuildConfig.VERSION_CODE)
        }
    }

    fun finish(prefs: Prefs, group: ReviewGroup, items: List<ReviewItem>, choices: Map<ReviewToggle, Boolean>): Boolean {
        val changed = ReviewPolicy.changes(items, choices)
        prefs.edit {
            for ((item) in changed) putBoolean(item.key, choices.getValue(item))
            putInt(group.through, maxOf(BuildConfig.VERSION_CODE, prefs.int(group.through, 0)))
        }
        return changed.any { it.toggle.engine }
    }
}
