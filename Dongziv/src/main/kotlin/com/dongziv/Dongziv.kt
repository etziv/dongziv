package com.dongziv

import com.dongziv.common.DomainResolver
import com.dongziv.common.LocalProxy
import com.dongziv.common.DonghuaMatcher
import com.dongziv.common.TitleMatcher

import android.util.Log
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.ShowStatus
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addEpisodes
import com.lagradost.cloudstream3.addSub
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.base64Decode
import com.lagradost.cloudstream3.fixUrl
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.text.SimpleDateFormat
import java.util.Locale

class Dongziv : MainAPI() {
    override var mainUrl: String
        get() = domains.current
        set(value) = domains.update(value)
    override var name = "Dongziv"
    override var lang = "id"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    companion object {
        const val DEFAULT_DOMAIN = "https://anichin.moe"


        /** Batas waktu satu server; server lambat/mati tidak menahan server lain. */
        private const val SERVER_TIMEOUT_MS = 10_000L

        private const val BROWSER_UA =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36"

        /** Halaman Anichin asli punya div.listupd (atau div.soralist di list-mode); halaman pengalih tidak. */
        private fun isAnichinPage(doc: Document) = doc.selectFirst("div.listupd, div.soralist") != null

        private const val DONGHUAFAST_SECTION = "donghuafast"
        private const val DONGHUAWORLD_SECTION = "donghuaworld"
        private const val AI_DONGHUA_SECTION = "donghuaworld-ai"
        private const val INDEX_TTL_MS = 60 * 60 * 1000L
        private const val AIR_DATE_TOLERANCE_MS = 3 * 24 * 60 * 60 * 1000L

        /** Daftar semua judul Anichin (list-mode), dipakai untuk mencocokkan judul DonghuaFast. */
        private val indexLock = Mutex()
        private var indexCache: List<Pair<String, String>> = emptyList()
        private var indexAt = 0L

        private val domains by lazy {
            DomainResolver(
                site = "anichin",
                default = DEFAULT_DOMAIN,
                // Halaman pengalih resmi (anichin.dev/.club ikut mengarah ke anichin.care).
                landingPages = listOf("https://anichin.care/", "https://anichin.dev/", "https://anichin.club/"),
                // Domain lama/cadangan; yang diblokir ISP akan gagal cepat dan dilewati.
                mirrors = listOf(
                    "https://anichin.moe", "https://anichin.my.id", "https://anichin.vip", "https://anichin.top",
                    "https://anichin.site", "https://anichin.xyz",
                ),
                isSitePage = ::isAnichinPage,
                storageKey = "ANICHIN_DOMAIN",
            )
        }
    }

    override val mainPage = mainPageOf(
        "" to "Episode Terbaru",
        "anime/?status=ongoing&order=update" to "Ongoing",
        "anime/?order=popular" to "Populer",
        "anime/?status=completed&order=update" to "Tamat",
        "anime/?type=movie&order=update" to "Movie",
        DONGHUAFAST_SECTION to "Hanya di DonghuaFast",
        DONGHUAWORLD_SECTION to "DonghuaWorld",
        AI_DONGHUA_SECTION to "AI Donghua",
    )

    /** Gambar Anichin dilindungi hotlink: wajib User-Agent browser + Referer. */
    private val imageHeaders get() = mapOf("User-Agent" to BROWSER_UA, "Referer" to "$mainUrl/")

    // ---------------------------------------------------------------- domain

    init {
        // Thumbnail episode lewat proxy lokal (CloudStream tidak mengirim header untuk gambar episode).
        LocalProxy.imageReferer = { host -> if (domains.isKnownHost(host)) "$mainUrl/" else null }
    }

    private fun rebase(url: String) = domains.rebase(url)

    /**
     * Ambil halaman Anichin. Domain aktif dicoba dulu (cepat); pencarian domain baru
     * (domains.json, anichin.care, mirror) hanya dilakukan bila domain aktif gagal.
     */
    private suspend fun fetch(url: String): Document {
        val domainUsed = mainUrl
        // Dua percobaan ke domain aktif dulu: gangguan jaringan sesaat jauh lebih sering
        // daripada ganti domain.
        repeat(2) {
            tryFetch(url)?.let { return it }
        }
        if (domains.refresh(domainUsed)) {
            tryFetch(url)?.let { return it }
        }
        throw ErrorLoadingException("Anichin tidak dapat diakses, coba lagi nanti")
    }

    /** Listing pages (home sections, list-mode) kept 10 min in memory: reopening home is instant. */
    private val pageCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Document>>()

