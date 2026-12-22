package com.lk21

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LK21HelpersTest {
    @Test
    fun seriesSlugFromLk21RedirectLink() {
        assertEquals("substitute-2026", lk21SeriesSlug("/nontondrama?page=substitute-2026"))
        assertEquals("quiztopia-2026", lk21SeriesSlug("https://tv14.lk21official.cc/nontondrama/?page=quiztopia-2026&x=1"))
    }

    @Test
    fun movieLinkHasNoSeriesSlug() {
        assertNull(lk21SeriesSlug("/all-sudden-2026"))
        assertNull(lk21SeriesSlug("https://tv1.nontondrama.vip/substitute-2026"))
    }

    @Test
    fun durationInMinutes() {
        assertEquals(196, parseDuration("3h 16m"))
        assertEquals(60, parseDuration("1h"))
        assertEquals(45, parseDuration("45m"))
    }

    @Test
    fun nonDurationTagsAreIgnored() {
        assertNull(parseDuration("720p"))
        assertNull(parseDuration("BluRay"))
        assertNull(parseDuration("13+"))
        assertNull(parseDuration(""))
    }

    @Test
    fun redirectPageListsDomains() {
        val html = """
            const domains = ['dramamu.lk21.de'];
            const tvStart = 2; const tvMax = 3;
            for (let i = tvStart; i <= tvMax; i++) domains.push('tv' + i + '.layanfilem.my');
        """
        assertEquals(
            listOf("https://dramamu.lk21.de", "https://tv2.layanfilem.my", "https://tv3.layanfilem.my"),
            parseLk21Redirect(html),
        )
    }

    @Test
    fun castServerIsSkipped() {
        assertTrue(isCaptchaServer("CAST", "https://videonode.de/iframe3/cast/abc123"))
        assertTrue(isCaptchaServer("Server 2", "https://videonode.de/iframe3/cast/abc123"))
        assertTrue(isCaptchaServer(" cast ", "https://example.com/embed/x"))
    }

    @Test
    fun playableServersAreKept() {
        assertFalse(isCaptchaServer("P2P", "https://videonode.de/iframe3/p2p/abc123"))
        assertFalse(isCaptchaServer("HYDRAX", "https://videonode.de/iframe3/hydrax/abc123"))
        assertFalse(isCaptchaServer("Player", "https://example.com/embed/castle-movie"))
    }
}
