package com.dongziv

import android.util.Base64
import android.util.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder

/**
 * Klien donghuafast.site (aplikasi SvelteKit, bukan WordPress). Semua data diambil dari
 * endpoint `__data.json` yang memakai format "devalue" SvelteKit:
 *  - `/__data.json`                      -> animes[] (seluruh katalog, ~70 judul)
 *  - `/donghua/<id>/__data.json`          -> anime { ..., episodes[] }
 *  - `/donghua/<id>/<epId>/__data.json`   -> episode { video_url, ... }
 * Setiap episode hanya punya satu video_url (iframe/Drive/player pembungkus/mp4).
 */
object DonghuaFast {
    const val BASE = "https://donghuafast.site"
    const val LABEL = "DonghuaFast"
    private const val UA =
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36"
    private const val TIMEOUT = 15L
    private const val CATALOG_TTL_MS = 30 * 60 * 1000L

    val imageHeaders = mapOf("User-Agent" to UA)

    data class Title(
        val id: String,
        val title: String,
        val poster: String?,
        val type: String?,
        val status: String?,
        val rating: Double?,
        val latestEpisode: Int?,
        val updatedAt: String?,
        val synopsis: String?,
    ) {
        val url get() = "$BASE/donghua/$id"
    }

    data class Episode(val id: String, val number: Int?, val title: String?)

    data class Anime(val info: Title, val episodes: List<Episode>)

    fun isDonghuaFast(url: String) = runCatching { URI(url).host?.contains("donghuafast") == true }.getOrDefault(false)

    fun idOf(url: String): String? = Regex("""/donghua/([0-9a-f-]{36})""").find(url)?.groupValues?.get(1)

    // ---------------------------------------------------------- devalue

    /** Ubah format "flattened devalue" SvelteKit menjadi Map/List/primitive biasa. */
    private fun devalue(data: JSONArray): Any? {
        val memo = HashMap<Int, Any?>()
        fun resolve(index: Int): Any? {
            if (index < 0) return null // -1 undefined, -2 hole, -3 NaN, dll.
            memo[index]?.let { return it }
            return when (val v = data.opt(index)) {
                is JSONArray -> {
                    if (v.length() > 0 && v.opt(0) is String &&
                        v.getString(0) in setOf("Date", "Set", "Map", "BigInt", "RegExp", "URL")
                    ) {
                        v.opt(1)
                    } else {
                        val list = ArrayList<Any?>()
                        memo[index] = list
                        for (i in 0 until v.length()) list.add(resolve(v.optInt(i, -1)))
                        list
                    }
                }
                is JSONObject -> {
                    val map = LinkedHashMap<String, Any?>()
                    memo[index] = map
                    v.keys().forEach { k -> map[k] = resolve(v.optInt(k, -1)) }
                    map
                }
                JSONObject.NULL -> null
                else -> v
            }
        }
        return resolve(0)
    }

    /** Ambil `__data.json` sebuah route lalu kembalikan node data yang punya [key]. */
    private suspend fun data(path: String, key: String): Map<*, *>? {
        val url = BASE + path.trimEnd('/') + "/__data.json?x-sveltekit-invalidated=01"
        val json = JSONObject(app.get(url, headers = mapOf("User-Agent" to UA), referer = "$BASE/", timeout = TIMEOUT).text)
        val nodes = json.optJSONArray("nodes") ?: return null
        for (i in 0 until nodes.length()) {
            val node = nodes.optJSONObject(i) ?: continue
            if (node.optString("type") != "data") continue
            val root = devalue(node.optJSONArray("data") ?: continue) as? Map<*, *> ?: continue
            if (root.containsKey(key)) return root
        }
        return null
    }

    private fun Map<*, *>.str(key: String) = (this[key] as? String)?.trim()?.ifBlank { null }
    private fun Map<*, *>.num(key: String) = (this[key] as? Number)
        ?: (this[key] as? String)?.toDoubleOrNull()

    private fun Map<*, *>.toTitle(): Title? {
        val id = str("id") ?: return null
        return Title(
            id = id,
            title = str("title") ?: return null,
            poster = str("poster_url"),
            type = str("type"),
            status = str("status"),
            rating = num("rating")?.toDouble(),
            latestEpisode = num("latest_episode")?.toInt(),
            updatedAt = str("updated_at"),
            synopsis = str("synopsis")?.let(::cleanSynopsis),
        )
    }

