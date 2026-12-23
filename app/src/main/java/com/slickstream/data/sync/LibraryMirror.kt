package com.slickstream.data.sync

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * Mirrors profiles, favourites and watch history. Profiles go first because every other row belongs
 * to one: once they are in (and duplicates merged) the two library collections run independently, so
 * trouble in one never holds up another.
 */
class LibraryMirror(
    store: SyncStore,
    cloud: SyncCloud,
    historyThrottleMs: Long = HISTORY_THROTTLE_MS,
    now: () -> Long = System::currentTimeMillis,
    retryBaseMs: Long = 2_000L,
    onError: (SyncKind, Throwable) -> Unit = { _, _ -> },
    onSynced: (SyncKind) -> Unit = {},
) {
    private val profiles = CollectionMirror(
        SyncKind.PROFILE, store, cloud, 0L, now, retryBaseMs, onError, onSynced,
        afterApply = { store.reconcileProfiles() },
    )
    private val favorites =
        CollectionMirror(SyncKind.FAVORITE, store, cloud, 0L, now, retryBaseMs, onError, onSynced)
    private val history =
        CollectionMirror(SyncKind.HISTORY, store, cloud, historyThrottleMs, now, retryBaseMs, onError, onSynced)

    fun flush() {
        profiles.flush()
        favorites.flush()
        history.flush()
    }

    suspend fun run() = coroutineScope {
        val ready = CompletableDeferred<Unit>()
        launch { profiles.run(onFirstBatch = { ready.complete(Unit) }) }
        ready.await()
        launch { favorites.run() }
        launch { history.run() }
    }

    private companion object {
        /** The player saves every 10 s; upload at most this often per episode. Starting or finishing
         *  one, and leaving the app, upload immediately. */
        const val HISTORY_THROTTLE_MS = 15_000L
    }
}
