package com.slickstream.data.sync

import android.util.Log
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.google.firebase.firestore.FirebaseFirestoreException
import com.slickstream.core.diagnostics.Diagnostics
import com.slickstream.data.settings.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Runs cross-device sync while an account is linked: the library through [LibraryMirror] and the
 * device-agnostic settings here. The two are independent, and each recovers on its own from network
 * loss or a dropped subscription.
 */
@Singleton
class LibrarySyncCoordinator @Inject constructor(
    private val store: SyncStore,
    private val settings: SettingsRepository,
    private val sync: FirebaseSync,
    private val diagnostics: Diagnostics,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var activeUid: String? = null
    @Volatile private var mirror: LibraryMirror? = null

    private val lastSynced = ConcurrentHashMap<SyncKind, Long>()
    private val lastErrors = ConcurrentHashMap<SyncKind, String>()

    init {
        // Lifecycle observers must be registered on the main thread; this singleton may not be.
        CoroutineScope(Dispatchers.Main).launch {
            ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
                // Leaving the app: hand the last position over NOW. A TV box may freeze or kill the
                // process seconds later, and "stop on the TV, carry on in bed" depends on this write.
                override fun onStop(owner: LifecycleOwner) { mirror?.flush() }
                // Coming back: start sync if it wasn't running (e.g. Firebase linked late).
                override fun onStart(owner: LifecycleOwner) { onSignedIn() }
            })
        }
    }

    /** Called after sign-in, on session restore, and whenever the app returns. Idempotent. */
    @Synchronized
    fun onSignedIn() {
        val uid = sync.uid() ?: return
        if (job?.isActive == true && activeUid == uid) return
        stop()   // a different account was linked
        val cloud = sync.libraryCloud() ?: return
        activeUid = uid
        val m = LibraryMirror(
            store, cloud,
            onError = ::reportError,
            onSynced = { lastSynced[it] = System.currentTimeMillis(); lastErrors.remove(it) },
        )
        mirror = m
        job = scope.launch {
            launch {
                store.bindAccount(uid)
                m.run()
            }
            launch { syncSettings() }
        }
    }

    fun onSignedOut() {
        stop()
        sync.signOut()
    }

    @Synchronized
    private fun stop() {
        job?.cancel()
        job = null
        mirror = null
        activeUid = null
        lastSynced.clear()
        lastErrors.clear()
    }

    /** One line per collection for "Test cloud sync": is each live subscription actually working? */
    fun status(): String {
        if (job?.isActive != true) return "Live sync isn't running on this device."
        val now = System.currentTimeMillis()
        return SyncKind.entries.joinToString("\n") { kind ->
            val name = when (kind) {
                SyncKind.PROFILE -> "Profiles"
                SyncKind.FAVORITE -> "Watchlist"
                SyncKind.HISTORY -> "Episode progress"
            }
            val at = lastSynced[kind]
            val error = lastErrors[kind]
            when {
                error != null -> "$name: retrying after $error"
                at == null -> "$name: waiting for the server"
                else -> "$name: live, last update ${(now - at) / 60_000} min ago"
            }
        }
    }

    private fun reportError(kind: SyncKind, t: Throwable) {
        if (t is CancellationException) return
        Log.w(TAG, "${kind.collection} sync error", t)
        val code = (t as? FirebaseFirestoreException)?.code?.name ?: t.javaClass.simpleName
        // Report a given fault once per outage, not on every retry.
        if (lastErrors.put(kind, code) != code) {
            diagnostics.event("sync_error", mapOf("kind" to kind.collection, "code" to code))
        }
    }

    /**
     * Quality, subtitles, stream size, up-next thresholds, density. Last write wins by updatedAt, which
     * every synced setter stamps, so comparing timestamps is loop-free. Screen calibration and cache
     * size are per-device and never travel.
     */
    private suspend fun syncSettings() {
        while (true) {
            try {
                coroutineScope {
                    var cloudTs = -1L
                    suspend fun pushIfNewer() {
                        val localTs = settings.syncedUpdatedAt()
                        if (localTs <= cloudTs) return
                        cloudTs = localTs
                        sync.pushSettings(settings.syncedSettingsMap() + ("updatedAt" to localTs))
                    }
                    val pusher = launch(start = CoroutineStart.LAZY) {
                        settings.settings.collectLatest {
                            delay(SETTINGS_DEBOUNCE_MS)   // toggles can tick quickly
                            pushIfNewer()
                        }
                    }
                    sync.settingsChanges().collect { remote ->
                        val remoteTs = (remote?.get("updatedAt") as? Number)?.toLong() ?: -1L
                        cloudTs = remoteTs
                        if (remote != null && remoteTs > settings.syncedUpdatedAt()) {
                            settings.applySyncedSettings(remote)
                        }
                        // Only push once the server has told us what it holds: a failed read must never
                        // look like "no settings yet" and overwrite the account with this device's.
                        pushIfNewer()
                        pusher.start()
                    }
                    pusher.cancel()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.w(TAG, "settings sync error", t)
            }
            delay(SETTINGS_RETRY_MS)
        }
    }

    private companion object {
        const val TAG = "LibrarySync"
        const val SETTINGS_DEBOUNCE_MS = 2_000L
        const val SETTINGS_RETRY_MS = 30_000L
    }
}
