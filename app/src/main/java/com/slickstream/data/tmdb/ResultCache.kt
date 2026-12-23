package com.slickstream.data.tmdb

import com.slickstream.core.model.DataResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async

/**
 * Small in-memory cache of successful results (least recently used dropped first). Callers asking for
 * the same key at the same time share one request. The request runs in [scope], so one caller giving up
 * does not cancel it for the others. Errors are never kept.
 */
internal class ResultCache<K : Any, V : Any>(
    private val maxEntries: Int,
    private val ttlMs: Long,
    private val scope: CoroutineScope,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private class Entry<V>(val value: V, val at: Long)

    private val lock = Any()
    private val entries = object : LinkedHashMap<K, Entry<V>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, Entry<V>>): Boolean = size > maxEntries
    }
    private val inFlight = HashMap<K, Deferred<DataResult<V>>>()

    suspend fun get(key: K, load: suspend () -> DataResult<V>): DataResult<V> {
        val request = synchronized(lock) {
            entries[key]?.let { hit ->
                if (now() - hit.at < ttlMs) return DataResult.Success(hit.value)
                entries.remove(key)
            }
            // LAZY: nothing runs under the lock; await() below starts it.
            inFlight.getOrPut(key) { request(key, load) }
        }
        return request.await()
    }

    private fun request(key: K, load: suspend () -> DataResult<V>): Deferred<DataResult<V>> =
        scope.async(start = CoroutineStart.LAZY) { fetch(key, load) }

    private suspend fun fetch(key: K, load: suspend () -> DataResult<V>): DataResult<V> {
        var loaded: DataResult<V>? = null
        try {
            return load().also { loaded = it }
        } finally {
            synchronized(lock) {
                (loaded as? DataResult.Success<V>)?.let { entries[key] = Entry(it.data, now()) }
                inFlight.remove(key)
            }
        }
    }
}
