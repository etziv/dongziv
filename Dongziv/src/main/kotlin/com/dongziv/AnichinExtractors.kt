package com.dongziv

import com.dongziv.common.AbyssExtractor
import com.dongziv.common.DomainResolver
import com.dongziv.common.LocalProxy

import android.util.Base64
import android.util.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.JsUnpacker
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private typealias Emit = (ExtractorLink) -> Unit
private typealias Subs = (SubtitleFile) -> Unit

/**
 * Extractor untuk semua server yang muncul di dropdown episode Anichin.
 * Setiap fungsi melempar exception / tidak memanggil callback bila server mati;
 * pemanggil membungkusnya dengan timeout sehingga server lain tetap jalan.
 */
object AnichinExtractors {
    private const val UA =
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36"
    private const val TIMEOUT = 15L

    suspend fun extract(label: String, rawUrl: String, referer: String, subs: Subs, emit: Emit) {
        val url = rawUrl.trim().let { if (it.startsWith("//")) "https:$it" else it }
        val host = runCatching { URI(url).host?.lowercase() }.getOrNull().orEmpty()
        val tag = label.lowercase()
        when {
            host.endsWith("ok.ru") || host.contains("odnoklassniki") -> okru(label, url, emit)
            host.contains("dailymotion") || host.contains("nunadrama") -> dailymotion(label, url, subs, emit)
            host.contains("rumble.com") -> rumble(label, url, emit)
            host.startsWith("playi.donghuaworld") || host.startsWith("playing.donghuaworld") ->
                rumbleRelay(label, url, subs, emit)
            host.contains("d.tube") -> dtube(label, url, emit)
            AbyssExtractor.isAbyss(host) -> AbyssExtractor.extract(label, url, "https://anichin.moe/", emit)
            host.contains("mega.nz") || host.contains("mega.co.nz") -> mega(label, url, emit)
            host.contains("pixeldrain") -> pixeldrain(label, url, emit)
            host.contains("odysee.com") -> odysee(label, url, emit)
            host.contains("filemoon") -> filemoon(label, url, emit)
            host.contains("vidara") -> vidara(label, url, subs, emit)
            host.contains("linkbox") -> linkbox(label, url, emit)
            host.contains("rpmvid") || host.contains("rpmplay") || host.startsWith("endstar.") ->
                rpmshare(label, url, referer, subs, emit)
            "dood" in tag || isDoodHost(host) -> dood(label, url, referer, subs, emit)
            "streamhg" in tag || host.startsWith("hgcloud") || host.startsWith("hglink") ->
                streamhg(label, url, referer, subs, emit)
            else -> generic(label, url, referer, subs, emit)
        }
    }

    // ------------------------------------------------------------ helpers

    private suspend fun link(
        label: String,
        url: String,
        referer: String?,
        quality: Int = Qualities.Unknown.value,
        type: ExtractorLinkType? = null,
        headers: Map<String, String> = emptyMap(),
        emit: Emit,
        source: String = label,
    ) {
        val linkType = type ?: if (url.contains(".m3u8") || url.contains("/hls")) ExtractorLinkType.M3U8
        else ExtractorLinkType.VIDEO
        emit(newExtractorLink(source, label, url, linkType) {
            this.referer = referer.orEmpty()
            this.quality = quality
            this.headers = headers
        })
    }

    private fun origin(url: String): String = URI(url).let { "${it.scheme}://${it.host}" }

