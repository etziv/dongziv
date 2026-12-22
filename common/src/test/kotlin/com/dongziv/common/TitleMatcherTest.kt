package com.dongziv.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TitleMatcherTest {
    @Test
    fun seasonWrittenDifferentlyMatches() {
        assertEquals(1.0, TitleMatcher.score("Wu Dong Qian Kun S7", "Wu Dong Qian Kun Season 7"), 0.0)
        assertEquals(1.0, TitleMatcher.score("Martial God Asura 2", "Martial God Asura Season 2"), 0.0)
    }

    @Test
    fun seasonNamedOnOneSideOnlyStillMatches() {
        assertTrue(TitleMatcher.score("Against the Gods S2", "Against the Gods") >= TitleMatcher.THRESHOLD)
    }

    @Test
    fun differentSeasonsNeverMatch() {
        assertEquals(0.0, TitleMatcher.score("Wu Dong Qian Kun S6", "Wu Dong Qian Kun S7"), 0.0)
    }

    @Test
    fun bestPicksTheClosestTitleAboveThreshold() {
        val catalog = listOf("Soul Land 2: The Unrivaled Tang Sect", "Battle Through the Heavens S5", "Renegade Immortal")
        assertEquals("Battle Through the Heavens S5", TitleMatcher.best("BTTH Season 5", catalog) { it })
        assertNull(TitleMatcher.best("Perfect World", catalog) { it })
    }
}
