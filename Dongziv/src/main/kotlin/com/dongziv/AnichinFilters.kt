package com.dongziv

import com.dongziv.common.FilterSelection
import com.dongziv.common.filterGroup
import com.dongziv.common.filterOptions
import com.dongziv.common.many
import com.dongziv.common.single
import com.dongziv.common.valueSet
import java.net.URLEncoder

internal object AnichinFilter {
    const val GENRE = "genre"
    const val STATUS = "status"
    const val TYPE = "type"
    const val ORDER = "order"

    private const val GENRE_PARAM = "genre[]"

    private val genres = filterOptions(
        "action" to "Action", "adventure" to "Adventure", "blood" to "Blood", "comedy" to "Comedy",
        "crossdressing" to "Crossdressing", "cultivation" to "Cultivation", "demons" to "Demons", "drama" to "Drama",
        "ecchi" to "Ecchi", "fantasy" to "Fantasy", "friendship" to "Friendship", "game" to "Game", "gore" to "Gore",
        "gourmet" to "Gourmet", "guoman" to "Guoman", "harem" to "Harem", "historical" to "Historical",
        "horror" to "Horror", "isekai" to "Isekai", "magic" to "Magic", "martial-arts" to "Martial Arts",
        "mecha" to "Mecha", "military" to "Military", "music" to "Music", "mystery" to "Mystery",
        "psychological" to "Psychological", "reincarnation" to "Reincarnation", "romance" to "Romance",
        "school" to "School", "sci-fi" to "Sci-fi", "shoujo" to "Shoujo", "shounen" to "Shounen",
        "slice-of-life" to "Slice of Life", "space" to "Space", "sports" to "Sports", "super-power" to "Super Power",
        "supernatural" to "Supernatural", "suspense" to "Suspense", "thriller" to "Thriller",
        "time-travel" to "Time Travel", "urban-fantasy" to "Urban Fantasy", "vampire" to "Vampire",
        "video-game" to "Video Game", "youth" to "Youth",
    )

    private val statuses = filterOptions(
        "ongoing" to "Ongoing", "completed" to "Completed", "upcoming" to "Upcoming", "hiatus" to "Hiatus",
    )

    private val types = filterOptions(
        "donghua" to "Donghua", "donghua ai" to "Donghua AI", "tv" to "TV Series", "movie" to "Movie",
        "ova" to "OVA", "ona" to "ONA", "special" to "Special", "bd" to "BD", "live action" to "Live Action",
        "music" to "Music",
    )

    private val orders = filterOptions(
        "update" to "Latest Update", "latest" to "Latest Added", "popular" to "Popular", "rating" to "Rating",
        "title" to "A-Z", "titlereverse" to "Z-A",
    )

    private val genreValues = genres.valueSet()
    private val statusValues = statuses.valueSet()
    private val typeValues = types.valueSet()
    private val orderValues = orders.valueSet()

    val groups: List<Map<String, Any>> = listOf(
        filterGroup(GENRE, "Genre", genres, multi = true),
        filterGroup(STATUS, "Status", statuses),
        filterGroup(TYPE, "Tipe", types),
        filterGroup(ORDER, "Urutkan", orders),
    )

    fun path(selection: FilterSelection, page: Int): String {
        val params = selection.many(GENRE, genreValues).map { GENRE_PARAM to it } + listOfNotNull(
            selection.single(STATUS, statusValues)?.let { STATUS to it },
            selection.single(TYPE, typeValues)?.let { TYPE to it },
            selection.single(ORDER, orderValues)?.let { ORDER to it },
            if (page > 1) "page" to "$page" else null,
        )
        return "anime/?" + params.joinToString("&") { (key, value) -> "$key=${encode(value)}" }
    }

    private fun encode(text: String) = URLEncoder.encode(text, "UTF-8")
}
