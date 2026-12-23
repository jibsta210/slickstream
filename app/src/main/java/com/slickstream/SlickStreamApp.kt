package com.slickstream

import android.app.ActivityManager
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.slickstream.core.repository.TorrentStreamer
import com.slickstream.data.torrent.TorrentEngine
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltAndroidApp
class SlickStreamApp : Application(), ImageLoaderFactory {

    private val appIoScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO,
    )

    @Inject
    lateinit var torrentEngine: TorrentEngine

    @Inject
    lateinit var torrentStreamer: TorrentStreamer

    @Inject
    lateinit var diagnostics: com.slickstream.core.diagnostics.Diagnostics

    /** True on RAM-starved TV boxes (the common cheap Android TV) — used to shrink the image cache so a
     *  long session with big backdrops + multi-GB torrents doesn't get OOM-killed mid-playback. */
    private val lowRam: Boolean by lazy {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        am?.isLowRamDevice == true || (am?.memoryClass ?: 256) < 192
    }

    override fun onCreate() {
        super.onCreate()
        // FLIGHT RECORDER: arm the crash handler FIRST (before anything can throw) so a fatal on any
        // path — including one our try/catches miss — is written to disk with its stack + breadcrumb
        // trail, then uploaded to Firestore on the next launch. Then flush any crash from the last run.
        runCatching {
            diagnostics.installCrashRecorder()
            diagnostics.flushPendingCrash()
        }
        // Load libtorrent and warm its session + DHT at launch (off-main) so the DHT routing table is already
        // bootstrapped — and the persisted .session_state restored — by the time the user presses
        // Play. Otherwise the first stream pays session.start + DHT bootstrap on the critical path.
        // ensureStarted() is idempotent (AtomicBoolean guard), so this is safe to fire-and-forget.
        // Shortly AFTER launch: on a weak box it otherwise competes with drawing the first screen. Playing
        // sooner than that starts it on demand.
        appIoScope.launch {
            kotlinx.coroutines.delay(ENGINE_WARM_DELAY_MS)
            runCatching { torrentEngine.ensureStarted() }
        }
        // When the whole app goes to background, flush libtorrent's DHT/session state so the next
        // cold start finds peers fast even if the process is later killed.
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStop(owner: LifecycleOwner) {
                appIoScope.launch {
                    // The process may be killed any time from here: keep what each stream has so far.
                    runCatching { torrentEngine.checkpointStreaming() }
                    runCatching { torrentEngine.saveSessionState() }
                }
            }
        })
    }

    // One bounded ImageLoader for the whole app. On TV the default 25%-of-heap cache can be both
    // too big (GC churn) and back oversized ARGB_8888 backdrops; cap it and cache TMDB art (which
    // is immutable) aggressively. The cap scales DOWN on low-RAM boxes so images don't crowd out the
    // torrent/player buffers and trigger an OOM-SIGKILL mid-playback.
    override fun newImageLoader(): ImageLoader =
        ImageLoader.Builder(this)
            .crossfade(true)
            // Half the bitmap memory on RAM-starved boxes: TMDB art is opaque JPEG, so RGB_565 is
            // visually free at 10 feet and doubles how many posters the small cache can hold —
            // less GC churn and fewer re-decodes during D-pad row flings.
            .allowRgb565(lowRam)
            .memoryCache { MemoryCache.Builder(this).maxSizePercent(if (lowRam) 0.10 else 0.20).build() }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("image_cache"))
                    .maxSizeBytes(96L * 1024 * 1024)
                    .build()
            }
            .respectCacheHeaders(false)
            .build()

    /**
     * Shed memory under system pressure. Coil auto-trims its own image cache via its ComponentCallbacks,
     * and on real pressure the torrent cache is trimmed back to the size the user chose. Never below it:
     * deleting films from disk frees no RAM.
     *
     * Only the RUNNING_* levels mean pressure. UI_HIDDEN and BACKGROUND are higher numbers but arrive on
     * every press of Home; reacting to them wiped partly watched titles.
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level != ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW &&
            level != ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
        ) return
        // Via the streamer, which knows which hashes are actively streaming/warmed (protected) and
        // runs the eviction off-main.
        runCatching { torrentStreamer.onMemoryPressure() }
    }

    private companion object {
        const val ENGINE_WARM_DELAY_MS = 2_500L
    }
}
