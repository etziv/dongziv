package com.lk21

import com.dongziv.common.parseZivFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LK21FilterTest {
    private fun path(data: String, page: Int = 1) = Lk21Filter.path(parseZivFilter(data), page)

    @Test
    fun emptySelectionListsPopularOfBothTypes() {
        assertEquals("populer/type/both", path("zivfilter:"))
    }

    @Test
    fun everyGroupBecomesAPathSegmentInSiteOrder() {
        assertEquals(
            "latest/type/series/genre1/action/genre2/comedy/country/south-korea/year/2024",
            path("zivfilter:sort=latest&type=series&genre=action&genre=comedy&country=south-korea&year=2024"),
        )
    }

    @Test
    fun onlyTheFirstTwoGenresAreUsed() {
        assertEquals("populer/type/movie/genre1/drama/genre2/horror", path("zivfilter:type=movie&genre=drama&genre=horror&genre=war"))
    }

    @Test
    fun laterPagesAppendPageSegment() {
        assertEquals("rating/type/both/country/japan/page/3", path("zivfilter:sort=rating&country=japan", page = 3))
    }

    @Test
    fun unknownValuesAreDropped() {
        assertEquals("populer/type/both", path("zivfilter:sort=..%2Fadmin&type=x&genre=foo&country=mars&year=20x4"))
    }

    @Test
    fun yearsCountDownFromNewest() {
        val years = Lk21Filter.years(2026)
        assertEquals(30, years.size)
        assertEquals("2026", years.first().value)
        assertEquals("1997", years.last().value)
    }

    @Test
    fun groupsFollowContractOrder() {
        val groups = Lk21Filter.groups(2026)
        assertEquals(listOf("sort", "type", "genre", "country", "year"), groups.map { it["key"] })
        assertEquals(listOf(false, false, true, false, false), groups.map { it["multi"] })
    }

    @Test
    fun nextPageIsFoundInPaginationLinks() {
        assertTrue(Lk21Filter.linksToPage("https://tv1.nontondrama.vip/populer/type/both/country/japan/page/2", 2))
        assertFalse(Lk21Filter.linksToPage("https://tv1.nontondrama.vip/populer/type/both/country/japan/page/12", 2))
        assertFalse(Lk21Filter.linksToPage("https://tv1.nontondrama.vip/populer/type/both/country/japan/page/1", 2))
    }
}