    /** Sinopsis donghuafast diakhiri baris SEO ("Nonton <judul> ..."); buang. */
    private fun cleanSynopsis(text: String): String =
        text.split(Regex("""\n\s*\n\s*Nonton """)).first().trim()

    // ---------------------------------------------------------- catalog

    private val catalogLock = Mutex()
    private var catalogCache: List<Title> = emptyList()
    private var catalogAt = 0L

    /** Seluruh katalog (di-cache 30 menit). Kosong bila situs tidak bisa diakses. */
    suspend fun catalog(): List<Title> = catalogLock.withLock {
        if (catalogCache.isNotEmpty() && System.currentTimeMillis() - catalogAt < CATALOG_TTL_MS) return catalogCache
        val fresh = runCatching {
            (data("", "animes")?.get("animes") as? List<*>).orEmpty().mapNotNull { (it as? Map<*, *>)?.toTitle() }
        }.onFailure { Log.w(LABEL, "Katalog gagal: $it") }.getOrDefault(emptyList())
        Log.i(LABEL, "Katalog: ${fresh.size} judul")
        if (fresh.isNotEmpty()) {
            catalogCache = fresh.sortedByDescending { it.updatedAt.orEmpty() }
            catalogAt = System.currentTimeMillis()
        }
        catalogCache
    }

    suspend fun anime(id: String): Anime? {
        val root = data("/donghua/$id", "anime") ?: return null
        val anime = root["anime"] as? Map<*, *> ?: return null
        val info = anime.toTitle() ?: return null
        val episodes = (anime["episodes"] as? List<*>).orEmpty().mapNotNull { e ->
            val m = e as? Map<*, *> ?: return@mapNotNull null
            Episode(m.str("id") ?: return@mapNotNull null, m.num("episode_number")?.toInt(), m.str("title"))
        }
        return Anime(info, episodes)
    }

    // ---------------------------------------------------------- video

    /** `episodeRef` = "<animeId>/<episodeId>". */
    suspend fun loadLinks(episodeRef: String, subs: (SubtitleFile) -> Unit, emit: (ExtractorLink) -> Unit) {
        val root = data("/donghua/$episodeRef", "episode") ?: return
        val raw = (root["episode"] as? Map<*, *>)?.str("video_url") ?: return
        resolve(raw, subs, emit)
    }

    private suspend fun resolve(raw: String, subs: (SubtitleFile) -> Unit, emit: (ExtractorLink) -> Unit) {
        val url = Regex("""src=["']([^"']+)""").find(raw)?.groupValues?.get(1)?.takeIf { "<iframe" in raw } ?: raw.trim()
        val host = runCatching { URI(url).host.orEmpty().lowercase() }.getOrDefault("")
        val query = runCatching { URI(url).rawQuery.orEmpty() }.getOrDefault("")
        fun param(name: String) = Regex("""(?:^|&)$name=([^&]*)""").find(query)?.groupValues?.get(1)
            ?.let { URLDecoder.decode(it, "UTF-8") }

        when {
            host.contains("drive.google.com") || host.contains("drive.usercontent.google.com") -> {
                val id = Regex("""/d/([A-Za-z0-9_-]+)""").find(url)?.groupValues?.get(1) ?: param("id") ?: return
                video("Drive", "https://drive.usercontent.google.com/download?id=$id&export=download&confirm=t", emit)
            }
            // Player pembungkus di GitHub Pages: ?id=<base64url JSON {"sources":[{file}],"s":sub}>
            host.endsWith("github.io") && param("id") != null -> {
                val json = JSONObject(String(b64(param("id")!!)))
                json.optJSONArray("sources")?.let { list ->
                    for (i in 0 until list.length()) list.optJSONObject(i)?.optString("file")?.let { video("Player", it, emit) }
                }
                json.optString("s").takeIf { it.startsWith("http") }?.let { subs(newSubtitleFile("Indonesia", it)) }
            }
            host.endsWith("github.io") && param("sources") != null -> {
                val list = JSONArray(param("sources")!!)
                for (i in 0 until list.length()) list.optJSONObject(i)?.optString("src")?.let { video("Player", it, emit) }
            }
            // player-embed(2).blogspot.com/?play=<key> -> API KV.
            host.contains("player-embed") && param("play") != null -> {
                val json = JSONObject(
                    app.get("https://kv-clone.pages.dev/api/kv/streaming_6512/${param("play")}", timeout = TIMEOUT).text
                )
                val v = json.optString("v")
                val sources = runCatching { JSONArray(v) }.getOrNull()
                if (sources != null) {
                    for (i in 0 until sources.length()) sources.optJSONObject(i)?.optString("src")?.let { video("Player", it, emit) }
                } else if (v.startsWith("http")) video("Player", v, emit)
            }
            // player.deploy-html.sbs/player.html?player=<key> -> baris di Google Sheet CSV.
            host.contains("deploy-html") && param("player") != null -> sheetPlayer(param("player")!!, subs, emit)
            // get.*.workers.dev/v/<id> -> <source src="..."> (yang relatif sudah mati).
            host.endsWith("workers.dev") -> {
                val page = app.get(url, referer = "$BASE/", headers = mapOf("User-Agent" to UA), timeout = TIMEOUT).text
                Regex("""<source[^>]+src=["'](https?://[^"']+)""").find(page)?.groupValues?.get(1)?.let { video("Player", it, emit) }
            }
            // xhtml player: ?id=<base64 {"v":url}>
            param("id") != null && host.contains("xhtml") -> {
                JSONObject(String(b64(param("id")!!))).optString("v").takeIf { it.startsWith("http") }?.let { video("Player", it, emit) }
            }
            Regex("""\.(mp4|mkv|webm)(\?|$)""").containsMatchIn(url) -> video("MP4", url, emit)
            else -> AnichinExtractors.extract(serverName(host), url, "$BASE/", subs, emit)
        }
    }

