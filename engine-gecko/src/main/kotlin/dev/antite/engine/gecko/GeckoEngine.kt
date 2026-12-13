package dev.antite.engine.gecko

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import dev.antite.engine.AutofillStore
import dev.antite.engine.BackgroundService
import dev.antite.engine.Capability
import dev.antite.engine.ColorScheme
import dev.antite.engine.CookiePolicy
import dev.antite.engine.DataKind
import dev.antite.engine.DnsOverHttpsMode
import dev.antite.engine.DownloadRequest
import dev.antite.engine.Engine
import dev.antite.engine.EngineInfo
import dev.antite.engine.EngineSettings
import dev.antite.engine.EngineTab
import dev.antite.engine.EngineView
import dev.antite.engine.Extension
import dev.antite.engine.Extensions
import dev.antite.engine.FingerprintProtection
import dev.antite.engine.Language
import dev.antite.engine.LanguageModel
import dev.antite.engine.NotificationHandler
import dev.antite.engine.PermissionEntry
import dev.antite.engine.PermissionStore
import dev.antite.engine.PermissionValue
import dev.antite.engine.SitePermission
import dev.antite.engine.StorageCleaner
import dev.antite.engine.TabCallbacks
import dev.antite.engine.TabOptions
import dev.antite.engine.TrackingProtection
import dev.antite.engine.Translation
import dev.antite.engine.WebNotificationEvent
import org.json.JSONObject
import org.mozilla.geckoview.ContentBlocking
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSession.PermissionDelegate
import org.mozilla.geckoview.GeckoSession.PermissionDelegate.ContentPermission
import org.mozilla.geckoview.GeckoWebExecutor
import org.mozilla.geckoview.WebRequest
import org.mozilla.geckoview.StorageController
import org.mozilla.geckoview.TranslationsController.RuntimeTranslation
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebExtensionController
import org.mozilla.geckoview.WebNotification
import org.mozilla.geckoview.WebNotificationDelegate

