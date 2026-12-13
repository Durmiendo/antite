package dev.antite.engine.gecko

import dev.antite.engine.BackgroundService
import dev.antite.engine.EngineSettings
import dev.antite.engine.FingerprintProtection
import dev.antite.engine.PermissionDefault
import dev.antite.engine.WebRtcPolicy

internal object GeckoPreferences {
    // use-surfacecontrol: Gecko draws into a child SurfaceControl of its own size, so a resized view crops the
    // old frame instead of Android stretching it until the next one (off by default in Firefox, read at startup).
    private const val BASE_CONFIG =
        "prefs:\n  media.hardwaremediakeys.enabled: true\n  widget.android.use-surfacecontrol: true\n  dom.ipc.processPriorityManager.backgroundGracePeriodMS: 300000\n  dom.ipc.processPriorityManager.backgroundPerceivableGracePeriodMS: 300000\n"
    private const val CONNECTIVITY = "connectivity"
    private const val REMOTE_SETTINGS = "remote-settings"
    private const val ADDON_UPDATES = "addon-updates"
    private const val OCSP = "ocsp"
    private val SAFE_BROWSING_HOSTS = listOf("safebrowsing.googleapis.com")
    private val REMOTE_SETTINGS_HOSTS =
        listOf("firefox.settings.services.mozilla.com", "firefox-settings-attachments.cdn.mozilla.net")


    val services = listOf(
        BackgroundService(
            BackgroundService.SAFE_BROWSING, "Безопасный просмотр Google",
            "Списки опасных сайтов и загрузок, обновляются несколько раз в час",
            SAFE_BROWSING_HOSTS, defaultEnabled = false,
        ),
        BackgroundService(
            CONNECTIVITY, "Проверка подключения",
            "При запуске и смене сети: запрос success.txt по IPv4 и IPv6 и DNS-запрос example.org",
            listOf("firefox-portal-detection.com", "example.org"), defaultEnabled = true,
            offEffect = "Браузер не заметит страницу входа в сеть Wi-Fi (кафе, транспорт) и хуже определит, есть ли IPv6",
        ),
        BackgroundService(
            REMOTE_SETTINGS, "Списки Mozilla",
            "Раз в сутки: отозванные сертификаты (CRLite), промежуточные сертификаты, списки трекеров, " +
                "запрещённые расширения. По запросу: модели перевода",
            REMOTE_SETTINGS_HOSTS, defaultEnabled = true,
            offEffect = "Перестанут обновляться списки трекеров и отозванных сертификатов, не будет работать перевод страниц",
        ),
        BackgroundService(
            ADDON_UPDATES, "Обновления расширений",
            "Раз в сутки: версии установленных расширений, новая версия скачивается",
            listOf("versioncheck.addons.mozilla.org", "addons.mozilla.org"), defaultEnabled = true,
            offEffect = "uBlock Origin и другие расширения не будут обновляться. Списки фильтров uBlock обновляются отдельно",
        ),
        BackgroundService(
            OCSP, "Проверка сертификатов (OCSP)",
            "Для сайтов с EV-сертификатом: вопрос центру сертификации, не отозван ли сертификат. Центр видит, какой сайт открыт",
            listOf("OCSP-сервер центра сертификации сайта"), defaultEnabled = true,
            offEffect = "Отзыв EV-сертификатов проверяется только по спискам CRLite",
        ),
    )

    fun values(settings: EngineSettings): Map<String, Any> = buildMap {
        val off = settings.disabledServices
        val safeBrowsing = BackgroundService.SAFE_BROWSING !in off
        put("datareporting.policy.dataSubmissionEnabled", false)
        put("datareporting.healthreport.uploadEnabled", false)
        put("toolkit.telemetry.enabled", false)
        put("toolkit.telemetry.unified", false)
        put("browser.safebrowsing.malware.enabled", safeBrowsing)
        put("browser.safebrowsing.phishing.enabled", safeBrowsing)
        put("browser.safebrowsing.downloads.remote.enabled", safeBrowsing)
        put("network.connectivity-service.enabled", CONNECTIVITY !in off)
        put("extensions.update.enabled", ADDON_UPDATES !in off)
        put("security.OCSP.enabled", if (OCSP in off) 0 else 2)
        // Remote settings ignore a custom server in release builds, so disabled hosts resolve to localhost.
        val sinkholed = (if (safeBrowsing) emptyList() else SAFE_BROWSING_HOSTS) +
            (if (REMOTE_SETTINGS in off) REMOTE_SETTINGS_HOSTS else emptyList())
        put("network.dns.localDomains", sinkholed.joinToString(","))

        put("privacy.resistFingerprinting", settings.fingerprinting == FingerprintProtection.MAXIMUM)
        put("privacy.donottrackheader.enabled", settings.doNotTrack)

        for (name in listOf(
            "network.prefetch-next", "network.predictor.enabled", "browser.places.speculativeConnect.enabled",
        )) put(name, settings.preload)
        put("network.dns.disablePrefetch", !settings.preload)
        put("network.http.speculative-parallel-limit", if (settings.preload) 6 else 0)

        val rtc = settings.webRtc
        put("media.peerconnection.enabled", rtc != WebRtcPolicy.DISABLED)
        val hide = rtc != WebRtcPolicy.DEFAULT
        put("media.peerconnection.ice.default_address_only", hide)
        put("media.peerconnection.ice.no_host", hide)
        put("media.peerconnection.ice.proxy_only_if_behind_proxy", hide)
        put("media.peerconnection.ice.proxy_only", rtc == WebRtcPolicy.PROXY_ONLY)

        put("device.sensors.motion.enabled", settings.motionSensors)
        put("device.sensors.orientation.enabled", settings.motionSensors)
        for ((perm, def) in settings.permissionDefaults) {
            val value = when (def) {
                PermissionDefault.ASK -> 0
                PermissionDefault.ALLOW -> 1
                PermissionDefault.BLOCK -> 2
            }
            for (type in geckoTypes(perm)) put("permissions.default.$type", value)
        }

        put("signon.rememberSignons", settings.savePasswords)
        put("signon.generation.enabled", settings.savePasswords)
        put("extensions.formautofill.available", "on")
        put("extensions.formautofill.addresses.supported", if (settings.autofillAddresses) "on" else "off")
        put("extensions.formautofill.addresses.capture.requiredFields", "street-address,address-level2")
        put("extensions.formautofill.addresses.enabled", settings.autofillAddresses)
        put("extensions.formautofill.addresses.capture.enabled", settings.autofillAddresses)
        put("extensions.formautofill.creditCards.enabled", settings.autofillCards)
    }

    fun config(settings: EngineSettings) = buildString {
        append(BASE_CONFIG)
        for ((key, value) in values(settings)) {
            append("  ").append(key).append(": ")
            if (value is String) append('"').append(value).append('"') else append(value)
            append('\n')
        }
    }
}
