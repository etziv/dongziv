package com.dongziv.common

import android.util.Base64
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.newExtractorLink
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

    fun isAbyss(host: String) = host.contains("abyss") || host == "short.icu" || host == "short.ink"

    suspend fun extract(label: String, url: String, referer: String, emit: (ExtractorLink) -> Unit) {
        val res = app.get(url, referer = referer, headers = mapOf("User-Agent" to UA), timeout = 15L)
        val datas = Regex("""datas\s*=\s*"([^"]+)"""").find(res.text)?.groupValues?.get(1) ?: return
        val info = JSONObject(String(b64(datas), Charsets.ISO_8859_1))
        val key = md5Hex("${info.get("user_id")}:${info.get("slug")}:${info.get("md5_id")}").toByteArray()
        val media = JSONObject(
            String(aesCtr(key, key.copyOf(16), info.getString("media").toByteArray(Charsets.ISO_8859_1)), Charsets.UTF_8)
        )
        val sources = media.optJSONObject("mp4")?.optJSONArray("sources") ?: return
        val playerOrigin = URI(res.url).let { "${it.scheme}://${it.host}/" }
        for (i in 0 until sources.length()) {
            val s = sources.getJSONObject(i)
            if (!s.optBoolean("status", true)) continue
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

    private fun md5Hex(text: String): String =
        MessageDigest.getInstance("MD5").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun aesCtr(key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray =
        Cipher.getInstance("AES/CTR/NoPadding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            doFinal(data)
        }

    private fun b64(text: String): ByteArray =
        Base64.decode(text.replace('-', '+').replace('_', '/'), Base64.DEFAULT)
}
