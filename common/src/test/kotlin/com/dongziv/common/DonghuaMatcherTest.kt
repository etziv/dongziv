package com.dongziv.common

import com.dongziv.common.DonghuaMatcher.Info
import com.dongziv.common.DonghuaMatcher.Prepared
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * DonghuaMatcher against the Python matcher (tools/matcher). The fixture in resources/donghua-matcher/ is written by
 * common/src/test/python/gen_donghua_matcher_fixture.py from tools/matcher/testdata.
 */
class DonghuaMatcherTest {
    private data class Labelled(
        val a: Pair<String, String>, val b: Pair<String, String>, val label: String, val candidate: Boolean,
        val evidence: Boolean, val rule: Boolean, val decision: Boolean, val features: String, val ts: Double,
        val at: String, val bt: String,
    )

    companion object {
        private val PAIRS = listOf("donghuafast" to "anichin", "donghuaworld" to "anichin", "donghuafast" to "donghuaworld")

        private fun cell(raw: String): String? {
            if (raw == "\\N") return null
            if ('\\' !in raw) return raw
            val sb = StringBuilder()
            var i = 0
            while (i < raw.length) {
                val c = raw[i++]
                if (c != '\\') { sb.append(c); continue }
                sb.append(when (val e = raw[i++]) { 't' -> '\t'; 'n' -> '\n'; 'r' -> '\r'; else -> e })
            }
            return sb.toString()
        }

        private fun rows(name: String): List<List<String?>> {
            val stream = DonghuaMatcherTest::class.java.getResourceAsStream("/donghua-matcher/$name")
                ?: error("fixture $name missing from the test classpath")
            return stream.bufferedReader(Charsets.UTF_8).readLines().filter { it.isNotEmpty() }
                .map { line -> line.trimEnd('\r').split('\t').map(::cell) }
        }

        private val infos: Map<Pair<String, String>, Info> by lazy {
            rows("records.tsv").associate { r ->
                (r[0]!! to r[1]!!) to Info(
                    site = r[0]!!, title = r[2] ?: "", alt = r[3], synopsis = r[4], releaseDate = r[5], type = r[6],
                    latestEpisode = r[7]?.toInt(), firstEpisode = r[8]?.toInt(),
                )
            }
        }
        private val prepared: Map<Pair<String, String>, Prepared> by lazy { infos.mapValues { DonghuaMatcher.prepare(it.value) } }
        private val index by lazy { DonghuaMatcher.nameIndex(prepared.values) }
        private val labelled: List<Labelled> by lazy {
            rows("pairs.tsv").map { r ->
                Labelled(r[0]!! to r[1]!!, r[2]!! to r[3]!!, r[4]!!, r[5] == "1", r[6] == "1", r[7] == "1", r[8] == "1",
                    r[9]!!, r[10]!!.toDouble(), r[11]!!, r[12]!!)
            }
        }

        private fun b(x: Boolean) = if (x) "1" else "0"
        private fun opt(x: Any?) = x?.toString() ?: "-"

        /** features.py pair features in the generator's feature_text() form (ts left out). */
        private fun text(f: DonghuaMatcher.Features) = listOf(
            "cjk=${opt(f.cjk)}", "acr=${b(f.acr)}", "nm=${f.nm}", "nmu=${f.nmu}", "kind=${b(f.kind)}",
            "film=${b(f.film)}", "seas=${f.seas}", "ydiff=${opt(f.ydiff)}", "date=${b(f.date)}",
            "lat=${opt(f.la)},${opt(f.lb)}", "lat_eq=${b(f.latEq)}", "lat_close=${b(f.latClose)}",
            "motion=${b(f.motion)}", "head=${b(f.head)}", "tail=${b(f.tail)}", "seqflag=${b(f.seqA)},${b(f.seqB)}",
            "first=${opt(f.firstA)},${opt(f.firstB)}",
            "seasons=${f.seasonsA.joinToString(",")}/${f.seasonsB.joinToString(",")}",
        ).joinToString(";")

        private fun Set<String>.joined() = sorted().joinToString("|")

        /** normalize.prepare() fields in the generator's prepared_row() form. */
        private fun row(p: Prepared): List<String?> = listOf(
            p.info.site, null, p.year?.toString(), p.date, p.kind, p.seasons.sorted().joinToString(","),
            b(p.sequelOnly), b(p.isFinal), b(p.motion), p.variants.joinToString("|") { it.joinToString(" ") },
            p.squashed.joined(), p.initials.joined(), p.acronyms.joined(), p.cjk.joined(), p.cjkBase.joined(),
            p.names.joined(), p.heads.joined(), p.tails.joined(),
        )

        private val COLUMNS = listOf("site", "key", "year", "date", "kind", "seasons", "sequel_only", "final", "motion",
            "variants", "squashed", "initials", "acronyms", "cjk", "cjk_base", "names", "heads", "tails")

        private data class Score(val tp: Int, val fp: List<String>, val positives: Int) {
            val precision get() = if (tp + fp.size == 0) 1.0 else tp.toDouble() / (tp + fp.size)
            val recall get() = tp.toDouble() / positives
            override fun toString() =
                "TP=$tp FP=${fp.size} labelled MATCH=$positives precision=%.3f recall=%.3f".format(precision, recall)
        }

        private fun score(decide: (Labelled) -> Boolean): Score {
            var tp = 0
            val fp = ArrayList<String>()
            for (l in labelled) {
                if (!decide(l)) continue
                if (l.label == "MATCH") tp++
                if (l.label == "NO") fp.add("${l.at} <> ${l.bt}")
            }
            return Score(tp, fp, labelled.count { it.label == "MATCH" })
        }
    }

