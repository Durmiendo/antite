package dev.antite.browser.data

import android.graphics.Bitmap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.antite.browser.l10n.T
import dev.antite.engine.EngineTab

class Tab(override val id: TabId, override val incognito: Boolean) : SessionTab {
    companion object {
        private var nextId = System.currentTimeMillis()

        fun create(incognito: Boolean) = Tab(TabId(nextId++), incognito)
    }

    init {
        if (id.value >= nextId) nextId = id.value + 1
    }

    override var url by mutableStateOf("")
    override var title by mutableStateOf("")
    override var state: String? = null
    override var restoredFrom: Long? = null
    var thumb by mutableStateOf<Bitmap?>(null)
    var thumbRequested = false
    internal var previewRevision = 0
    override var parentId: TabId? = null
    override var savedPosition: Int? = null
    override var lastUsed = 0L
    var lastCrashAt = 0L
    var canGoBack by mutableStateOf(false)
    var canGoForward by mutableStateOf(false)
    var loading by mutableStateOf(false)
    var progress by mutableIntStateOf(0)
    var secure by mutableStateOf(false)
    var securityHost by mutableStateOf("")
    var issuer by mutableStateOf("")
    var httpsOnlyFailed by mutableStateOf<String?>(null)
    override var desktop by mutableStateOf(false)
    // A user category id from Categories; null means only "All".
    override var category by mutableStateOf<CategoryId?>(null)
    // A container id from Containers, fixed when the tab is made; null is the common storage.
    override var container: ContainerId? = null
    var docLang: String? = null
    var translated by mutableStateOf(false)
    var bookmarked by mutableStateOf(false)
    var engineTab: EngineTab? = null
    var sessionGeneration = 0

    val live: Boolean get() = engineTab != null

    val label: String
        get() = when {
            title.isNotEmpty() -> title
            url.isNotEmpty() && url != "about:blank" -> url
            else -> T.tabNew
        }
}
