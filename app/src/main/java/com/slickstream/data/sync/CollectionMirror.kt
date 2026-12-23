package com.slickstream.data.sync

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job

/**
 * Two-way mirror of ONE collection between [store] and [cloud].
 *
 * All decisions run in a single coroutine, so there are no races between "a remote change arrived"
 * and "a local change needs uploading". It keeps [cloudState] — what the cloud is known to hold — and
 * uploads any local row that is newer. That makes it self-healing: when a stale write from a device
 * that was offline overwrites something newer, every device holding the newer row puts it back.
 *
 * Nothing here waits for the server to acknowledge a write, and a subscription that dies is
 * re-opened with backoff. (The previous design did neither: one stalled write at launch meant the
 * live listeners were never attached, and a dead listener stayed dead until the app was restarted.)
 */
class CollectionMirror(
    private val kind: SyncKind,
    private val store: SyncStore,
    private val cloud: SyncCloud,
    /** Minimum gap between uploads of the same row when nothing important changed (player ticks). */
    private val throttleMs: Long = 0L,
    private val now: () -> Long = System::currentTimeMillis,
    private val retryBaseMs: Long = 2_000L,
    private val onError: (SyncKind, Throwable) -> Unit = { _, _ -> },
    private val onSynced: (SyncKind) -> Unit = {},
    /** Runs after each remote batch has been applied. */
    private val afterApply: suspend () -> Unit = {},
) {
    private class Known(val updatedAt: Long, val tag: Any)

    private sealed interface Event {
        class Cloud(val batch: CloudBatch) : Event
        class CloudRejected(val error: Throwable) : Event
    }

    private val cloudState = HashMap<String, Known>()
    private val lastPushAt = HashMap<String, Long>()
    private val events = Channel<Event>(Channel.UNLIMITED)
    private val wake = Channel<Unit>(Channel.CONFLATED)

    @Volatile private var flushRequested = false
    private var serverSeen = false
    private var pausedUntil = 0L
    private var rejections = 0

    /** Upload everything pending now, ignoring the throttle (app going to background). */
    fun flush() {
        flushRequested = true
        wake.trySend(Unit)
    }

    /** Runs until cancelled. [onFirstBatch] fires once the first remote contents have been applied. */
    suspend fun run(onFirstBatch: suspend () -> Unit = {}) = coroutineScope {
        launch { subscribe() }
        launch {
            store.localChanges(kind)
                .retryWhen { e, attempt -> onError(kind, e); delay(backoff(attempt)); true }
                .collect { wake.trySend(Unit) }
        }
        var first = true
        var timer: Job? = null
        while (true) {
            // Wait for work, then drain every queued remote event before deciding what to upload.
            var event = kotlinx.coroutines.selects.select<Event?> {
                events.onReceive { it }
                wake.onReceive { null }
            }
            while (event != null) {
                when (event) {
                    is Event.Cloud -> {
                        try {
                            applyBatch(event.batch)
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            onError(kind, t)
                        }
                        if (first && (event.batch.fromServer || event.batch.changes.isNotEmpty())) {
                            first = false
                            onFirstBatch()
                        }
                    }
                    is Event.CloudRejected -> {
                        rejections++
                        pausedUntil = now() + backoff(rejections.toLong() + 3)
                        onError(kind, event.error)
                    }
                }
                event = events.tryReceive().getOrNull()
            }
            val again = try {
                push()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                onError(kind, t)
                backoff(2)
            }
            timer?.cancel()
            timer = again?.let { wakeIn(it) }
        }
    }

    private fun CoroutineScope.wakeIn(ms: Long) = launch { delay(ms); wake.trySend(Unit) }

    private suspend fun subscribe() {
        var failures = 0L
        flow { emitAll(cloud.changes(kind)) }
            .onEach { if (it.fromServer) failures = 0 }
            .retryWhen { e, _ ->
                onError(kind, e)
                delay(backoff(failures++))
                true
            }
            .collect { events.send(Event.Cloud(it)) }
    }

    private suspend fun applyBatch(batch: CloudBatch) {
        if (batch.initial) cloudState.clear()
        batch.removedKeys.forEach(cloudState::remove)
        for (record in batch.changes) {
            // Record exactly what the cloud holds, even if it is OLDER than ours: that is what makes
            // push() repair it.
            cloudState[record.key] = Known(record.updatedAt, tagOf(record))
            try {
                store.apply(kind, record)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                onError(kind, t)   // one bad row must not stop the rest
            }
        }
        if (batch.changes.isNotEmpty() || batch.initial) afterApply()
        if (batch.fromServer) {
            serverSeen = true
            onSynced(kind)
        }
    }

    /** Upload what the cloud lacks. Returns how long until throttled rows are due, or null if done. */
    private suspend fun push(): Long? {
        // Until the server has answered we don't know what is newer; the local rows are durable.
        if (!serverSeen) return null
        val t = now()
        if (t < pausedUntil) return pausedUntil - t
        val force = flushRequested
        flushRequested = false

        val due = ArrayList<SyncRecord>()
        var nextIn: Long? = null
        for (record in store.snapshot(kind)) {
            val known = cloudState[record.key]
            // A deletion of something the cloud never had needs no upload.
            if (known == null && record.isDeletion) continue
            if (known != null && record.updatedAt <= known.updatedAt) continue
            val wait = when {
                force || throttleMs == 0L || known == null || known.tag != tagOf(record) -> 0L
                // max with 0: a wall clock stepping backwards must not extend the wait.
                else -> throttleMs - (t - (lastPushAt[record.key] ?: 0L)).coerceAtLeast(0L)
            }
            if (wait <= 0L) due += record else nextIn = minOf(nextIn ?: wait, wait)
        }
        if (due.isNotEmpty()) {
            cloud.put(kind, due) { events.trySend(Event.CloudRejected(it)) }
            for (record in due) {
                cloudState[record.key] = Known(record.updatedAt, tagOf(record))
                lastPushAt[record.key] = t
            }
        }
        return nextIn
    }

    /** A change of tag (started / finished / deleted) uploads immediately; same tag may be throttled. */
    private fun tagOf(record: SyncRecord): Any = when (val p = record.payload) {
        null -> "deleted"
        is SyncPayload.HistoryData -> if (p.progress.isFinished) "finished" else "watching"
        else -> "live"
    }

    private fun backoff(attempt: Long): Long =
        (retryBaseMs shl attempt.coerceIn(0, 7).toInt()).coerceAtMost(MAX_BACKOFF_MS)

    private companion object {
        const val MAX_BACKOFF_MS = 5 * 60_000L
    }
}