    @Test
    fun preparedFieldsEqualPython() {
        val diffs = ArrayList<String>()
        val python = rows("prepared.tsv")
        assertEquals(infos.size, python.size)
        for (r in python) {
            val id = r[0]!! to r[1]!!
            val kt = row(prepared.getValue(id))
            for (c in 2..<COLUMNS.size) {
                if (kt[c] != r[c]) diffs.add("$id ${COLUMNS[c]}: python=${r[c]} kotlin=${kt[c]}")
            }
        }
        assertTrue("${diffs.size} field differences:\n" + diffs.take(40).joinToString("\n"), diffs.isEmpty())
    }

    @Test
    fun labelledPairsEqualPython() {
        val decisions = ArrayList<String>()
        val features = ArrayList<String>()
        for (l in labelled) {
            val a = prepared.getValue(l.a)
            val c = prepared.getValue(l.b)
            assertEquals(a to c, DonghuaMatcher.oriented(c, a))
            val f = DonghuaMatcher.features(a, c, index)
            val kt = text(f)
            if (kt != l.features || kotlin.math.abs(f.ts - l.ts) > 1e-12) {
                features.add("${l.at} <> ${l.bt}\n  python=${l.features} ts=${l.ts}\n  kotlin=$kt ts=${f.ts}")
            }
            val parts = listOf(DonghuaMatcher.isCandidate(a, c), DonghuaMatcher.hasEvidence(f), DonghuaMatcher.ruleH(f))
            val decision = DonghuaMatcher.matches(a, c, index)
            assertEquals(decision, DonghuaMatcher.matches(c, a, index))
            if (decision != l.decision || parts != listOf(l.candidate, l.evidence, l.rule)) {
                decisions.add("${l.at} <> ${l.bt} [${l.label}]: python=${l.decision} kotlin=$decision " +
                    "(candidate/evidence/rule python=${listOf(l.candidate, l.evidence, l.rule)} kotlin=$parts)")
            }
        }
        println("labelled pairs: ${labelled.size}, decision mismatches: ${decisions.size}, feature mismatches: ${features.size}")
        assertTrue("${decisions.size} decision mismatches:\n" + decisions.joinToString("\n"), decisions.isEmpty())
        assertTrue("${features.size} feature mismatches:\n" + features.take(40).joinToString("\n"), features.isEmpty())
    }

    @Test
    fun precisionAndRecallOnGroundTruth() {
        val s = score { DonghuaMatcher.matches(prepared.getValue(it.a), prepared.getValue(it.b), index) }
        println("rule H (Kotlin, catalog name index): $s")
        assertEquals("false positives: ${s.fp}", emptyList<String>(), s.fp)
        assertEquals(1.0, s.precision, 0.0)
        assertTrue("recall ${s.recall}", s.recall >= 0.85)
    }

