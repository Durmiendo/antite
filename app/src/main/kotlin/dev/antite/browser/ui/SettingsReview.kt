package dev.antite.browser.ui

import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import dev.antite.browser.Browser
import dev.antite.browser.data.ReviewGroup
import dev.antite.browser.data.ReviewToggle
import dev.antite.browser.data.SettingsReview
import dev.antite.browser.l10n.T

private val ReviewGroup.title get() = when (this) {
    ReviewGroup.New -> T.reviewNew
    ReviewGroup.Recommendations -> T.reviewRecommended
}

private val ReviewToggle.title get() = when (this) {
    ReviewToggle.Wrap -> T.vaultWrap
    ReviewToggle.Https -> T.privacyHttpsOnly
}

private val ReviewToggle.reason get() = when (this) {
    ReviewToggle.Wrap -> T.reviewWrap
    ReviewToggle.Https -> T.reviewHttps
}

private fun label(value: Boolean) = if (value) T.reviewOn else T.settingsOff

internal fun LazyListScope.reviewSettings(b: Browser, nav: Nav) {
    section(T.reviewUpdates)
    for (group in ReviewGroup.entries) item(key = group.flag) {
        val summary = if (group == ReviewGroup.New) T.reviewNotifyNew else T.reviewNotifyChanges
        SwitchRow(group.title, summary, b.prefs.bool(group.flag, false)) { SettingsReview.enable(b.prefs, group, it) }
    }
    nav(nav, T.reviewTitle, T.reviewManual) { ReviewPage(b, it, false) }
}

@Composable
internal fun ReviewPage(b: Browser, nav: Nav, automatic: Boolean) {
    val groups = ReviewGroup.entries.associateWith { SettingsReview.items(b.prefs, it, automatic) }
    val selections = remember { mutableStateMapOf<ReviewToggle, Boolean>() }
    Screen(b, nav, T.reviewTitle) {
        if (groups.values.all { it.isEmpty() }) note(T.reviewEmpty)
        for ((group, items) in groups) {
            if (items.isEmpty()) continue
            section(group.title)
            for ((toggle, current) in items) item(key = toggle.key) {
                val summary = T.reviewValues(current = label(current), proposed = label(toggle.recommended))
                SwitchRow(toggle.title, "$summary\n${toggle.reason}", selections[toggle] ?: current) { selections[toggle] = it }
            }
            fun finish(apply: Boolean) {
                if (items != SettingsReview.items(b.prefs, group, automatic)) {
                    selections.clear()
                    b.toast(T.reviewStale)
                    return
                }
                if (SettingsReview.finish(b.prefs, group, items, if (apply) selections else emptyMap())) b.applyEngineSettings()
                if (groups.all { it.key == group || it.value.isEmpty() }) nav.back()
            }
            action(T.reviewApply, null, "apply:${group.flag}") { finish(true) }
            action(T.reviewSkip, null, "skip:${group.flag}") { finish(false) }
        }
        if (groups.values.any { it.isNotEmpty() }) action(T.actionLater, T.reviewLater, "reviewLater") { nav.back() }
    }
}
