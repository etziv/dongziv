package com.dongziv.common

sealed interface Attempt<out T> {
    data class Page<T>(val value: T) : Attempt<T>
    data class Unreachable(val timedOut: Boolean) : Attempt<Nothing>
    data class Rejected(val status: Int, val isSitePage: Boolean) : Attempt<Nothing>
}

suspend fun <T> recover(
    request: suspend () -> Attempt<T>,
    isDomainAlive: suspend () -> Boolean,
    refresh: suspend () -> Boolean,
): Attempt<T> {
    var last = request()
    if (last is Attempt.Unreachable && !last.timedOut) last = request()
    val domainLost = when (last) {
        is Attempt.Page -> return last
        is Attempt.Unreachable -> true
        is Attempt.Rejected -> !last.isSitePage && !isDomainAlive()
    }
    if (!domainLost || !refresh()) return last
    return request()
}