class GeckoEngine private constructor(
    internal val context: Context,
    settings: (List<BackgroundService>) -> EngineSettings,
) : Engine, dev.antite.engine.PageNetwork {
    companion object {
        private const val ICONS_EXTENSION_ID = "icons@antite.dev"
        private const val ICONS_EXTENSION_URL = "resource://android/assets/extensions/icons/"
        @Volatile
        private var instance: GeckoEngine? = null

        internal fun create(context: Context, settings: (List<BackgroundService>) -> EngineSettings): GeckoEngine =
            instance ?: synchronized(this) {
                instance ?: GeckoEngine(context.applicationContext, settings).also { instance = it }
            }
    }

    internal val proxyFilter = org.mozilla.geckoview.ProxyFilter()
    internal val runtime: GeckoRuntime
    internal val main = Handler(Looper.getMainLooper())
    internal var iconsExtension: WebExtension? = null
    internal var trackingEnabled = true
        private set
    private val liveTabs = mutableSetOf<GeckoTab>()
    override val backgroundServices = GeckoPreferences.services

    override val info = EngineInfo("gecko", org.mozilla.geckoview.BuildConfig.MOZILLA_VERSION)

    override val capabilities = setOf(
        Capability.EXTENSIONS,
        Capability.AUTOFILL,
        Capability.TRANSLATION,
        Capability.SITE_PERMISSIONS,
        Capability.WEB_NOTIFICATIONS,
        Capability.SAVE_AS_PDF,
        Capability.MEDIA_SESSION,
    )

    init {
        runtime = GeckoRuntime.create(
            context,
            GeckoRuntimeSettings.Builder().configFilePath(GeckoConfig.prepare(context, settings(backgroundServices))).build(),
        )
        installPageMessages(runtime.webExtensionController, ICONS_EXTENSION_URL, ICONS_EXTENSION_ID) { e ->
            iconsExtension = e
            liveTabs.forEach { it.attachIconMessages() }
        }
    }

    internal fun register(tab: GeckoTab) {
        liveTabs += tab
    }

    internal fun unregister(tab: GeckoTab) {
        liveTabs -= tab
    }

    override fun createTab(options: TabOptions, callbacks: TabCallbacks): EngineTab =
        GeckoTab(this, options, callbacks, open = true)

    override fun createView(context: Context): EngineView = GeckoEngineView(TouchGeckoView(context))

    private val web by lazy { GeckoWebExecutor(runtime) }
    private val io = java.util.concurrent.Executors.newCachedThreadPool()

    override fun fetch(url: String, maxBytes: Int, done: (ByteArray?) -> Unit) =
        fetch(url, maxBytes, GeckoWebExecutor.FETCH_FLAGS_NONE, done)

    override fun proxyStatus(configured: () -> Boolean) {
        proxyFilter.configured = configured
    }

    override fun privateFetch(url: String, maxBytes: Int, done: (ByteArray?) -> Unit) =
        fetch(url, maxBytes, GeckoWebExecutor.FETCH_FLAGS_PRIVATE or GeckoWebExecutor.FETCH_FLAGS_ANONYMOUS, done)

    private fun fetch(url: String, maxBytes: Int, flags: Int, done: (ByteArray?) -> Unit) {
        val result = try {
            web.fetch(WebRequest.Builder(url).build(), flags)
        } catch (e: Exception) {
            done(null)
            return
        }
        result.accept({ resp ->
            io.execute {
                val bytes = try {
                    val body = resp?.body
                    if (resp == null || resp.statusCode !in 200..299 || body == null) null
                    else body.use { input ->
                        val out = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(16 * 1024)
                        while (out.size() <= maxBytes) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                        }
                        if (out.size() > maxBytes) null else out.toByteArray()
                    }
                } catch (e: Exception) {
                    null
                }
                main.post { done(bytes) }
            }
        }, { main.post { done(null) } })
    }

    override fun download(url: String, referrer: String?, privateMode: Boolean, done: (DownloadRequest?) -> Unit) {
        val result = try {
            val request = WebRequest.Builder(url).apply { if (referrer != null) referrer(referrer) }.build()
            web.fetch(request, if (privateMode) GeckoWebExecutor.FETCH_FLAGS_PRIVATE else GeckoWebExecutor.FETCH_FLAGS_NONE)
        } catch (e: Exception) {
            done(null)
            return
        }
        result.accept({ resp ->
            val body = resp?.body
            if (resp == null || resp.statusCode !in 200..299 || body == null) {
                try { body?.close() } catch (e: java.io.IOException) { Log.w("Antite", "fetch body not closed", e) }
                main.post { done(null) }
                return@accept
            }
            fun header(name: String) = resp.headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
            val r = responseDownload(resp.uri, body, ::header)
            main.post { done(r) }
        }, { main.post { done(null) } })
    }

    override fun applySettings(settings: EngineSettings) {
        val s = runtime.settings
        s.setPreferredColorScheme(
            when (settings.colorScheme) {
                ColorScheme.SYSTEM -> GeckoRuntimeSettings.COLOR_SCHEME_SYSTEM
                ColorScheme.LIGHT -> GeckoRuntimeSettings.COLOR_SCHEME_LIGHT
                ColorScheme.DARK -> GeckoRuntimeSettings.COLOR_SCHEME_DARK
            },
        )
        s.setJavaScriptEnabled(true)
        s.setAutomaticFontSizeAdjustment(false)
        s.setFontSizeFactor(settings.fontScale)
        s.setForceUserScalableEnabled(settings.forceUserZoom)
        s.setDoubleTapZoomingEnabled(settings.doubleTapZoom)
        s.setGlobalPrivacyControl(settings.globalPrivacyControl)
        s.setAllowInsecureConnections(
            if (settings.httpsOnly) GeckoRuntimeSettings.HTTPS_ONLY else GeckoRuntimeSettings.ALLOW_ALL,
        )
        s.setTranslationsOfferPopup(settings.offerTranslation)
        s.setLocales(settings.locales.takeIf { it.isNotEmpty() }?.toTypedArray())

        val doh = settings.dohUrl
        if (settings.dohMode == DnsOverHttpsMode.OFF || doh == null) {
            s.setTrustedRecursiveResolverMode(GeckoRuntimeSettings.TRR_MODE_OFF)
        } else {
            s.setTrustedRecursiveResolverUri(doh)
            s.setTrustedRecursiveResolverMode(
                if (settings.dohMode == DnsOverHttpsMode.ONLY) GeckoRuntimeSettings.TRR_MODE_ONLY
                else GeckoRuntimeSettings.TRR_MODE_FIRST,
            )
        }

        val cb = s.contentBlocking
        trackingEnabled = settings.tracking != TrackingProtection.OFF
        liveTabs.forEach { it.session.settings.useTrackingProtection = trackingEnabled }
        when (settings.tracking) {
            TrackingProtection.STRICT -> {
                cb.setEnhancedTrackingProtectionLevel(ContentBlocking.EtpLevel.STRICT)
                cb.setAntiTracking(ContentBlocking.AntiTracking.STRICT)
                cb.setStrictSocialTrackingProtection(true)
            }
            TrackingProtection.OFF -> {
                cb.setEnhancedTrackingProtectionLevel(ContentBlocking.EtpLevel.NONE)
                cb.setAntiTracking(ContentBlocking.AntiTracking.NONE)
                cb.setStrictSocialTrackingProtection(false)
            }
            TrackingProtection.STANDARD -> {
                cb.setEnhancedTrackingProtectionLevel(ContentBlocking.EtpLevel.DEFAULT)
                cb.setAntiTracking(ContentBlocking.AntiTracking.DEFAULT)
                cb.setStrictSocialTrackingProtection(false)
            }
        }
        val cookies = when (settings.cookies) {
            CookiePolicy.ISOLATE_THIRD_PARTY -> ContentBlocking.CookieBehavior.ACCEPT_FIRST_PARTY_AND_ISOLATE_OTHERS
            CookiePolicy.BLOCK_TRACKERS -> ContentBlocking.CookieBehavior.ACCEPT_NON_TRACKERS
            CookiePolicy.BLOCK_THIRD_PARTY -> ContentBlocking.CookieBehavior.ACCEPT_FIRST_PARTY
            CookiePolicy.ALLOW_ALL -> ContentBlocking.CookieBehavior.ACCEPT_ALL
        }
        cb.setCookieBehavior(cookies)
        cb.setCookieBehaviorPrivateMode(cookies)
        cb.setQueryParameterStrippingEnabled(settings.stripTrackingParams)
        cb.setQueryParameterStrippingPrivateBrowsingEnabled(settings.stripTrackingParams)
        val off = settings.disabledServices
        val safeBrowsing = BackgroundService.SAFE_BROWSING !in off
        cb.setSafeBrowsing(if (safeBrowsing) ContentBlocking.SafeBrowsing.DEFAULT else ContentBlocking.SafeBrowsing.NONE)
        s.setFingerprintingProtection(settings.fingerprinting != FingerprintProtection.PRIVATE_ONLY)
        s.setFingerprintingProtectionPrivateBrowsing(true)
        s.setLoginAutofillEnabled(settings.autofillPasswords)
        GeckoConfig.apply(settings)
    }

    override fun setAutofillStore(store: AutofillStore) {
        runtime.autocompleteStorageDelegate = GeckoAutofill.storage(store)
    }

    override fun setNotificationHandler(handler: NotificationHandler) {
        runtime.webNotificationDelegate = object : WebNotificationDelegate {
            override fun onShowNotification(n: WebNotification) {
                handler.onNotification(
                    WebNotificationEvent.Show(
                        id = "${n.origin}|${n.tag}",
                        title = n.title ?: "",
                        text = n.text ?: "",
                        origin = n.origin,
                        silent = n.silent,
                        click = { n.click() },
                        shown = { ok -> if (ok) n.show() else n.dismiss() },
                    ),
                )
            }

            override fun onCloseNotification(n: WebNotification) {
                handler.onNotification(WebNotificationEvent.Close("${n.origin}|${n.tag}"))
            }
        }
    }

    override val storage = object : StorageCleaner {
        override fun clear(what: Set<DataKind>, done: (Boolean) -> Unit) {
            var flags = 0L
            if (DataKind.CACHE in what) flags = flags or StorageController.ClearFlags.ALL_CACHES
            if (DataKind.COOKIES_AND_SITE_DATA in what) {
                flags = flags or StorageController.ClearFlags.COOKIES or StorageController.ClearFlags.SITE_DATA or
                    StorageController.ClearFlags.DOM_STORAGES or StorageController.ClearFlags.AUTH_SESSIONS
            }
            if (DataKind.PERMISSIONS in what) {
                flags = flags or StorageController.ClearFlags.PERMISSIONS or StorageController.ClearFlags.SITE_SETTINGS
            }
            if (flags == 0L) {
                done(true)
                return
            }
            runtime.storageController.clearData(flags).accept({ done(true) }, { done(false) })
        }

        override fun clearSite(host: String, done: (Boolean) -> Unit) {
            runtime.storageController.clearDataFromBaseDomain(host, StorageController.ClearFlags.ALL)
                .accept({ done(true) }, { done(false) })
        }

        override fun clearContainer(id: String, done: (Boolean) -> Unit) {
            runtime.storageController.clearDataForSessionContext(id)
            done(true)
        }
    }

    override val permissions = object : PermissionStore {
        private val known = mutableMapOf<Pair<String, SitePermission>, ContentPermission>()

        override fun list(done: (List<PermissionEntry>) -> Unit) {
            runtime.storageController.allPermissions.accept({ list ->
                val out = mutableListOf<PermissionEntry>()
                for (p in list.orEmpty()) {
                    val kind = sitePermission(p.permission) ?: continue
                    known[p.uri to kind] = p
                    out += PermissionEntry(p.uri, kind, permissionValue(p.value), p.privateMode)
                }
                done(out)
            }, { done(emptyList()) })
        }

        override fun set(origin: String, permission: SitePermission, value: PermissionValue) {
            val raw = when (value) {
                PermissionValue.ALLOW -> ContentPermission.VALUE_ALLOW
                PermissionValue.BLOCK -> ContentPermission.VALUE_DENY
                PermissionValue.ASK -> 0
            }
            for (type in geckoTypes(permission)) {
                val p = make(origin, type) ?: continue
                runtime.storageController.setPermission(p, raw)
            }
        }

        override fun remove(entry: PermissionEntry) {
            val p = known[entry.origin to entry.permission] ?: return
            runtime.storageController.setPermission(p, 0)
        }
    }

    internal fun forgetLater(p: ContentPermission) {
        main.postDelayed({ runtime.storageController.setPermission(p, 0) }, 1500)
    }

    private fun make(origin: String, type: String): ContentPermission? = try {
        val base = origin.trimEnd('/')
        ContentPermission.fromJson(
            JSONObject()
                .put("uri", "$base/")
                .put("principal", JSONObject().put("1", JSONObject().put("0", "$base/")).toString())
                .put("privateMode", false)
                .put("perm", type)
                .put("value", ContentPermission.VALUE_PROMPT),
        )
    } catch (e: Exception) {
        null
    }

    private fun permissionValue(v: Int) = when (v) {
        ContentPermission.VALUE_ALLOW -> PermissionValue.ALLOW
        ContentPermission.VALUE_DENY -> PermissionValue.BLOCK
        else -> PermissionValue.ASK
    }

    override val extensions: Extensions = object : Extensions {
        private val installed = linkedMapOf<String, WebExtension>()
        private val actions = mutableMapOf<String, WebExtension.Action>()
        private var popupHandler: (((TabCallbacks) -> EngineTab) -> Unit)? = null
        private var changed: (() -> Unit)? = null

        init {
            val ctl = runtime.webExtensionController
            ctl.promptDelegate = object : WebExtensionController.PromptDelegate {
                override fun onInstallPromptRequest(
                    extension: WebExtension,
                    permissions: Array<String>,
                    origins: Array<String>,
                    dataCollectionPermissions: Array<String>,
                ): GeckoResult<WebExtension.PermissionPromptResponse> =
                    GeckoResult.fromValue(WebExtension.PermissionPromptResponse(true, true, false))
            }
            ctl.list().accept { list -> list.orEmpty().filter { !it.isBuiltIn }.forEach(::register) }
        }

        private fun register(e: WebExtension?) {
            if (e == null) return
            installed[e.id] = e
            e.setActionDelegate(object : WebExtension.ActionDelegate {
                override fun onBrowserAction(ext: WebExtension, session: GeckoSession?, action: WebExtension.Action) {
                    if (session == null) actions[ext.id] = action
                }

                override fun onTogglePopup(ext: WebExtension, action: WebExtension.Action) = openPopup()

                override fun onOpenPopup(ext: WebExtension, action: WebExtension.Action) = openPopup()
            })
            changed?.invoke()
        }

        private fun openPopup(): GeckoResult<GeckoSession>? {
            val handler = popupHandler ?: return null
            var tab: GeckoTab? = null
            handler { cb -> GeckoTab.popup(this@GeckoEngine, cb).also { tab = it } }
            return tab?.let { GeckoResult.fromValue(it.session) }
        }

        override fun list() = installed.values.map {
            Extension(it.id, it.metaData.name ?: it.id, it.metaData.optionsPageUrl, actions.containsKey(it.id))
        }

        override fun ensureInstalled(id: String, url: String) {
            runtime.webExtensionController.list().accept { list ->
                if (list.orEmpty().none { it.id == id }) runtime.webExtensionController.install(url).accept(::register)
            }
        }

        override fun clickAction(id: String) {
            actions[id]?.click()
        }

        override fun setTabActive(tab: EngineTab, active: Boolean) {
            runtime.webExtensionController.setTabActive((tab as GeckoTab).session, active)
        }

        override fun setPopupHandler(handler: ((TabCallbacks) -> EngineTab) -> Unit) {
            popupHandler = handler
        }

        override fun setChangeListener(listener: () -> Unit) {
            changed = listener
        }
    }

    override val translation: Translation = object : Translation {
        override fun supported(done: (List<Language>, List<Language>) -> Unit, failed: () -> Unit) {
            RuntimeTranslation.listSupportedLanguages().accept({ sup ->
                if (sup == null) {
                    failed()
                    return@accept
                }
                done(
                    sup.fromLanguages.orEmpty().map { Language(it.code, it.localizedDisplayName ?: it.code) },
                    sup.toLanguages.orEmpty().map { Language(it.code, it.localizedDisplayName ?: it.code) },
                )
            }, { failed() })
        }

        override fun models(done: (List<LanguageModel>) -> Unit, failed: () -> Unit) {
            RuntimeTranslation.listModelDownloadStates().accept({ list ->
                done(list.orEmpty().mapNotNull { m ->
                    val l = m.language ?: return@mapNotNull null
                    LanguageModel(Language(l.code, l.localizedDisplayName ?: l.code), m.isDownloaded == true, m.size)
                })
            }, { failed() })
        }

        private fun manage(code: String, op: String, done: (Boolean) -> Unit) {
            RuntimeTranslation.manageLanguageModel(
                RuntimeTranslation.ModelManagementOptions.Builder()
                    .languageToManage(code)
                    .operation(op)
                    .operationLevel(RuntimeTranslation.LANGUAGE)
                    .build(),
            ).accept({ done(true) }, { done(false) })
        }

        override fun downloadModel(code: String, done: (Boolean) -> Unit) = manage(code, RuntimeTranslation.DOWNLOAD, done)

        override fun deleteModel(code: String, done: (Boolean) -> Unit) = manage(code, RuntimeTranslation.DELETE, done)

        override fun neverTranslateSites(done: (List<String>) -> Unit) {
            RuntimeTranslation.getNeverTranslateSiteList().accept({ done(it.orEmpty()) }, { done(emptyList()) })
        }

        override fun allowTranslateSite(site: String, done: () -> Unit) {
            RuntimeTranslation.setNeverTranslateSpecifiedSite(false, site).accept({ done() }, { done() })
        }
    }
}