    private fun isListing(url: String) = url.trimEnd('/') == mainUrl || "/page/" in url || "/anime/?" in url || url.contains("list-mode")

    private suspend fun tryFetch(url: String): Document? {
        val cached = pageCache[url]?.takeIf { System.currentTimeMillis() - it.first < 10 * 60 * 1000L }?.second
        if (cached != null) return cached.clone()
        return tryFetchNetwork(url)?.also { if (isListing(url)) pageCache[url] = System.currentTimeMillis() to it.clone() }
    }

    private suspend fun tryFetchNetwork(url: String): Document? {
        val res = runCatching { app.get(rebase(url), timeout = 15L) }.getOrNull() ?: return null
        if (!res.isSuccessful) return null
        val doc = res.document
        if (!isAnichinPage(doc)) return null
        // Domain lama yang me-redirect ke domain baru: ikut pindah.
        DomainResolver.origin(res.url)?.takeIf { it != mainUrl }?.let { domains.update(it) }
        return doc
    }

    // ------------------------------------------------------------- listing

    private fun typeOf(text: String?): TvType {
        val t = text?.lowercase() ?: return TvType.Anime
        return when {
            "movie" in t -> TvType.AnimeMovie
            "ova" in t || "special" in t -> TvType.OVA
            else -> TvType.Anime
        }
    }

    private fun Element.image(): String? {
        val img = selectFirst("img") ?: return null
        val src = img.attr("data-src").ifBlank { img.attr("data-lazy-src") }.ifBlank { img.attr("src") }
        return src.takeIf { it.isNotBlank() && !it.startsWith("data:") }?.let { fixUrl(it) }
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val link = selectFirst("div.bsx > a, a") ?: return null
        val href = fixUrl(link.attr("href"))
        // Kartu episode berisi judul series di .tt (tanpa h2), kartu series cukup title.
        val title = selectFirst("div.tt")?.ownText()?.trim()?.ifBlank { null }
            ?: link.attr("title").ifBlank { selectFirst("h2")?.text() }
            ?: return null
        val episode = selectFirst("span.epx")?.text()
            ?.let { Regex("""(?i)ep\.?\s*(\d+)""").find(it)?.groupValues?.get(1)?.toIntOrNull() }
        return newAnimeSearchResponse(title, href, typeOf(selectFirst("div.typez")?.text())) {
            posterUrl = image()
            posterHeaders = imageHeaders
            addSub(episode)
        }
    }

    // ------------------------------------------------------- DonghuaFast

    /** (judul, url) semua series Anichin dari halaman list-mode (satu request, di-cache 1 jam). */
    private suspend fun anichinIndex(): List<Pair<String, String>> = indexLock.withLock {
        if (indexCache.isNotEmpty() && System.currentTimeMillis() - indexAt < INDEX_TTL_MS) return indexCache
        val fresh = runCatching {
            fetch("$mainUrl/anime/list-mode/").select("a.series[href]").map { it.text().trim() to fixUrl(it.attr("href")) }
        }.getOrDefault(emptyList())
        if (fresh.isNotEmpty()) {
            indexCache = fresh
            indexAt = System.currentTimeMillis()
        }
        indexCache
    }

    private fun dfType(type: String?) =
        if (type?.contains("movie", true) == true) TvType.AnimeMovie else TvType.Anime

    private fun DonghuaFast.Title.toSearchResult(): SearchResponse =
        newAnimeSearchResponse(title, url, dfType(type)) {
            posterUrl = poster
            posterHeaders = DonghuaFast.imageHeaders
            addSub(latestEpisode)
        }

    /**
     * Judul DonghuaFast yang tidak punya padanan di Anichin. Dengan matches.json cukup grupnya (tanpa unduh daftar
     * Anichin dan tanpa pencocokan di HP, D-007); tanpa file itu baru pencocokan judul.
     */
    private suspend fun donghuaFastOnly(): List<DonghuaFast.Title> {
        val matches = Matches.index()
        val catalog = DonghuaFast.catalog()
        if (!matches.isEmpty) return catalog.filter { matches.donghuafast(it.id)?.anichin == null }
        val index = anichinIndex()
        return catalog.filter { df -> TitleMatcher.best(df.title, index) { it.first } == null }
    }

    private fun DonghuaWorld.Card.toSearchResult(): SearchResponse =
        newAnimeSearchResponse(title, DonghuaWorld.urlOf(path), typeOf(type)) { posterUrl = poster }

    /** Judul DonghuaWorld yang tampil sendiri: tidak tergabung, atau penomoran episodenya berbeda. */
    private fun DonghuaWorld.Card.isOwnEntry(matches: Matches.Index): Boolean {
        val group = matches.donghuaworld(path) ?: return true
        return (group.anichin == null && group.donghuafast == null) || !group.dwSameNumbering
    }

