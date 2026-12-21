package com.dongziv.common

import android.util.Log
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URI

/**
 * Pencari domain aktif untuk situs yang sering berganti domain (diblokir ISP).
 *
 * Urutan sumber petunjuk saat domain aktif gagal:
 *  1. domains.json di repo zivstream (bisa diubah tanpa update plugin),
 *  2. halaman pengalih resmi (mis. anichin.care) bila ada,
 *  3. daftar mirror yang dikenal.
 * Semua kandidat dicek paralel; yang dipakai adalah kandidat pertama (menurut urutan di
 * atas) yang halamannya benar-benar halaman situs tersebut.
 */
class DomainResolver(
    /** Nama situs di domains.json dan di penyimpanan, mis. "anichin". */
    private val site: String,
    default: String,
    private val landingPages: List<String> = emptyList(),
    private val mirrors: List<String> = emptyList(),
    private val isSitePage: (Document) -> Boolean,
    /** Link di halaman pengalih/hub yang cocok pola ini ikut dijadikan kandidat (mis. Regex("nontondrama")). */
    private val hintPattern: Regex? = null,
    /** Parser khusus situs untuk halaman pengalih (mis. daftar domain di dalam JavaScript). */
    private val hintParser: ((String) -> List<String>)? = null,
    storageKey: String = "DONGZIV_DOMAIN_${site.uppercase()}",
) {
    companion object {
        const val REMOTE_DOMAINS = "https://raw.githubusercontent.com/etziv/zivstream/main/domains.json"
        private const val TAG = "DomainResolver"

        fun origin(url: String): String? = runCatching {
            URI(url.trim()).let { if (it.host == null) null else "${it.scheme ?: "https"}://${it.host}" }
        }.getOrNull()
    }

    private val domainKey = storageKey
    private val historyKey = "${storageKey}_HISTORY"
    private val lock = Mutex()

    @Volatile
    var current: String = load(domainKey)?.let(::origin) ?: default.trimEnd('/')
        private set

    /** Semua host yang pernah dipakai situs ini, untuk memindahkan URL bookmark lama. */
    private val knownHosts: MutableSet<String> = (
        listOf(default, current) + mirrors + load(historyKey).orEmpty().split('|')
    ).mapNotNull { origin(it)?.let { o -> URI(o).host } }.toMutableSet()

    private fun load(key: String): String? =
        runCatching { getKey<String>(key) }.getOrNull()?.takeIf { it.isNotBlank() }

    fun isKnownHost(host: String?): Boolean =
        host != null && (host in knownHosts || host.contains(site, ignoreCase = true))

    /** Ganti host URL lama (bookmark/riwayat) ke domain aktif. */
    fun rebase(url: String): String {
        if (!url.startsWith("http")) return current + "/" + url.removePrefix("/")
        val host = runCatching { URI(url).host }.getOrNull() ?: return url
        if (!isKnownHost(host)) return url
        val tail = url.substringAfter(host).dropWhile { it == ':' || it.isDigit() }
        return current + tail
    }

    fun update(newOrigin: String) {
        val clean = origin(newOrigin) ?: return
        if (clean == current) return
        Log.i(TAG, "$site: domain $current -> $clean")
        current = clean
        URI(clean).host?.let { knownHosts += it }
        runCatching {
            setKey(domainKey, clean)
            setKey(historyKey, knownHosts.joinToString("|"))
        }
    }

    /**
     * Cari domain baru setelah [failed] tidak bisa dipakai.
     * Mengembalikan true bila domain aktif sekarang berbeda dari [failed].
     */
    suspend fun refresh(failed: String): Boolean = lock.withLock {
        if (current != failed) return@withLock true // sudah diperbarui request lain

        val hints = coroutineScope {
            (listOf(async { fromRemote() }) + landingPages.map { async { fromLanding(it) } }).awaitAll()
        }.flatten()
        val candidates = (hints + mirrors).mapNotNull(::origin).distinct().filter { it != failed }
        if (candidates.isEmpty()) return@withLock false

        val checked = coroutineScope { candidates.map { async { probe(it) } }.awaitAll() }
        val found = checked.firstOrNull { it != null } ?: return@withLock false
        update(found)
        current != failed
    }

    /** domains.json: { "anichin": "https://..." } atau { "anichin": ["https://...", ...] } */
    private suspend fun fromRemote(): List<String> = runCatching {
        val json = JSONObject(app.get(REMOTE_DOMAINS, timeout = 10L).text)
        val value: Any? = json.opt(site)
        when (value) {
            is String -> listOf(value)
            is org.json.JSONArray -> (0 until value.length()).map { value.getString(it) }
            else -> emptyList()
        }
    }.getOrDefault(emptyList())

    /** Halaman pengalih/hub: newDomain = '...', meta refresh, canonical, atau link berpola [hintPattern]. */
    private suspend fun fromLanding(url: String): List<String> = runCatching {
        val res = app.get(url, timeout = 15L) // redirect HTTP ikut diikuti
        val html = res.text
        val patternLinks = hintPattern?.let { pattern ->
            Regex("""href=["'](https?://[^"'#]+)""").findAll(html).map { it.groupValues[1] }
                .filter { pattern.containsMatchIn(it) }.toList()
        }.orEmpty()
        listOfNotNull(
            res.url.takeIf { hintPattern?.containsMatchIn(it) == true },
            Regex("""newDomain\s*=\s*['"](https?://[^'"]+)""").find(html)?.groupValues?.get(1),
            Regex("""http-equiv=["']refresh["'][^>]*url=(https?://[^"'>\s]+)""", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.get(1),
            Jsoup.parse(html).selectFirst("link[rel=canonical]")?.attr("href")?.takeIf { it.startsWith("http") },
        ) + patternLinks + (hintParser?.let { parse -> runCatching { parse(html) }.getOrNull() }.orEmpty())
    }.getOrDefault(emptyList())

    /** Kembalikan origin akhir (setelah redirect) bila halamannya halaman situs ini. */
    private suspend fun probe(candidate: String): String? = runCatching {
        val res = app.get("$candidate/", timeout = 10L)
        if (res.isSuccessful && isSitePage(res.document)) origin(res.url) else null
    }.getOrNull()
}