    private fun md5Hex(text: String): String =
        MessageDigest.getInstance("MD5").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun aesCtr(key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray =
        Cipher.getInstance("AES/CTR/NoPadding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            doFinal(data)
        }

    private fun b64(text: String): ByteArray =
        Base64.decode(text.replace('-', '+').replace('_', '/'), Base64.DEFAULT)

    // --------------------------------------------------- generic (packed)

    private val hlsLinksRegex = Regex(""""(hls\d)"\s*:\s*"([^"]+)"""")
    private val fileRegex = Regex("""(?:file|src)\s*:\s*["']([^"']+?\.(?:m3u8|mp4|txt)[^"']*)["']""")
    private val anyMediaRegex = Regex("""https?://[^"'\s<>\\]+?\.(?:m3u8|mp4)(?:\?[^"'\s<>\\]*)?""")

    /**
     * Platform JWPlayer dengan script packed: VidHide, StreamWish, Earnvids, StreamHide,
     * Filelions, StreamRuby, Acefile, StreamHG, dll. Bila tidak dikenali, diserahkan ke
     * extractor bawaan CloudStream.
     */
    private suspend fun generic(label: String, url: String, referer: String, subs: Subs, emit: Emit) {
        if (!sniff(label, url, referer, emit)) loadExtractor(url, referer, subs) { emit(it) }
    }

    /** Cari link video di halaman embed (termasuk script packed). True bila ketemu. */
    private suspend fun sniff(label: String, url: String, referer: String, emit: Emit, timeout: Long = TIMEOUT): Boolean {
        val res = runCatching { app.get(url, referer = referer, headers = mapOf("User-Agent" to UA), timeout = timeout) }
            .getOrNull()
        val page = res?.takeIf { it.isSuccessful }?.text ?: return false
        val pageUrl = res.url
        val script = buildString {
            append(page)
            Regex("""eval\(function\(p,a,c,k,e,d\).*?\.split\('\|'\).*?\)\)""", RegexOption.DOT_MATCHES_ALL)
                .findAll(page).forEach { packed ->
                    runCatching { JsUnpacker(packed.value).unpack() }.getOrNull()?.let { append('\n').append(it) }
                }
        }
        val hls = hlsLinksRegex.findAll(script).associate { it.groupValues[1] to it.groupValues[2] }
        val candidate = listOf("hls2", "hls4", "hls3").firstNotNullOfOrNull { hls[it] }
            ?: fileRegex.find(script)?.groupValues?.get(1)
            ?: anyMediaRegex.find(script)?.value
            ?: return false
        val media = if (candidate.startsWith("http")) candidate else origin(pageUrl) + "/" + candidate.removePrefix("/")
        val type = if (media.contains(".mp4") && !media.contains(".m3u8")) ExtractorLinkType.VIDEO
        else ExtractorLinkType.M3U8
        link(label, media, origin(pageUrl) + "/", type = type, emit = emit)
        return true
    }

    // ------------------------------------------------------------- StreamHG

    /**
     * hgcloud.to/hglink.to hanya berisi script yang mengarahkan ke salah satu mirror acak
     * (dibaca dari main.js mereka, Des 2026). Mirror dicoba berurutan sampai ada yang jalan.
     */
    private val streamHgMirrors = listOf("vibuxer.com", "hanerix.com", "audinifer.com")

    private suspend fun streamhg(label: String, url: String, referer: String, subs: Subs, emit: Emit) {
        if (sniff(label, url, referer, emit)) return
        val id = Regex("""/(?:e|v|f)/([A-Za-z0-9]+)""").find(url)?.groupValues?.get(1)
            ?: return generic(label, url, referer, subs, emit)
        val origin = origin(url) + "/"
        for (mirror in streamHgMirrors) {
            if (sniff(label, "https://$mirror/e/$id", origin, emit, timeout = 8L)) return
        }
        loadExtractor(url, referer, subs) { emit(it) }
    }

    // ---------------------------------------------------------------- OK.ru

    /** One source name per family, so a single CloudStream source priority applies to all of them. */
    const val OKRU = "OK.ru"
    const val RUMBLE = "Rumble"

    /** Site labels vary ("Okru", "OK.RU [NO OP-ED]", "DonghuaFast · OK.ru"); keep the prefix and the no-op-ed hint. */
    private fun okName(label: String): String {
        val prefix = label.substringBefore(" · ", "").let { if (it.isBlank()) "" else "$it · " }
        return prefix + OKRU + if (Regex("""(?i)op\W*ed""").containsMatchIn(label)) " (No OP-ED)" else ""
    }

    private suspend fun okru(label: String, url: String, emit: Emit) {
        val id = Regex("""video(?:embed)?/(\d+)""").find(url)?.groupValues?.get(1) ?: return
        val doc = app.get("https://ok.ru/videoembed/$id", headers = mapOf("User-Agent" to UA), timeout = TIMEOUT).document
        val options = JSONObject(doc.selectFirst("[data-options]")?.attr("data-options") ?: return)
        val flash = options.getJSONObject("flashvars")
        val meta = when (val m = flash.opt("metadata")) { is JSONObject -> m; null -> return; else -> JSONObject(m.toString()) }
        val headers = mapOf("User-Agent" to UA)
        val names = mapOf("mobile" to 144, "lowest" to 240, "low" to 360, "sd" to 480, "hd" to 720, "full" to 1080,
            "quad" to 1440, "ultra" to 2160)
        val videos = meta.optJSONArray("videos") ?: JSONArray()
        // MP4 per resolusi dulu: langsung kualitas penuh (HLS adaptif mulai dari 256x108 lalu naik pelan).
        for (i in 0 until videos.length()) {
            val v = videos.getJSONObject(i)
            val quality = names[v.optString("name")] ?: continue
            if (quality < 360) continue
            link(okName(label), v.getString("url"), "https://ok.ru/", quality, ExtractorLinkType.VIDEO, headers, emit, OKRU)
        }
        // HLS sebagai cadangan (kualitas Unknown, jadi diurutkan setelah MP4).
        meta.optString("hlsManifestUrl").takeIf { it.isNotBlank() }?.let {
            link("${okName(label)} (auto)", it, "https://ok.ru/", Qualities.Unknown.value, ExtractorLinkType.M3U8, headers, emit, OKRU)
        }
    }

    // ---------------------------------------------------------- Dailymotion

    /** Lewati proxy iklan (nunadrama/geo player) dan ambil langsung dari API Dailymotion. */
    private suspend fun dailymotion(label: String, url: String, subs: Subs, emit: Emit) {
        val id = Regex("""[?&]video=([A-Za-z0-9]+)""").find(url)?.groupValues?.get(1)
            ?: Regex("""/video/([A-Za-z0-9]+)""").find(url)?.groupValues?.get(1)
            ?: return
        val meta = JSONObject(
            app.get("https://www.dailymotion.com/player/metadata/video/$id",
                headers = mapOf("User-Agent" to UA), timeout = TIMEOUT).text
        )
        val auto = meta.optJSONObject("qualities")?.optJSONArray("auto") ?: return
        for (i in 0 until auto.length()) {
            val src = auto.getJSONObject(i).optString("url").ifBlank { continue }
            link(label, src, "https://www.dailymotion.com/", type = ExtractorLinkType.M3U8, emit = emit)
            break
        }
        meta.optJSONObject("subtitles")?.optJSONObject("data")?.let { data ->
            data.keys().forEach { lang ->
                val sub = data.getJSONObject(lang)
                val file = sub.optJSONArray("urls")?.optString(0).orEmpty().ifBlank { return@forEach }
                subs(newSubtitleFile(sub.optString("label", lang), file))
            }
        }
    }

    // --------------------------------------------------------------- Rumble

    /**
     * DNS-over-HTTPS lewat API JSON (Cloudflare, lalu Google), dengan timeout pendek per
     * endpoint supaya resolusi yang gagal tidak menahan daftar server terlalu lama.
     */
    private object JsonDoh : Dns {
        // Lewat IP langsung: DNS operator (mis. Telkomsel) membelokkan nama cloudflare-dns.com /
        // dns.google ke server blokir. Sertifikat kedua layanan mencakup alamat IP ini.
        private val endpoints = listOf(
            "https://1.1.1.1/dns-query?type=A&name=",
            "https://8.8.8.8/resolve?type=A&name=",
            "https://1.0.0.1/dns-query?type=A&name=",
            "https://cloudflare-dns.com/dns-query?type=A&name=",
        )
        private val cache = ConcurrentHashMap<String, List<InetAddress>>()
        private val client by lazy { app.baseClient.newBuilder().callTimeout(4, TimeUnit.SECONDS).build() }

        override fun lookup(hostname: String): List<InetAddress> {
            cache[hostname]?.let { return it }
            for (endpoint in endpoints) {
                val ips = runCatching {
                    val req = Request.Builder().url(endpoint + hostname).header("Accept", "application/dns-json").build()
                    client.newCall(req).execute().use { res ->
                        val answers = JSONObject(res.body.string()).optJSONArray("Answer") ?: return@use emptyList()
                        (0 until answers.length()).map { answers.getJSONObject(it) }
                            .filter { it.optInt("type") == 1 }
                            .map { InetAddress.getByName(it.getString("data")) }
                    }
                }.onFailure { Log.w("Anichin", "DoH $endpoint gagal untuk $hostname: $it") }
                    .getOrNull().orEmpty()
                if (ips.isNotEmpty()) return ips.also { cache[hostname] = it }
            }
            Log.w("Anichin", "DoH gagal total untuk $hostname, pakai DNS sistem")
            return Dns.SYSTEM.lookup(hostname)
        }
    }

    /**
     * rumble.com diblokir DNS ISP Indonesia, jadi halaman embed diambil dengan DoH.
     * CDN videonya (rumble.cloud) tidak diblokir sehingga bisa diputar langsung.
     */
    private val dohClient by lazy {
        app.baseClient.newBuilder().dns(JsonDoh).callTimeout(9, TimeUnit.SECONDS).build()
    }

    /** Eksekusi OkHttp yang ikut batal saat coroutine dibatalkan (timeout per server). */
    private suspend fun Call.text(): String = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = cont.resumeWithException(e)
            override fun onResponse(call: Call, response: Response) {
                runCatching { response.use { it.body.string() } }
                    .onSuccess { cont.resume(it) }
                    .onFailure { cont.resumeWithException(it) }
            }
        })
    }

    private suspend fun rumble(label: String, url: String, emit: Emit) {
        val page = dohClient.newCall(Request.Builder().url(url).header("User-Agent", UA).build()).text()
            .replace("\\/", "/")
        val tar = Regex(""""(\d{3,4})":\{"url":"(https://[^"]+?\.tar\?r_file=chunklist\.m3u8[^"]*)"""")
            .findAll(page).map { it.groupValues[1].toInt() to it.groupValues[2] }.toMap()
        if (tar.isNotEmpty()) {
            tar.toSortedMap(compareByDescending { it }).forEach { (q, u) ->
                link(label, u, "https://rumble.com/", q, ExtractorLinkType.M3U8, emit = emit, source = RUMBLE)
            }
            return
        }
        Regex(""""(\d{3,4})":\{"url":"(https://[^"]+?\.mp4[^"]*)","meta":\{[^}]*"h":(\d+)""").findAll(page)
            .filter { it.groupValues[3].toInt() >= 240 }
            .forEach { link(label, it.groupValues[2], "https://rumble.com/", it.groupValues[1].toInt(), ExtractorLinkType.VIDEO, emit = emit, source = RUMBLE) }
    }

    /**
     * Relay Rumble milik DonghuaWorld ("Dark Server"): playi.donghuaworld.com/<rumbleId>.
     * GET playing.donghuaworld.com/?json=1&id=<id> dengan header Origin wajib; isinya JSON embed Rumble
     * (`ua` atau `u`: tar = HLS per kualitas, mp4) plus subtitle VTT di `cc`. ok:false = video dihapus.
     */
    private suspend fun rumbleRelay(label: String, url: String, subs: Subs, emit: Emit) {
        val id = url.substringBefore('?').trimEnd('/').substringAfterLast('/').ifBlank { return }
        val json = JSONObject(
            app.get(
                "https://playing.donghuaworld.com/?json=1&id=$id",
                headers = mapOf("User-Agent" to UA, "Origin" to "https://playi.donghuaworld.com"),
                timeout = TIMEOUT,
            ).text
        )
        if (!json.optBoolean("ok")) return
        val data = json.optJSONObject("data") ?: return
        val media = data.optJSONObject("ua")?.takeIf { it.length() > 0 } ?: data.optJSONObject("u") ?: return
        fun qualities(kind: String) = media.optJSONObject(kind)?.let { obj ->
            obj.keys().asSequence().mapNotNull { q ->
                val u = obj.optJSONObject(q)?.optString("url").orEmpty()
                q.toIntOrNull()?.takeIf { it >= 240 && u.startsWith("http") }?.let { it to u }
            }.sortedByDescending { it.first }.toList()
        }.orEmpty()
        val tar = qualities("tar")
        if (tar.isNotEmpty()) {
            tar.forEach { (q, u) -> link(label, u, null, q, ExtractorLinkType.M3U8, emit = emit, source = RUMBLE) }
        } else {
            qualities("mp4").forEach { (q, u) -> link(label, u, null, q, ExtractorLinkType.VIDEO, emit = emit, source = RUMBLE) }
        }
        data.optJSONObject("cc")?.let { cc ->
            cc.keys().forEach { lang ->
                val track = cc.optJSONObject(lang) ?: return@forEach
                val path = track.optString("path").replace("1a-1791.com", "hugh.cdn.rumble.cloud")
                if (path.startsWith("http")) subs(newSubtitleFile(track.optString("language", lang), path))
            }
        }
    }

    // ---------------------------------------------------------------- D-Tube

    private suspend fun dtube(label: String, url: String, emit: Emit) {
        val id = Regex("""[?&]v=([^&]+)""").find(url)?.groupValues?.get(1)
            ?: url.trimEnd('/').substringAfterLast('/')
        for (node in listOf("https://nas1.d.tube", "https://nas2.d.tube")) {
            val master = "$node/videos/$id/master.m3u8"
            val ok = runCatching { app.get(master, referer = "https://play.d.tube/", timeout = 8L).text.startsWith("#EXTM3U") }
                .getOrDefault(false)
            if (ok) {
                link(label, master, "https://play.d.tube/", type = ExtractorLinkType.M3U8, emit = emit)
                return
            }
        }
    }

    // ----------------------------------------------------------------- Dood

    private val doodHosts = listOf(
        "dood", "ds2play", "ds2video", "dsvplay", "d0000d", "d000d", "do0od", "doply", "vidply",
        "myvidplay", "playmogo", "my3cloud", "vide0", "all3do", "doodcdn", "dooood", "d-s.io", "doods",
    )

    private fun isDoodHost(host: String) = doodHosts.any { host.contains(it) }

    private suspend fun dood(label: String, url: String, referer: String, subs: Subs, emit: Emit) {
        val res = app.get(url.replace("/d/", "/e/"), referer = referer, headers = mapOf("User-Agent" to UA), timeout = TIMEOUT)
        val page = res.text
        val passPath = Regex("""/pass_md5/[^'"]+""").find(page)?.value
        if (passPath == null) {
            loadExtractor(url, referer, subs) { emit(it) }
            return
        }
        val host = origin(res.url)
        val base = app.get(host + passPath, referer = res.url, headers = mapOf("User-Agent" to UA), timeout = TIMEOUT).text
        if (!base.startsWith("http")) return
        val token = passPath.substringAfterLast('/')
        val chars = ('a'..'z') + ('A'..'Z') + ('0'..'9')
        val random = (1..10).map { chars.random() }.joinToString("")
        val video = "$base$random?token=$token&expiry=${System.currentTimeMillis()}"
        val quality = Regex("""\[(\d{3,4})p]""").find(page)?.groupValues?.get(1)?.toIntOrNull() ?: Qualities.Unknown.value
        link(label, video, "$host/", quality, ExtractorLinkType.VIDEO, mapOf("User-Agent" to UA), emit)
    }

    // ------------------------------------------------------------- Filemoon

    private suspend fun filemoon(label: String, url: String, emit: Emit) {
        val res = app.get(url, headers = mapOf("User-Agent" to UA), timeout = TIMEOUT)
        val doc = res.document
        val hls = doc.selectFirst("[data-hls-url]")?.attr("data-hls-url")?.ifBlank { null }
            ?: Regex("""filemoon\.[a-z]+/(?:[a-z]{2}/)?([A-Za-z0-9]+)""").find(res.url)?.groupValues?.get(1)
                ?.let { "${origin(res.url)}/en/$it/stream?hls=1" }
            ?: return
        link(label, hls, res.url, type = ExtractorLinkType.M3U8, emit = emit)
    }

    // --------------------------------------------------------------- Vidara

    private suspend fun vidara(label: String, url: String, subs: Subs, emit: Emit) {
        val code = url.substringBefore('?').trimEnd('/').substringAfterLast('/')
        val host = origin(url)
        val body = JSONObject().put("filecode", code).put("device", "android").put("codecs", JSONArray()).toString()
        val json = JSONObject(
            app.post("$host/api/stream", referer = url,
                requestBody = body.toRequestBody("application/json".toMediaType()),
                headers = mapOf("User-Agent" to UA, "Origin" to host), timeout = TIMEOUT).text
        )
        val stream = json.optString("streaming_url").ifBlank { return }
        link(label, stream, "$host/", type = ExtractorLinkType.M3U8, headers = mapOf("User-Agent" to UA), emit = emit)
        json.optJSONArray("subtitles")?.let { list ->
            for (i in 0 until list.length()) {
                val s = list.getJSONObject(i)
                if (s.optInt("type", 0) != 0) continue
                val file = s.optString("file_path").ifBlank { continue }
                subs(newSubtitleFile(s.optString("language", "Subtitle"), file))
            }
        }
    }

    // ---------------------------------------------------------- Pixeldrain

    private suspend fun pixeldrain(label: String, url: String, emit: Emit) {
        val id = Regex("""/(?:u|l|api/file)/([A-Za-z0-9]+)""").find(url)?.groupValues?.get(1) ?: return
        link(label, "https://pixeldrain.com/api/file/$id", "https://pixeldrain.com/",
            getQualityFromName(label), ExtractorLinkType.VIDEO, emit = emit)
    }

    // --------------------------------------------------------------- Odysee

    private suspend fun odysee(label: String, url: String, emit: Emit) {
        val page = app.get(url, headers = mapOf("User-Agent" to UA), timeout = TIMEOUT).text
        val content = Regex(""""contentUrl"\s*:\s*"([^"]+)"""").find(page)?.groupValues?.get(1) ?: return
        link(label, content, "https://odysee.com/", getQualityFromName(page.substringAfter("<title>").substringBefore("</title>")),
            ExtractorLinkType.VIDEO, emit = emit)
    }

    // -------------------------------------------------------------- Linkbox

    private suspend fun linkbox(label: String, url: String, emit: Emit) {
        val id = Regex("""[?&]id=([A-Za-z0-9]+)""").find(url)?.groupValues?.get(1) ?: return
        val info = JSONObject(app.get("https://www.linkbox.to/api/file/detail?itemId=$id", timeout = TIMEOUT).text)
            .optJSONObject("data")?.optJSONObject("itemInfo") ?: return
        val list = info.optJSONArray("resolutionList")
        if (list != null && list.length() > 0) {
            for (i in 0 until list.length()) {
                val r = list.getJSONObject(i)
                val u = r.optString("url").ifBlank { continue }
                link(label, u, "https://www.linkbox.to/", getQualityFromName(r.optString("resolution")), emit = emit)
            }
        } else {
            info.optString("url").ifBlank { null }?.let {
                link(label, it, "https://www.linkbox.to/", getQualityFromName(label), emit = emit)
            }
        }
    }

    // ------------------------------------------------------------ RPMShare

    private suspend fun rpmshare(label: String, url: String, referer: String, subs: Subs, emit: Emit) {
        val host = URI(url).host
        val id = url.substringAfter('#', "").trim().ifBlank { return }
        val json = JSONObject(
            app.get("https://$host/api/public/resolve?file1=$id&host=$host",
                headers = mapOf("User-Agent" to UA, "X-Forwarded-Host" to host), timeout = TIMEOUT).text
        )
        val target = json.optString("url").ifBlank { return }
        generic(label, target, "https://$host/", subs, emit)
    }

    // ----------------------------------------------------------------- Mega

    /** File Mega terenkripsi penuh (AES-CTR, kunci dari #fragment); didekripsi lewat proxy lokal. */
    private suspend fun mega(label: String, url: String, emit: Emit) {
        val decoded = URLDecoder.decode(url, "UTF-8")
        val match = Regex("""(?:embed|file)/([A-Za-z0-9_-]+)#([A-Za-z0-9_-]+)""").find(decoded)
            ?: Regex("""#!([A-Za-z0-9_-]+)!([A-Za-z0-9_-]+)""").find(decoded)
            ?: return
        val (handle, keyText) = match.destructured
        val raw = b64(keyText)
        if (raw.size < 32) return
        val k = ByteArray(16) { (raw[it].toInt() xor raw[it + 16].toInt()).toByte() }
        val iv = raw.copyOfRange(16, 24) + ByteArray(8)
        val body = JSONArray().put(JSONObject().put("a", "g").put("g", 1).put("ssl", 2).put("p", handle)).toString()
        val reply = JSONArray(
            app.post("https://g.api.mega.co.nz/cs?id=${(Math.random() * 1e9).toLong()}",
                requestBody = body.toRequestBody("application/json".toMediaType()), timeout = TIMEOUT).text
        ).optJSONObject(0) ?: return
        val fileUrl = reply.optString("g").ifBlank { return }
        val name = runCatching {
            val attr = Cipher.getInstance("AES/CBC/NoPadding").run {
                init(Cipher.DECRYPT_MODE, SecretKeySpec(k, "AES"), IvParameterSpec(ByteArray(16)))
                String(doFinal(b64(reply.getString("at"))), Charsets.UTF_8)
            }
            JSONObject(attr.removePrefix("MEGA").trimEnd('\u0000')).optString("n")
        }.getOrNull().orEmpty()
        val local = LocalProxy.register(
            LocalProxy.Source(
                url = fileUrl,
                size = reply.optLong("s", -1L),
                key = k,
                iv = iv,
                encryptedLength = Long.MAX_VALUE,
                headers = mapOf("User-Agent" to UA),
            )
        )
        link(label, local, null, getQualityFromName(name.ifBlank { label }), ExtractorLinkType.VIDEO, emit = emit)
    }
}
