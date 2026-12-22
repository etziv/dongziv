package com.lk21

import com.dongziv.common.AbyssExtractor
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONObject
import java.net.URI

/**
 * Server LK21 (film dan NontonDrama). Semua tombol player mengarah ke videonode.de/iframe3/<server>/<id>,
 * yang hanya membungkus embed asli (didapat dari POST /api.php):
 *  - HYDRAX -> abyssplayer.com  (480p/720p/1080p, lewat [AbyssExtractor])
 *  - P2P    -> playcdn.de       (HLS dari GET /verify/<slug>)
 *  - CAST   -> Byse (mfw09.org)  wajib captcha di sisi host; diserahkan ke extractor bawaan.
 */
object LK21Extractors {
    private const val UA =
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36"
    private const val TIMEOUT = 15L

    suspend fun extract(
        label: String,
        url: String,
        referer: String,
        subs: (SubtitleFile) -> Unit,
        emit: (ExtractorLink) -> Unit,
    ) {
        val embed = if (URI(url).host.orEmpty().contains("videonode")) resolveVideonode(url) ?: return else url
        val host = URI(embed).host.orEmpty().lowercase()
        when {
            AbyssExtractor.isAbyss(host) -> AbyssExtractor.extract(label, embed, "https://videonode.de/", emit)
            host.contains("playcdn") -> playcdn(label, embed, emit)
            else -> loadExtractor(embed, "https://videonode.de/", subs) { emit(it) }
        }
    }

    /** videonode.de/iframe3/<server>/<id> -> embedUrl asli. */
    private suspend fun resolveVideonode(url: String): String? {
        val match = Regex("""/iframe\d*/([^/]+)/([^/?#]+)""").find(url) ?: return null
        val (server, id) = match.destructured
        val origin = URI(url).let { "${it.scheme}://${it.host}" }
        val json = app.post(
            "$origin/api.php",
            data = mapOf("host" to server, "id" to id),
            referer = url,
            headers = mapOf("User-Agent" to UA, "Origin" to origin, "X-Requested-With" to "XMLHttpRequest"),
            timeout = TIMEOUT,
        ).text
        return JSONObject(json).optString("embedUrl").ifBlank { null }
    }

    /** playcdn.de/<slug>: GET /verify/<slug> -> {"fileUrl": "...m3u8"}. */
    private suspend fun playcdn(label: String, url: String, emit: (ExtractorLink) -> Unit) {
        val uri = URI(url)
        val slug = uri.path.trimEnd('/').substringAfterLast('/').ifBlank { return }
        val origin = "${uri.scheme}://${uri.host}"
        val json = JSONObject(
            app.get("$origin/verify/$slug", referer = url, headers = mapOf("User-Agent" to UA), timeout = TIMEOUT).text
        )
        if (json.optString("status") != "success") return
        val file = json.optString("fileUrl").ifBlank { return }
        // Satu kualitas per episode; nama playlist kadang berupa resolusi (mis. .../2/480.m3u8).
        val quality = Regex("""/(\d{3,4})\.m3u8""").find(file)?.groupValues?.get(1)?.toIntOrNull()
            ?.takeIf { it >= 144 } ?: Qualities.Unknown.value
        emit(newExtractorLink(label, label, file, ExtractorLinkType.M3U8) {
            this.referer = "$origin/"
            this.quality = quality
        })
    }
}
