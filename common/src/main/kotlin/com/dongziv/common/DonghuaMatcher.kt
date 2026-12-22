package com.dongziv.common

/**
 * Port of "rule H" from tools/matcher (normalize.py, features.py, rules.py): decides whether two titles on
 * different sites (Anichin, DonghuaFast, DonghuaWorld) are the same show. Precision 1.000, recall 0.875 on
 * tools/matcher/testdata/ground_truth.json; the unit test checks every decision against the Python.
 *
 * Use: build an [Info] per title the way parse.py builds a record (synopsis through [cleanSynopsis], episode
 * numbers through [episodeNumber]), [prepare] each one, build a [NameIndex] with [nameIndex], then call [matches].
 *
 * Character names count as evidence only when unique within each site's catalog. On the device, with one title and
 * a handful of candidates from the other site, pass exactly those to [nameIndex]: a name then counts as unique when
 * it appears in at most one candidate (the unit test measures this approximation on the ground truth).
 *
 * Regexes avoid `\b \w \d \s` and embedded flags, whose meaning differs between Python, the JVM and Android's ICU:
 * Python's Unicode classes are spelled out below.
 */
object DonghuaMatcher {
    data class Info(
        /** "anichin", "donghuafast" or "donghuaworld". */
        val site: String,
        val title: String,
        /** span.alter text (may hold Chinese and comma-separated titles). */
        val alt: String? = null,
        /** Synopsis already passed through [cleanSynopsis] (DonghuaFast: the text before "\n\nNonton "). */
        val synopsis: String? = null,
        /** The site's type label, e.g. "Donghua", "Movie", "Special". */
        val type: String? = null,
        /** As shown on the site, e.g. "Sep 25, 2023" or "2023"; DonghuaFast has none. */
        val releaseDate: String? = null,
        /** Highest and lowest episode number of the episode list. */
        val latestEpisode: Int? = null,
        val firstEpisode: Int? = null,
        /** The same by [overallEpisodeNumber], only for a list with bracketed overall numbers ("74 [205] (4K)"). */
        val overallLatestEpisode: Int? = null,
        val overallFirstEpisode: Int? = null,
    )

    class Prepared internal constructor(
        val info: Info,
        internal val year: Int?,
        internal val date: String?,
        internal val kind: String,
        internal val seasons: Set<Int>,
        internal val sequelOnly: Boolean,
        internal val isFinal: Boolean,
        internal val motion: Boolean,
        internal val variants: List<List<String>>,
        internal val squashed: Set<String>,
        internal val initials: Set<String>,
        internal val acronyms: Set<String>,
        internal val cjk: Set<String>,
        internal val cjkBase: Set<String>,
        internal val names: Set<String>,
        internal val heads: Set<String>,
        internal val tails: Set<String>,
    ) {
        internal val site get() = info.site
        internal val full: Set<String> = variants.mapTo(HashSet()) { it.joinToString(" ") }

        /** The index keys of features.candidates(): a pair is a candidate when it shares one. */
        internal val keys: Set<String> = buildSet {
            for (v in variants) for (w in v) if (w.length >= 3) add("w:$w")
            for (c in cjkBase) add("c:" + c.take(2))
            for (q in squashed) add("q:$q")
            for (n in names) add("n:$n")
            if (!date.isNullOrEmpty()) add("d:$date")
        }
    }

    /** How many titles of each site name each character. */
    class NameIndex internal constructor(private val counts: Map<String, Map<String, Int>>) {
        internal fun count(site: String, name: String): Int = counts[site]?.get(name) ?: 0
    }

    fun nameIndex(all: Collection<Prepared>): NameIndex {
        val counts = HashMap<String, HashMap<String, Int>>()
        for (p in all) {
            val site = counts.getOrPut(p.site) { HashMap() }
            for (n in p.names) site[n] = (site[n] ?: 0) + 1
        }
        return NameIndex(counts)
    }

    /** True when [a] and [b] (titles of two different sites) are the same show. */
    fun matches(a: Prepared, b: Prepared, names: NameIndex): Boolean {
        val (x, y) = oriented(a, b) ?: return false
        if (!isCandidate(x, y)) return false
        val f = features(x, y, names)
        return hasEvidence(f) && ruleH(f)
    }

    fun prepare(info: Info): Prepared {
        val title = pyStrip(unescape(info.title))
        val alt = info.alt
        val strings = titleStrings(title, alt)
        val cjk = cjkList(alt, title)
        val cjkClean = cjk.filterNotTo(LinkedHashSet()) { MOTION.containsMatchIn(it) }
        val kind = kind(title, info.type, alt)
        val named = seasonsFromTitle(title).ifEmpty { cjkSeasons(cjk) }
        val variants = variants(strings)
        return Prepared(
            info = info,
            year = yearOf(info.releaseDate),
            date = releaseDate(info.releaseDate),
            kind = kind,
            seasons = if (kind == FILM) emptySet() else named.ifEmpty { sequelNumber(title) },
            sequelOnly = named.isEmpty(),
            isFinal = "final season" in title.lowercase(),
            motion = MOTION.containsMatchIn((alt ?: "") + title),
            variants = variants,
            squashed = strings.map { NON_ALNUM.replace(unescape(it).lowercase(), "") }.filterTo(HashSet()) { it.length >= 4 },
            initials = initials(strings),
            acronyms = acronyms(title),
            cjk = cjkClean,
            cjkBase = cjkClean.map(::cjkBase).filterTo(HashSet()) { it.length >= 2 },
            names = names(info.synopsis),
            heads = heads(strings),
            tails = tails(strings),
        )
    }

