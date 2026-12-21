package com.dongziv

import android.util.Log
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * First page of every home section, saved on the phone. Opening the app shows the saved list at once; a list older
 * than [FRESH_MS] is refreshed in the background for the next opening (stale-while-revalidate).
 */
object HomeCache {
    private const val FOLDER = "DONGZIV_HOME"
    private const val FRESH_MS = 15 * 60 * 1000L
    private const val MAX_AGE_MS = 24 * 60 * 60 * 1000L

    data class Item(
        val name: String,
        val url: String,
        val poster: String?,
        val type: String,
        val episode: Int?,
        val headers: Map<String, String>,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshing = ConcurrentHashMap.newKeySet<String>()

    /** Saved items, or null when there is nothing younger than a day; [onStale] runs in the background when old. */
    fun get(section: String, onStale: suspend () -> Unit): List<Item>? {
        val raw = runCatching { getKey<String>(FOLDER, section) }.getOrNull() ?: return null
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val age = System.currentTimeMillis() - json.optLong("at")
        if (age > MAX_AGE_MS) return null
        if (age > FRESH_MS && refreshing.add(section)) {
            scope.launch {
                runCatching { onStale() }.onFailure { Log.w("HomeCache", "refresh $section: $it") }
                refreshing.remove(section)
            }
        }
        val list = json.optJSONArray("items") ?: return null
        return (0 until list.length()).mapNotNull { i ->
            val o = list.optJSONObject(i) ?: return@mapNotNull null
            val headers = o.optJSONObject("h")?.let { h -> h.keys().asSequence().associateWith { h.optString(it) } }.orEmpty()
            Item(o.optString("n"), o.optString("u"), o.optString("p").ifBlank { null }, o.optString("t"),
                o.optInt("e", -1).takeIf { it >= 0 }, headers)
        }.ifEmpty { null }
    }

    fun put(section: String, items: List<Item>) {
        if (items.isEmpty()) return
        val list = JSONArray()
        items.forEach { item ->
            list.put(JSONObject().put("n", item.name).put("u", item.url).put("p", item.poster.orEmpty()).put("t", item.type)
                .put("e", item.episode ?: -1).put("h", JSONObject(item.headers)))
        }
        runCatching { setKey(FOLDER, section, JSONObject().put("at", System.currentTimeMillis()).put("items", list).toString()) }
    }
}