    @Test
    fun wholeCatalogEqualsPython() {
        val python = rows("accepted.tsv").mapTo(HashSet()) { (it[0]!! to it[1]!!) to (it[2]!! to it[3]!!) }
        val bySite = prepared.entries.groupBy { it.key.first }
        val kotlin = HashSet<Pair<Pair<String, String>, Pair<String, String>>>()
        for ((sa, sb) in PAIRS) {
            for (a in bySite[sa].orEmpty()) for (c in bySite[sb].orEmpty()) {
                if (DonghuaMatcher.matches(a.value, c.value, index)) kotlin.add(a.key to c.key)
            }
        }
        println("whole catalog: python accepts ${python.size} pairs, kotlin ${kotlin.size}")
        assertEquals("only python: ${python - kotlin}\nonly kotlin: ${kotlin - python}", python, kotlin)
    }

    /**
     * On the device only one title and a handful of candidates from the other site are known, so names are unique
     * when they appear in at most one of them. Candidates here: the other-site titles labelled against the same title.
     */
    @Test
    fun onDeviceNameApproximationKeepsPrecision() {
        val neighbours = labelled.groupBy { it.a to it.b.first }.mapValues { (_, ls) -> ls.map { it.b } }
        val handful = score { l ->
            val a = prepared.getValue(l.a)
            val idx = DonghuaMatcher.nameIndex(listOf(a) + neighbours.getValue(l.a to l.b.first).map(prepared::getValue))
            DonghuaMatcher.matches(a, prepared.getValue(l.b), idx)
        }
        val pairOnly = score { l ->
            val a = prepared.getValue(l.a)
            val c = prepared.getValue(l.b)
            DonghuaMatcher.matches(a, c, DonghuaMatcher.nameIndex(listOf(a, c)))
        }
        val noNames = score { l ->
            DonghuaMatcher.matches(prepared.getValue(l.a), prepared.getValue(l.b), DonghuaMatcher.nameIndex(emptyList()))
        }
        println("on-device names, title + labelled candidates: $handful FP=${handful.fp}")
        println("on-device names, the two titles only: $pairOnly FP=${pairOnly.fp}")
        println("names never unique (empty index): $noNames FP=${noNames.fp}")
        assertTrue("precision ${handful.precision}: ${handful.fp}", handful.precision >= 0.99)
    }

    @Test
    fun helpersEqualPython() {
        val unescape = mapOf(
            "Tom &amp; Jerry" to "Tom & Jerry", "&amp;amp;" to "&amp;", "&ampx" to "&x", "&lt;b&gt;" to "<b>",
            "&#39;s" to "'s", "&#x27;" to "'", "&#150;" to "–", "&#0;" to "�", "&#xD800;" to "�",
            "&#1114112;" to "�", "&notanentity;" to "¬anentity;", "&S" to "&S", "A&B" to "A&B",
            "&quot;Hi&quot;" to "\"Hi\"", "&nbsp;x" to " x", "&copy2024" to "©2024", "&rsquo;" to "’",
            "&hellip;" to "…", "&#1;" to "", "&#x1F600;" to "😀",
        )
        for ((input, expected) in unescape) assertEquals(input, expected, DonghuaMatcher.unescape(input))

        val dates = mapOf(
            "Sep 25, 2023" to "2023-09-25", "sep 5, 2023" to "2023-09-05", "September 25, 2023" to "2023-09-25",
            "Sep  5,   2023" to "2023-09-05", "Sep 31, 2023" to null, "Feb 29, 2024" to "2024-02-29",
            "Feb 29, 2023" to null, "Sept 25, 2023" to null, "2023" to null, "Sep 25 2023" to null,
            "Sep 25, 2023x" to null, "Sep 05, 2023" to "2023-09-05", " Sep 25, 2023 " to "2023-09-25",
            "MAY 1, 2020" to "2020-05-01", "Jun 00, 2020" to null,
        )
        for ((input, expected) in dates) {
            assertEquals(input, expected, DonghuaMatcher.prepare(Info("anichin", "X", releaseDate = input)).date)
        }

        assertEquals(25, DonghuaMatcher.episodeNumber("13-25"))
        assertEquals(172, DonghuaMatcher.episodeNumber("172 (4K)"))
        assertEquals(2, DonghuaMatcher.episodeNumber("Part 2"))
        assertEquals(14, DonghuaMatcher.episodeNumber("12 - 14 END"))
        assertNull(DonghuaMatcher.episodeNumber("Episode"))
        assertNull(DonghuaMatcher.episodeNumber(null))

        assertEquals("Wang Lin is a boy.",
            DonghuaMatcher.cleanSynopsis("Renegade Immortal: Wang Lin is a boy.", "Renegade Immortal"))
        assertEquals("Story here", DonghuaMatcher.cleanSynopsis("[Sub Indo] Story here ", "X"))
        assertEquals("tag] rest", DonghuaMatcher.cleanSynopsis("X - [tag] rest", "X"))
        assertEquals("", DonghuaMatcher.cleanSynopsis(null, "X"))
        assertEquals("Text", DonghuaMatcher.cleanSynopsis("Text", null))
    }

