package com.anichin

import com.lagradost.cloudstream3.app
import okhttp3.Request
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Server HTTP kecil di 127.0.0.1 yang meneruskan request (termasuk Range) ke CDN
 * lalu mendekripsi AES-CTR bagian file yang terenkripsi sebelum dikirim ke player.
 * Dipakai untuk Abyss (64 KB pertama terenkripsi) dan Mega (seluruh file).
 */
object DecryptProxy {
    data class Source(
        val url: String,
        val size: Long,
        val key: ByteArray,
        val iv: ByteArray,
        /** Byte [0, encryptedLength) terenkripsi; sisanya plaintext. */
        val encryptedLength: Long,
        val headers: Map<String, String>,
    )

    private val sources = ConcurrentHashMap<String, Source>()
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "anichin-proxy").apply { isDaemon = true } }

    @Volatile
    private var server: ServerSocket? = null

    @Synchronized
    private fun port(): Int {
        server?.takeIf { !it.isClosed }?.let { return it.localPort }
        val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        server = socket
        pool.execute {
            while (!socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                pool.execute { runCatching { handle(client) }; runCatching { client.close() } }
            }
        }
        return socket.localPort
    }

    fun register(source: Source): String {
        val id = UUID.randomUUID().toString().replace("-", "")
        sources[id] = source
        return "http://127.0.0.1:${port()}/$id.mp4"
    }

    private fun handle(client: Socket) {
        client.soTimeout = 30_000
        val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.ISO_8859_1))
        val requestLine = reader.readLine() ?: return
        val headers = generateSequence { reader.readLine()?.takeIf { it.isNotEmpty() } }
            .associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
        val (method, path) = requestLine.split(' ').let { it.getOrElse(0) { "GET" } to it.getOrElse(1) { "/" } }
        val out = client.getOutputStream()
        val source = sources[path.trim('/').substringBefore('.')]
        if (source == null) {
            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            return
        }

        val range = headers["range"]?.let { Regex("""bytes=(\d*)-(\d*)""").find(it) }
        val start = range?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val requestedEnd = range?.groupValues?.get(2)?.toLongOrNull()

        val upstream = Request.Builder().url(source.url).apply {
            source.headers.forEach { (k, v) -> header(k, v) }
            header("Range", "bytes=$start-${requestedEnd ?: ""}")
        }.build()
        app.baseClient.newCall(upstream).execute().use { res ->
            val total = res.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
                ?: source.size.takeIf { it > 0 }
            val body = res.body
            val length = body.contentLength()
            val end = if (length >= 0) start + length - 1 else requestedEnd ?: (total?.minus(1) ?: -1)
            val partial = res.code == 206 || start > 0 || range != null
            val head = buildString {
                append(if (partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
                append("Content-Type: video/mp4\r\n")
                append("Accept-Ranges: bytes\r\n")
                if (length >= 0) append("Content-Length: $length\r\n")
                if (partial && total != null && end >= 0) append("Content-Range: bytes $start-$end/$total\r\n")
                append("Connection: close\r\n\r\n")
            }
            out.write(head.toByteArray(Charsets.ISO_8859_1))
            if (method.equals("HEAD", true) || !res.isSuccessful) return
            stream(body.byteStream(), out, source, start)
        }
        out.flush()
    }

    private fun stream(input: java.io.InputStream, out: OutputStream, source: Source, start: Long) {
        val cipher = if (start < source.encryptedLength) cipherAt(source, start) else null
        val buffer = ByteArray(64 * 1024)
        var position = start
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (cipher != null && position < source.encryptedLength) {
                val encrypted = minOf(read.toLong(), source.encryptedLength - position).toInt()
                val plain = cipher.update(buffer, 0, encrypted)
                System.arraycopy(plain, 0, buffer, 0, encrypted)
            }
            out.write(buffer, 0, read)
            position += read
        }
    }

    /** Cipher AES-CTR yang sudah diposisikan pada byte [offset]. */
    private fun cipherAt(source: Source, offset: Long): Cipher {
        val block = offset / 16
        val counter = BigInteger(1, source.iv).add(BigInteger.valueOf(block))
            .mod(BigInteger.ONE.shiftLeft(128))
        val ivBytes = counter.toByteArray().let { bytes ->
            ByteArray(16).also { iv ->
                val src = if (bytes.size > 16) bytes.copyOfRange(bytes.size - 16, bytes.size) else bytes
                System.arraycopy(src, 0, iv, 16 - src.size, src.size)
            }
        }
        return Cipher.getInstance("AES/CTR/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(source.key, "AES"), IvParameterSpec(ivBytes))
            val skip = (offset % 16).toInt()
            if (skip > 0) update(ByteArray(skip))
        }
    }
}
