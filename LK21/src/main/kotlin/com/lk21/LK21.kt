package com.lk21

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
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder

/**
 * LK21 terdiri dari dua situs dengan CMS yang sama: film di lk21official, series di nontondrama.
 * Provider ini menggabungkan keduanya; tiap situs punya domain (dan pendeteksi domain) sendiri.
 */
class LK21 : MainAPI() {
    override var mainUrl: String
        get() = movies.current
        set(value) = movies.update(value)
    override var name = "LK21"
    override var lang = "id"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.AsianDrama, TvType.TvSeries)

    /** Nilai <body data-web_type> tiap situs. */
    private enum class Site(val webType: String, val label: String) {
        MOVIE("movie", "LK21"),
        SERIES("series", "NontonDrama"),
    }

    companion object {
        const val MOVIE_DOMAIN = "https://tv14.lk21official.cc"
        const val SERIES_DOMAIN = "https://tv1.nontondrama.vip"

        /** Poster di situs hanya disimpan sebagai path relatif ke host ini (data-thumbnail_url). */
        private const val POSTER_BASE = "https://poster.assetsy.de/wp-content/uploads/"

        /** API pencarian kedua situs (data-search_url); wajib Referer/Origin situs, tanpa itu kena Cloudflare. */
        private const val SEARCH_API = "https://gudangvape.com/search.php"

        private const val SERVER_TIMEOUT_MS = 10_000L

        private const val ONGOING_ONLY = "#ongoing"

        private fun isPage(doc: Document, site: Site) =
            doc.selectFirst("body[data-web_type=${site.webType}]") != null

        private val movies by lazy {
            DomainResolver(
                site = "lk21",
                default = MOVIE_DOMAIN,
                // www.lk21.de selalu redirect ke domain film yang aktif.
                landingPages = listOf("https://www.lk21.de/", "https://tele.lk21.de/"),
                mirrors = (10..20).map { "https://tv$it.lk21official.cc" },
                isSitePage = { isPage(it, Site.MOVIE) },
                hintPattern = Regex("lk21official"),
            )
        }

        private val series by lazy {
            DomainResolver(
                site = "nontondrama",
                default = SERIES_DOMAIN,
                // www.lk21.de/nontondrama -> halaman pengalih LK21 berisi daftar domain resmi.
                landingPages = listOf("https://www.lk21.de/nontondrama", "https://d21.team/"),
                // dramamu.lk21.de selalu redirect ke domain aktif; sisanya mirror yang dikenal.
                mirrors = listOf("https://dramamu.lk21.de", "https://tv2.layanfilem.my") +
                    (1..5).map { "https://tv$it.layanfilem.my" } +
                    (1..12).map { "https://tv$it.nontondrama.vip" },
                isSitePage = { isPage(it, Site.SERIES) },
                hintPattern = Regex("nontondrama|layanfilem"),
                hintParser = ::parseLk21Redirect,
            )
        }

        private fun domains(site: Site) = if (site == Site.MOVIE) movies else series

        /** Host nontondrama (atau mirrornya) -> series; selain itu (termasuk URL relatif) -> film. */
        private fun siteOf(url: String): Site {
            val host = runCatching { URI(url).host }.getOrNull()
            return if (series.isKnownHost(host)) Site.SERIES else Site.MOVIE
        }
    }

    /**
     * Tiap section: daftar "<web_type>:<path>" dipisah '|'; isi beberapa sumber digabung selang-seling.
     * Akhiran [ONGOING_ONLY] menyaring kartu series yang belum tamat (situs tidak punya filter status per negara).
     */
    override val mainPage = mainPageOf(
        "movie:latest|series:latest" to "Terbaru",
        "series:country/south-korea$ONGOING_ONLY|series:country/china$ONGOING_ONLY" to "Ongoing",
        "movie:country/south-korea|series:country/south-korea" to "Korea",
        "movie:country/china|series:country/china" to "China",
        "movie:country/japan|series:country/japan" to "Jepang",
        "movie:country/usa|series:series/west" to "Barat",
        "movie:country/thailand|series:country/thailand" to "Thailand",
        "movie:genre/animation|series:genre/animation" to "Animasi",
    )

    private val imageHeaders get() = mapOf("Referer" to "$mainUrl/")

    // ---------------------------------------------------------------- domain

    private suspend fun fetch(url: String, site: Site = siteOf(url)): Document {
        val domains = domains(site)
        val domainUsed = domains.current
        repeat(2) { tryFetch(url, site)?.let { return it } }
        if (domains.refresh(domainUsed)) tryFetch(url, site)?.let { return it }
        throw ErrorLoadingException("${site.label} tidak dapat diakses, coba lagi nanti")
    }

    private suspend fun tryFetch(url: String, site: Site): Document? {
        val domains = domains(site)
        val res = runCatching { app.get(domains.rebase(url), timeout = 15L) }.getOrNull() ?: return null
        if (!res.isSuccessful) return null
        val doc = res.document
        if (!isPage(doc, site)) return null
        DomainResolver.origin(res.url)?.let { domains.update(it) }
        return doc
    }

    // ------------------------------------------------------------- listing

    private fun seriesType(section: String?): TvType =
        if (section?.contains("west", true) == true || section?.contains("barat", true) == true) TvType.TvSeries
        else TvType.AsianDrama

    private fun Element.toSearchResult(site: Site, section: String): SearchResponse? {
        val link = selectFirst("figure a[href], a[href]") ?: return null
        val href = link.attr("href")
        val title = selectFirst("h3.poster-title")?.text()?.trim()?.ifBlank { null }
            ?: link.attr("title").ifBlank { return null }
        val img = selectFirst("img")
        val poster = img?.attr("data-src")?.ifBlank { null } ?: img?.attr("src")
        val year = selectFirst("span.year")?.text()?.toIntOrNull()
        val score = selectFirst("span[itemprop=ratingValue]")?.text()?.toDoubleOrNull()?.let { Score.from(it, 10) }
        val isSeries = site == Site.SERIES || selectFirst("span.episode") != null || lk21SeriesSlug(href) != null

        if (!isSeries) {
            return newMovieSearchResponse(title, movies.rebase(href), TvType.Movie) {
                posterUrl = poster?.takeIf { it.startsWith("http") }
                posterHeaders = imageHeaders
                this.year = year
                this.score = score
            }
        }
        // Kartu series di situs film menunjuk ke /nontondrama?page=<slug> atau /<slug>; slug-nya sama di nontondrama.
        val url = if (site == Site.SERIES) series.rebase(href)
        else "${series.current}/${lk21SeriesSlug(href) ?: href.trim('/').substringAfterLast('/')}"
        return newTvSeriesSearchResponse(title, url, seriesType(section)) {
            posterUrl = poster?.takeIf { it.startsWith("http") }
            posterHeaders = imageHeaders
            this.year = year
            this.score = score
        }
    }

    private suspend fun listing(site: Site, source: String, page: Int): Pair<List<SearchResponse>, Boolean> {
        val section = source.removeSuffix(ONGOING_ONLY)
        val path = if (page <= 1) section else "$section/page/$page"
        val doc = fetch("${domains(site).current}/$path", site)
        val cards = doc.select("div.gallery-grid article, ul.gallery-grid article, main article, article")
        val items = cards
            // Kartu series tamat: <span class="episode complete">; yang masih berjalan tanpa "complete".
            .filter { source == section || it.selectFirst("span.episode:not(.complete)") != null }
            .mapNotNull { it.toSearchResult(site, section) }
            .distinctBy { it.url }
        val hasNext = doc.selectFirst("a[rel=next], .pagination a.next, a.next") != null || cards.size >= 20
        return items to hasNext
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val sources = request.data.split('|').map { source ->
            Site.entries.first { source.startsWith("${it.webType}:") } to source.substringAfter(':')
        }
        // Satu situs gagal tidak mengosongkan section; error baru dilempar bila semua sumber gagal.
        val results = sources.amap { (site, section) ->
            runCatching { listing(site, section, page) }.onFailure { if (it is CancellationException) throw it }
        }
        val lists = results.mapNotNull { it.getOrNull() }
        if (lists.isEmpty()) throw results.first().exceptionOrNull() ?: ErrorLoadingException("Gagal memuat")
        val longest = lists.maxOf { it.first.size }
        val items = (0..<longest).flatMap { i -> lists.mapNotNull { it.first.getOrNull(i) } }.distinctBy { it.url }
        return newHomePageResponse(request.name, items, lists.any { it.second })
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
        return (0 until data.length()).map { data.getJSONObject(it) }.map { item ->
            val title = item.optString("title")
                .replace(Regex("""\s*-\s*Series$"""), "")
                .replace(Regex("""\s*\(\d{4}\)$"""), "")
            val slug = item.optString("slug")
            val poster = item.optString("poster").ifBlank { null }?.let { POSTER_BASE + it }
            val year = item.optInt("year").takeIf { it > 0 }
            val score = item.optDouble("rating").takeIf { !it.isNaN() && it > 0 }?.let { Score.from(it, 10) }
            if (item.optString("type") == "series") {
                newTvSeriesSearchResponse(title, "${series.current}/$slug", TvType.AsianDrama) {
                    posterUrl = poster
                    posterHeaders = imageHeaders
                    this.year = year
                    this.score = score
                }
            } else {
                newMovieSearchResponse(title, "${movies.current}/$slug", TvType.Movie) {
                    posterUrl = poster
                    posterHeaders = imageHeaders
                    this.year = year
                    this.score = score
                }
            }
        }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    // ----------------------------------------------------------------- load

    override suspend fun load(url: String): LoadResponse {
        val target = lk21SeriesSlug(url)?.let { "${series.current}/$it" } ?: url
        val site = siteOf(target)
        var doc = fetch(target, site)
        // Halaman episode (dari riwayat): pindah ke halaman series lewat tombol "Info".
        if (doc.selectFirst("script#season-data") == null && doc.selectFirst("#player-list") != null) {
            doc.selectFirst("a:has(i.fa-info-circled)")?.attr("href")?.let { doc = fetch(domains(site).rebase(it), site) }
        }
        val domains = domains(site)
        val pageUrl = doc.selectFirst("meta[property=og:url]")?.attr("content")?.let { domains.rebase(it) }
            ?: domains.rebase(target)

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
            // Film, atau entri tunggal (special) di nontondrama: diputar dari halaman ini sendiri.
            return newMovieLoadResponse(title, pageUrl, TvType.Movie, pageUrl) {
                posterUrl = poster
                posterHeaders = imageHeaders
                this.year = year
                this.plot = plot
                this.tags = tags
                duration = infoTags.firstNotNullOfOrNull(::parseDuration)
                score = rating?.let { Score.from(it, 10) }
                addActors(actors)
                if (!trailer.isNullOrBlank()) addTrailer(trailer)
            }
        }

        val seasons = JSONObject(seasonJson)
        val episodes = seasons.keys().asSequence().flatMap { key ->
            val list = seasons.getJSONArray(key)
            (0..<list.length()).asSequence().map { list.getJSONObject(it) }
        }.map { ep ->
            newEpisode("${domains.current}/${ep.optString("slug")}", initializer = {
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
        val site = siteOf(data)
        val doc = fetch(data, site)
        val referer = "${domains(site).current}/"
        val players = doc.select("#player-list a[data-url]").map { a ->
            a.text().trim().ifBlank { a.attr("data-server") } to a.attr("data-url")
        }.ifEmpty {
            doc.select("iframe#main-player[src]").map { "Player" to it.attr("src") }
        }.distinctBy { it.second }

        var found = false
        players.amap<Pair<String, String>, Unit> { (label, url) ->
            val done = withTimeoutOrNull(SERVER_TIMEOUT_MS) {
                runCatching<Unit> {
                    LK21Extractors.extract(label, url, referer, subtitleCallback) {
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

/** Situs film menautkan series sebagai /nontondrama?page=<slug> (halaman pengalih JavaScript). */
internal fun lk21SeriesSlug(url: String): String? =
    Regex("""/nontondrama/?\?page=([^&#]+)""").find(url)?.groupValues?.get(1)

/** Durasi di info-tag film, mis. "3h 16m", "1h", "45m" -> menit. */
internal fun parseDuration(text: String): Int? {
    val match = Regex("""^(?:(\d+)h)?\s*(?:(\d+)m)?$""").matchEntire(text.trim()) ?: return null
    val (h, m) = match.destructured
    if (h.isEmpty() && m.isEmpty()) return null
    return (h.toIntOrNull() ?: 0) * 60 + (m.toIntOrNull() ?: 0)
}

/**
 * Halaman pengalih resmi LK21 (/nontondrama) memuat daftar domain di JavaScript:
 *   const domains = ['dramamu.lk21.de']; ... domains.push('tv' + i + '.layanfilem.my') ...
 *   const fallbackDomain = 'vip.lk21online.de';
 */
internal fun parseLk21Redirect(html: String): List<String> {
    val list = Regex("""const\s+domains\s*=\s*\[([^\]]*)]""").find(html)?.groupValues?.get(1)
        ?.let { Regex("""['"]([^'"]+)['"]""").findAll(it).map { m -> m.groupValues[1] }.toList() }.orEmpty()
    val start = Regex("""tvStart\s*=\s*(\d+)""").find(html)?.groupValues?.get(1)?.toIntOrNull() ?: 1
    val end = Regex("""tvMax\s*=\s*(\d+)""").find(html)?.groupValues?.get(1)?.toIntOrNull() ?: 0
    val pattern = Regex("""['"]tv['"]\s*\+\s*i\s*\+\s*['"]([^'"]+)['"]""").find(html)?.groupValues?.get(1)
    val numbered = if (pattern != null && end >= start) (start..end).map { "tv$it$pattern" } else emptyList()
    return (list + numbered).map { "https://$it" }
}
