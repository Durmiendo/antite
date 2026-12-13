package dev.antite.browser.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.util.LruCache
import androidx.compose.runtime.mutableIntStateOf
import dev.antite.browser.lang.catching
import dev.antite.browser.lang.decodedOrNull
import dev.antite.engine.Engine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File

// Site icons and theme colours, each category's apart under its key (CategoryFiles): the index "icons" maps a host to
// a random piece id and its theme colour, the pieces hold the pictures. Nothing names a host on the disk, and a site
// seen in a locked category shows in no other one. Incognito pages keep none.
class IconCache(context: Context, private val engine: Engine, private val files: CategoryFiles, private val download: () -> Boolean) {
    companion object {
        private const val SIZE = 96
        private const val MAX_BYTES = 512 * 1024
        private const val REFRESH_MS = 7L * 24 * 3600 * 1000
        private const val KIND = "icons"
        private val MISSING: Bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ALPHA_8)
    }

    val version = mutableIntStateOf(0)

    private val mem = LruCache<String, Bitmap>(300)
    private val colors = HashMap<String, Int>()
    private val themes = HashMap<String, Int>()
    private val inFlight = HashSet<String>()
    @Volatile private var generation = 0
    // Index of each category read so far: host -> {id, at, theme}. IO thread only.
    private val index = HashMap<String, JSONObject>()

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    init {
        // Before this cache: pictures named by their hosts, colours by host in the open. Only a cache: it goes.
        scope.launch {
            File(context.filesDir, "icons").deleteRecursively()
            context.deleteSharedPreferences("themes")
        }
    }

    private fun key(name: String, host: String) = "$name\u0000$host"

    private fun changed() {
        version.intValue++
    }

    private fun indexOf(name: String): JSONObject? = index[name] ?: catching { files.read(name, KIND) }
        .onFailure { android.util.Log.w("Antite", "site icon index unavailable for $name", it) }.getOrNull()?.also { index[name] = it }

    private fun entry(name: String, host: String): JSONObject? = indexOf(name)?.optJSONObject(host)

    fun get(category: CategoryId?, host: String?) = get(HistoryStore.nameOf(category), host)

    fun get(name: String, host: String?): Bitmap? {
        version.intValue
        if (host.isNullOrEmpty()) return null
        val k = key(name, host)
        val b = mem.get(k)
        if (b == null) {
            val requested = generation
            mem.put(k, MISSING)
            scope.launch {
                // Locked: asked again once the key is there.
                if (indexOf(name) == null) return@launch withContext(Dispatchers.Main) { if (requested == generation) mem.remove(k) }
                val e = entry(name, host) ?: return@launch
                val theme = e.optInt("theme")
                val d = e.optString("id").ifEmpty { null }?.let { files.readPiece(name, KIND, it) }?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                withContext(Dispatchers.Main) {
                    if (generation != requested) return@withContext
                    if (theme != 0) themes[k] = theme
                    if (d != null) {
                        mem.put(k, d)
                        colors.remove(k)
                    }
                    if (d != null || theme != 0) changed()
                }
            }
            return null
        }
        return if (b === MISSING) null else b
    }

    fun setTheme(category: CategoryId?, host: String, color: Int?) {
        val name = HistoryStore.nameOf(category)
        val k = key(name, host)
        val c = color ?: 0
        if ((themes[k] ?: 0) == c) return
        if (c == 0) themes.remove(k) else themes[k] = c
        changed()
        scope.launch {
            val idx = indexOf(name) ?: return@launch
            val e = idx.optJSONObject(host) ?: JSONObject().also { idx.put(host, it) }
            if (c == 0) e.remove("theme") else e.put("theme", c)
            catching { files.write(name, KIND, idx) }
        }
    }

    fun color(category: CategoryId?, host: String?): Int {
        if (host.isNullOrEmpty()) return 0
        val k = key(HistoryStore.nameOf(category), host)
        val b = get(category, host)
        themes[k]?.let { return it }
        colors[k]?.let { return it }
        if (b == null) return 0
        return dominant(b).also { colors[k] = it }
    }

    private fun dominant(b: Bitmap): Int {
        var r = 0L
        var g = 0L
        var bl = 0L
        var n = 0
        val hsv = FloatArray(3)
        for (y in 0 until b.height step 2) for (x in 0 until b.width step 2) {
            val p = b.getPixel(x, y)
            if (Color.alpha(p) < 160) continue
            Color.colorToHSV(p, hsv)
            if (hsv[1] < 0.3f || hsv[2] < 0.25f) continue
            r += Color.red(p)
            g += Color.green(p)
            bl += Color.blue(p)
            n++
        }
        if (n < (b.width / 2) * (b.height / 2) / 12) return 0
        return Color.rgb((r / n).toInt(), (g / n).toInt(), (bl / n).toInt())
    }

    fun onPageIcon(category: CategoryId?, host: String, iconUrl: String?, origin: String) {
        if (host.isEmpty() || iconUrl == null || !download()) return
        val name = HistoryStore.nameOf(category)
        val url = iconUrl.takeIf { it.startsWith("https://") || it.startsWith("http://") } ?: "$origin/favicon.ico"
        val requested = generation
        scope.launch {
            val e = entry(name, host)
            if (e != null && e.has("id") && System.currentTimeMillis() - e.optLong("at") < REFRESH_MS) return@launch
            if (files.key(name) == null) return@launch
            withContext(Dispatchers.Main) {
                if (generation == requested && inFlight.add(key(name, host))) fetch(name, host, url, "$origin/favicon.ico", requested)
            }
        }
    }

    private fun fetch(name: String, host: String, url: String, fallback: String?, requested: Int) {
        val k = key(name, host)
        engine.fetch(url, MAX_BYTES) { bytes ->
            scope.launch {
                if (generation != requested) return@launch
                val bmp = bytes?.let { decodedOrNull { BitmapFactory.decodeByteArray(it, 0, it.size) } }
                if (bmp == null) {
                    withContext(Dispatchers.Main) {
                        if (generation != requested) return@withContext
                        if (fallback != null && fallback != url) fetch(name, host, fallback, null, requested) else inFlight.remove(k)
                    }
                    return@launch
                }
                val scaled = Bitmap.createScaledBitmap(bmp, SIZE, SIZE, true)
                catching {
                    val idx = indexOf(name) ?: return@catching
                    val e = idx.optJSONObject(host) ?: JSONObject().also { idx.put(host, it) }
                    val id = e.optString("id").ifEmpty { files.newId() }
                    val png = ByteArrayOutputStream().also { scaled.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
                    if (files.writePiece(name, KIND, id, png)) {
                        e.put("id", id).put("at", System.currentTimeMillis())
                        files.write(name, KIND, idx)
                    }
                }
                withContext(Dispatchers.Main) {
                    if (generation != requested) return@withContext
                    inFlight.remove(k)
                    mem.put(k, scaled)
                    colors.remove(k)
                    changed()
                }
            }
        }
    }

    // A category's icons leave memory with its key; read again on the next use.
    fun close() {
        generation++
        inFlight.clear()
        mem.evictAll()
        colors.clear()
        themes.clear()
        scope.launch { index.clear() }
        changed()
    }

    fun clear() {
        close()
        scope.launch { files.dropKind(KIND) }
    }
}