    /** normalize.clean_synopsis: drops a leading copy of the title and a leading "[...]". */
    fun cleanSynopsis(synopsis: String?, title: String?): String {
        var s = synopsis ?: ""
        val t = pyStrip(title ?: "")
        if (t.isNotEmpty() && s.startsWith(t)) s = s.substring(t.length).trimStart { it in " :-–[]" }
        return pyStrip(LEADING_TAG.replaceFirst(s, ""))
    }

    /** normalize.episode_number: "13-25" -> 25, "172 (4K)" -> 172, "Part 2" -> 2. */
    fun episodeNumber(label: String?): Int? {
        val m = EPISODE.find(label ?: "") ?: return null
        return pyInt((m.groups[2] ?: m.groups[1]!!).value)
    }

    /** normalize.overall_episode_number: "74 [205] (4K)" -> 205, "15-16 [31-32]" -> 32, else [episodeNumber]. */
    fun overallEpisodeNumber(label: String?): Int? {
        val m = BRACKETED.find(label ?: "") ?: return episodeNumber(label)
        return pyInt((m.groups[2] ?: m.groups[1]!!).value)
    }

    /** features.readings: (latest, first) as labelled and, when the list has bracketed numbers, by those. */
    private fun readings(info: Info): List<Pair<Int?, Int?>> = listOfNotNull(
        info.latestEpisode to info.firstEpisode,
        info.overallLatestEpisode?.let { it to info.overallFirstEpisode },
    )

    /**
     * features.episode_span: each side's (latest, first) in the numbering whose latest is closest to the other side's;
     * the labelled numbering wins ties.
     */
    fun episodeSpan(a: Info, b: Info): Pair<Pair<Int?, Int?>, Pair<Int?, Int?>> {
        val pairs = readings(a).flatMap { ra -> readings(b).map { rb -> ra to rb } }
        return pairs.minBy { (ra, rb) ->
            val la = ra.first
            val lb = rb.first
            if (la != null && lb != null) kotlin.math.abs(la - lb).toDouble() else Double.POSITIVE_INFINITY
        }
    }

    // ---- pair features (features.py) and rule H (rules.py)

    internal data class Features(
        val cjk: String?, val ts: Double, val acr: Boolean, val nm: Int, val nmu: Int, val kind: Boolean,
        val film: Boolean, val seas: String, val ydiff: Int?, val date: Boolean, val la: Int?, val lb: Int?,
        val latEq: Boolean, val latClose: Boolean, val motion: Boolean, val head: Boolean, val tail: Boolean,
        val seqA: Boolean, val seqB: Boolean, val firstA: Int?, val firstB: Int?,
        val seasonsA: List<Int>, val seasonsB: List<Int>,
    )

    /** Sides in the orientation of features.PAIRS (the a side first), or null for an unsupported pair. */
    internal fun oriented(a: Prepared, b: Prepared): Pair<Prepared, Prepared>? {
        val ra = SITE_ORDER.indexOf(a.site)
        val rb = SITE_ORDER.indexOf(b.site)
        return when {
            ra < 0 || rb < 0 || ra == rb -> null
            ra < rb -> a to b
            else -> b to a
        }
    }

    internal fun isCandidate(a: Prepared, b: Prepared): Boolean =
        a.acronyms.isNotEmpty() || b.acronyms.isNotEmpty() || a.keys.any { it in b.keys }

    internal fun features(a: Prepared, b: Prepared, idx: NameIndex): Features {
        val shared = a.names intersect b.names
        val (spanA, spanB) = episodeSpan(a.info, b.info)
        val la = spanA.first
        val lb = spanB.first
        val ya = a.year
        val yb = b.year
        return Features(
            cjk = cjkRelation(a, b),
            ts = if (a.squashed.any { it in b.squashed }) 1.0 else titleSimilarity(a.variants, b.variants),
            acr = a.acronyms.any { it in b.initials } || b.acronyms.any { it in a.initials },
            nm = shared.size,
            nmu = shared.count { idx.count(a.site, it) == 1 && idx.count(b.site, it) == 1 },
            kind = a.kind == b.kind,
            film = a.kind == FILM && b.kind == FILM,
            seas = seasonRelation(a, b),
            ydiff = if (ya != null && yb != null) kotlin.math.abs(ya - yb) else null,
            date = !a.date.isNullOrEmpty() && a.date == b.date,
            la = la, lb = lb,
            latEq = truthy(la) && la == lb,
            latClose = truthy(la) && truthy(lb) && kotlin.math.abs(la!! - lb!!) <= 2,
            motion = a.motion != b.motion,
            head = a.heads.any { it in b.full || it in b.heads } || b.heads.any { it in a.full },
            tail = a.tails.any { it in b.full } || b.tails.any { it in a.full } || a.tails.any { it in b.tails },
            seqA = a.sequelOnly && a.seasons.isNotEmpty(),
            seqB = b.sequelOnly && b.seasons.isNotEmpty(),
            firstA = spanA.second, firstB = spanB.second,
            seasonsA = a.seasons.sorted(), seasonsB = b.seasons.sorted(),
        )
    }

