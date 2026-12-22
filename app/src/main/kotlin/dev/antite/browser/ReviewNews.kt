package dev.antite.browser

import dev.antite.browser.data.ReviewGroup
import dev.antite.browser.data.SettingsReview
import dev.antite.browser.l10n.T

internal class ReviewNews(private val browser: Browser) {
    private companion object {
        var offered = false
    }

    var request = -1
        private set

    fun offer() {
        if (offered || ReviewGroup.entries.none { SettingsReview.items(browser.prefs, it, true).isNotEmpty() }) return
        offered = true
        browser.show(UiDialog.Message(T.reviewTitle, T.reviewOffer, buttons = listOf(
            DialogButton(T.actionLater),
            DialogButton(T.reviewOpen) {
                request = browser.settingsOpenCount + 1
                browser.showSettings()
            },
        )))
    }
}
