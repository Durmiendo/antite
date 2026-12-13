package dev.antite.browser

import android.Manifest
import android.app.role.RoleManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Bundle
import android.os.PersistableBundle
import android.provider.DocumentsContract
import android.view.WindowInsets
import android.view.WindowInsetsController
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.toArgb
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import dev.antite.browser.data.Tab
import dev.antite.browser.engine.EngineSetupActivity
import dev.antite.browser.engine.Engines
import dev.antite.browser.l10n.T
import dev.antite.browser.platform.AndroidRuntime
import dev.antite.browser.service.DownloadService
import dev.antite.browser.service.MediaService
import dev.antite.browser.ui.AntiteTheme
import dev.antite.browser.ui.BrowserScreen
import dev.antite.browser.ui.LocalBrowser
import dev.antite.browser.ui.showTransferRecovery
import dev.antite.browser.ui.paletteOf
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    companion object {
        private const val STARTED_AFTER_MS = 10_000L
    }

    lateinit var browser: Browser
        private set
    val pip = Pip(this)

    private var filesResult: ((List<Uri>?) -> Unit)? = null
    private var createResult: ((Uri?) -> Unit)? = null
    private var openResult: ((Uri?) -> Unit)? = null
    private var permissionsResult: ((Boolean) -> Unit)? = null
    private var roleResult: ((Boolean) -> Unit)? = null
    private var navHidden = false
    private var resumeAuthPending = false

    private val pick = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val done = filesResult
        filesResult = null
        done?.invoke(ActivityResultContracts.GetMultipleContents().parseResult(result.resultCode, result.data))
    }
    private val create = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        createResult?.invoke(if (r.resultCode == RESULT_OK) r.data?.data else null)
        createResult = null
    }
    private val open = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        openResult?.invoke(uri)
        openResult = null
    }
    private var openManyResult: ((List<Uri>) -> Unit)? = null
    private val openMany = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        openManyResult?.invoke(uris)
        openManyResult = null
    }
    private val requestRole = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        roleResult?.invoke(r.resultCode == RESULT_OK)
        roleResult = null
    }
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        permissionsResult?.invoke(r.isNotEmpty() && r.values.all { it })
        permissionsResult = null
    }

    override fun onCreate(state: Bundle?) {
        if (BuildConfig.TAB_TIMING) TabTiming.configure(intent?.getStringExtra("tabTimingDelay"))
        TabTiming.mark("activity.begin")
        super.onCreate(state)
        StrictModeSetup.enableIfDebuggable(this)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        val app = application as AntiteApp
        app.recoveryFailure?.let { return showTransferRecovery(app, it) }
        val engine = TabTiming.stage("engine") { Engines.create(this) }
        if (engine == null) {
            startActivity(Intent(this, EngineSetupActivity::class.java).putExtras(intent))
            finish()
            return
        }
        if (engine !is dev.antite.engine.PageNetwork &&
            dev.antite.browser.data.PageProxies.configured(dev.antite.browser.data.Prefs(this))) {
            android.widget.Toast.makeText(this, dev.antite.browser.l10n.T.proxyUpdate, android.widget.Toast.LENGTH_LONG).show()
            startActivity(Intent(this, EngineSetupActivity::class.java).putExtra("requireProxy", true))
            finish()
            return
        }
        if (engine is dev.antite.engine.PageNetwork) {
            val prefs = dev.antite.browser.data.Prefs(applicationContext)
            engine.proxyStatus { dev.antite.browser.data.PageProxies.configured(prefs) }
        }
        browser = TabTiming.stage("browser") { Browser(this, engine) }
        pip.register()
        val store = Engines.store(this)
        window.decorView.postDelayed({ Thread { store.markStarted() }.start() }, STARTED_AFTER_MS)
        TabTiming.stage("view") { browser.attachView(browser.engine.createView(this)) }
        browser.engineNews.pollWhileOpen()
        val action = intent?.action
        TabTiming.stage("restore") { browser.restore(intent?.data == null && (action == null || action == Intent.ACTION_MAIN)) }
        browser.moveCipher()
        if (state == null) {
            browser.handleIntent(intent, browser.categoryToResume == null && (browser.current == null || browser.prefs.int("startup", 0) == 1))
        } else if (browser.current == null && browser.categoryToResume == null) {
            browser.newTabAndFocus(false)
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                TabTiming.mark("back.handled")
                if (!browser.onBack()) moveTaskToBack(true)
            }
        })
        setContent {
            val dark = browser.prefs.isDark()
            val oled = browser.prefs.isOled()
            SideEffect { browser.engineView?.setCover(paletteOf(dark, oled).page.toArgb()) }
            AntiteTheme(dark, oled) {
                CompositionLocalProvider(LocalBrowser provides browser) { BrowserScreen(browser) }
            }
            window.insetsController?.setSystemBarsAppearance(
                if (dark) 0 else WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
            )
        }
        if (BuildConfig.TAB_TIMING) AndroidRuntime.traceFirstDraw(window.decorView)
        TabTiming.mark("activity.end")
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (::browser.isInitialized) browser.handleIntent(intent, false) else setIntent(intent)
    }

    override fun onResume() {
        TabTiming.mark("resume.begin")
        super.onResume()
        if (::browser.isInitialized) {
            if (browser.current?.let(browser::tabLocked) != true) browser.restoreLostPage()
            browser.engineNews.onResume()
            browser.defaultBrowser.check()
            browser.vaultAccess.relock()
            browser.reenter()
            resumeAuthPending = true
            window.decorView.post(::resumeProtectedPage)
            DownloadService.startWaiting(this)
            if (MediaService.playing) MediaService.update(this)
        }
        TabTiming.mark("resume.end")
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (BuildConfig.TAB_TIMING && event.keyCode == android.view.KeyEvent.KEYCODE_BACK &&
            event.action == android.view.KeyEvent.ACTION_UP) TabTiming.mark("back")
        return super.dispatchKeyEvent(event)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) window.decorView.post(::resumeProtectedPage)
    }

    private fun resumeProtectedPage() {
        if (!resumeAuthPending || !hasWindowFocus()) return
        resumeAuthPending = false
        if (browser.overlay == Overlay.VAULT && !browser.vaultAccess.open) {
            browser.overlay = Overlay.NONE
            browser.showVault()
        } else browser.resumeLockedCategory()
    }

    override fun onPause() {
        resumeAuthPending = false
        super.onPause()
        if (!::browser.isInitialized) return
        browser.captureThumb(browser.current)
        browser.saveNow()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (::browser.isInitialized && AndroidRuntime.memoryPressure(level)) {
            browser.trimPreviews()
        }
    }

    override fun onStop() {
        super.onStop()
        if (::browser.isInitialized) browser.onStop()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (::browser.isInitialized) pip.unregister()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (::browser.isInitialized) pip.onUserLeaveHint()
    }

    override fun onPictureInPictureModeChanged(inPip: Boolean, config: Configuration) {
        super.onPictureInPictureModeChanged(inPip, config)
        if (::browser.isInitialized) pip.onModeChanged(inPip, lifecycle.currentState == Lifecycle.State.CREATED)
    }

    fun pickFiles(mimeTypes: List<String>, multiple: Boolean, source: UploadSource?, done: (List<Uri>?) -> Unit) {
        filesResult = { uris ->
            if (uris.isNullOrEmpty()) done(uris) else lifecycleScope.launch { done(Uploads.copy(this@MainActivity, uris)) }
        }
        val intent = Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType(mimeTypes.singleOrNull()?.takeIf { '/' in it } ?: "*/*")
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multiple)
        val start = when (source) {
            UploadSource.DOWNLOADS -> DocumentsContract.buildRootUri("com.android.providers.downloads.documents", "downloads")
            UploadSource.IMAGES -> DocumentsContract.buildRootUri("com.android.providers.media.documents", "images_root")
            UploadSource.DEVICE -> DocumentsContract.buildRootUri("com.android.externalstorage.documents", "primary")
            UploadSource.RECENT, null -> null
        }
        if (start != null) intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, start)
        pick.launch(intent)
    }

    fun createDocument(name: String, mime: String, done: (Uri?) -> Unit) {
        createResult = done
        create.launch(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(mime)
            .putExtra(Intent.EXTRA_TITLE, name))
    }

    fun openDocument(mimeTypes: List<String>, done: (Uri?) -> Unit) {
        openResult = done
        open.launch(arrayOf("*/*") + mimeTypes)
    }

    fun openDocuments(done: (List<Uri>) -> Unit) {
        openManyResult = done
        openMany.launch(arrayOf("*/*"))
    }

    fun requestPermissions(list: List<String>, done: (Boolean) -> Unit) {
        permissionsResult?.invoke(false)
        permissionsResult = done
        permissions.launch(list.toTypedArray())
    }

    fun requestNotificationPermission(onlyOnce: Boolean) {
        if (onlyOnce) {
            if (browser.prefs.sp.getBoolean("askedNotif", false)) return
            browser.prefs.edit { putBoolean("askedNotif", true) }
        }
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(listOf(Manifest.permission.POST_NOTIFICATIONS)) {}
        }
    }

    fun canBeDefaultBrowser() = getSystemService(RoleManager::class.java).isRoleAvailable(RoleManager.ROLE_BROWSER)

    fun isDefaultBrowser() = getSystemService(RoleManager::class.java).isRoleHeld(RoleManager.ROLE_BROWSER)

    // The system asks the user; it answers "no" at once without asking after the user refused twice.
    fun requestDefaultBrowser(done: (Boolean) -> Unit) {
        roleResult = done
        requestRole.launch(getSystemService(RoleManager::class.java).createRequestRoleIntent(RoleManager.ROLE_BROWSER))
    }

    fun setFullscreen(full: Boolean) {
        browser.fullscreen = full
        pip.update()
        val c = window.insetsController ?: return
        if (full) {
            c.hide(WindowInsets.Type.systemBars())
            c.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } else {
            c.show(WindowInsets.Type.systemBars())
            navHidden = false
        }
    }

    // Like Cromite: the navigation bar slides away with the toolbar while scrolling down.
    fun setNavigationBarHidden(hide: Boolean) {
        val c = window.insetsController ?: return
        if (browser.fullscreen || hide == navHidden) return
        navHidden = hide
        if (hide) {
            c.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            c.hide(WindowInsets.Type.navigationBars())
        } else {
            c.show(WindowInsets.Type.navigationBars())
        }
    }

    fun copy(text: String, sensitive: Boolean = false) {
        val clip = ClipData.newPlainText(if (sensitive) "password" else "url", text)
        if (sensitive) clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
        getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
        browser.toast(T.toastCopied)
    }

    fun share(url: String, title: String?) {
        if (url.isEmpty()) return
        val i = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, url)
        if (!title.isNullOrEmpty()) i.putExtra(Intent.EXTRA_SUBJECT, title)
        startActivity(Intent.createChooser(i, null))
    }

    fun addShortcut(t: Tab, icon: Bitmap?) {
        if (!Urls.isWeb(t.url)) return browser.toast(T.shortcutSiteOnly)
        val sm = getSystemService(ShortcutManager::class.java)
        if (sm == null || !sm.isRequestPinShortcutSupported) return browser.toast(T.shortcutUnsupported)
        val host = Urls.host(t.url)
        val label = t.title.ifEmpty { host }
        // The id names the address: two sites must not share one, or pinning the second replaces the first.
        val id = java.security.MessageDigest.getInstance("SHA-256").digest(t.url.toByteArray())
            .take(16).joinToString("") { "%02x".format(it) }
        sm.requestPinShortcut(ShortcutInfo.Builder(this, "site-$id")
            .setShortLabel(label.take(24))
            .setLongLabel(label)
            .setIcon(Icon.createWithBitmap(icon ?: letterIcon(host)))
            .setIntent(Intent(Intent.ACTION_VIEW, Uri.parse(t.url)).setClass(this, MainActivity::class.java))
            .build(), null)
    }

    private fun letterIcon(host: String): Bitmap {
        val size = (48 * resources.displayMetrics.density).toInt()
        val b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.color = android.graphics.Color.HSVToColor(floatArrayOf(Math.abs(host.hashCode() % 360).toFloat(), 0.45f, 0.75f))
        c.drawCircle(size / 2f, size / 2f, size / 2f, p)
        p.color = android.graphics.Color.WHITE
        p.textSize = size * 0.5f
        p.textAlign = Paint.Align.CENTER
        p.typeface = Typeface.DEFAULT_BOLD
        c.drawText(host.take(1).uppercase(), size / 2f, size / 2f + size * 0.18f, p)
        return b
    }
}
