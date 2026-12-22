package com.dongziv.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ZivFilterTest {
    @Test
    fun repeatedKeysKeepEveryValueInOrder() {
        assertEquals(
            mapOf("genre" to listOf("action", "sci fi"), "year" to listOf("2024")),
            parseZivFilter("zivfilter:genre=action&genre=sci+fi&year=2024"),
        )
    }

    @Test
    fun percentEncodingIsDecoded() {
        assertEquals(mapOf("type" to listOf("donghua ai"), "g" to listOf("a&b")), parseZivFilter("zivfilter:type=donghua%20ai&g=a%26b"))
    }

    @Test
    fun emptySelectionGivesNoKeys() {
        assertEquals(emptyMap<String, List<String>>(), parseZivFilter("zivfilter:"))
    }

    @Test
    fun blankAndBrokenPairsAreSkipped() {
        assertEquals(mapOf("year" to listOf("2024")), parseZivFilter("zivfilter:&genre=&=x&bad=%zz&year=2024&novalue"))
    }

    @Test
    fun onlyPrefixedDataIsAFilter() {
        assertTrue(isZivFilter("zivfilter:genre=action"))
        assertFalse(isZivFilter("movie:latest"))
        assertFalse(isZivFilter(""))
    }

    @Test
    fun selectionKeepsOnlyAllowedValues() {
        val selection = mapOf("g" to listOf("x", "a", "b", "a"), "s" to listOf("x", "b"))
        assertEquals(listOf("a", "b"), selection.many("g", setOf("a", "b")))
        assertEquals("b", selection.single("s", setOf("a", "b")))
        assertEquals(null, selection.single("missing", setOf("a")))
    }

    @Test
    fun groupHasContractShape() {
        val group = filterGroup("genre", "Genre", filterOptions("action" to "Action"), multi = true)
        assertEquals("genre", group["key"])
        assertEquals("Genre", group["label"])
        assertEquals(true, group["multi"])
        assertEquals(listOf(mapOf("value" to "action", "label" to "Action")), group["options"])
    }
}
