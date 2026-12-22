package com.dongziv

import android.util.Log
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

object Matches {
    private const val URL = "https://raw.githubusercontent.com/etziv/zivstream-ext/data/matches.json"
    private const val TTL_MS = 6 * 60 * 60 * 1000L
    private const val RETRY_MS = 5 * 60 * 1000L

    data class Group(
        val anichin: String?,
        val donghuafast: String?,
        val donghuaworld: String?,
        val dwSameNumbering: Boolean,
    )

    class Index(groups: List<Group>) {
        private val byAnichin = groups.filter { it.anichin != null }.associateBy { it.anichin!! }
        private val byDf = groups.filter { it.donghuafast != null }.associateBy { it.donghuafast!! }
        private val byDw = groups.filter { it.donghuaworld != null }.associateBy { it.donghuaworld!! }
        val isEmpty = groups.isEmpty()

        fun anichin(path: String) = byAnichin[normalize(path)]
        fun donghuafast(id: String) = byDf[id]
        fun donghuaworld(path: String) = byDw[normalize(path)]
    }

    private val lock = Mutex()
    private var cache = Index(emptyList())
    private var nextLoadAt = 0L

    fun normalize(path: String): String = "/" + path.trim().trim('/') + "/"

    suspend fun index(): Index = lock.withLock {
        if (System.currentTimeMillis() < nextLoadAt) return cache
        runCatching {
            val groups = JSONObject(app.get(URL, timeout = 10L).text).getJSONArray("groups")
            (0 until groups.length()).map { i ->
                val g = groups.getJSONObject(i)
                fun opt(key: String) = g.optString(key).trim().ifBlank { null }
                Group(
                    anichin = opt("anichin")?.let(::normalize),
                    donghuafast = opt("donghuafast"),
                    donghuaworld = opt("donghuaworld")?.let(::normalize),
                    dwSameNumbering = g.optString("dwNumbering") == "same",
                )
            }
        }.onSuccess {
            cache = Index(it)
            nextLoadAt = System.currentTimeMillis() + TTL_MS
            Log.i("Matches", "${it.size} grup judul")
        }.onFailure {
            if (it is CancellationException) throw it
            nextLoadAt = System.currentTimeMillis() + RETRY_MS
            Log.w("Matches", "matches.json tidak terbaca: $it")
        }
        cache
    }
}
