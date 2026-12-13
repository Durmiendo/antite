package dev.antite.browser.data

import org.json.JSONArray
import org.json.JSONObject

internal object TabSnapshot {
    fun tabs(root: JSONObject): List<TabStore.Placed> = tabs(root.getJSONArray("tabs"))

    private fun tabs(arr: JSONArray) = (0 until arr.length()).map { i ->
        val o = arr.getJSONObject(i)
        TabStore.Placed(o.optInt("pos", i), tabOf(o))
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