    private fun SearchResponse.toCacheItem(): HomeCache.Item = HomeCache.Item(
        name, url, posterUrl, (type ?: TvType.Anime).name,
        (this as? com.lagradost.cloudstream3.AnimeSearchResponse)?.episodes?.get(DubStatus.Subbed), posterHeaders.orEmpty(),
    )

    private fun HomeCache.Item.toSearchResponse(): SearchResponse =
        newAnimeSearchResponse(name, url, runCatching { TvType.valueOf(type) }.getOrDefault(TvType.Anime)) {
            posterUrl = poster
            posterHeaders = headers.ifEmpty { null }
            addSub(episode)
        }

    /** Page 1 of each section comes from [HomeCache] when saved, so opening the app needs no network at all. */
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page > 1) return fetchMainPage(page, request)
        val cached = HomeCache.get(request.data) {
            HomeCache.put(request.data, fetchMainPage(1, request).items.flatMap { it.list }.map { it.toCacheItem() })
        }
        if (cached != null) return newHomePageResponse(request.name, cached.map { it.toSearchResponse() }, hasNext = true)
        return fetchMainPage(1, request).also { res ->
            HomeCache.put(request.data, res.items.flatMap { it.list }.map { it.toCacheItem() })
        }
    }

    private suspend fun fetchMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (request.data == DONGHUAFAST_SECTION) {
            val items = if (page <= 1) donghuaFastOnly().map { it.toSearchResult() } else emptyList()
            return newHomePageResponse(request.name, items, hasNext = false)
        }
        if (request.data == DONGHUAWORLD_SECTION || request.data == AI_DONGHUA_SECTION) {
            // AI Donghua punya seksi dan paginasi sendiri (filter situs type=ai donghua).
            val ai = request.data == AI_DONGHUA_SECTION
            val matches = Matches.index()
            val cards = DonghuaWorld.listing(page, if (ai) "ai donghua" else null)
            val items = cards.filter { it.isAi == ai && it.isOwnEntry(matches) }.map { it.toSearchResult() }
            return newHomePageResponse(request.name, items, hasNext = cards.isNotEmpty())
        }
        val url = if (request.data.isEmpty()) {
            if (page <= 1) "$mainUrl/" else "$mainUrl/page/$page/"
        } else {
            "$mainUrl/${request.data}&page=$page"
        }
        val doc = fetch(url)
        val container = if (request.data.isEmpty()) {
            doc.selectFirst("div.listupd.normal") ?: doc.selectFirst("div.listupd")
        } else {
            doc.selectFirst("div.listupd")
        }
        val items = container?.select("article.bs")?.mapNotNull { it.toSearchResult() }.orEmpty()
        val hasNext = doc.selectFirst("div.hpage a.r, div.pagination a.next, a.next.page-numbers") != null
        return newHomePageResponse(request.name, items, hasNext = hasNext || items.size >= 20)
    }

    override suspend fun search(query: String): List<SearchResponse> = coroutineScope {
        val matchesDeferred = async { Matches.index() }
        val dfDeferred = async { runCatching { DonghuaFast.catalog() }.getOrDefault(emptyList()) }
        val dwDeferred = async { runCatching { DonghuaWorld.search(query) }.getOrDefault(emptyList()) }
        val anichin = runCatching {
            fetch("$mainUrl/?s=${java.net.URLEncoder.encode(query, "UTF-8")}")
                .select("div.listupd article.bs").mapNotNull { it.toSearchResult() }
        }.getOrDefault(emptyList())
        val matches = matchesDeferred.await()
        val words = query.lowercase().split(Regex("""\s+""")).filter { it.isNotBlank() }
        // Urutan sumber: Anichin, DonghuaFast, DonghuaWorld; judul yang sudah tampil tidak diulang.
        val donghuaFast = dfDeferred.await()
            .filter { df -> words.all { df.title.lowercase().contains(it) } }
            .filter { df ->
                val group = matches.donghuafast(df.id)
                if (group != null) group.anichin == null else TitleMatcher.best(df.title, anichin) { it.name } == null
            }
            .map { it.toSearchResult() }
        val shown = anichin + donghuaFast
        val donghuaWorld = dwDeferred.await()
            .filter { it.isOwnEntry(matches) }
            .filter { matches.donghuaworld(it.path) != null || TitleMatcher.best(it.title, shown) { s -> s.name } == null }
            .map { it.toSearchResult() }
        shown + donghuaWorld
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    // ----------------------------------------------------------------- load

    override suspend fun load(url: String): LoadResponse {
        val matches = Matches.index()
        if (DonghuaWorld.isDonghuaWorld(url)) {
            val path = DonghuaWorld.pathOf(url)
            val group = matches.donghuaworld(path)?.takeIf { it.dwSameNumbering }
            return when {
                group?.anichin != null -> loadAnichin(mainUrl + group.anichin, group)
                group?.donghuafast != null -> loadDonghuaFastEntry(group.donghuafast, group)
                else -> loadDonghuaWorldOnly(path)
            }
        }
        if (DonghuaFast.isDonghuaFast(url)) {
            val id = DonghuaFast.idOf(url) ?: throw ErrorLoadingException("URL DonghuaFast tidak valid")
            val group = matches.donghuafast(id)
            if (group?.anichin != null) return loadAnichin(mainUrl + group.anichin, group)
            if (group == null) {
                // Tanpa grup harian: cocokkan judul di perangkat.
                val df = DonghuaFast.anime(id) ?: throw ErrorLoadingException("DonghuaFast tidak dapat diakses")
                val match = runCatching { TitleMatcher.best(df.info.title, anichinIndex()) { it.first } }.getOrNull()
                if (match != null) return loadAnichin(match.second, Matches.Group(null, id, null, false))
            }
            return loadDonghuaFastEntry(id, group)
        }
        return loadAnichin(url, null)
    }

    private val dateFormat = SimpleDateFormat("MMMM d, yyyy", Locale.ENGLISH)

    private fun parseDate(text: String?): Long? = text?.trim()?.let {
        runCatching { dateFormat.parse(it)?.time }.getOrNull()
    }

    private fun episodeNumber(text: String?): Int? =
        text?.let { Regex("""(\d+(?:\.\d+)?)""").find(it)?.groupValues?.get(1)?.toDoubleOrNull()?.toInt() }

    /** "Judul Series Episode 05 Subtitle Indonesia" -> "Episode 05"; judul khusus dibiarkan. */
    private fun shortEpisodeName(name: String?, series: String): String? = name
        ?.replace(Regex("""(?i)\s*subtitle\s+indonesia\s*$"""), "")
        ?.let { if (it.startsWith(series, ignoreCase = true)) it.substring(series.length) else it }
        ?.trim(' ', '-', ':', '|')
        ?.ifBlank { null }

    // -------------------------------------------------- merging sources

    /**
     * Episode data: a plain Anichin URL, or JSON with one key per source:
     * "a" = Anichin episode URL, "d" = "animeId/episodeId" (DonghuaFast), "w" = DonghuaWorld episode path.
     */
    private fun dataOf(episode: Episode): JSONObject =
        if (episode.data.startsWith("{")) JSONObject(episode.data) else JSONObject().put("a", episode.data)

    /** Adds [extra] (number to reference) under [key]; a number not yet listed becomes a new episode. */
    private fun attach(episodes: List<Episode>, extra: List<Pair<Int, String>>, key: String, poster: String?): List<Episode> {
        if (extra.isEmpty()) return episodes
        val byNumber = episodes.filter { it.episode != null }.associateBy { it.episode }
        val added = extra.distinctBy { it.first }.mapNotNull { (number, ref) ->
            val existing = byNumber[number]
            if (existing != null) {
                existing.data = dataOf(existing).put(key, ref).toString()
                null
            } else {
                newEpisode(JSONObject().put(key, ref).toString(), initializer = {
                    episode = number
                    name = "Episode $number"
                    posterUrl = poster
                })
            }
        }
        return (episodes + added).sortedBy { it.episode ?: Int.MIN_VALUE }
    }

    private fun DonghuaFast.Anime.refs() =
        episodes.mapNotNull { ep -> ep.number?.let { it to "${info.id}/${ep.id}" } }

    /**
     * DonghuaWorld episodes by the main source's numbers. A page holding several seasons (bracketed overall numbers
     * "1 [125]", or a number used twice) is placed by air date on [main], the main source's episodes: nearest within
     * 3 days, each number once, a tie going to the same number, else the lowest. Episodes aired after the main
     * source's newest continue its numbering; one that cannot be placed is left out rather than misplaced.
     */
    private fun DonghuaWorld.Series.refs(main: List<Episode> = emptyList()): List<Pair<Int, String>> {
        val numbers = episodes.mapNotNull { it.number }
        val severalSeasons = episodes.any { it.absolute != null } || numbers.size != numbers.toSet().size
        if (!severalSeasons) return episodes.mapNotNull { ep -> ep.number?.let { it to ep.path } }
        val dated = main.filter { it.episode != null && it.date != null }
        if (dated.isEmpty()) return emptyList()
        val taken = HashSet<Int>()
        val placed = episodes.filter { it.date != null }.mapNotNull { ep ->
            val near = dated.filter { it.episode !in taken }
                .map { it.episode!! to kotlin.math.abs(it.date!! - ep.date!!) }
                .filter { it.second <= AIR_DATE_TOLERANCE_MS }
            val closest = near.minOfOrNull { it.second } ?: return@mapNotNull null
            val tied = near.filter { it.second == closest }.map { it.first }
            val number = tied.firstOrNull { it == ep.absolute || it == ep.number } ?: tied.min()
            taken += number
            number to ep.path
        }
        val lastAired = dated.maxOf { it.date!! } + AIR_DATE_TOLERANCE_MS
        var next = dated.maxOf { it.episode!! }
        val newer = episodes.filter { (it.date ?: 0L) > lastAired }.sortedBy { it.date }.map { ++next to it.path }
        return placed + newer
    }

    private suspend fun donghuaWorldFor(group: Matches.Group?): DonghuaWorld.Series? =
        group?.donghuaworld?.takeIf { group.dwSameNumbering }?.let { path ->
            withTimeoutOrNull(8_000L) { runCatching { DonghuaWorld.series(path) }.getOrNull() }
        }

    /** Same numbers as tools/matcher reads them (parse.series_page). */
    private fun DonghuaWorld.Series.toMatchInfo(): DonghuaMatcher.Info {
        val labelled = episodes.mapNotNull { DonghuaMatcher.episodeNumber(it.label) }
        val overall = if (episodes.none { '[' in it.label }) emptyList()
        else episodes.mapNotNull { DonghuaMatcher.overallEpisodeNumber(it.label) }
        return DonghuaMatcher.Info(
            site = "donghuaworld",
            title = title,
            alt = alt,
            synopsis = DonghuaMatcher.cleanSynopsis(synopsis, title),
            type = type,
            releaseDate = released,
            latestEpisode = labelled.maxOrNull(),
            firstEpisode = labelled.minOrNull(),
            overallLatestEpisode = overall.maxOrNull(),
            overallFirstEpisode = overall.minOrNull(),
        )
    }

    private fun DonghuaFast.Title.toMatchInfo() = DonghuaMatcher.Info(
        site = "donghuafast",
        title = title,
        synopsis = DonghuaMatcher.cleanSynopsis(synopsis, title),
        type = type,
        latestEpisode = latestEpisode,
    )

    /** Same tolerance as tools/matcher: latest episodes within max(3, 25 %). */
    private fun sameNumbering(main: Int?, other: Int?): Boolean {
        if (main == null || other == null) return false
        return kotlin.math.abs(main - other) <= maxOf(3, (maxOf(main, other) * 0.25).toInt())
    }

    /**
     * D-007: an Anichin title missing from matches.json is matched once with rule H (no catalog-wide character names,
     * so it never merges wrongly) and the result is kept in [MatchCache]; a "no match" is retried only after the
     * other sites' catalogs grew. DonghuaFast is checked against its whole catalog (one cached request); DonghuaWorld
     * opens at most 4 closest titles, 3 s in total. A timeout is never cached as "no match".
     */
    private suspend fun onDeviceGroup(anichinPath: String, self: DonghuaMatcher.Info): Matches.Group? = coroutineScope {
        val dfCatalogDeferred = async { runCatching { DonghuaFast.catalog() }.getOrDefault(emptyList()) }
        val dwCatalog = runCatching { DonghuaWorld.catalog() }.getOrDefault(emptyList())
        val dfCatalog = dfCatalogDeferred.await()
        val path = Matches.normalize(anichinPath)
        MatchCache.get("anichin", path)?.takeIf { MatchCache.isFresh(it, dwCatalog.size, dfCatalog.size) }
            ?.let { return@coroutineScope it.group }

        val started = System.currentTimeMillis()
        val me = DonghuaMatcher.prepare(self)
        val names = DonghuaMatcher.nameIndex(emptyList())
        val df = dfCatalog.firstOrNull { DonghuaMatcher.matches(me, DonghuaMatcher.prepare(it.toMatchInfo()), names) }

        val shortlist = dwCatalog.map { it to TitleMatcher.score(self.title, it.first) }
            .filter { it.second >= 0.5 }.sortedByDescending { it.second }.take(4).map { it.first.second }
        val fetched = withTimeoutOrNull(3_000L) {
            shortlist.amap { p -> runCatching { DonghuaWorld.series(p) }.getOrNull() }
        }
        val dw = fetched.orEmpty().filterNotNull()
            .firstOrNull { DonghuaMatcher.matches(me, DonghuaMatcher.prepare(it.toMatchInfo()), names) }

        val group = if (df == null && dw == null) null else Matches.Group(
            anichin = path,
            donghuafast = df?.id,
            donghuaworld = dw?.path,
            dwSameNumbering = dw != null && DonghuaMatcher.episodeSpan(self, dw.toMatchInfo()).let { (main, other) -> sameNumbering(main.first, other.first) },
        )
        Log.i(name, "Cocokkan ${self.title}: DF=${df?.title} DW=${dw?.title} (${shortlist.size} kandidat, ${System.currentTimeMillis() - started} ms)")
        if (group != null || (fetched != null && dwCatalog.isNotEmpty() && dfCatalog.isNotEmpty())) {
            MatchCache.put("anichin", path, MatchCache.Entry(group, dwCatalog.size, dfCatalog.size))
        }
        group
    }

    private fun statusOf(text: String?) = when {
        text == null -> null
        text.contains("ongoing", true) -> ShowStatus.Ongoing
        else -> ShowStatus.Completed
    }

    private suspend fun loadDonghuaFastEntry(id: String, group: Matches.Group?): LoadResponse = coroutineScope {
        val dwDeferred = async { donghuaWorldFor(group) }
        val df = DonghuaFast.anime(id) ?: throw ErrorLoadingException("DonghuaFast tidak dapat diakses")
        val info = df.info
        val base = df.episodes.filter { it.number != null }.distinctBy { it.number }.sortedBy { it.number }.map { ep ->
            newEpisode(JSONObject().put("d", "${info.id}/${ep.id}").toString(), initializer = {
                episode = ep.number
                name = "Episode ${ep.number}"
            })
        }
        val dw = dwDeferred.await()
        val episodes = attach(base, dw?.refs().orEmpty(), "w", null)
        newAnimeLoadResponse(info.title, info.url, dfType(info.type)) {
            posterUrl = info.poster
            posterHeaders = DonghuaFast.imageHeaders
            plot = info.synopsis ?: dw?.synopsis
            tags = dw?.tags
            showStatus = statusOf(info.status)
            score = info.rating?.let { Score.from(it, 10) }
            addEpisodes(DubStatus.Subbed, episodes)
        }
    }

    private suspend fun loadDonghuaWorldOnly(path: String): LoadResponse {
        val dw = DonghuaWorld.series(path) ?: throw ErrorLoadingException("DonghuaWorld tidak dapat diakses")
        val episodes = dw.episodes.map { ep ->
            newEpisode(JSONObject().put("w", ep.path).toString(), initializer = {
                episode = ep.number
                name = ep.number?.let { "Episode $it" } ?: ep.label
            })
        }
        return newAnimeLoadResponse(dw.title, DonghuaWorld.urlOf(dw.path), typeOf(dw.type)) {
            posterUrl = dw.poster
            plot = dw.synopsis
            tags = dw.tags
            year = dw.year
            showStatus = statusOf(dw.status)
            addEpisodes(DubStatus.Subbed, episodes)
        }
    }

    private suspend fun loadAnichin(url: String, preset: Matches.Group?): LoadResponse = coroutineScope {
        // Katalog DonghuaFast hanya perlu untuk pencocokan di perangkat (tanpa grup harian).
        val matches = Matches.index()
        val doc = fetch(url)
        // Halaman series punya .bigcontent + .eplister; halaman episode punya .single-info
        // dan daftar episode lengkap juga, jadi cukup satu request untuk keduanya.
        val isSeries = doc.selectFirst("div.eplister") != null
        val info = if (isSeries) doc.selectFirst("div.bigcontent") ?: doc else doc.selectFirst("div.single-info") ?: doc

        val title = (if (isSeries) doc.selectFirst("h1.entry-title")?.text()
        else info.selectFirst("[itemprop=partOfSeries], div.infox h2")?.text()
            ?: doc.selectFirst("div.headlist div.det h2 a")?.text())
            ?.trim() ?: throw ErrorLoadingException("Judul tidak ditemukan")

        val seriesUrl = if (isSeries) rebase(url) else {
            doc.selectFirst("div.headlist div.det h2 a, div.nvs.nvsc a, div.ts-breadcrumb span:nth-child(2) a")
                ?.attr("href")?.let { fixUrl(it) } ?: rebase(url)
        }
        val group = preset ?: matches.anichin(java.net.URI(seriesUrl).path)

        val spe = info.select("div.spe span").associate { span ->
            span.selectFirst("b")?.text()?.trim()?.trimEnd(':')?.lowercase().orEmpty() to
                span.text().substringAfter(":").trim()
        }
        val type = typeOf(spe["tipe"] ?: spe["type"])
        val status = when {
            spe["status"]?.contains("ongoing", true) == true -> ShowStatus.Ongoing
            spe["status"]?.contains("completed", true) == true -> ShowStatus.Completed
            else -> null
        }
        val year = (spe["tanggal rilis"] ?: spe["dirilis"] ?: spe["released"])
            ?.let { Regex("""\d{4}""").find(it)?.value?.toIntOrNull() }
        val rating = info.selectFirst("div.rating strong")?.text()
            ?.let { Regex("""\d+(?:\.\d+)?""").find(it)?.value?.toDoubleOrNull() }
        // div.desc di halaman series hanya teks SEO ("Tonton streaming ..."), jadi dilewati.
        val plot = (doc.select("div[itemprop=description]") + info.select("div.desc.mindes, div.desc"))
            .map { it.text().trim() }
            .firstOrNull { it.isNotBlank() && !it.startsWith("Tonton streaming", true) }
        val trailer = doc.selectFirst("a.trailerbutton")?.attr("href")

        val seriesPoster = info.selectFirst("div.thumb")?.image()
        val episodeItems = if (isSeries) doc.select("div.eplister li a") else doc.select("div.episodelist li a")
        val episodes = episodeItems.mapNotNull { a ->
            val href = a.attr("href").ifBlank { return@mapNotNull null }
            val epTitle = a.selectFirst("div.epl-title, h3")?.text()?.trim()
            val numText = a.selectFirst("div.epl-num")?.text()
                ?: a.selectFirst("div.playinfo span")?.text()?.substringBefore(" - ")
            val dateText = a.selectFirst("div.epl-date")?.text()
                ?: a.selectFirst("div.playinfo span")?.text()?.substringAfter(" - ", "")
            newEpisode(fixUrl(href), initializer = {
                name = shortEpisodeName(epTitle, title)
                episode = episodeNumber(numText) ?: episodeNumber(epTitle?.substringAfter("Episode", ""))
                date = parseDate(dateText)
                // Halaman episode punya thumbnail per episode; halaman series tidak.
                posterUrl = (a.selectFirst("div.thumbnel")?.image() ?: seriesPoster)?.let { LocalProxy.imageUrl(it) }
            })
        }.reversed()

        // Sumber lain (penomoran episode sama), diambil paralel: DonghuaFast lalu DonghuaWorld.
        // Judul yang belum ada di matches.json: dicocokkan sekali di HP (D-007).
        val sources = group ?: onDeviceGroup(
            java.net.URI(seriesUrl).path,
            DonghuaMatcher.Info(
                site = "anichin",
                title = title,
                alt = info.selectFirst("span.alter")?.text(),
                synopsis = DonghuaMatcher.cleanSynopsis(plot, title),
                type = spe["tipe"] ?: spe["type"],
                releaseDate = spe["tanggal rilis"] ?: spe["released"],
                latestEpisode = episodes.mapNotNull { it.episode }.maxOrNull(),
                firstEpisode = episodes.mapNotNull { it.episode }.minOrNull(),
            ),
        )
        val dfId = sources?.donghuafast
        val dfDeferred = async { dfId?.let { withTimeoutOrNull(8_000L) { runCatching { DonghuaFast.anime(it) }.getOrNull() } } }
        val dwDeferred = async { donghuaWorldFor(sources) }
        val poster = seriesPoster?.let { LocalProxy.imageUrl(it) }
        val merged = attach(attach(episodes, dfDeferred.await()?.refs().orEmpty(), "d", poster), dwDeferred.await()?.refs(episodes).orEmpty(), "w", poster)

        newAnimeLoadResponse(title, seriesUrl, type) {
            posterUrl = seriesPoster
            posterHeaders = imageHeaders
            this.year = year
            this.plot = plot
            this.tags = info.select("div.genxed a").map { it.text() }
            showStatus = status
            engName = title
            japName = info.selectFirst("span.alter")?.text()
            score = rating?.let { Score.from(it, 10) }
            addEpisodes(DubStatus.Subbed, merged)
            if (!trailer.isNullOrBlank()) addTrailer(trailer)
        }
    }

    // ---------------------------------------------------------------- links

    /** Hapus penanda iklan dari nama server, sisanya dibiarkan seperti di dropdown. */
    private fun cleanLabel(label: String): String = label
        .replace(Regex("""(?i)\s*\[(ads|setting dns|use vpn|banyak iklan[^]]*|ganti server[^]]*|sekarang banyak[^]]*)]"""), "")
        .trim()
        .ifBlank { "Server" }

    /** Ambil URL embed dari isi option mirror (HTML iframe, shortcode, atau div Vidguard). */
    private fun embedUrl(decoded: String): String? {
        val html = Jsoup.parse(decoded)
        html.selectFirst("iframe[src], iframe[SRC]")?.attr("src")?.takeIf { it.isNotBlank() }?.let {
            return if (it.startsWith("//")) "https:$it" else it
        }
        Regex("""\[dialy\s+id=([A-Za-z0-9]+)]""").find(decoded)?.let {
            return "https://www.dailymotion.com/embed/video/${it.groupValues[1]}"
        }
        html.selectFirst("div[domain][id]")?.let {
            return "https://${it.attr("domain")}/e/${it.attr("id")}"
        }
        return Regex("""https?://[^\s"'<>]+""").find(decoded)?.value
    }

    /**
     * Server order (boss 2026-12-21): OK.ru, then Rumble, then the rest by resolution, regardless of the site;
     * equal resolution goes to the more stable host. CloudStream sorts by quality and keeps the arrival order on ties,
     * and starts playback only after every server finished, so links are buffered and emitted in this order.
     */
    private fun serverRank(link: ExtractorLink): Int {
        val host = runCatching { java.net.URI(link.url).host.orEmpty() }.getOrDefault("")
        return when {
            host.contains("okcdn") || host.contains("vkuser") || host.endsWith("ok.ru") -> 0
            host.contains("rumble") -> 1
            else -> 2
        }
    }

    private fun stability(link: ExtractorLink): Int {
        val host = runCatching { java.net.URI(link.url).host.orEmpty() }.getOrDefault("")
        return when {
            host.contains("dailymotion") || host.contains("dmcdn") -> 0
            host == "127.0.0.1" -> 1 // Abyss / Mega lewat proxy lokal
            host.contains("drive.usercontent.google") || host.contains("kinescope") -> 2
            else -> 3
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        // OK.ru and Rumble go out at once: CloudStream shows "Skip loading" and, with source priority 10, starts
        // playing without waiting for the slowest server. The rest is emitted sorted when every server finished.
        var found = false
        val rest = java.util.Collections.synchronizedList(mutableListOf<ExtractorLink>())
        collectLinks(data, subtitleCallback) { link ->
            found = true
            if (serverRank(link) <= 1) callback(link) else rest.add(link)
        }
        synchronized(rest) { rest.toList() }
            .sortedWith(compareBy<ExtractorLink>({ -it.quality }, { stability(it) }))
            .forEach(callback)
        return found
    }

    private suspend fun collectLinks(
        data: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (!data.startsWith("{")) return anichinLinks(data, subtitleCallback, callback)
        // Episode gabungan: server semua sumber diambil paralel.
        val json = JSONObject(data)
        var found = false
        val emit: (ExtractorLink) -> Unit = { found = true; callback(it) }
        listOf("a", "d", "w").map { it to json.optString(it) }.filter { it.second.isNotBlank() }
            .amap<Pair<String, String>, Unit> { (key, ref) ->
                runCatching {
                    when (key) {
                        "a" -> anichinLinks(ref, subtitleCallback, emit)
                        "d" -> withTimeoutOrNull(SERVER_TIMEOUT_MS) { DonghuaFast.loadLinks(ref, subtitleCallback, emit) }
                        else -> DonghuaWorld.loadLinks(ref, subtitleCallback, emit)
                    }
                }.onFailure { Log.w(name, "Sumber $key ($ref) gagal: $it") }
            }
        return found
    }

    private suspend fun anichinLinks(
        data: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = fetch(data)
        val servers: List<Pair<String, String>> = doc.select("select.mirror option[value]").toList().mapNotNull { option ->
            val value = option.attr("value").trim().ifBlank { return@mapNotNull null }
            val decoded = runCatching { base64Decode(value) }.getOrNull() ?: return@mapNotNull null
            val url = embedUrl(decoded) ?: return@mapNotNull null
            cleanLabel(option.text()) to url
        }.ifEmpty {
            doc.select("div.player-embed iframe[src], div#embed_holder iframe[src]").map {
                "Default" to fixUrl(it.attr("src"))
            }
        }.distinctBy { it.second }

        val referer = "$mainUrl/"
        var found = false
        // Semua server diekstrak paralel; link muncul di CloudStream begitu siap.
        servers.amap<Pair<String, String>, Unit> { (label, url) ->
            val done = withTimeoutOrNull(SERVER_TIMEOUT_MS) {
                runCatching<Unit> {
                    AnichinExtractors.extract(label, url, referer, subtitleCallback) {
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