    internal fun hasEvidence(f: Features): Boolean =
        f.cjk != null || f.ts >= 0.34 || f.acr || f.nm > 0 || (f.date && f.latClose)

    internal fun ruleH(f: Features): Boolean {
        val cjkEq = f.cjk == "eq"
        val cjkNear = f.cjk == "base" || f.cjk == "contain"
        val title = f.ts >= 0.9
        val titleMid = f.ts >= 0.6
        val date = f.date
        val head = f.head || f.tail
        val acr = f.acr
        val name = f.nmu >= 1
        val names2 = f.nmu >= 2
        val year0 = f.ydiff == 0
        val agree = episodesAgree(f)
        val seasEq = f.seas == "eq"

        if (!f.kind || f.motion || f.seas == "conflict") return false
        if ((f.seas == "one" || f.seas == "one1") && !(continuous(f) && (title || cjkEq || head || acr))) return false
        if (f.ydiff != null && f.ydiff >= 2 && !(agree || (cjkEq && title) || (title && names2))) return false
        if (episodesContradict(f) && !(cjkEq && (year0 || date))) return false

        if (cjkEq && (titleMid || cjkNear || agree || name || year0 || date)) return true
        if (title && (episodesClose(f) || name || year0 || date || cjkEq || cjkNear || seasEq || f.film)) return true
        if ((head || acr) && (agree || date) && (name || year0 || date || titleMid || seasEq || cjkNear)) return true
        if ((head || acr) && f.film && name) return true
        if (date && (name || cjkNear || titleMid)) return true
        if (date && f.latEq && (minOf(f.la!!, f.lb!!) >= 20 || seasEq)) return true
        if (cjkNear && agree && (year0 || name)) return true
        return name && agree
    }

    private fun truthy(n: Int?) = n != null && n != 0

    private fun episodesAgree(f: Features): Boolean {
        val la = f.la ?: 0
        val lb = f.lb ?: 0
        return la != 0 && lb != 0 && la >= 5 && lb >= 5 && kotlin.math.abs(la - lb) <= 2
    }

    private fun episodesClose(f: Features): Boolean {
        val la = f.la ?: 0
        val lb = f.lb ?: 0
        return la != 0 && lb != 0 && kotlin.math.abs(la - lb) <= maxOf(3.0, 0.25 * maxOf(la, lb))
    }

    private fun episodesContradict(f: Features): Boolean {
        val la = f.la ?: 0
        val lb = f.lb ?: 0
        return la != 0 && lb != 0 && minOf(la, lb) >= 10 && maxOf(la, lb).toDouble() / minOf(la, lb) >= 2.5
    }

    /** The side that names a season numbers its episodes cumulatively, so it continues the other side. */
    private fun continuous(f: Features): Boolean {
        val first: Int?
        val last: Int?
        val other: Int?
        val sequel: Boolean
        when {
            f.seasonsA.isNotEmpty() && f.seasonsB.isEmpty() -> { first = f.firstA; last = f.la; other = f.lb; sequel = f.seqA }
            f.seasonsB.isNotEmpty() && f.seasonsA.isEmpty() -> { first = f.firstB; last = f.lb; other = f.la; sequel = f.seqB }
            else -> return false
        }
        if (sequel) return false
        if (!truthy(first) || first!! <= 1 || !truthy(last) || !truthy(other)) return false
        return kotlin.math.abs(last!! - other!!) <= 2 || last <= other
    }

    private fun seasonRelation(a: Prepared, b: Prepared): String {
        val sa = a.seasons
        val sb = b.seasons
        return when {
            a.isFinal && b.isFinal -> "eq"
            sa.isNotEmpty() && sb.isNotEmpty() -> if (sa.any { it in sb }) "eq" else "conflict"
            sa.isNotEmpty() || sb.isNotEmpty() -> if (sa.ifEmpty { sb } == setOf(1)) "one1" else "one"
            else -> "none"
        }
    }

    private fun cjkRelation(a: Prepared, b: Prepared): String? {
        if (a.cjk.any { it in b.cjk }) return "eq"
        if (a.cjkBase.any { it in b.cjkBase }) return "base"
        for (p in a.cjkBase) for (q in b.cjkBase) {
            if (minOf(p.length, q.length) >= 2 && (p in q || q in p)) return "contain"
        }
        return null
    }

    private fun titleSimilarity(va: List<List<String>>, vb: List<List<String>>): Double {
        var best = 0.0
        for (x in va) for (y in vb) {
            if (x == y || x.joinToString("") == y.joinToString("")) return 1.0
            val sx = x.toSet()
            val sy = y.toSet()
            val j = sx.count { it in sy }.toDouble() / (sx + sy).size
            best = maxOf(best, j)
            if (j >= 0.3) {
                val r = sequenceRatio(x.joinToString(" "), y.joinToString(" "))
                if (r >= 0.85) best = maxOf(best, r)
            }
        }
        return best
    }