    /** DonghuaWorld season page "74 [205] (4K)" numbers episodes per season with the overall number in brackets. */
    @Test
    fun bracketedOverallNumberJoinsSeasonPageToAnichin() {
        assertEquals(205, DonghuaMatcher.overallEpisodeNumber("74 [205] (4K)"))
        assertEquals(32, DonghuaMatcher.overallEpisodeNumber("15-16 [31-32] (4K)"))
        assertEquals(46, DonghuaMatcher.overallEpisodeNumber("46 (4K) [END]"))
        assertEquals(74, DonghuaMatcher.episodeNumber("74 [205] (4K)"))

        val labels = listOf("1 [125] (4K)", "2 [126] (4K)", "3 [127] (4K)") + (4..45).map { "$it (4K)" } +
            listOf("46 (4K) [END]") + (47..58).map { "$it [${it + 130}] (4K)" } + listOf("58 [189] (4K)") +
            (59..74).map { "$it [${it + 131}] (4K)" }
        val labelled = labels.mapNotNull(DonghuaMatcher::episodeNumber)
        val overall = labels.mapNotNull(DonghuaMatcher::overallEpisodeNumber)
        val anichin = Info(
            site = "anichin",
            title = "A Record of A Mortal’s Journey to Immortality",
            alt = "凡人修仙传",
            synopsis = "Bocah biasa Han Li terlahir dalam kemiskinan.",
            type = "Donghua",
            releaseDate = "Jul 25, 2020",
            latestEpisode = 205,
            firstEpisode = 1,
        )
        val donghuaWorld = Info(
            site = "donghuaworld",
            title = "A Record Of Mortal’s Journey To Immortality Season 5",
            alt = "A Record Of Mortal’s Journey To Immortality Season 5, 凡人修仙传 第第五季, " +
                "Fanren Xiu Xian Chuan 5th Season , A Mortal's Journey to Immortality Season 4",
            synopsis = "Young Han Li, born an ordinary mortal, embarks on a quest for greatness.",
            type = "Donghua",
            releaseDate = "Nov 25, 2023",
            latestEpisode = labelled.maxOrNull(),
            firstEpisode = labelled.minOrNull(),
            overallLatestEpisode = overall.maxOrNull(),
            overallFirstEpisode = overall.minOrNull(),
        )
        assertTrue(DonghuaMatcher.matches(DonghuaMatcher.prepare(anichin), DonghuaMatcher.prepare(donghuaWorld),
            DonghuaMatcher.nameIndex(emptyList())))
        assertEquals((205 to 1) to (205 to 4), DonghuaMatcher.episodeSpan(anichin, donghuaWorld))

        // Lord of the Mysteries: 1..13, then "1 [14]".."3 [16]"; the labelled reading stays closest to Anichin's 13.
        val lord = Info("donghuaworld", "X", latestEpisode = 13, firstEpisode = 1, overallLatestEpisode = 16, overallFirstEpisode = 1)
        assertEquals((13 to 1) to (13 to 1), DonghuaMatcher.episodeSpan(Info("anichin", "X", latestEpisode = 13, firstEpisode = 1), lord))
    }
}
