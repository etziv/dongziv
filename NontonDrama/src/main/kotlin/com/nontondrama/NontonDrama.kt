package com.nontondrama

import android.util.Log
import com.dongziv.common.DomainResolver
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.ShowStatus
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.fixUrl
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

class NontonDrama : MainAPI() {
    override var mainUrl: String
        get() = domains.current
        set(value) = domains.update(value)
    override var name = "NontonDrama"
    override var lang = "id"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.AsianDrama, TvType.TvSeries)

    companion object {
        const val DEFAULT_DOMAIN = "https://tv1.nontondrama.vip"

        /** Poster di situs hanya disimpan sebagai path relatif ke host ini (data-thumbnail_url). */
        private const val POSTER_BASE = "https://poster.assetsy.de/wp-content/uploads/"

        /** API pencarian situs (data-search_url); wajib Referer/Origin situs, tanpa itu kena Cloudflare. */
        private const val SEARCH_API = "https://gudangvape.com/search.php"

        private const val SERVER_TIMEOUT_MS = 10_000L

        /** Semua halaman NontonDrama: <body data-web_type="series">; situs LK21 film tidak. */
        private fun isNontonDramaPage(doc: Document) = doc.selectFirst("body[data-web_type=series]") != null

        /**
         * Halaman pengalih resmi LK21 (/nontondrama) memuat daftar domain di JavaScript:
         *   const domains = ['dramamu.lk21.de']; ... domains.push('tv' + i + '.layanfilem.my') ...
         *   const fallbackDomain = 'vip.lk21online.de';
         */
        private fun parseLk21Redirect(html: String): List<String> {
            val list = Regex("""const\s+domains\s*=\s*\[([^\]]*)]""").find(html)?.groupValues?.get(1)
                ?.let { Regex("""['"]([^'"]+)['"]""").findAll(it).map { m -> m.groupValues[1] }.toList() }.orEmpty()
            val start = Regex("""tvStart\s*=\s*(\d+)""").find(html)?.groupValues?.get(1)?.toIntOrNull() ?: 1
            val end = Regex("""tvMax\s*=\s*(\d+)""").find(html)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val pattern = Regex("""['"]tv['"]\s*\+\s*i\s*\+\s*['"]([^'"]+)['"]""").find(html)?.groupValues?.get(1)
            val numbered = if (pattern != null && end >= start) (start..end).map { "tv$it$pattern" } else emptyList()
            return (list + numbered).map { "https://$it" }
        }

        private val domains by lazy {
            DomainResolver(
                site = "nontondrama",
                default = DEFAULT_DOMAIN,
                // www.lk21.de/nontondrama -> halaman pengalih LK21 berisi daftar domain resmi.
                landingPages = listOf("https://www.lk21.de/nontondrama", "https://d21.team/"),
                // dramamu.lk21.de selalu redirect ke domain aktif; sisanya mirror yang dikenal.
                mirrors = listOf("https://dramamu.lk21.de", "https://tv2.layanfilem.my") +
                    (1..5).map { "https://tv$it.layanfilem.my" } +
                    (1..12).map { "https://tv$it.nontondrama.vip" },
                isSitePage = ::isNontonDramaPage,
                hintPattern = Regex("nontondrama|layanfilem"),
                hintParser = ::parseLk21Redirect,
            )
        }
    }

    override val mainPage = mainPageOf(
        "latest" to "Terbaru",
        "series/asian" to "Drama Asia",
        "series/west" to "Serial Barat",
        "country/south-korea" to "Drama Korea",
        "country/china" to "Drama China",
        "populer" to "Populer",
        "rating" to "Rating Tertinggi",
    )

    private val imageHeaders get() = mapOf("Referer" to "$mainUrl/")

    // ---------------------------------------------------------------- domain

    private suspend fun fetch(url: String): Document {
        val domainUsed = mainUrl
        repeat(2) { tryFetch(url)?.let { return it } }
        if (domains.refresh(domainUsed)) tryFetch(url)?.let { return it }
        throw ErrorLoadingException("NontonDrama tidak dapat diakses, coba lagi nanti")
    }

    private suspend fun tryFetch(url: String): Document? {
        val res = runCatching { app.get(domains.rebase(url), timeout = 15L) }.getOrNull() ?: return null
        if (!res.isSuccessful) return null
        val doc = res.document
        if (!isNontonDramaPage(doc)) return null
        DomainResolver.origin(res.url)?.takeIf { it != mainUrl }?.let { domains.update(it) }
        return doc
    }

    // ------------------------------------------------------------- listing

    private fun typeFor(section: String?): TvType =
        if (section?.contains("west", true) == true || section?.contains("barat", true) == true) TvType.TvSeries
        else TvType.AsianDrama

    private fun Element.toSearchResult(type: TvType): SearchResponse? {
        val link = selectFirst("figure a[href], a[href]") ?: return null
        val title = selectFirst("h3.poster-title")?.text()?.trim()?.ifBlank { null }
            ?: link.attr("title").ifBlank { return null }
        val img = selectFirst("img")
        val poster = img?.attr("data-src")?.ifBlank { null } ?: img?.attr("src")
        return newTvSeriesSearchResponse(title, fixUrl(link.attr("href")), type) {
            posterUrl = poster?.takeIf { it.startsWith("http") }
            posterHeaders = imageHeaders
            year = selectFirst("span.year")?.text()?.toIntOrNull()
            score = selectFirst("span[itemprop=ratingValue]")?.text()?.toDoubleOrNull()?.let { Score.from(it, 10) }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val path = if (page <= 1) request.data else "${request.data}/page/$page"
        val doc = fetch("$mainUrl/$path")
        val type = typeFor(request.data)
        val items = doc.select("div.gallery-grid article, ul.gallery-grid article, main article, article")
            .mapNotNull { it.toSearchResult(type) }
            .distinctBy { it.url }
        val hasNext = doc.selectFirst("a[rel=next], .pagination a.next, a.next") != null || items.size >= 20
        return newHomePageResponse(request.name, items, hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val json = JSONObject(
            app.get(
                "$SEARCH_API?s=${URLEncoder.encode(query, "UTF-8")}&page=1",
                headers = mapOf("Referer" to "$mainUrl/", "Origin" to mainUrl),
                timeout = 15L,
            ).text
        )
        val data = json.optJSONArray("data") ?: return emptyList()
        return (0 until data.length()).map { data.getJSONObject(it) }
            // Situs ini khusus series; film (type=movie) ada di situs LK21 terpisah.
            .filter { it.optString("type") == "series" }
            .map { item ->
                val title = item.optString("title")
                    .replace(Regex("""\s*-\s*Series$"""), "")
                    .replace(Regex("""\s*\(\d{4}\)$"""), "")
                newTvSeriesSearchResponse(title, "$mainUrl/${item.optString("slug")}", TvType.AsianDrama) {
                    posterUrl = item.optString("poster").ifBlank { null }?.let { POSTER_BASE + it }
                    posterHeaders = imageHeaders
                    year = item.optInt("year").takeIf { it > 0 }
                    score = item.optDouble("rating").takeIf { !it.isNaN() && it > 0 }?.let { Score.from(it, 10) }
                }
            }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    // ----------------------------------------------------------------- load

    override suspend fun load(url: String): LoadResponse {
        var doc = fetch(url)
        // Halaman episode (dari riwayat): pindah ke halaman series lewat tombol "Info".
        if (doc.selectFirst("script#season-data") == null && doc.selectFirst("#player-list") != null) {
            doc.selectFirst("a:has(i.fa-info-circled)")?.attr("href")?.let { doc = fetch(fixUrl(it)) }
        }
        val pageUrl = doc.selectFirst("meta[property=og:url]")?.attr("content")?.let { domains.rebase(it) } ?: domains.rebase(url)

        val heading = doc.selectFirst("div.movie-info h1, h1")?.text()?.trim()
            ?: throw ErrorLoadingException("Judul tidak ditemukan")
        val year = Regex("""\((\d{4})\)\s*$""").find(heading)?.groupValues?.get(1)?.toIntOrNull()
        val title = heading.replace(Regex("""\s*\(\d{4}\)\s*$"""), "")
        val infoTags = doc.select("div.info-tag span").map { it.text().trim() }
        val type = if (infoTags.any { it.equals("West", true) }) TvType.TvSeries else TvType.AsianDrama
        val status = when {
            infoTags.any { it.equals("Ongoing", true) } -> ShowStatus.Ongoing
            infoTags.any { it.equals("Completed", true) || it.equals("Tamat", true) } -> ShowStatus.Completed
            else -> null
        }
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
        val plot = doc.selectFirst("div.synopsis")?.text()?.trim()
        val tags = doc.select("div.tag-list a[href*=/genre/]").map { it.text() }
        val rating = doc.selectFirst(".rating-number")?.attr("data-base-rating")?.toDoubleOrNull()
            ?: doc.selectFirst(".rating-number")?.text()?.toDoubleOrNull()
        val actors = doc.select("div.detail p").firstOrNull { it.text().startsWith("Bintang Film") }
            ?.select("a")?.map { it.text() }.orEmpty()
        val trailer = doc.selectFirst("div.trailer-series iframe, iframe[src*=youtube]")?.attr("src")

        val seasonJson = doc.selectFirst("script#season-data")?.data()
        if (seasonJson.isNullOrBlank()) {
            // Tanpa data season: entri tunggal (film/special) yang diputar dari halaman ini sendiri.
            return newMovieLoadResponse(title, pageUrl, TvType.Movie, pageUrl) {
                posterUrl = poster
                posterHeaders = imageHeaders
                this.year = year
                this.plot = plot
                this.tags = tags
                score = rating?.let { Score.from(it, 10) }
                addActors(actors)
                if (!trailer.isNullOrBlank()) addTrailer(trailer)
            }
        }

        val seasons = JSONObject(seasonJson)
        val episodes = seasons.keys().asSequence().flatMap { key ->
            val list = seasons.getJSONArray(key)
            (0 until list.length()).asSequence().map { list.getJSONObject(it) }
        }.map { ep ->
            newEpisode("$mainUrl/${ep.optString("slug")}", initializer = {
                season = ep.optInt("s").takeIf { it > 0 }
                episode = ep.optInt("episode_no").takeIf { it > 0 }
                name = episode?.let { "Episode $it" }
                posterUrl = poster
            })
        }.sortedWith(compareBy({ it.season ?: 0 }, { it.episode ?: 0 })).toList()

        return newTvSeriesLoadResponse(title, pageUrl, type, episodes) {
            posterUrl = poster
            posterHeaders = imageHeaders
            this.year = year
            this.plot = plot
            this.tags = tags
            showStatus = status
            score = rating?.let { Score.from(it, 10) }
            addActors(actors)
            if (!trailer.isNullOrBlank()) addTrailer(trailer)
        }
    }

    // ---------------------------------------------------------------- links

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = fetch(data)
        val players = doc.select("#player-list a[data-url]").map { a ->
            a.text().trim().ifBlank { a.attr("data-server") } to a.attr("data-url")
        }.ifEmpty {
            doc.select("iframe#main-player[src]").map { "Player" to it.attr("src") }
        }.distinctBy { it.second }

        var found = false
        players.amap<Pair<String, String>, Unit> { (label, url) ->
            val done = withTimeoutOrNull(SERVER_TIMEOUT_MS) {
                runCatching<Unit> {
                    NontonDramaExtractors.extract(label, url, "$mainUrl/", subtitleCallback) {
                        found = true
                        callback(it)
                    }
                }.onFailure { Log.w(name, "Server $label gagal ($url): $it") }
            }
            if (done == null) Log.w(name, "Server $label timeout ($url)")
        }
        return found
    }
}