    /** difflib.SequenceMatcher(None, a, b).ratio(), autojunk included. */
    internal fun sequenceRatio(a: String, b: String): Double {
        val total = a.length + b.length
        if (total == 0) return 1.0
        val b2j = HashMap<Char, MutableList<Int>>()
        for ((j, c) in b.withIndex()) b2j.getOrPut(c) { ArrayList() }.add(j)
        if (b.length >= 200) {
            val ntest = b.length / 100 + 1
            b2j.entries.removeAll { it.value.size > ntest }
        }

        fun longest(alo: Int, ahi: Int, blo: Int, bhi: Int): Triple<Int, Int, Int> {
            var bi = alo
            var bj = blo
            var size = 0
            var j2len = HashMap<Int, Int>()
            for (i in alo..<ahi) {
                val next = HashMap<Int, Int>()
                for (j in b2j[a[i]] ?: emptyList()) {
                    if (j < blo) continue
                    if (j >= bhi) break
                    val k = (j2len[j - 1] ?: 0) + 1
                    next[j] = k
                    if (k > size) { bi = i - k + 1; bj = j - k + 1; size = k }
                }
                j2len = next
            }
            while (bi > alo && bj > blo && a[bi - 1] == b[bj - 1]) { bi--; bj--; size++ }
            while (bi + size < ahi && bj + size < bhi && a[bi + size] == b[bj + size]) size++
            return Triple(bi, bj, size)
        }

        var matched = 0
        val queue = ArrayDeque<IntArray>()
        queue.addLast(intArrayOf(0, a.length, 0, b.length))
        while (queue.isNotEmpty()) {
            val (alo, ahi, blo, bhi) = queue.removeLast()
            val (i, j, k) = longest(alo, ahi, blo, bhi)
            if (k == 0) continue
            matched += k
            if (alo < i && blo < j) queue.addLast(intArrayOf(alo, i, blo, j))
            if (i + k < ahi && j + k < bhi) queue.addLast(intArrayOf(i + k, ahi, j + k, bhi))
        }
        return 2.0 * matched / total
    }

    // ---- normalize.py

    private const val FILM = "film"
    private val SITE_ORDER = listOf("donghuafast", "donghuaworld", "anichin")

    /** Python's Unicode \s, \w and \d, which differ from the JVM's ASCII and ICU's classes. */
    private const val SP = """\t\n\u000B\f\r\u001C-\u001F \u0085\u00A0\u1680\u2000-\u200A\u2028\u2029\u202F\u205F\u3000"""
    private const val S = "[$SP]"
    private const val W = """[\p{L}\p{N}_]"""
    private const val D = """\p{Nd}"""
    private const val WB = "(?<!$W)"
    private const val WE = "(?!$W)"
    private const val HAN = """\u3400-\u9fff\uf900-\ufaff"""

    private val PY_SPACE: Set<Char> = buildSet {
        addAll("\t\n\u000B\u000C\r\u001C\u001D\u001E\u001F \u0085\u00A0\u1680\u2028\u2029\u202F\u205F\u3000".toList())
        for (c in '\u2000'..'\u200A') add(c)
    }

    private fun pyStrip(s: String) = s.trim { it in PY_SPACE }
    private fun pySplit(s: String) = s.split(*PY_SPACE.toCharArray()).filter { it.isNotEmpty() }

    /** int() of a digit run; a run too long for an Int (never seen in titles) becomes Int.MAX_VALUE. */
    private fun pyInt(s: String) = s.toIntOrNull() ?: Int.MAX_VALUE

    private val CJK = Regex("[$HAN]+(?:[$SP·：:！!，,、\\-–—0-9IVXⅠ-Ⅻ]*[$HAN]+)*[ⅠⅡⅢⅣⅤⅥⅦⅧⅨⅩ]*")
    private val CJK_PUNCT = Regex("[$SP·：:！!，,、\\-–—]")
    private val CJK_BASE = Regex(
        "第[0-9一二三四五六七八九十]+[季部章]|年番|动态漫画?|动画|剧场版|特别篇|电影|番外|之?[0-9]+$" +
            "|[ⅠⅡⅢⅣⅤⅥⅦⅧⅨⅩIVX]+$|3D|在线播放"
    )
    private val CJK_SEASON = Regex("第([0-9一二三四五六七八九十]+)[季部]")
    private val CJK_ROMAN_END = Regex("([ⅡⅢⅣⅤⅥⅦⅧⅨⅩ])$")
    private val CN = mapOf(
        "一" to 1, "二" to 2, "三" to 3, "四" to 4, "五" to 5, "六" to 6, "七" to 7, "八" to 8, "九" to 9, "十" to 10,
        "Ⅱ" to 2, "Ⅲ" to 3, "Ⅳ" to 4, "Ⅴ" to 5, "Ⅵ" to 6, "Ⅶ" to 7, "Ⅷ" to 8, "Ⅸ" to 9, "Ⅹ" to 10,
    )
    private val MOTION = Regex("动态漫|motion comic|dongtai man", RegexOption.IGNORE_CASE)

    private fun cjkList(vararg texts: String?): List<String> {
        val out = LinkedHashSet<String>()
        for (s in texts) for (m in CJK.findAll(s ?: "")) {
            val c = CJK_PUNCT.replace(m.value, "")
            if (c.length >= 2) out.add(c)
        }
        return out.toList()
    }

    private fun cjkBase(c: String) = CJK_BASE.replace(c, "")

    private fun cjkSeasons(cjk: List<String>): Set<Int> {
        val s = HashSet<Int>()
        for (c in cjk) {
            for (m in CJK_SEASON.findAll(c)) {
                val g = m.groupValues[1]
                s.add(if (g.all { it in '0'..'9' }) pyInt(g) else CN[g] ?: 0)
            }
            CJK_ROMAN_END.find(c)?.let { s.add(CN.getValue(it.groupValues[1])) }
        }
        s.remove(0)
        return s
    }

