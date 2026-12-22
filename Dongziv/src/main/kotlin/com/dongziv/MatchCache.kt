package com.dongziv

import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import org.json.JSONObject

/**
 * On-device matches of titles that are not in matches.json (D-007): each title is matched once and the result kept.
 * A "no match" is checked again only when the other sites' catalogs grew (a new title appeared there).
 */
object MatchCache {
    private const val FOLDER = "DONGZIV_MATCH"

    /** Raised when the matching rules change, so results saved by older rules are matched again. */
    private const val RULES = 2

    data class Entry(val group: Matches.Group?, val dwCount: Int, val dfCount: Int, val rules: Int = RULES)

    private fun key(site: String, id: String) = "$site:$id"

    fun get(site: String, id: String): Entry? = runCatching {
        val raw = getKey<String>(FOLDER, key(site, id)) ?: return null
        val json = JSONObject(raw)
        val group = json.optJSONObject("g")?.let { g ->
            Matches.Group(
                anichin = g.optString("a").ifBlank { null },
                donghuafast = g.optString("d").ifBlank { null },
                donghuaworld = g.optString("w").ifBlank { null },
                dwSameNumbering = g.optBoolean("same"),
            )
        }
        Entry(group, json.optInt("dw"), json.optInt("df"), json.optInt("r", 1))
    }.getOrNull()

    fun put(site: String, id: String, entry: Entry) {
        val json = JSONObject().put("dw", entry.dwCount).put("df", entry.dfCount).put("r", entry.rules)
        entry.group?.let { g ->
            json.put("g", JSONObject().put("a", g.anichin.orEmpty()).put("d", g.donghuafast.orEmpty())
                .put("w", g.donghuaworld.orEmpty()).put("same", g.dwSameNumbering))
        }
        runCatching { setKey(FOLDER, key(site, id), json.toString()) }
    }

    /**
     * True when a cached result can be used: one from the current rules, and then a match always, a "no match" only
     * while no new titles appeared.
     */
    fun isFresh(entry: Entry, dwCount: Int, dfCount: Int): Boolean =
        entry.rules == RULES && (entry.group != null || (dwCount <= entry.dwCount && dfCount <= entry.dfCount))
}
