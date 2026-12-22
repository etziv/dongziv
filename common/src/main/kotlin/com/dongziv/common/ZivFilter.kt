package com.dongziv.common

import java.net.URLDecoder

const val ZIV_FILTER_PREFIX = "zivfilter:"

typealias FilterSelection = Map<String, List<String>>

fun isZivFilter(data: String): Boolean = data.startsWith(ZIV_FILTER_PREFIX)

fun parseZivFilter(data: String): FilterSelection =
    data.removePrefix(ZIV_FILTER_PREFIX).split('&')
        .mapNotNull(::decodePair)
        .groupBy({ it.first }, { it.second })

private fun decodePair(pair: String): Pair<String, String>? {
    val parts = pair.split('=', limit = 2)
    val key = decode(parts[0])?.trim().orEmpty()
    val value = decode(parts.getOrElse(1) { "" })?.trim().orEmpty()
    return if (key.isEmpty() || value.isEmpty()) null else key to value
}

private fun decode(text: String): String? = runCatching { URLDecoder.decode(text, "UTF-8") }.getOrNull()

fun FilterSelection.single(key: String, allowed: Collection<String>): String? =
    this[key].orEmpty().firstOrNull { it in allowed }

fun FilterSelection.many(key: String, allowed: Collection<String>): List<String> =
    this[key].orEmpty().filter { it in allowed }.distinct()

data class FilterOption(val value: String, val label: String)

fun filterOptions(vararg pairs: Pair<String, String>): List<FilterOption> =
    pairs.map { (value, label) -> FilterOption(value, label) }

fun List<FilterOption>.valueSet(): Set<String> = mapTo(HashSet()) { it.value }

fun filterGroup(key: String, label: String, options: List<FilterOption>, multi: Boolean = false): Map<String, Any> =
    mapOf(
        "key" to key,
        "label" to label,
        "multi" to multi,
        "options" to options.map { mapOf("value" to it.value, "label" to it.label) },
    )