    private val ROM = mapOf("i" to 1, "ii" to 2, "iii" to 3, "iv" to 4, "v" to 5, "vi" to 6, "vii" to 7, "viii" to 8,
        "ix" to 9, "x" to 10)
    private val WORDS = mapOf("first" to 1, "second" to 2, "third" to 3, "fourth" to 4, "fifth" to 5, "sixth" to 6,
        "seventh" to 7, "eighth" to 8, "ninth" to 9, "tenth" to 10, "kedua" to 2, "ketiga" to 3, "keempat" to 4,
        "kelima" to 5)
    private val SEASON_RANGE = Regex("${WB}season$S*($D+)(?:$S*(?:-|&|and|,)$S*($D+))?")
    private val S_RANGE = Regex("${WB}s($D{1,2})(?:$S*(?:-|&|and)$S*($D{1,2}))?$WE")
    private val ORDINAL_SEASON = Regex("$WB($D+)(?:st|nd|rd|th)$S+season")
    private val WORD_SEASON =
        Regex("$WB(first|second|third|fourth|fifth|sixth|seventh|eighth|ninth|tenth)$S+season")
    private val MUSIM = Regex("${WB}musim$S+($D+|kedua|ketiga|keempat|kelima)")
    private val PARENS_LAZY = Regex("""\([^\n]*?\)|\[[^\n]*?\]""")
    private val ROMAN_END = Regex("$WB(ii|iii|iv|vi|vii|viii|ix)$S*$")
    private val PART = Regex("$WB(?:nianfan|part)$S*($D+)$WE")

    private fun MutableSet<Int>.addRange(m: MatchResult) {
        val a = pyInt(m.groupValues[1])
        val b = m.groups[2]?.let { pyInt(it.value) } ?: a
        for (i in a..minOf(b, a + 1_000_000)) add(i)
    }

    private fun seasonsFromTitle(title: String?): Set<Int> {
        val t = unescape(title ?: "").lowercase()
        val s = HashSet<Int>()
        SEASON_RANGE.findAll(t).forEach { s.addRange(it) }
        S_RANGE.findAll(t).forEach { s.addRange(it) }
        ORDINAL_SEASON.findAll(t).forEach { s.add(pyInt(it.groupValues[1])) }
        WORD_SEASON.findAll(t).forEach { s.add(WORDS.getValue(it.groupValues[1])) }
        MUSIM.findAll(t).forEach { m -> m.groupValues[1].let { s.add(WORDS[it] ?: pyInt(it)) } }
        ROMAN_END.find(pyStrip(PARENS_LAZY.replace(t, "")))?.let { s.add(ROM.getValue(it.groupValues[1])) }
        PART.find(t)?.let { s.add(pyInt(it.groupValues[1])) }
        return s
    }

    private val BRACKETS = Regex("""[(\[][^)\]]*[)\]]""")
    private val BRACKET_GROUP = Regex("""[(\[]([^)\]]+)[)\]]""")
    private val SEQ = Regex("(?<=$S)($D{1,2})(?=$S|$|[:：–-])")
    private val STARTS_WITH_DIGIT = Regex("^$D")
    private val ROMAN_SEQ = Regex("$WB(II|III|IV|V|VI|VII)$WE")
    private val ROMAN = mapOf("ii" to 2, "iii" to 3, "iv" to 4, "v" to 5, "vi" to 6, "vii" to 7)

    /** A bare sequel number ("Soul Land 2") or Roman numeral, used only when no season is named. */
    private fun sequelNumber(title: String): Set<Int> {
        val t = pyStrip(BRACKETS.replace(unescape(title), ""))
        val m = SEQ.find(t)
        if (m != null && !STARTS_WITH_DIGIT.containsMatchIn(t)) return setOf(pyInt(m.groupValues[1]))
        return ROMAN_SEQ.find(t)?.let { setOf(ROMAN.getValue(it.groupValues[1].lowercase())) } ?: emptySet()
    }

    private val YEAR = Regex("(19|20)$D$D")

    private fun yearOf(s: String?): Int? = YEAR.find(s ?: "")?.let { pyInt(it.value) }

    private val MONTHS_ABBR = listOf("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec")
    private val MONTHS_FULL = listOf("january", "february", "march", "april", "may", "june", "july", "august",
        "september", "october", "november", "december")

    /** datetime.strptime(s, "%b %d, %Y") (then "%B %d, %Y"): its regex, a full match, a valid calendar date. */
    private val DATE_FORMATS = listOf(MONTHS_ABBR, MONTHS_FULL).map { months ->
        months to Regex(
            "^(${months.joinToString("|")})$S+(3[01]|[12]$D|0[1-9]|[1-9]| [1-9]),$S+($D$D$D$D)",
            RegexOption.IGNORE_CASE,
        )
    }

    private fun releaseDate(raw: String?): String? {
        val s = pyStrip(raw ?: "")
        for ((months, regex) in DATE_FORMATS) {
            val m = regex.find(s) ?: continue
            if (m.range.last + 1 != s.length) continue
            val month = months.indexOf(m.groupValues[1].lowercase()) + 1
            val day = pyInt(m.groupValues[2].trim())
            val year = pyInt(m.groupValues[3])
            if (month < 1 || year < 1 || day > daysIn(month, year)) continue
            return year.toString().padStart(4, '0') + "-" + month.toString().padStart(2, '0') + "-" +
                day.toString().padStart(2, '0')
        }
        return null
    }

