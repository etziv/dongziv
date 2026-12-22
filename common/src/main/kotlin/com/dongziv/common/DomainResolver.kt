package com.dongziv.common

import android.util.Log
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.io.InterruptedIOException
import java.net.URI

class DomainResolver(
    private val site: String,
    default: String,
    private val landingPages: List<String> = emptyList(),
    private val mirrors: List<String> = emptyList(),
    private val isSitePage: (Document) -> Boolean,
    private val hintPattern: Regex? = null,
    private val hintParser: ((String) -> List<String>)? = null,
    storageKey: String = "DONGZIV_DOMAIN_${site.uppercase()}",
) {
    companion object {
        const val REMOTE_DOMAINS = "https://raw.githubusercontent.com/etziv/zivstream-ext/main/domains.json"
        private const val TAG = "DomainResolver"
        private const val PAGE_TIMEOUT_S = 15L
        private const val FAILED_SEARCH_RETRY_MS = 5 * 60 * 1000L
        private val HREF = Regex("""href=["'](https?://[^"'#]+)""")
        private val NEW_DOMAIN = Regex("""newDomain\s*=\s*['"](https?://[^'"]+)""")
        private val META_REFRESH = Regex("""http-equiv=["']refresh["'][^>]*url=(https?://[^"'>\s]+)""", RegexOption.IGNORE_CASE)

        fun origin(url: String): String? = runCatching {
            URI(url.trim()).let { if (it.host == null) null else "${it.scheme ?: "https"}://${it.host}" }
        }.getOrNull()
    }

    private val domainKey = storageKey
    private val historyKey = "${storageKey}_HISTORY"
    private val search = SharedSearch(FAILED_SEARCH_RETRY_MS)

    @Volatile
    var current: String = load(domainKey)?.let(::origin) ?: default.trimEnd('/')
        private set

    private val knownHosts: MutableSet<String> = (
        listOf(default, current) + mirrors + load(historyKey).orEmpty().split('|')
    ).mapNotNull { origin(it)?.let { o -> URI(o).host } }.toMutableSet()

    private fun load(key: String): String? =
        runCatching { getKey<String>(key) }.getOrNull()?.takeIf { it.isNotBlank() }

    fun isKnownHost(host: String?): Boolean =
        host != null && (host in knownHosts || host.contains(site, ignoreCase = true))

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

    suspend fun fetch(url: String): Attempt<Document> {
        val domainUsed = current
        return recover(
            request = { page(url) },
            isDomainAlive = { probe(domainUsed)?.also(::update) == domainUsed },
            refresh = { refresh(domainUsed) },
        )
    }

    private suspend fun page(url: String): Attempt<Document> {
        val res = try {
            app.get(rebase(url), timeout = PAGE_TIMEOUT_S)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return Attempt.Unreachable(timedOut = e is InterruptedIOException)
        }
        val doc = res.document
        if (!isSitePage(doc)) return Attempt.Rejected(res.code, isSitePage = false)
        if (!res.isSuccessful) return Attempt.Rejected(res.code, isSitePage = true)
        origin(res.url)?.let(::update)
        return Attempt.Page(doc)
    }

    suspend fun refresh(failed: String): Boolean {
        if (current != failed) return true
        search.run { discover(failed) }
        return current != failed
    }

    private suspend fun discover(failed: String): Boolean {
        if (current != failed) return true
        val hints = coroutineScope {
            (listOf(async { fromRemote() }) + landingPages.map { async { fromLanding(it) } }).awaitAll()
        }.flatten()
        val candidates = (hints + mirrors).mapNotNull(::origin).distinct().filter { it != failed }
        val found = firstInOrder(candidates) { probe(it) } ?: return false
        update(found)
        return true
    }

    private suspend fun fromRemote(): List<String> = runCatching {
        val json = JSONObject(app.get(REMOTE_DOMAINS, timeout = 10L).text)
        val value: Any? = json.opt(site)
        when (value) {
            is String -> listOf(value)
            is org.json.JSONArray -> (0 until value.length()).map { value.getString(it) }
            else -> emptyList()
        }
    }.getOrDefault(emptyList())

    private suspend fun fromLanding(url: String): List<String> = runCatching {
        val res = app.get(url, timeout = 15L)
        val html = res.text
        val patternLinks = hintPattern?.let { pattern ->
            HREF.findAll(html).map { it.groupValues[1] }
                .filter { pattern.containsMatchIn(it) }.toList()
        }.orEmpty()
        listOfNotNull(
            res.url.takeIf { hintPattern?.containsMatchIn(it) == true },
            NEW_DOMAIN.find(html)?.groupValues?.get(1),
            META_REFRESH.find(html)?.groupValues?.get(1),
            Jsoup.parse(html).selectFirst("link[rel=canonical]")?.attr("href")?.takeIf { it.startsWith("http") },
        ) + patternLinks + (hintParser?.let { parse -> runCatching { parse(html) }.getOrNull() }.orEmpty())
    }.getOrDefault(emptyList())

    private suspend fun probe(candidate: String): String? = runCatching {
        val res = app.get("$candidate/", timeout = 10L)
        if (res.isSuccessful && isSitePage(res.document)) origin(res.url) else null
    }.getOrNull()
}

fun <T> Attempt<T>.valueOr(site: String): T = when (this) {
    is Attempt.Page -> value
    is Attempt.Rejected -> throw ErrorLoadingException("$site: halaman tidak tersedia (HTTP $status)")
    is Attempt.Unreachable -> throw ErrorLoadingException("$site tidak dapat diakses, coba lagi nanti")
}
