package com.dongziv.common

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

suspend fun <R> orNull(block: suspend () -> R?): R? = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    null
}

suspend fun <T, R : Any> firstInOrder(items: List<T>, check: suspend (T) -> R?): R? = coroutineScope {
    val checks = items.map { async { orNull { check(it) } } }
    try {
        checks.firstNotNullOfOrNull { it.await() }
    } finally {
        checks.forEach { it.cancel() }
    }
}

suspend fun <T, R : Any> fastest(items: List<T>, check: suspend (T) -> R?): R? = coroutineScope {
    val results = Channel<R?>(items.size)
    val jobs = items.map { launch { results.send(orNull { check(it) }) } }
    try {
        repeat(items.size) { results.receive()?.let { return@coroutineScope it } }
        null
    } finally {
        jobs.forEach { it.cancel() }
    }
}

class SharedSearch(
    private val retryAfterMs: Long,
    private val clock: () -> Long = System::currentTimeMillis,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private var running: Deferred<Boolean>? = null
    private var failedAt: Long? = null

    suspend fun run(search: suspend () -> Boolean): Boolean {
        val shared = synchronized(this) {
            failedAt?.let { if (clock() - it < retryAfterMs) return false }
            running?.takeIf { it.isActive } ?: scope.async { record(orNull { search() } == true) }.also { running = it }
        }
        return shared.await()
    }

    private fun record(found: Boolean): Boolean = synchronized(this) {
        failedAt = if (found) null else clock()
        found
    }
}

class ExpiringCache<V>(
    private val ttlMs: Long,
    private val maxEntries: Int,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private class Entry<V>(val at: Long, val value: CompletableDeferred<V>)

    private class Abandoned : Exception()

    private val entries = LinkedHashMap<String, Entry<V>>()

    suspend fun getOrLoad(key: String, load: suspend () -> V): V {
        while (true) {
            val (entry, isOwner) = claim(key)
            if (isOwner) return fill(key, entry, load)
            try {
                return entry.value.await()
            } catch (e: Abandoned) {
                continue
            }
        }
    }

    private fun claim(key: String): Pair<Entry<V>, Boolean> = synchronized(entries) {
        val now = clock()
        entries[key]?.takeIf { !it.value.isCompleted || now - it.at < ttlMs }?.let { return it to false }
        val created = Entry<V>(now, CompletableDeferred())
        entries.remove(key)
        entries[key] = created
        while (entries.size > maxEntries) entries.remove(entries.keys.first())
        created to true
    }

    private suspend fun fill(key: String, entry: Entry<V>, load: suspend () -> V): V {
        try {
            return load().also { entry.value.complete(it) }
        } catch (e: Throwable) {
            synchronized(entries) { if (entries[key] === entry) entries.remove(key) }
            entry.value.completeExceptionally(if (e is CancellationException) Abandoned() else e)
            throw e
        }
    }
}
