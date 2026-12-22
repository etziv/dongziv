package com.dongziv

import com.dongziv.common.parseZivFilter
import org.junit.Assert.assertEquals
import org.junit.Test

class AnichinFilterTest {
    private fun path(data: String, page: Int = 1) = AnichinFilter.path(parseZivFilter(data), page)

    @Test
    fun emptySelectionListsEverySeries() {
        assertEquals("anime/?", path("zivfilter:"))
    }

    @Test
    fun everyGenreRepeatsTheArrayParameter() {
        assertEquals(
            "anime/?genre[]=action&genre[]=fantasy&status=ongoing&type=donghua+ai&order=popular&page=2",
            path("zivfilter:genre=action&genre=fantasy&status=ongoing&type=donghua+ai&order=popular", page = 2),
        )
    }

    @Test
    fun firstPageHasNoPageParameter() {
        assertEquals("anime/?type=movie", path("zivfilter:type=movie", page = 1))
        assertEquals("anime/?type=movie&page=3", path("zivfilter:type=movie", page = 3))
    }

    @Test
    fun unknownValuesAreDropped() {
        assertEquals("anime/?order=update", path("zivfilter:genre=a&status=dead&type=x%26y&order=update"))
    }

    @Test
    fun groupsFollowContractOrder() {
        assertEquals(listOf("genre", "status", "type", "order"), AnichinFilter.groups.map { it["key"] })
        assertEquals(listOf(true, false, false, false), AnichinFilter.groups.map { it["multi"] })
    }
}
