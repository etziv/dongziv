package com.anichin

import com.dongziv.common.DomainResolver
import com.dongziv.common.LocalProxy
import com.dongziv.common.TitleMatcher

import android.util.Log
import com.lagradost.cloudstream3.DubStatus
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

class Anichin : MainAPI() {
    override var mainUrl: String
        get() = domains.current
        set(value) = domains.update(value)
    override var name = "Anichin"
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
        private const val INDEX_TTL_MS = 60 * 60 * 1000L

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

    private suspend fun tryFetch(url: String): Document? {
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

    /** Judul DonghuaFast yang tidak punya padanan di Anichin. */
    private suspend fun donghuaFastOnly(): List<DonghuaFast.Title> {
        val index = anichinIndex()
        return DonghuaFast.catalog().filter { df -> TitleMatcher.best(df.title, index) { it.first } == null }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (request.data == DONGHUAFAST_SECTION) {
            val items = if (page <= 1) donghuaFastOnly().map { it.toSearchResult() } else emptyList()
            return newHomePageResponse(request.name, items, hasNext = false)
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
        val dfDeferred = async { runCatching { DonghuaFast.catalog() }.getOrDefault(emptyList()) }
        val anichin = runCatching {
            fetch("$mainUrl/?s=${java.net.URLEncoder.encode(query, "UTF-8")}")
                .select("div.listupd article.bs").mapNotNull { it.toSearchResult() }
        }.getOrDefault(emptyList())
        val words = query.lowercase().split(Regex("""\s+""")).filter { it.isNotBlank() }
        // Judul yang sudah ada di hasil Anichin tidak ditampilkan dua kali.
        val extra = dfDeferred.await()
            .filter { df -> words.all { df.title.lowercase().contains(it) } }
            .filter { df -> TitleMatcher.best(df.title, anichin) { it.name } == null }
            .map { it.toSearchResult() }
        anichin + extra
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    // ----------------------------------------------------------------- load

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

    override suspend fun load(url: String): LoadResponse {
        if (DonghuaFast.isDonghuaFast(url)) {
            val id = DonghuaFast.idOf(url) ?: throw ErrorLoadingException("URL DonghuaFast tidak valid")
            val df = DonghuaFast.anime(id) ?: throw ErrorLoadingException("DonghuaFast tidak dapat diakses")
            // Judul yang juga ada di Anichin dibuka sebagai satu entri gabungan.
            val match = runCatching { TitleMatcher.best(df.info.title, anichinIndex()) { it.first } }.getOrNull()
            return if (match != null) loadAnichin(match.second, df) else loadDonghuaFastOnly(df)
        }
        return loadAnichin(url, null)
    }

    private fun dfData(df: DonghuaFast.Anime, ep: DonghuaFast.Episode) = "${df.info.id}/${ep.id}"

    /** Data episode: URL Anichin biasa, atau JSON {"a": urlAnichin, "d": "animeId/episodeId"} bila ada DonghuaFast. */
    private fun episodeData(anichinUrl: String?, dfRef: String?): String =
        if (dfRef == null) anichinUrl.orEmpty()
        else JSONObject().apply { anichinUrl?.let { put("a", it) }; put("d", dfRef) }.toString()

    private suspend fun loadDonghuaFastOnly(df: DonghuaFast.Anime): LoadResponse {
        val info = df.info
        val episodes = df.episodes.filter { it.number != null }.distinctBy { it.number }.sortedBy { it.number }.map { ep ->
            newEpisode(episodeData(null, dfData(df, ep)), initializer = {
                episode = ep.number
                name = "Episode ${ep.number}"
            })
        }
        return newAnimeLoadResponse(info.title, info.url, dfType(info.type)) {
            posterUrl = info.poster
            posterHeaders = DonghuaFast.imageHeaders
            plot = info.synopsis
            showStatus = when {
                info.status?.contains("ongoing", true) == true -> ShowStatus.Ongoing
                info.status != null -> ShowStatus.Completed
                else -> null
            }
            score = info.rating?.let { Score.from(it, 10) }
            addEpisodes(DubStatus.Subbed, episodes)
        }
    }

    private suspend fun loadAnichin(url: String, knownDf: DonghuaFast.Anime?): LoadResponse = coroutineScope {
        // Katalog DonghuaFast diambil paralel dengan halaman Anichin.
        val catalogDeferred = async {
            if (knownDf != null) emptyList() else runCatching { DonghuaFast.catalog() }.getOrDefault(emptyList())
        }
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

        // Gabungkan episode DonghuaFast (penomoran episode kedua situs sama).
        val df = knownDf ?: TitleMatcher.best(title, catalogDeferred.await()) { it.title }?.let { match ->
            withTimeoutOrNull(8_000L) { runCatching { DonghuaFast.anime(match.id) }.getOrNull() }
        }
        val merged = if (df == null) episodes else {
            val byNumber = episodes.filter { it.episode != null }.associateBy { it.episode }
            val extra = df.episodes.filter { it.number != null }.distinctBy { it.number }.mapNotNull { ep ->
                val existing = byNumber[ep.number]
                if (existing != null) {
                    existing.data = episodeData(existing.data, dfData(df, ep))
                    null
                } else {
                    newEpisode(episodeData(null, dfData(df, ep)), initializer = {
                        episode = ep.number
                        name = "Episode ${ep.number}"
                        posterUrl = seriesPoster?.let { LocalProxy.imageUrl(it) }
                    })
                }
            }
            (episodes + extra).sortedBy { it.episode ?: Int.MIN_VALUE }
        }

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

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (!data.startsWith("{")) return anichinLinks(data, subtitleCallback, callback)
        // Episode gabungan: server Anichin dan DonghuaFast diambil paralel.
        val json = JSONObject(data)
        var found = false
        val emit: (ExtractorLink) -> Unit = { found = true; callback(it) }
        listOf(json.optString("a"), json.optString("d")).amap<String, Unit> { part ->
            if (part.isBlank()) return@amap
            if (part.startsWith("http")) {
                runCatching { anichinLinks(part, subtitleCallback, emit) }
            } else {
                withTimeoutOrNull(SERVER_TIMEOUT_MS) {
                    runCatching { DonghuaFast.loadLinks(part, subtitleCallback, emit) }
                        .onFailure { Log.w(name, "DonghuaFast $part gagal: $it") }
                }
            }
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
