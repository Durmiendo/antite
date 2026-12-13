package dev.antite.browser.ui

import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.withResumed
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.antite.browser.Browser
import dev.antite.browser.LibraryKind
import dev.antite.browser.Overlay
import dev.antite.browser.R
import dev.antite.browser.confirmStorage
import dev.antite.browser.data.Secure
import dev.antite.browser.data.AppStorage
import dev.antite.browser.data.AppStorage.Group
import dev.antite.browser.lang.catching
import dev.antite.browser.l10n.T
import dev.antite.browser.ring
import dev.antite.browser.showVault
import java.text.NumberFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun StoragePage(b: Browser, nav: Nav) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    var deviceRequest by remember { mutableIntStateOf(-1) }
    val mode = remember(Secure.revision.intValue) { b.ring.mode }
    var access by remember(mode) { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    var group by remember { mutableStateOf<Group?>(null) }
    fun lock() {
        revision++
        access = false
        group = null
    }
    DisposableEffect(b, lifecycle) {
        b.storageScreens++
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE && (access || deviceRequest != revision)) lock()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lock()
            lifecycle.removeObserver(observer)
            b.storageScreens--
        }
    }

    val visible = b.overlay == Overlay.SETTINGS
    LaunchedEffect(visible) { if (!visible) lock() }
    if (!access || !visible) {
        Screen(b, nav, T.settingsStorage) {
            item {
                Box(Modifier.fillMaxWidth().padding(top = 24.dp), contentAlignment = Alignment.Center) {
                    Ico(R.drawable.ic_shield_lock, size = 40)
                }
            }
            action(T.storageUnlockTitle, modeName(mode), "storage:unlock") {
                val request = ++revision
                fun valid() = revision == request && b.overlay == Overlay.SETTINGS && b.ring.mode == mode
                b.confirmStorage(::valid, { deviceRequest = request }) {
                    scope.launch {
                        lifecycle.withResumed {
                            if (valid()) {
                                deviceRequest = -1
                                access = true
                            }
                        }
                    }
                }
            }
        }
        return
    }

    val selected = group
    if (selected == null) {
        BackHandler {
            lock()
            nav.back()
        }
        StorageOverview(b, { lock(); nav.back() }) { group = it }
    } else {
        BackHandler { group = null }
        StorageDetails(b, nav, selected, { group = null }, ::lock)
    }
}

@Composable
private fun StorageOverview(b: Browser, back: () -> Unit, select: (Group) -> Unit) {
    var revision by remember { mutableIntStateOf(0) }
    val result by produceState<Result<AppStorage.Usage>?>(null, revision) {
        value = null
        value = withContext(Dispatchers.IO) { catching { AppStorage.read(b.activity.dataDir.toPath()) { ensureActive() } } }
    }
    val percent = remember { NumberFormat.getPercentInstance() }
    PageScaffold(T.settingsStorage, back) {
        val usage = result?.getOrNull()
        when {
            result == null -> note(T.storageReading)
            usage == null -> note(T.storageReadFailed)
            else -> {
                item(key = "total") { StorageSummary(b, usage) }
                if (!usage.complete) note(T.storagePartial)
                note(T.storageScope)
                for ((group, bytes) in usage.bytes) {
                    val title = group.storageTitle()
                    item(key = group) {
                        val p = LocalPalette.current
                        val share = if (usage.total > 0) percent.format(bytes.toDouble() / usage.total) else percent.format(0.0)
                        SettingRow(title, "${Formatter.formatFileSize(b.activity, bytes)} · $share", onClick = { select(group) },
                            leading = {
                                Box(Modifier.size(38.dp).background(group.storageColor().copy(alpha = .16f), CircleShape),
                                    contentAlignment = Alignment.Center) {
                                    Ico(group.storageIcon(), tint = group.storageColor())
                                }
                            }, trailing = { Ico(R.drawable.ic_chevron_right, tint = p.icon) })
                    }
                }
            }
        }
        if (result != null) action(T.storageRecalculate, null, "storage:refresh") { revision++ }
    }
}

@Composable
private fun StorageSummary(b: Browser, usage: AppStorage.Usage) {
    val p = LocalPalette.current
    val segments = usage.bytes.map { (group, bytes) -> group.storageColor() to bytes }
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)
            .background(p.card, RoundedCornerShape(20.dp)).padding(18.dp),
    ) {
        Text(T.storageTotal, color = p.textSecondary, fontSize = 14.sp)
        Text(Formatter.formatFileSize(b.activity, usage.total), color = p.text, fontSize = 32.sp, fontWeight = FontWeight.SemiBold)
        Canvas(Modifier.fillMaxWidth().padding(top = 14.dp).height(12.dp).clip(RoundedCornerShape(6.dp)).background(p.divider)) {
            if (usage.total == 0L) return@Canvas
            var start = 0f
            for ((color, bytes) in segments) {
                val width = (size.width * (bytes.toDouble() / usage.total)).toFloat()
                if (width > 0) drawRect(color, Offset(start, 0f), Size(width, size.height))
                start += width
            }
        }
    }
}

