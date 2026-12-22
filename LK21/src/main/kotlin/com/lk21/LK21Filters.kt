package com.lk21

import com.dongziv.common.FilterOption
import com.dongziv.common.FilterSelection
import com.dongziv.common.filterGroup
import com.dongziv.common.filterOptions
import com.dongziv.common.many
import com.dongziv.common.single
import com.dongziv.common.valueSet

internal object Lk21Filter {
    const val SORT = "sort"
    const val TYPE = "type"
    const val GENRE = "genre"
    const val COUNTRY = "country"
    const val YEAR = "year"

    private const val DEFAULT_SORT = "populer"
    private const val DEFAULT_TYPE = "both"
    private const val MAX_GENRES = 2
    private const val YEAR_SPAN = 30
    private val FOUR_DIGITS = Regex("""\d{4}""")

    private val sorts = filterOptions(
        "populer" to "Populer",
        "latest" to "Terbaru",
        "rating" to "Rating",
        "release" to "Tahun rilis",
    )

    private val types = filterOptions("movie" to "Film", "series" to "Series", "both" to "Semua")

    private val genres = filterOptions(
        "action" to "Action", "adventure" to "Adventure", "animation" to "Animation", "biography" to "Biography",
        "comedy" to "Comedy", "crime" to "Crime", "documentary" to "Documentary", "drama" to "Drama",
        "family" to "Family", "fantasy" to "Fantasy", "film-noir" to "Film-Noir", "game-show" to "Game-Show",
        "history" to "History", "horror" to "Horror", "musical" to "Music", "mystery" to "Mystery",
        "psychological" to "Psychological", "reality-tv" to "Reality-TV", "romance" to "Romance",
        "sci-fi" to "Sci-fi", "short" to "Short", "sport" to "Sport", "supernatural" to "Supernatural",
        "tv-movie" to "TV Movie", "talk" to "Talk-Show", "thriller" to "Thriller", "war" to "War",
        "western" to "Western", "wrestling" to "Wrestling",
    )

    private val countries = filterOptions(
        "usa" to "United States", "uk" to "United Kingdom", "japan" to "Japan", "china" to "China",
        "south-korea" to "South Korea", "india" to "India", "france" to "France", "canada" to "Canada",
        "germany" to "Germany", "hong-kong" to "Hong Kong", "australia" to "Australia", "spain" to "Spain",
        "thailand" to "Thailand", "italy" to "Italy", "belgium" to "Belgium", "malaysia" to "Malaysia",
        "philippines" to "Philippines", "mexico" to "Mexico", "sweden" to "Sweden", "ireland" to "Ireland",
        "taiwan" to "Taiwan", "denmark" to "Denmark", "poland" to "Poland", "netherlands" to "Netherlands",
        "russia" to "Russia", "brazil" to "Brazil", "turkey" to "Turkey", "argentina" to "Argentina",
        "norway" to "Norway", "new-zealand" to "New Zealand", "south-africa" to "South Africa",
        "switzerland" to "Switzerland", "singapore" to "Singapore", "finland" to "Finland",
        "czech-republic" to "Czech Republic", "romania" to "Romania", "austria" to "Austria",
        "vietnam" to "Vietnam", "greece" to "Greece", "colombia" to "Colombia", "portugal" to "Portugal",
        "iran" to "Iran", "israel" to "Israel", "egypt" to "Egypt", "nigeria" to "Nigeria",
        "bangladesh" to "Bangladesh",
    )

    private val sortValues = sorts.valueSet()
    private val typeValues = types.valueSet()
    private val genreValues = genres.valueSet()
    private val countryValues = countries.valueSet()

    fun groups(newestYear: Int): List<Map<String, Any>> = listOf(
        filterGroup(SORT, "Urutkan", sorts),
        filterGroup(TYPE, "Tipe", types),
        filterGroup(GENRE, "Genre", genres, multi = true),
        filterGroup(COUNTRY, "Negara", countries),
        filterGroup(YEAR, "Tahun", years(newestYear)),
    )

    fun years(newest: Int): List<FilterOption> =
        (newest downTo newest - YEAR_SPAN + 1).map { FilterOption("$it", "$it") }

    fun path(selection: FilterSelection, page: Int): String = buildList {
        add(selection.single(SORT, sortValues) ?: DEFAULT_SORT)
        addAll(listOf(TYPE, selection.single(TYPE, typeValues) ?: DEFAULT_TYPE))
        selection.many(GENRE, genreValues).take(MAX_GENRES).forEachIndexed { i, genre ->
            addAll(listOf("genre${i + 1}", genre))
        }
        selection.single(COUNTRY, countryValues)?.let { addAll(listOf(COUNTRY, it)) }
        selection[YEAR].orEmpty().firstOrNull(FOUR_DIGITS::matches)?.let { addAll(listOf(YEAR, it)) }
        if (page > 1) addAll(listOf("page", "$page"))
    }.joinToString("/")

    fun linksToPage(href: String, page: Int): Boolean = href.trimEnd('/').endsWith("/page/$page")
}
