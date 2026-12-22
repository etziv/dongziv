package com.dongziv

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Locale

class AirDateTest {
    private fun expected(text: String) = SimpleDateFormat("MMMM d, yyyy", Locale.ENGLISH).parse(text)!!.time

    @Test
    fun parsesSiteDates() {
        assertEquals(expected("December 21, 2026"), parseAirDate(" December 21, 2026 "))
        assertNull(parseAirDate("kemarin"))
        assertNull(parseAirDate(null))
    }

    @Test
    fun parallelParsingGivesTheSameDates() = runBlocking {
        val texts = (1..28).map { "March $it, 2025" }
        val wanted = texts.map(::expected)
        repeat(20) {
            val parsed = texts.map { async(Dispatchers.Default) { parseAirDate(it) } }.awaitAll()
            assertEquals(wanted, parsed)
        }
    }
}