    private suspend fun sheetPlayer(key: String, subs: (SubtitleFile) -> Unit, emit: (ExtractorLink) -> Unit) {
        val csv = app.get(
            "https://docs.google.com/spreadsheets/d/e/2PACX-1vTlt5mlyjooF95OBhR94NLtKxYMlOPzIr4xbiPM27iVXq4_f40gHKxLlXkwQrzCG6LM-WpK58p_hKtN/pub?gid=301438118&single=true&output=csv",
            timeout = TIMEOUT,
        ).text
        val row = parseCsv(csv).firstOrNull { it.firstOrNull() == key } ?: return
        val json = JSONObject(row.getOrNull(1) ?: return)
        json.optJSONArray("sources")?.let { list ->
            for (i in 0 until list.length()) list.optJSONObject(i)?.optString("url")?.let { video("Player", it, emit) }
        }
        json.optJSONArray("tracks")?.let { list ->
            for (i in 0 until list.length()) {
                val t = list.optJSONObject(i) ?: continue
                t.optString("src").takeIf { it.startsWith("http") }?.let { subs(newSubtitleFile(t.optString("label", "Indonesia"), it)) }
            }
        }
    }

    /** CSV sederhana (RFC 4180): field ber-kutip boleh berisi koma, newline, dan "" escape. */
    private fun parseCsv(text: String): List<List<String>> {
        val rows = ArrayList<List<String>>()
        var row = ArrayList<String>()
        val field = StringBuilder()
        var quoted = false
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                quoted && c == '"' && text.getOrNull(i + 1) == '"' -> { field.append('"'); i++ }
                c == '"' -> quoted = !quoted
                !quoted && c == ',' -> { row.add(field.toString()); field.clear() }
                !quoted && (c == '\n' || c == '\r') -> {
                    if (c == '\r' && text.getOrNull(i + 1) == '\n') i++
                    row.add(field.toString()); field.clear(); rows.add(row); row = ArrayList()
                }
                else -> field.append(c)
            }
            i++
        }
        if (field.isNotEmpty() || row.isNotEmpty()) { row.add(field.toString()); rows.add(row) }
        return rows
    }

    private suspend fun video(kind: String, url: String, emit: (ExtractorLink) -> Unit) {
        if (!url.startsWith("http") || url.contains("vidmingo")) return // vidmingo sudah mati (404 semua)
        val name = "$LABEL · $kind"
        val type = if (url.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
        emit(newExtractorLink(name, name, url, type) {
            headers = mapOf("User-Agent" to UA)
        })
    }

    private fun serverName(host: String) = "$LABEL · " + when {
        host.endsWith("ok.ru") -> "OK.ru"
        else -> host.removePrefix("www.").substringBefore('.').replaceFirstChar { it.uppercase() }
    }

    private fun b64(text: String): ByteArray {
        val clean = text.trim().replace('-', '+').replace('_', '/')
        return Base64.decode(clean + "=".repeat((4 - clean.length % 4) % 4), Base64.DEFAULT)
    }
}
