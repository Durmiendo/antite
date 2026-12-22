package dev.antite.browser.ui

import android.net.Uri
import androidx.compose.runtime.Composable
import dev.antite.browser.data.ReviewToggle
import dev.antite.browser.Browser
import dev.antite.browser.FormField
import dev.antite.browser.R
import dev.antite.browser.clearDataDialog
import dev.antite.browser.data.CustomValues
import dev.antite.browser.data.Options
import dev.antite.browser.engine.Sources
import dev.antite.browser.l10n.L10n
import dev.antite.browser.l10n.T
import dev.antite.browser.openUboDashboard
import dev.antite.engine.BackgroundService

internal fun securityPage(b: Browser) = SettingsPage(T.settingsSecurity) { nav ->
    toggle(b, T.privacyHttpsOnly,
        T.privacyHttpsOnlySummary, ReviewToggle.Https.key, ReviewToggle.Https.default, ReviewToggle.Https.engine)
    b.engine.backgroundServices.firstOrNull { it.id == BackgroundService.SAFE_BROWSING }?.let { sb ->
        toggle(b, T.privacySafeBrowsing,
            T.privacySafeBrowsingSummary,
            b.prefs.serviceKey(sb.id), sb.defaultEnabled, true)
    }
    nav(nav, T.privacySecureDns, dohLabel(b)) { DnsPage(b, it) }
    section(T.privacyStorageKeys)
    page(b, nav, vaultSettingsPage(b), null)
    page(b, nav, keysPage(b), keysSummary(b))
    nav(nav, T.deviceTitle, T.deviceSummary) { DevicePage(b, it) }
}

internal fun privacyPage(b: Browser) = SettingsPage(T.settingsPrivacy) { nav ->
    action(T.menuClearData, T.privacyClearSummary, "row:clearData", b::clearDataDialog)
    section(T.privacyTrackingSection)
    choice(b, nav, T.privacyTracking, "tracking", Options.tracking, 0, true)
    choice(b, nav, T.privacyCookies, "cookies", Options.cookies, 0, true)
    choice(b, nav, T.privacyFingerprint, "fingerprint", Options.fingerprint, 0, true)
    if (b.prefs.int("fingerprint", 0) == 2) {
        note(T.privacyFingerprintMaximumNote)
    }
    choice(b, nav, "WebRTC", "webrtc", Options.webRtc, 1, true)
    toggle(b, T.privacyDnt, null, "dnt", false, true)
    toggle(b, "Global Privacy Control", T.privacyGpcSummary, "gpc", true, true)
    toggle(b, T.privacyStrip, T.privacyStripSummary, "strip", true, true)
    toggle(b, T.privacyPreload, T.privacyPreloadSummary,
        "preload", false, true)
    page(b, nav, networkPage(b), T.privacyNetworkSummary)
    section(T.privacySites)
    page(b, nav, siteSettingsPage(b), T.settingsSitesSummary)
    action("uBlock Origin", T.settingsUboSummary, "row:ubo", b::openUboDashboard)
}

// The engine describes its requests in its own words; known ones are shown in the interface language (bg-<id>-<part>).
private fun serviceText(s: BackgroundService, part: String, engineText: String): String {
    val key = "bg-${s.id}-$part"
    return L10n.format(key).takeIf { it != key } ?: engineText
}

internal fun serviceTitle(s: BackgroundService) = serviceText(s, "title", s.title)

internal fun serviceSummary(s: BackgroundService, on: Boolean) = buildString {
    append(serviceText(s, "summary", s.summary)).append("\n")
        .append(T.networkDestination(hosts = serviceText(s, "hosts", s.hosts.joinToString(", "))))
    val off = s.offEffect
    if (!on && off != null) append("\n").append(T.networkWhenOff(effect = serviceText(s, "off", off)))
}

internal fun networkPage(b: Browser) = SettingsPage(T.privacyNetwork) { nav ->
    note(T.networkNote)
    section("Antite")
    proxyRow(b, null)
    nav(nav, T.settingsUpdates, T.networkUpdates(interval = updatesSummary(b).replaceFirstChar { it.uppercase() }) + "\n" +
        T.networkDestination(hosts = Sources.updateSource(b.activity).let { Uri.parse(it.url).host ?: it.url })) {
        UpdatesPage(b, it)
    }
    toggle(b, T.privacySuggest,
        T.networkSuggestSummary + "\n" + T.networkDestination(hosts = b.prefs.suggestUrl?.let { Uri.parse(it).host } ?: T.networkSuggestNone), "searchSuggest", true, false)
    toggle(b, T.networkIcons, T.networkIconsSummary + "\n" + T.networkIconsDestination, "siteIcons", true, false)
    item(key = "dns") {
        val doh = b.prefs.dohUrl
        SettingRow(T.privacySecureDns,
            if (doh == null) T.networkDnsOff else T.networkDnsAll + "\n" + T.networkDestination(hosts = Uri.parse(doh).host),
            onClick = { nav.push(T.privacySecureDns) { DnsPage(b, it) } })
    }
    section(T.networkEngine(type = b.engine.info.type))
    b.engine.backgroundServices.forEach { s ->
        item(key = "bg:${s.id}") {
            val on = b.prefs.serviceEnabled(s)
            SwitchRow(serviceTitle(s), serviceSummary(s, on), on) { v ->
                b.prefs.edit { putBoolean(b.prefs.serviceKey(s.id), v) }
                b.applyEngineSettings()
            }
        }
    }
    section(T.networkExtensions)
    item {
        SettingRow("uBlock Origin",
            T.networkUboSummary,
            onClick = b::openUboDashboard)
    }
    section(T.networkNotSent)
    note(T.networkNotSentNote)
}

private fun dohLabel(b: Browser): String = when (val i = b.prefs.int("doh", 0)) {
    Options.doh.size -> b.prefs.custom("doh", Options.doh.size)?.let(::hostOf) ?: Options.doh[0].label
    else -> Options.doh[i.coerceIn(0, Options.doh.lastIndex)].label
}

@Composable
internal fun DnsPage(b: Browser, nav: Nav) {
    val doh = b.prefs.int("doh", 0)
    val own = b.prefs.custom("doh", Options.doh.size)
    Screen(b, nav, T.privacySecureDns) {
        item {
            SwitchRow(T.dnsUse, T.dnsUseSummary, doh != 0) { on ->
                b.prefs.edit { putInt("doh", if (on) maxOf(1, b.prefs.int("dohLast", 1)) else 0) }
                b.applyEngineSettings()
            }
        }
        if (doh != 0) {
            section(T.dnsProvider)
            Options.doh.drop(1).forEachIndexed { i, o ->
                item {
                    RadioRow(o.label, doh == i + 1) {
                        b.prefs.edit { putInt("doh", i + 1); putInt("dohLast", i + 1) }
                        b.applyEngineSettings()
                    }
                }
            }
            item {
                RadioRow(own?.let { T.choiceCustomValue(value = hostOf(it)) } ?: T.choiceCustom, doh == Options.doh.size) {
                    askCustom(b, T.dnsProvider, Custom(T.customDohField, FormField.Kind.URL, { CustomValues.dohUrl(it) != null }), own) { text ->
                        b.prefs.edit { putInt("doh", Options.doh.size); putInt("dohLast", Options.doh.size); putString("doh.custom", text) }
                        b.applyEngineSettings()
                    }
                }
            }
            choice(b, nav, T.dnsMode, "dohMode", Options.dohModes, 0, true)
        }
    }
}
