package com.dongziv.common

import org.jsoup.parser.Parser

/**
 * Mencocokkan judul series dari dua situs yang menulis judulnya berbeda-beda, mis.
 * "Wu Dong Qian Kun S7" = "Wu Dong Qian Kun Season 7",
 * "Soul Land 2: The Peerless Tang Clan" = "Soul Land 2: The Unrivaled Tang Sect",
 * "Against the Gods S2" ~ "Against the Gods" (season hanya disebut di satu sisi).
 * Diuji terhadap katalog Anichin (586 judul) vs DonghuaFast (70 judul), Des 2026.
 */
object TitleMatcher {
    const val THRESHOLD = 0.8

    private val stopWords = setOf(
        "the", "of", "a", "an", "and", "to", "in", "on", "subtitle", "indonesia", "sub", "indo",
        "donghua", "svip", "vip", "movie", "special", "spesial", "final", "nianfan",
    )
    private val wordNumbers = mapOf("one" to "1", "two" to "2", "three" to "3", "four" to "4", "five" to "5",
        "ii" to "2", "iii" to "3", "iv" to "4")
    private val aliases = mapOf("btth" to listOf("battle", "through", "heavens"))
    private val seasonToken = Regex("""s\d+""")

    private data class Parsed(val words: List<String>, val season: String?)

    private fun tokens(title: String): List<String> {
        var t = Parser.unescapeEntities(title, false).lowercase().replace('’', '\'').replace('‘', '\'')
        t = t.replace(Regex("""\[[^]]*]"""), " ")
            .replace(Regex("""'s\b"""), "s")
            .replace(Regex("""\bseason\s*(\d+)|\bs(\d+)\b""")) { " s" + (it.groupValues[1].ifEmpty { it.groupValues[2] }) + " " }
            .replace(Regex("""[^a-z0-9]+"""), " ")
        val toks = t.split(' ').filter { it.isNotBlank() }
            .flatMap { aliases[it] ?: listOf(wordNumbers[it] ?: it) }
            .toMutableList()
        // "Martial God Asura 2" -> season 2 (bukan "100 000").
        if (toks.size >= 2 && toks.last().matches(Regex("""\d{1,2}""")) && !toks[toks.size - 2].matches(Regex("""\d+"""))) {
            toks[toks.size - 1] = "s" + toks.last()
        }
        return toks
    }

    private fun parse(title: String): Parsed {
        val toks = tokens(title)
        return Parsed(
            words = toks.filter { it !in stopWords && !seasonToken.matches(it) },
            season = toks.firstOrNull { seasonToken.matches(it) },
        )
    }

    private fun variants(title: String): List<String> {
        val t = title.trim()
        val m = Regex("""^(.*?)\(([^)]+)\)\s*$""").find(t) ?: return listOf(t)
        return listOf(t, m.groupValues[1].trim(), m.groupValues[2].trim())
    }

    private fun similarity(a: String, b: String): Double {
        // Rasio Ratcliff/Obershelp sederhana via LCS karakter, cukup untuk menangkap typo.
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val dp = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 1..a.length) for (j in 1..b.length) {
            dp[i][j] = if (a[i - 1] == b[j - 1]) dp[i - 1][j - 1] + 1 else maxOf(dp[i - 1][j], dp[i][j - 1])
        }
        return 2.0 * dp[a.length][b.length] / (a.length + b.length)
    }

    private fun scoreOne(a: String, b: String): Double {
        val pa = parse(a)
        val pb = parse(b)
        if (pa.words.isEmpty() || pb.words.isEmpty()) return 0.0
        val penalty = when {
            pa.season == pb.season -> 1.0
            pa.season != null && pb.season != null && setOf(pa.season, pb.season) != setOf("s1") -> return 0.0
            else -> 0.85 // season hanya disebut di salah satu judul
        }
        val ka = pa.words.joinToString(" ")
        val kb = pb.words.joinToString(" ")
        if (ka == kb) return penalty
        var best = 0.0
        if (':' in a && ':' in b) {
            val ha = parse(a.substringBefore(':')).words
            val hb = parse(b.substringBefore(':')).words
            val ra = parse(a.substringAfter(':')).words.toSet()
            val rb = parse(b.substringAfter(':')).words.toSet()
            if (ha.isNotEmpty() && ha == hb && (ra intersect rb).isNotEmpty()) best = 0.9
        }
        val sa = pa.words.toSet()
        val sb = pb.words.toSet()
        val jaccard = (sa intersect sb).size.toDouble() / (sa union sb).size
        val ratio = similarity(ka, kb)
        best = maxOf(best, jaccard, if (ratio >= 0.9) ratio * 0.95 else 0.0)
        return best * penalty
    }

    fun score(a: String, b: String): Double =
        variants(a).maxOf { x -> variants(b).maxOf { y -> scoreOne(x, y) } }

    /** Kandidat terbaik dengan skor >= [THRESHOLD], atau null. */
    fun <T> best(title: String, candidates: Collection<T>, titleOf: (T) -> String): T? =
        candidates.map { it to score(title, titleOf(it)) }
            .filter { it.second >= THRESHOLD }
            .maxByOrNull { it.second }?.first
}