private fun Group.storageTitle() = when (this) {
    Group.ENGINE -> T.storageEngine
    Group.SITES -> T.storageSites
    Group.TABS -> T.storageTabs
    Group.HISTORY -> T.menuHistory
    Group.LIBRARY -> T.storageLibrary
    Group.VAULT -> T.vaultTitle
    Group.AUTOFILL -> T.storageAutofill
    Group.KEYS -> T.keysTitle
    Group.SETTINGS -> T.settingsTitle
    Group.CACHE -> T.storageCache
    Group.OTHER -> T.storageOther
}

private fun Group.storageIcon() = when (this) {
    Group.ENGINE -> R.drawable.ic_devices
    Group.SITES -> R.drawable.ic_public
    Group.TABS -> R.drawable.ic_tab
    Group.HISTORY -> R.drawable.ic_history
    Group.LIBRARY -> R.drawable.ic_download
    Group.VAULT -> R.drawable.ic_shield_lock
    Group.AUTOFILL, Group.KEYS -> R.drawable.ic_key
    Group.SETTINGS -> R.drawable.ic_settings
    Group.CACHE, Group.OTHER -> R.drawable.ic_folder
}

@Composable
private fun Group.storageColor(): Color {
    val p = LocalPalette.current
    return when (this) {
        Group.ENGINE -> if (p.dark) Color(0xFF9AB8FF) else Color(0xFF315ABD)
        Group.SITES -> if (p.dark) Color(0xFF78D8AE) else Color(0xFF20704E)
        Group.TABS -> if (p.dark) Color(0xFFC9AEFF) else Color(0xFF7050A7)
        Group.HISTORY -> if (p.dark) Color(0xFFF6C680) else Color(0xFF8A550E)
        Group.CACHE -> if (p.dark) Color(0xFFF5A6B4) else Color(0xFF9B3D55)
        Group.VAULT -> p.secure
        else -> p.textSecondary
    }
}

@Composable
private fun StorageDetails(b: Browser, nav: Nav, group: Group, back: () -> Unit, lock: () -> Unit) {
    val technical = group == Group.ENGINE || group == Group.CACHE
    val inventory by produceState<Result<AppStorage.Inventory>?>(null, group) {
        if (technical) value = withContext(Dispatchers.IO) {
            catching { AppStorage.files(b.activity.dataDir.toPath(), group) { ensureActive() } }
        }
    }
    fun open(action: () -> Unit) {
        lock()
        action()
    }
    fun open(page: SettingsPage): Unit = open { nav.push(page.title) { Screen(b, it, page) } }
    PageScaffold(group.storageTitle(), back) {
        when (group) {
            Group.SITES -> action(T.settingsSites, T.settingsSitesSummary, "storage:sites") { open(siteSettingsPage(b)) }
            Group.TABS -> {
                action(T.storageOpenTabs, null, "storage:tabs") { open { b.showSwitcher() } }
                action(T.menuRecentTabs, null, "storage:closed") { open { b.showLibrary(LibraryKind.CLOSED) } }
            }
            Group.HISTORY -> action(T.menuHistory, null, "storage:history") { open { b.showLibrary(LibraryKind.HISTORY) } }
            Group.LIBRARY -> {
                action(T.menuBookmarks, null, "storage:bookmarks") { open { b.showLibrary(LibraryKind.BOOKMARKS) } }
                action(T.storageDownloadRecords, null, "storage:downloads") { open { b.showLibrary(LibraryKind.DOWNLOADS) } }
            }
            Group.VAULT -> action(T.storageOpenVault, null, "storage:vault") { open(b::showVault) }
            Group.AUTOFILL -> action(T.storageAutofill, T.settingsCatAutofillSummary, "storage:autofill") { open(autofillPage(b)) }
            Group.KEYS -> action(T.keysTitle, null, "storage:keys") { open(keysPage(b)) }
            Group.SETTINGS -> note(T.storageSettingsDescription)
            Group.OTHER -> note(T.storageOtherDescription)
            Group.ENGINE, Group.CACHE -> {
                val result = inventory
                val files = result?.getOrNull()
                when {
                    result == null -> note(T.storageReading)
                    files == null -> note(T.storageReadFailed)
                    else -> {
                        if (!files.complete) note(T.storagePartial)
                        if (files.files.isEmpty()) note(T.storageNoFiles)
                        items(files.files, key = { it.name }) { entry ->
                            val name = when (entry.name) {
                                "cache/uploads", "cache/uploads-vault" -> T.storageUploadFiles
                                else -> entry.name
                            }
                            SettingRow(name, Formatter.formatFileSize(b.activity, entry.size))
                        }
                    }
                }
            }
        }
    }
}