    private fun daysIn(month: Int, year: Int) = when (month) {
        2 -> if (year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)) 29 else 28
        4, 6, 9, 11 -> 30
        else -> 31
    }

    private val FILM_WORD = Regex("${WB}movie$WE|${WB}film$WE|剧场版")
    private val SPECIAL_WORD = Regex("${WB}special$WE|${WB}spesial$WE|${WB}ova$WE")

    private fun kind(title: String, type: String?, alt: String?): String {
        val t = "$title ".lowercase()
        val ty = (type ?: "").lowercase()
        if (FILM_WORD.containsMatchIn(t + (alt ?: "")) || ty == "movie") return FILM
        if (SPECIAL_WORD.containsMatchIn(t) || ty == "special" || ty == "ova") return FILM
        return "series"
    }

    private val EPISODE = Regex("($D+)(?:$S*-$S*($D+))?")
    private val BRACKETED = Regex("""\[$S*($D+)(?:$S*-$S*($D+))?$S*]""")
    private val LEADING_TAG = Regex("^\\[[^\\]]*\\]$S*")

    // ---- character names (pinyin "Surname Given") found in a synopsis

    private val SYLLABLES = """a ai an ang ao ba bai ban bang bao bei ben beng bi bian biao bie bin bing bo bu ca cai can
cang cao ce cen ceng cha chai chan chang chao che chen cheng chi chong chou chu chua chuai chuan chuang chui chun chuo ci
cong cou cu cuan cui cun cuo da dai dan dang dao de dei den deng di dian diao die ding diu dong dou du duan dui dun duo e
ei en eng er fa fan fang fei fen feng fo fou fu ga gai gan gang gao ge gei gen geng gong gou gu gua guai guan guang gui gun
guo ha hai han hang hao he hei hen heng hong hou hu hua huai huan huang hui hun huo ji jia jian jiang jiao jie jin jing
jiong jiu ju juan jue jun ka kai kan kang kao ke ken keng kong kou ku kua kuai kuan kuang kui kun kuo la lai lan lang lao le
lei leng li lia lian liang liao lie lin ling liu long lou lu luan lue lun luo lv ma mai man mang mao me mei men meng mi mian
miao mie min ming miu mo mou mu na nai nan nang nao ne nei nen neng ni nian niang niao nie nin ning niu nong nou nu nuan nue
nuo nv o ou pa pai pan pang pao pei pen peng pi pian piao pie pin ping po pou pu qi qia qian qiang qiao qie qin qing qiong
qiu qu quan que qun ran rang rao re ren reng ri rong rou ru ruan rui run ruo sa sai san sang sao se sen seng sha shai shan
shang shao she shei shen sheng shi shou shu shua shuai shuan shuang shui shun shuo si song sou su suan sui sun suo ta tai
tan tang tao te teng ti tian tiao tie ting tong tou tu tuan tui tun tuo wa wai wan wang wei wen weng wo wu xi xia xian
xiang xiao xie xin xing xiong xiu xu xuan xue xun ya yan yang yao ye yi yin ying yo yong you yu yuan yue yun za zai zan
zang zao ze zei zen zeng zha zhai zhan zhang zhao zhe zhei zhen zheng zhi zhong zhou zhu zhua zhuai zhuan zhuang zhui zhun
zhuo zi zong zou zu zuan zui zun zuo""".let(::pySplit).toSet()
    private val SURNAMES = """wang li zhang liu chen yang huang zhao wu zhou xu sun ma zhu hu guo he lin luo gao zheng liang
xie song tang han feng deng cao peng zeng xiao tian dong pan yuan cai jiang yu du ye cheng wei su lu ding ren shen yao cui
zhong tan fan jin shi liao jia xia fu fang zou xiong bai meng qin qiu hou yin xue yan duan lei long tao mao hao gu gong shao
wan qian dai mo kong xiang chang ling mu ji chu bu ning yun lan hua qing ning jun nie kang huo ouyang nangong shangguan situ
murong dongfang zhuge huangfu ximen linghu yuwen beiming duanmu zhangsun gongsun xuanyuan tuoba baili""".let(::pySplit).toSet()

    /** Valid pinyin strings that are ordinary English/Indonesian words. */
    private val COMMON = """he she a an in on long man can ran die ten men hen sun fan run gun king me we be no so go do to
hi den pan lie tie ban bin win tin pin sin chin shin dan ye yang di ke dia ada ini itu bagi lagi pula namun juga saat agar
oleh untuk dengan tetapi bahwa sang dari pada kota benua dunia jiwa naga raja bela dua tiga kuno diri awan racun mutiara
tuan nona ibu ayah kakak adik guru murid sekte klan istana kaisar dewa iblis tanah langit hutan gunung lembah sungai laut
pulau desa kerajaan kekaisaran surga neraka bumi bulan bintang matahari pedang tombak darah tulang api air angin petir es
salju emas perak besi batu giok mutiara naga harimau phoenix singa serigala rubah ular kura burung mulia agung
suci""".let(::pySplit).toSet()

    /** [word] splits into one to three pinyin syllables. */
    private fun isPinyin(word: String): Boolean {
        val w = word.lowercase()
        fun rec(i: Int, k: Int): Boolean {
            if (i == w.length) return k >= 1
            if (k == 3) return false
            return (minOf(6, w.length - i) downTo 1).any { size ->
                w.substring(i, i + size) in SYLLABLES && rec(i + size, k + 1)
            }
        }
        return rec(0, 0)
    }

    private val NAME_RUN = Regex("$WB[A-Z][a-z]+(?:[ -][A-Z][a-z]+){1,2}$WE")

    private fun names(text: String?): Set<String> {
        val out = HashSet<String>()
        if (text.isNullOrEmpty()) return out
        for (m in NAME_RUN.findAll(text)) {
            val ws = m.value.split(' ', '-')
            for (i in 0..<ws.size - 1) {
                val s = ws[i].lowercase()
                val g = ws[i + 1].lowercase()
                if (s in SURNAMES && isPinyin(g) && g !in COMMON && !(s in COMMON && g in COMMON)) {
                    var nm = "$s $g"
                    if (i + 2 < ws.size && isPinyin(ws[i + 2]) && ws[i + 2].lowercase() !in COMMON &&
                        g.length <= 4 && ws[i + 2].length <= 4
                    ) nm += " " + ws[i + 2].lowercase()
                    out.add(nm)
                    break
                }
            }
        }
        return out
    }

    // ---- English/Indonesian title tokens

    private val STOP = setOf("the", "of", "a", "an", "and", "to", "in", "on", "for", "is", "subtitle", "indonesia", "sub",
        "indo", "donghua", "svip", "vip", "special", "spesial", "final", "3d", "2d", "ai", "season", "s", "part", "multi",
        "subtitles", "4k", "di", "dan", "ke", "yang", "eng", "english", "anime", "animation", "chibi", "movie", "film")
    private val NUM = mapOf("one" to "1", "two" to "2", "three" to "3", "four" to "4", "five" to "5")
    private val HAN_RUN = Regex("[\\u3400-\\u9fff]+")
    private val POSSESSIVE = Regex("'s$WE")
    private val THOUSANDS = Regex("($D)[.,]($D{3})$WE")
    private val HUNDRED_THOUSAND = Regex("$WB(?:one )?hundred thousand$WE")
    private val TEN_THOUSAND = Regex("${WB}ten thousand$WE")
    private val SEASON_WORDS = Regex(
        "${WB}season$S*$D+(?:$S*(?:-|and|&)$S*$D+)?|${WB}s$D{1,2}$WE|$WB$D+(?:st|nd|rd|th) season$WE|${WB}musim $W+"
    )
    private val ROMAN_TAIL = Regex("$WB(?:ii|iii|iv|vi|vii)$WE$S*$")
    private val NON_ALNUM_RUN = Regex("[^a-z0-9]+")
    private val NON_ALNUM = Regex("[^a-z0-9]")

    private fun toks(text: String?): List<String> {
        var t = unescape(text ?: "").lowercase().replace('’', '\'').replace('‘', '\'')
        t = HAN_RUN.replace(t, "")
        t = POSSESSIVE.replace(t, "").replace("'", "")
        t = THOUSANDS.replace(t, "\$1\$2")
        t = HUNDRED_THOUSAND.replace(t, "100000")
        t = TEN_THOUSAND.replace(t, "10000")
        t = SEASON_WORDS.replace(t, "")
        t = ROMAN_TAIL.replace(pyStrip(t), "")
        t = NON_ALNUM_RUN.replace(t, " ")
        val out = ArrayList<String>()
        for (word in pySplit(t)) {
            var w = NUM[word] ?: word
            if (w in STOP) continue
            if (w.length > 4 && w.endsWith("s") && !w.endsWith("ss")) w = w.dropLast(1)
            out.add(w)
        }
        return out
    }

    private val ALT_SPLIT = Regex("[,;/]")
    private val HAN_CHAR = Regex("[\\u3400-\\u9fff]")
    private val LATIN3 = Regex("[A-Za-z]{3}")

    /** The title, the non-Chinese alternative titles, their bracketed parts and the titles without brackets. */
    private fun titleStrings(title: String, alt: String?): List<String> {
        val t = pyStrip(unescape(title))
        val out = mutableListOf(t)
        val parts = mutableListOf(t)
        if (!alt.isNullOrEmpty()) ALT_SPLIT.split(alt).mapTo(parts) { pyStrip(it) }
        for (p in parts) {
            if (p.isEmpty() || HAN_CHAR.containsMatchIn(p) && !LATIN3.containsMatchIn(p)) continue
            out.add(p)
            BRACKET_GROUP.findAll(p).mapTo(out) { it.groupValues[1] }
            out.add(BRACKETS.replace(p, ""))
        }
        return out
    }

    private fun variants(strings: List<String>): List<List<String>> {
        val vs = ArrayList<List<String>>()
        for (s in strings) {
            val tk = toks(s)
            if (tk.isNotEmpty() && tk !in vs) vs.add(tk)
        }
        return vs
    }

    private val ALNUM_RUN = Regex("[a-z0-9]+")
    private val NOT_INITIAL = Regex("s?[0-9]+|season|movie")

    private fun initials(strings: List<String>): Set<String> {
        val out = HashSet<String>()
        for (s in strings.take(3)) {
            val ws = ALNUM_RUN.findAll(s.lowercase().replace("'", "")).map { it.value }
                .filterNot { NOT_INITIAL.matches(it) }.toList()
            for (n in 3..minOf(7, ws.size)) out.add(ws.take(n).joinToString("") { it.take(1) })
        }
        return out
    }

    private val CAPS_WORD = Regex("$WB[A-Z]{3,5}$WE")
    private val VOWEL = Regex("[AEIOU]")

    /** Acronyms written in a title (BTTH, HOK); an all-caps title only counts its vowel-less words. */
    private fun acronyms(title: String): Set<String> {
        val t = unescape(title)
        val caps = t.uppercase() == t
        return CAPS_WORD.findAll(t).map { it.value }.filter { !caps || !VOWEL.containsMatchIn(it) }
            .mapTo(HashSet()) { it.lowercase() }
    }

    private val HEAD_SPLIT = Regex("$S*(?::|：| – | - |\\(|\\[)$S*")
    private val TAIL_SPLIT = Regex("$S*(?::|：| – )$S*")

    private fun heads(strings: List<String>): Set<String> {
        val out = HashSet<String>()
        val picked = strings.take(1) + strings.drop(1).filter { it.codePointCount(0, it.length) < 60 }
        for (s in picked) {
            val h = HEAD_SPLIT.find(s)?.let { s.substring(0, it.range.first) } ?: s
            val tk = toks(h)
            if (tk.isNotEmpty()) out.add(tk.joinToString(" "))
        }
        return out
    }

    private fun tails(strings: List<String>): Set<String> {
        val out = HashSet<String>()
        for (s in strings.take(3)) {
            val m = TAIL_SPLIT.find(s) ?: continue
            val tk = toks(s.substring(m.range.last + 1))
            if (tk.size >= 2) out.add(tk.joinToString(" "))
        }
        return out
    }

    // ---- html.unescape

    private val CHARREF = Regex("&(#[0-9]+;?|#[xX][0-9a-fA-F]+;?|[^\\t\\n\\f <&#;]{1,32};?)")

    /** The Latin-1 names, U+00A0..U+00FF in order: HTML5 also accepts them without the semicolon. */
    private val LATIN1 = """nbsp iexcl cent pound curren yen brvbar sect uml copy ordf laquo not shy reg macr deg plusmn
sup2 sup3 acute micro para middot cedil sup1 ordm raquo frac14 frac12 frac34 iquest Agrave Aacute Acirc Atilde Auml Aring
AElig Ccedil Egrave Eacute Ecirc Euml Igrave Iacute Icirc Iuml ETH Ntilde Ograve Oacute Ocirc Otilde Ouml times Oslash
Ugrave Uacute Ucirc Uuml Yacute THORN szlig agrave aacute acirc atilde auml aring aelig ccedil egrave eacute ecirc euml
igrave iacute icirc iuml eth ntilde ograve oacute ocirc otilde ouml divide oslash ugrave uacute ucirc uuml yacute thorn
yuml""".let(::pySplit)
    private val LEGACY: Map<String, String> = buildMap {
        LATIN1.forEachIndexed { i, n -> put(n, (0xA0 + i).toChar().toString()) }
        for ((n, v) in listOf("amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"")) { put(n, v); put(n.uppercase(), v) }
        put("COPY", "©")
        put("REG", "®")
    }

    /** Named references with a semicolon: the legacy ones and the common punctuation (Python knows all 2231). */
    private val NAMED: Map<String, String> = buildMap {
        for ((n, v) in LEGACY) put("$n;", v)
        val extra = listOf("apos" to "'", "hellip" to "…", "ndash" to "–", "mdash" to "—",
            "lsquo" to "‘", "rsquo" to "’", "ldquo" to "“", "rdquo" to "”", "sbquo" to "‚",
            "bdquo" to "„", "bull" to "•", "trade" to "™", "euro" to "€")
        for ((n, v) in extra) put("$n;", v)
    }

    /** html._invalid_charrefs for 0x80..0x9F (Windows-1252). */
    private const val CP1252 = "€\u0081‚ƒ„…†‡ˆ‰Š‹Œ" +
        "\u008DŽ\u008F\u0090‘’“”•–—˜™š›œ\u009D" +
        "žŸ"

    private fun invalidCodepoint(n: Int) = n in 0x1..0x8 || n == 0xB || n in 0xE..0x1F || n in 0x7F..0x9F ||
        n in 0xFDD0..0xFDEF || (n and 0xFFFE) == 0xFFFE

    private fun charref(s: String): String {
        if (s[0] == '#') {
            val digits = s.trimEnd(';')
            val num = if (digits.length > 1 && (digits[1] == 'x' || digits[1] == 'X')) {
                digits.substring(2).toLongOrNull(16)
            } else {
                digits.substring(1).toLongOrNull()
            }
            if (num == null || num > 0x10FFFF || num in 0xD800..0xDFFF) return "\uFFFD"
            val n = num.toInt()
            return when {
                n == 0 -> "\uFFFD"
                n == 0x0D -> "\r"
                n in 0x80..0x9F -> CP1252[n - 0x80].toString()
                invalidCodepoint(n) -> ""
                else -> String(Character.toChars(n))
            }
        }
        (NAMED[s] ?: LEGACY[s])?.let { return it }
        for (x in s.length - 1 downTo 2) {
            LEGACY[s.substring(0, x)]?.let { return it + s.substring(x) }
        }
        return "&$s"
    }

    internal fun unescape(s: String): String =
        if ('&' !in s) s else CHARREF.replace(s) { charref(it.groupValues[1]) }
}
