package com.dongziv.common

import android.util.Base64
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Abyss / AbyssPlayer / Hydrax: data video di halaman embed dienkripsi AES-CTR dengan kunci
 * md5("user_id:slug:md5_id"). File MP4 di CDN-nya juga terenkripsi pada 64 KB pertama
 * (kunci md5(nama file)), jadi diputar lewat [LocalProxy] yang mendekripsi on-the-fly.
 */
object AbyssExtractor {
    private const val UA =
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36"

    /** donghuaplanet.cloud = domain sendiri Abyss milik DonghuaWorld ("Light Server"). */
    fun isAbyss(host: String) =
        host.contains("abyss") || host == "short.icu" || host == "short.ink" || host.contains("donghuaplanet")

    suspend fun extract(label: String, url: String, referer: String, emit: (ExtractorLink) -> Unit) {
        // Domain sendiri (mis. donghuaplanet.cloud) diblokir sebagian jaringan; slug yang sama ada di abyssplayer.com.
        val pageUrl = URI(url).let { if (it.host.orEmpty().contains("donghuaplanet")) "https://abyssplayer.com${it.path}" else url }
        val res = app.get(pageUrl, referer = referer, headers = mapOf("User-Agent" to UA), timeout = 15L)
        val datas = Regex("""datas\s*=\s*"([^"]+)"""").find(res.text)?.groupValues?.get(1) ?: return
        val info = JSONObject(String(b64(datas), Charsets.ISO_8859_1))
        val key = md5Hex("${info.get("user_id")}:${info.get("slug")}:${info.get("md5_id")}").toByteArray()
        val media = JSONObject(
            String(aesCtr(key, key.copyOf(16), info.getString("media").toByteArray(Charsets.ISO_8859_1)), Charsets.UTF_8)
        )
        val mp4 = media.optJSONObject("mp4") ?: return
        val sources = mp4.optJSONArray("sources") ?: return
        val playerOrigin = URI(res.url).let { "${it.scheme}://${it.host}/" }
        val all = (0 until sources.length()).mapNotNull { sources.optJSONObject(it) }
            .filter { it.optBoolean("status", true) && it.optString("codec") != "av1" }

        // Format lama: tanpa url/path, file diambil per potongan lewat /sora/ (lihat [legacy]).
        all.filter { it.optString("path").isBlank() }
            .groupBy { it.optString("label") }
            .values.map { dupes -> dupes.maxByOrNull { it.optLong("size") }!! } // duplikat yang lebih kecil terpotong
            .forEach { s -> legacy(label, info, mp4, media.optJSONArray("services"), s, emit) }

        for (s in all) {
            val path = s.optString("path").ifBlank { continue }
            val fileUrl = s.optString("url").trimEnd('/') + "/" + path
            val fileKey = md5Hex(path.substringAfterLast('/')).toByteArray()
            val local = LocalProxy.register(
                LocalProxy.Source(
                    url = fileUrl,
                    size = s.optLong("size", -1L),
                    key = fileKey,
                    iv = fileKey.copyOf(16),
                    encryptedLength = 65_536L,
                    headers = mapOf("User-Agent" to UA, "Referer" to playerOrigin, "Origin" to playerOrigin.trimEnd('/')),
                )
            )
            emit(newExtractorLink(label, label, local, ExtractorLinkType.VIDEO) {
                quality = getQualityFromName(s.optString("label"))
            })
        }
    }

    /**
     * Format lama (sumber tanpa url/path). Potongan ke-i (ukuran [LEGACY_CHUNK]) ada di
     *   https://<host>/sora/<size>/<token>
     * token = b64(b64(AES-CTR(key, path + "/" + i))) tanpa '=', path = "/mp4/<md5_id>/<res_id>/<size>/<chunk>",
     * key = md5hex dari NILAI digit ukuran file (bukan ASCII), counter = key[0:16]. Isinya plaintext.
     * Host = domain yang memuat `sub`; bila ada daftar `services`, host dirotasi per potongan.
     * Wajib Referer/Origin abyssplayer.com. Diverifikasi pada 4 video / 12 kualitas (Des 2026).
     */
    private suspend fun legacy(
        label: String,
        info: JSONObject,
        mp4: JSONObject,
        services: JSONArray?,
        s: JSONObject,
        emit: (ExtractorLink) -> Unit,
    ) {
        val size = s.optLong("size").takeIf { it > 0 } ?: return
        val domains = mp4.optJSONArray("domains")?.let { d -> (0 until d.length()).map { d.getString(it) } }.orEmpty()
        if (domains.isEmpty()) return
        val sub = s.optString("sub")
        val domain = domains.firstOrNull { sub.isNotBlank() && it.contains(sub) } ?: domains[(size % domains.size).toInt()]
        val chunk = minOf(size, LEGACY_CHUNK)
        val path = "/mp4/${info.get("md5_id")}/${s.opt("res_id")}/$size/$chunk"
        val key = md5Hex(ByteArray(size.toString().length) { (size.toString()[it] - '0').toByte() }).toByteArray()

        val svc = services?.let { arr -> (0 until arr.length()).map { arr.optString(it).trim().lowercase() } }
            .orEmpty().filter { it.isNotBlank() }.distinct()
        val first = domain.substringBefore('.')
        val suffix = domain.substringAfter('.', "")
        val rotate = svc.size >= 2 && suffix.isNotBlank() && first in svc

        val local = LocalProxy.register(
            LocalProxy.Chunked(
                size = size,
                chunkSize = chunk,
                headers = mapOf("User-Agent" to UA, "Referer" to "https://abyssplayer.com/", "Origin" to "https://abyssplayer.com"),
                urls = { index ->
                    val token = b64Twice(aesCtr(key, key.copyOf(16), "$path/$index".toByteArray()))
                    val hosts = if (rotate) {
                        val start = svc.indexOf(first)
                        (0 until minOf(3, svc.size)).map { k -> svc[((start + index + k) % svc.size).toInt()] + "." + suffix }
                    } else emptyList()
                    (hosts + domain).distinct().map { "https://$it/sora/$size/$token" }
                },
            )
        )
        emit(newExtractorLink(label, label, local, ExtractorLinkType.VIDEO) {
            quality = getQualityFromName(s.optString("label"))
        })
    }

    private const val LEGACY_CHUNK = 2L * 1024 * 1024

    private fun b64Twice(bytes: ByteArray): String {
        val once = Base64.encodeToString(bytes, Base64.NO_WRAP).trimEnd('=')
        return Base64.encodeToString(once.toByteArray(), Base64.NO_WRAP).trimEnd('=')
    }

    private fun md5Hex(text: String): String = md5Hex(text.toByteArray())

    private fun md5Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun aesCtr(key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray =
        Cipher.getInstance("AES/CTR/NoPadding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            doFinal(data)
        }

    private fun b64(text: String): ByteArray =
        Base64.decode(text.replace('-', '+').replace('_', '/'), Base64.DEFAULT)
}
