package com.anichin

import android.util.Log
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.text.SimpleDateFormat
import java.util.Locale

class Anichin : MainAPI() {
    override var mainUrl = savedDomain() ?: DEFAULT_DOMAIN
    override var name = "Anichin"
    override var lang = "id"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie, TvType.OVA)

    companion object {
        const val DEFAULT_DOMAIN = "https://anichin.moe"

        /** Landing page resmi yang selalu menunjuk ke domain Anichin terbaru. */
        private const val LANDING_PAGE = "https://anichin.care/"
        private const val DOMAIN_KEY = "ANICHIN_DOMAIN"

        /** Batas waktu satu server; server lambat/mati tidak menahan server lain. */
        private const val SERVER_TIMEOUT_MS = 10_000L

        private const val BROWSER_UA =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36"

        private val domainLock = Mutex()

        private fun savedDomain(): String? =
            runCatching { getKey<String>(DOMAIN_KEY) }.getOrNull()?.takeIf { it.startsWith("http") }
    }

    override val mainPage = mainPageOf(
        "" to "Episode Terbaru",
        "anime/?status=ongoing&order=update" to "Ongoing",
        "anime/?order=popular" to "Populer",
        "anime/?status=completed&order=update" to "Tamat",
        "anime/?type=movie&order=update" to "Movie",
    )

    /** Gambar Anichin dilindungi hotlink: wajib User-Agent browser + Referer. */
    private val imageHeaders get() = mapOf("User-Agent" to BROWSER_UA, "Referer" to "$mainUrl/")

    // ---------------------------------------------------------------- domain

    /** Ganti host URL Anichin lama (bookmark/riwayat) ke domain yang sedang aktif. */
    private fun rebase(url: String): String {
        if (!url.startsWith("http")) return mainUrl + "/" + url.removePrefix("/")
        val uri = runCatching { URI(url) }.getOrNull() ?: return url
        if (uri.host?.contains("anichin") != true) return url
        val tail = url.substringAfter(uri.host).dropWhile { it == ':' || it.isDigit() }
        return mainUrl + tail
    }

    private fun setDomain(origin: String) {
        val clean = origin.trimEnd('/')
        if (clean == mainUrl) return
        mainUrl = clean
        runCatching { setKey(DOMAIN_KEY, clean) }
    }

    /** Baca domain terbaru dari anichin.care. Mengembalikan true bila domain berubah. */
    private suspend fun refreshDomain(failed: String): Boolean = domainLock.withLock {
        if (mainUrl != failed) return@withLock true // sudah diperbarui oleh request lain
        val html = runCatching { app.get(LANDING_PAGE, timeout = 20L).text }.getOrNull()
            ?: return@withLock false
        val found = Regex("""newDomain\s*=\s*['"](https?://[^'"]+)""").find(html)?.groupValues?.get(1)
            ?: Regex("""http-equiv=["']refresh["'][^>]*url=(https?://[^"'>]+)""", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.get(1)
            ?: Jsoup.parse(html).selectFirst("link[rel=canonical]")?.attr("href")
            ?: return@withLock false
        val origin = runCatching { URI(found).let { "${it.scheme}://${it.host}" } }.getOrNull()
            ?: return@withLock false
        if (origin == mainUrl) return@withLock false
        setDomain(origin)
        true
    }

    /**
     * Ambil halaman Anichin. Domain aktif dicoba dulu (cepat); anichin.care hanya
     * dihubungi bila domain aktif gagal, lalu request diulang ke domain baru.
     */
    private suspend fun fetch(url: String): Document {
        val domainUsed = mainUrl
        // Dua percobaan ke domain aktif dulu: gangguan jaringan sesaat jauh lebih sering
        // daripada ganti domain, dan anichin.care sendiri lambat.
        repeat(2) {
            tryFetch(url)?.let { return it }
        }
        if (refreshDomain(domainUsed)) {
            tryFetch(url)?.let { return it }
        }
        throw ErrorLoadingException("Anichin tidak dapat diakses, coba lagi nanti")
    }

    private suspend fun tryFetch(url: String): Document? {
        val res = runCatching { app.get(rebase(url), timeout = 15L) }.getOrNull() ?: return null
        if (!res.isSuccessful) return null
        val doc = res.document
        if (doc.selectFirst("div#content, div.listupd, div.bigcontent, div.megavid") == null) return null
        val finalHost = runCatching { URI(res.url).host }.getOrNull()
        if (finalHost != null && finalHost.contains("anichin") && !mainUrl.contains(finalHost)) {
            setDomain("https://$finalHost")
        }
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

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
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

    override suspend fun search(query: String): List<SearchResponse> {
        val doc = fetch("$mainUrl/?s=${java.net.URLEncoder.encode(query, "UTF-8")}")
        return doc.select("div.listupd article.bs").mapNotNull { it.toSearchResult() }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    // ----------------------------------------------------------------- load

    private val dateFormat = SimpleDateFormat("MMMM d, yyyy", Locale.ENGLISH)

    private fun parseDate(text: String?): Long? = text?.trim()?.let {
        runCatching { dateFormat.parse(it)?.time }.getOrNull()
    }

    private fun episodeNumber(text: String?): Int? =
        text?.let { Regex("""(\d+(?:\.\d+)?)""").find(it)?.groupValues?.get(1)?.toDoubleOrNull()?.toInt() }

    override suspend fun load(url: String): LoadResponse {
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

        val episodeItems = if (isSeries) doc.select("div.eplister li a") else doc.select("div.episodelist li a")
        val episodes = episodeItems.mapNotNull { a ->
            val href = a.attr("href").ifBlank { return@mapNotNull null }
            val epTitle = a.selectFirst("div.epl-title, h3")?.text()?.trim()
            val numText = a.selectFirst("div.epl-num")?.text()
                ?: a.selectFirst("div.playinfo span")?.text()?.substringBefore(" - ")
            val dateText = a.selectFirst("div.epl-date")?.text()
                ?: a.selectFirst("div.playinfo span")?.text()?.substringAfter(" - ", "")
            newEpisode(fixUrl(href), initializer = {
                name = epTitle
                episode = episodeNumber(numText) ?: episodeNumber(epTitle?.substringAfter("Episode", ""))
                date = parseDate(dateText)
            })
        }.reversed()

        return newAnimeLoadResponse(title, seriesUrl, type) {
            posterUrl = info.selectFirst("div.thumb")?.image()
            posterHeaders = imageHeaders
            this.year = year
            this.plot = plot
            this.tags = info.select("div.genxed a").map { it.text() }
            showStatus = status
            engName = title
            japName = info.selectFirst("span.alter")?.text()
            score = rating?.let { Score.from(it, 10) }
            addEpisodes(DubStatus.Subbed, episodes)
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
