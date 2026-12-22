package dev.antite.browser.data

import org.json.JSONArray
import org.json.JSONObject

internal object TabSnapshot {
    fun json(t: SessionTab, pos: Int) = JSONObject().apply {
        put("id", t.id.value)
        put("pos", pos)
        put("url", t.url)
        put("title", t.title)
        t.state?.let { put("state", it) }
        put("desktop", t.desktop)
        t.category?.let { put("category", it.value) }
        t.container?.let { put("container", it.value) }
        put("lastUsed", t.lastUsed)
        t.restoredFrom?.let { put("restoredFrom", it) }
    }

    fun decode(bytes: ByteArray): TabStore.Loaded {
        val root = JSONObject(bytes.decodeToString(throwOnInvalidSequence = true))
        return TabStore.Loaded(tabs(root), root.optLong("selected").takeIf { it != 0L }?.let(::TabId))
    }

    fun tabs(root: JSONObject): List<PlacedTab<Tab>> = tabs(root.getJSONArray("tabs"))

    private fun tabs(arr: JSONArray) = (0 until arr.length()).map { i ->
        val o = arr.getJSONObject(i)
        PlacedTab(o.optInt("pos", i), tabOf(o))
    }

    fun tabOf(o: JSONObject) = Tab(TabId(o.getLong("id")), false).apply {
        url = o.optString("url")
        title = o.optString("title")
        state = if (o.has("state")) o.getString("state") else null
        desktop = o.optBoolean("desktop")
        category = CategoryId.parse(o.optString("category"))
        container = ContainerId.parse(o.optString("container"))
        lastUsed = o.optLong("lastUsed")
        restoredFrom = o.optLong("restoredFrom").takeIf { o.has("restoredFrom") }
    }
}
