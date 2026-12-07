package dev.antite.engine

import android.graphics.Bitmap
import java.io.InputStream

data class TabOptions(
    val privateMode: Boolean,
    val desktopMode: Boolean,
    val javascript: Boolean,
    val state: String? = null,
    val url: String? = null,
    // Tabs with the same id share cookies and site data with each other only; null is the common storage.
    val container: String? = null,
)

interface EngineTab {
    var desktopMode: Boolean
    var javascript: Boolean

    fun load(url: String)

    fun reload(bypassCache: Boolean = false)

    fun stop()

    fun goBack()

    fun goForward()

    fun setActive(active: Boolean)

    // A hint to the system: the process of the tab in front is the last one it kills. An adapter without it ignores it.
    fun setPriority(high: Boolean) {}

    fun exitFullscreen()

    fun purgeHistory()

    fun find(text: String?, backwards: Boolean, result: (current: Int, total: Int) -> Unit)

    fun clearFind()

    fun saveAsPdf(done: (InputStream?) -> Unit)

    fun translate(from: String, to: String, done: (error: String?) -> Unit)

    fun restoreOriginal(done: () -> Unit)

    fun close()
}

data class SecurityInfo(val secure: Boolean, val host: String, val issuer: String)

data class ContextInfo(
    val linkUrl: String?,
    val linkText: String?,
    val srcUrl: String?,
    val isImage: Boolean,
) {
    var saveImage: (((DownloadRequest?) -> Unit) -> Unit)? = null
}

class DownloadRequest(
    val url: String,
    val contentDisposition: String?,
    val contentType: String?,
    val body: InputStream,
    val contentLength: Long = -1,
)

data class TranslationState(
    val pageLanguage: String?,
    val translated: Boolean,
    val error: String?,
)

data class MediaMetadata(val title: String?, val artist: String?)

interface MediaController {
    fun play()

    fun pause()

    fun stop()

    fun next()

    fun previous()

    fun seekTo(seconds: Double)
}

sealed interface MediaEvent {
    data class Activated(val controller: MediaController) : MediaEvent
    data class Deactivated(val controller: MediaController) : MediaEvent
    data class Metadata(val controller: MediaController, val metadata: MediaMetadata) : MediaEvent
    data class Artwork(val controller: MediaController, val image: Bitmap) : MediaEvent
    data class Playing(val controller: MediaController) : MediaEvent
    data class Paused(val controller: MediaController) : MediaEvent
    data class Stopped(val controller: MediaController) : MediaEvent
    data class Fullscreen(val controller: MediaController, val full: Boolean, val width: Long, val height: Long) : MediaEvent
}

// HTTPS_ONLY came with adapter revision 4 and is last, so older adapters and shells stay compatible: an older
// adapter reports that failure as OTHER.
enum class LoadError { HOST_NOT_FOUND, CONNECTION, TIMEOUT, OFFLINE, SECURITY, BLOCKED, OTHER, HTTPS_ONLY }

interface TabCallbacks {
    fun active(): Boolean = true
    fun onLocationChange(url: String)

    fun errorPage(url: String, error: LoadError): String?

    fun onTitleChange(title: String)

    fun onPageStart(url: String)

    fun onPageStop(success: Boolean)

    fun onProgress(percent: Int)

    fun onSecurityChange(info: SecurityInfo)

    fun onNavigationState(canGoBack: Boolean, canGoForward: Boolean)

    fun onStateChange(state: String)

    fun onFirstPaint()

    // The vertical scroll of the page in screen pixels.
    fun onScroll(y: Int)

    fun onFullscreen(full: Boolean)

    fun onFocusRequest()

    fun onCloseRequest()

    fun onCrash()

    fun onNewTab(url: String, create: (TabOptions, TabCallbacks) -> EngineTab): EngineTab

    fun allowJavascript(url: String): Boolean

    fun onVisit(url: String, title: String?): Boolean

    fun isVisited(urls: List<String>, done: (BooleanArray) -> Unit)

    fun onContextMenu(info: ContextInfo)

    fun onDownload(request: DownloadRequest)

    fun onPageMeta(pageUrl: String, iconUrl: String?, themeColor: Int?)

    fun onPrompt(prompt: Prompt)

    fun onContentPermission(request: ContentPermissionRequest)

    fun onMediaPermission(request: MediaPermissionRequest)

    fun onAndroidPermission(request: AndroidPermissionRequest)

    fun onTranslationOffer()

    fun onTranslationState(state: TranslationState)

    fun onMedia(event: MediaEvent)
}
