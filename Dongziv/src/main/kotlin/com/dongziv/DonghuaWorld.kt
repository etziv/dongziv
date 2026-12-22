package com.dongziv

import android.util.Base64
import android.util.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * donghuaworld.com: WordPress "animestream" like Anichin, but English labels, absolute links, and episode
 * servers as `div.server-item a[data-hash]` (base64 iframe) instead of `select.mirror`.
 */
object DonghuaWorld {
    const val BASE = "https://donghuaworld.com"
    const val LABEL = "DonghuaWorld"
    private const val TIMEOUT = 15L
    private const val SERVER_TIMEOUT_MS = 10_000L

    data class Card(val path: String, val title: String, val poster: String?, val type: String?) {
        val isAi get() = type?.contains("ai", ignoreCase = true) == true
    }

    /**
     * [number] is the number as labelled ("74 [205] (4K)" -> 74); [absolute] the bracketed overall number (205) that
     * season pages add to some episodes; [date] the air date.
     */
    data class Episode(val number: Int?, val path: String, val label: String, val absolute: Int? = null, val date: Long? = null)

    data class Series(
        val path: String,
        val title: String,
        val poster: String?,
        val synopsis: String?,
        val tags: List<String>,
        val type: String?,
        val status: String?,
        val year: Int?,
        val alt: String?,
        val released: String?,
        val episodes: List<Episode>,
    )

    fun isDonghuaWorld(url: String) = runCatching { URI(url).host?.contains("donghuaworld") == true }.getOrDefault(false)

    fun pathOf(url: String): String = runCatching { URI(url).path }.getOrNull()?.ifBlank { null }?.let(Matches::normalize) ?: url

    fun urlOf(path: String) = BASE + Matches.normalize(path)

    private suspend fun page(url: String): Document = app.get(url, timeout = TIMEOUT).document

    private fun Element.toCard(): Card? {
        val link = selectFirst("div.bsx > a, a[href]") ?: return null
        val title = selectFirst("div.tt")?.ownText()?.trim()?.ifBlank { null }
            ?: link.attr("title").ifBlank { selectFirst("h2")?.text() }?.trim()
            ?: return null
        val img = selectFirst("img")
        val poster = img?.attr("data-src")?.ifBlank { null } ?: img?.attr("src")
        return Card(pathOf(link.absUrl("href").ifBlank { link.attr("href") }), title, poster?.takeIf { it.startsWith("http") },
            selectFirst("div.typez")?.text())
    }

    private val catalogLock = Mutex()
    private var catalogCache: List<Pair<String, String>> = emptyList()
    private var catalogAt = 0L

    /** (title, path) of every series from /anime/list-mode/ (one request, cached 1 h). */
    suspend fun catalog(): List<Pair<String, String>> = catalogLock.withLock {
        if (catalogCache.isNotEmpty() && System.currentTimeMillis() - catalogAt < 60 * 60 * 1000L) return catalogCache
        val fresh = runCatching {
            page("$BASE/anime/list-mode/").select("div.soralist a.series[href]")
                .map { it.text().trim() to pathOf(it.absUrl("href").ifBlank { it.attr("href") }) }
        }.getOrDefault(emptyList())
        if (fresh.isNotEmpty()) {
            catalogCache = fresh
            catalogAt = System.currentTimeMillis()
        }
        catalogCache
    }

    /** Series cards of the update-ordered listing (30 per page); [type] is the site's filter value, e.g. "ai donghua". */
    suspend fun listing(page: Int, type: String? = null): List<Card> {
        val filter = type?.let { "&type=" + URLEncoder.encode(it, "UTF-8") }.orEmpty()
        return page("$BASE/anime/?order=update$filter&page=$page").select("div.listupd article.bs").mapNotNull { it.toCard() }
    }

    suspend fun search(query: String): List<Card> =
        page("$BASE/?s=${URLEncoder.encode(query, "UTF-8")}").select("div.listupd article.bs").mapNotNull { it.toCard() }

    /** "172 (4K)" -> 172, "Part 3" -> 3, "13-25" -> 13; "Movie (4K)" -> null. */
    private fun number(label: String): Int? = Regex("""\d+""").find(label)?.value?.toIntOrNull()

    /** "74 [205] (4K)" -> 205; "46 (4K) [END]" -> null. */
    private fun absolute(label: String): Int? = Regex("""\[(\d+)]""").find(label)?.groupValues?.get(1)?.toIntOrNull()

    private val dateFormat = SimpleDateFormat("MMMM d, yyyy", Locale.ENGLISH)

    private fun date(text: String?): Long? = text?.trim()?.let { runCatching { dateFormat.parse(it)?.time }.getOrNull() }

    suspend fun series(path: String): Series? {
        val doc = page(urlOf(path))
        val title = doc.selectFirst("h1.entry-title")?.text()?.trim() ?: return null
        val info = doc.selectFirst("div.bigcontent") ?: doc
        val spe = info.select("div.spe span").associate { span ->
            span.selectFirst("b")?.text()?.trim()?.trimEnd(':')?.lowercase().orEmpty() to span.text().substringAfter(":").trim()
        }
        val episodes = doc.select("div.eplister li a[href]").mapNotNull { a ->
            val label = a.selectFirst("div.epl-num")?.text()?.trim().orEmpty()
            Episode(number(label), pathOf(a.absUrl("href")), label.ifBlank { a.selectFirst("div.epl-title")?.text().orEmpty() },
                absolute(label), date(a.selectFirst("div.epl-date")?.text()))
        }.reversed()
        return Series(
            path = Matches.normalize(path),
            title = title,
            poster = info.selectFirst("div.thumb img")?.let { it.attr("data-src").ifBlank { it.attr("src") } }?.ifBlank { null },
            synopsis = doc.selectFirst("div[itemprop=description]")?.text()?.trim()?.ifBlank { null },
            tags = info.select("div.genxed a").map { it.text() },
            type = spe["type"],
            status = spe["status"],
            year = spe["released"]?.let { Regex("""\d{4}""").find(it)?.value?.toIntOrNull() },
            alt = info.selectFirst("span.alter")?.text()?.trim()?.ifBlank { null },
            released = spe["released"],
            episodes = episodes,
        )
    }

    /** All servers of one episode page, extracted in parallel. */
    suspend fun loadLinks(episodePath: String, subs: (SubtitleFile) -> Unit, emit: (ExtractorLink) -> Unit) {
        val doc = page(urlOf(episodePath))
        val servers = doc.select("div.server-item a[data-hash]").mapNotNull { a ->
            val html = runCatching { String(Base64.decode(a.attr("data-hash"), Base64.DEFAULT)) }.getOrNull() ?: return@mapNotNull null
            val src = Jsoup.parse(html).selectFirst("iframe[src]")?.attr("src")?.let { if (it.startsWith("//")) "https:$it" else it }
            src?.takeIf { runCatching { URI(it).host }.getOrNull() != null }?.let { "$LABEL · ${a.text().trim()}" to it }
        }.ifEmpty {
            doc.select("div#pembed iframe[src]").map { "$LABEL · Player" to it.attr("src") }
        }.distinctBy { it.second }

        servers.amap<Pair<String, String>, Unit> { (label, url) ->
            withTimeoutOrNull(SERVER_TIMEOUT_MS) {
                runCatching<Unit> { AnichinExtractors.extract(label, url, "$BASE/", subs, emit) }
                    .onFailure { Log.w(LABEL, "Server $label gagal ($url): $it") }
            }
        }
    }
}
