package com.slickstream.data.download

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.slickstream.core.model.DataResult
import com.slickstream.core.model.Download
import com.slickstream.core.model.DownloadStatus
import com.slickstream.core.model.MediaDetails
import com.slickstream.core.model.MediaItem
import com.slickstream.core.model.MediaType
import com.slickstream.core.model.StreamSource
import com.slickstream.core.model.isDownloadable
import com.slickstream.core.model.StreamState
import com.slickstream.core.repository.CatalogRepository
import com.slickstream.core.repository.ProfileRepository
import com.slickstream.core.repository.SourceRepository
import com.slickstream.core.repository.TorrentStreamer
import com.slickstream.data.settings.SettingsRepository
import com.slickstream.data.settings.QualityPreference
import com.slickstream.data.source.ImdbIdResolver
import com.slickstream.data.source.StreamPicker
import com.slickstream.data.local.dao.DownloadDao
import com.slickstream.data.local.entity.DownloadEntity
import com.slickstream.data.torrent.TorrentCacheManager
import com.slickstream.data.torrent.TorrentEngine
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Orchestrates OFFLINE downloads (movies / episodes / seasons). One at a time, queued.
 *
 * Each item resolves to a source at the user's DOWNLOAD quality+size (separate from streaming), then:
 *  - a TORRENT source is driven to a FULL download via [TorrentStreamer] and PINNED so the LRU cache
 *    never evicts it — the finished file plays offline via file:// with no swarm;
 *  - a DIRECT/RD source is HTTP-downloaded to the downloads dir.
 * Progress is written to [DownloadDao]; the Downloads UI observes it. A finished download stores a
 * local [Download.filePath] that the player uses to play with the network off.
 */
@Singleton
class DownloadManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dao: DownloadDao,
    private val sourceRepository: SourceRepository,
    private val catalogRepository: CatalogRepository,
    private val torrentStreamer: TorrentStreamer,
    private val engine: TorrentEngine,
    private val cache: TorrentCacheManager,
    private val settings: SettingsRepository,
    private val profiles: ProfileRepository,
    private val deviceProfile: com.slickstream.core.common.DeviceProfile,
    private val imdbIdResolver: ImdbIdResolver,
    private val network: NetworkMonitor,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val workLock = Mutex()
    // Explicit read timeout so a stalled/slow-drip direct host can't jam the one-at-a-time queue: a
    // gap longer than this throws, the failover loop advances, and workLock is released.
    private val http by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
            .build()
    }

    /** key -> its running/queued worker Job, so delete() can actually STOP an in-flight download
     *  (cancel → the streamer flow's awaitClose pauses the torrent) instead of letting it keep eating
     *  bandwidth and re-pinning the hash we just evicted. */
    private val activeJobs = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Job>()

    /** Bring up the foreground service so downloads survive the app being backgrounded / screen off.
     *  Safe to call repeatedly; the service self-stops once the queue drains. Called from every entry
     *  point that enqueues work (user tap or launch resume) — all foreground-initiated, so Android 12+
     *  background-start limits don't bite. */
    private fun ensureService() {
        runCatching {
            ContextCompat.startForegroundService(context, Intent(context, DownloadService::class.java))
        }.onFailure { Log.w(TAG, "startForegroundService failed", it) }
    }

    private val downloadsDir: File by lazy {
        (context.getExternalFilesDir("downloads") ?: File(context.filesDir, "downloads")).apply { mkdirs() }
    }

    /** True while the queue sits still for lack of a network, so the service can let the device sleep. */
    private val _waitingForNetwork = MutableStateFlow(false)
    val waitingForNetwork: StateFlow<Boolean> = _waitingForNetwork.asStateFlow()

    /** Download key -> what the user can do about its failure. */
    private val failureNotes = MutableStateFlow<Map<String, String>>(emptyMap())

    /** Live list of downloads for the Downloads screen (newest first). Mapped off-main: every progress
     *  write re-emits the whole table to each observer. */
    val downloads: Flow<List<Download>> = combine(dao.observeAll(), failureNotes) { rows, notes ->
        rows.map { row -> row.toDownload().let { it.copy(note = notes[it.key]) } }
    }.flowOn(Dispatchers.Default)

    /** Live status of one item — for the details-screen Download button. */
    fun observe(mediaId: Int, type: MediaType, season: Int?, episode: Int?): Flow<Download?> =
        dao.observe(mediaId, type, season ?: -1, episode ?: -1).map { it?.toDownload() }

    /** Resume any in-flight downloads left QUEUED/DOWNLOADING by a previous run (called at launch). */
    fun resumeInterrupted() {
        scope.launch {
            runCatching {
                // Files are listed BEFORE the rows are read, so a download created in between has a row
                // by the time its file is judged.
                val files = downloadsDir.listFiles()?.toList().orEmpty()
                val all = dao.getAll().map { it.toDownload() }
                orphanedDownloadFiles(
                    files, all.map { it.key }.toSet(), all.mapNotNull { it.filePath }.toSet(),
                ).forEach {
                    Log.w(TAG, "removing ${it.name}: no download owns it")
                    it.delete()
                }
                // JUNK SWEEP: builds before the anti-fake floors could store a 2 MB fake as COMPLETED
                // ("Downloaded" that plays seconds of junk). Purge the junk artifacts and RE-QUEUE — the
                // user asked for this title, and with the floors + failover it now lands a real source.
                //
                // Gate on the FIXED ABSOLUTE_MIN_BYTES (10 MB), NOT the runtime-aware minBytesFor: that
                // makes a TMDB call which FAILS offline and then returns the higher static CEILING, so on
                // a plane the sweep would flag a legit short download (a 20 MB Bluey episode) as junk and
                // DELETE it — unrecoverable with no network. Every real completed file is ≥ its
                // download-time floor ≥ ABSOLUTE_MIN_BYTES, so <10 MB can only be pre-fix junk. No network.
                val junk = all.filter { it.isComplete && it.totalBytes in 1 until ABSOLUTE_MIN_BYTES }
                val junkKeys = junk.map { it.key }.toSet()
                // Protect the hash of EVERY non-junk row (any status), not just completed ones — an
                // in-progress season-pack sibling shares the torrent and must not lose its files.
                val keepHashes = all.filter { it.key !in junkKeys }.mapNotNull { it.infoHash }.toSet()
                junk.forEach { j ->
                    Log.w(TAG, "junk sweep: re-queueing ${j.key} (${j.totalBytes} B)")
                    // Same season-pack guard as delete(): never evict a hash a good sibling still uses.
                    j.infoHash?.takeIf { it !in keepHashes }?.let { runCatching { cache.unpin(it); cache.evict(it) } }
                    j.filePath?.let { p -> if (p.startsWith(downloadsDir.absolutePath)) runCatching { File(p).delete() } }
                    dao.upsert(DownloadEntity.from(j.copy(
                        status = DownloadStatus.QUEUED, downloadedBytes = 0L, totalBytes = 0L,
                        filePath = null, infoHash = null, magnetUri = null, fileIndex = null, directUrl = null,
                    )))
                }
                val pending = all.filter { it.status == DownloadStatus.QUEUED || it.status == DownloadStatus.DOWNLOADING } + junk
                if (pending.isNotEmpty()) {
                    ensureService()
                    pending.forEach { kick(it) }
                }
            }.onFailure { Log.w(TAG, "resumeInterrupted failed", it) }
        }
    }

    /** Queue a movie or a single episode. Returns immediately; work runs on the queue. */
    fun download(item: MediaItem, season: Int? = null, episode: Int? = null, episodeLabel: String? = null) {
        scope.launch {
            runCatching {
                // Idempotent: a repeat tap (or "Download season" re-run over already-saved episodes) must
                // NOT wipe an in-flight/finished row back to QUEUED. Only (re)start when absent or FAILED.
                val existing = dao.get(item.id, item.mediaType, season ?: -1, episode ?: -1)?.toDownload()
                if (existing != null && existing.status != DownloadStatus.FAILED) {
                    if (existing.status == DownloadStatus.QUEUED) { ensureService(); kick(existing) }
                    return@launch
                }
                val profileId = profiles.currentProfileId()
                val subtitle = when {
                    season != null && episode != null ->
                        "S$season · E$episode" + (episodeLabel?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: "")
                    else -> ""
                }
                val row = DownloadEntity(
                    mediaId = item.id, mediaType = item.mediaType, season = season ?: -1, episode = episode ?: -1,
                    title = item.title, subtitle = subtitle, posterUrl = item.posterUrl, backdropUrl = item.backdropUrl,
                    overview = item.overview, quality = "", sizeBytes = 0L, infoHash = null, magnetUri = null,
                    directUrl = null, filePath = null, status = DownloadStatus.QUEUED.name,
                    downloadedBytes = 0L, totalBytes = 0L, addedAt = System.currentTimeMillis(), profileId = profileId,
                )
                dao.upsert(row)
                ensureService()
                kick(row.toDownload())
            }.onFailure { Log.w(TAG, "download($item) failed", it) }
        }
    }

    /** Queue every AIRED episode of a season. */
    fun downloadSeason(show: MediaItem, seasonNumber: Int) {
        scope.launch {
            runCatching {
                val eps = (catalogRepository.getEpisodes(show.id, seasonNumber) as? DataResult.Success)?.data ?: return@launch
                // Skip episodes with a FUTURE air date — they have no sources yet and would just pile up
                // as FAILED rows. Unknown (null) air dates are kept (some shows omit them). Same
                // predicate the download UI gates/aggregates use — keep them in sync.
                eps.filter { it.isDownloadable() }
                    .forEach { ep -> download(show, seasonNumber, ep.episodeNumber, ep.name) }
            }.onFailure { Log.w(TAG, "downloadSeason failed", it) }
        }
    }

    /** Retry a FAILED (or any) download in place: reset the row to QUEUED, clear the dead source, and
     *  re-enqueue — no need to delete and re-navigate to the title. */
    fun retry(d: Download) {
        scope.launch {
            runCatching {
                val reset = d.copy(
                    status = DownloadStatus.QUEUED, downloadedBytes = 0L, totalBytes = 0L,
                    filePath = null, infoHash = null, magnetUri = null, fileIndex = null, directUrl = null,
                )
                dao.upsert(DownloadEntity.from(reset))
                ensureService()
                kick(reset)
            }.onFailure { Log.w(TAG, "retry(${d.key}) failed", it) }
        }
    }

    /**
     * Android 15 has cut off our background time. Stop working, leave the rows QUEUED, and carry on the
     * next time the user opens the app, which also resets the limit.
     */
    fun pauseForSystemLimit() {
        val jobs = activeJobs.values.toList()
        jobs.forEach { it.cancel() }
        scope.launch {
            withTimeoutOrNull(WORKER_STOP_TIMEOUT_MS) { jobs.joinAll() }
            runCatching {
                dao.getAll().map { it.toDownload() }
                    .filter { it.status == DownloadStatus.DOWNLOADING }
                    .forEach { setStatus(it, DownloadStatus.QUEUED) }
            }.onFailure { Log.w(TAG, "pauseForSystemLimit failed", it) }
            withContext(Dispatchers.Main) {
                val lifecycle = ProcessLifecycleOwner.get().lifecycle
                lifecycle.addObserver(object : DefaultLifecycleObserver {
                    override fun onStart(owner: LifecycleOwner) {
                        lifecycle.removeObserver(this)
                        resumeInterrupted()
                    }
                })
            }
        }
    }

    /** Delete a download: STOP it if running, then unpin + remove its files + drop the row. */
    suspend fun delete(d: Download) = withContext(Dispatchers.IO) {
        runCatching {
            // Cancel first so the worker stops writing progress / re-pinning as we tear the row down.
            val worker = activeJobs.remove(d.key)
            worker?.cancel()
            // The caller's copy may be older than the row: the worker can have picked a source (and pinned
            // it) while the "delete?" question was on screen.
            val hashes = setOfNotNull(
                d.infoHash,
                dao.get(d.mediaId, d.mediaType, d.season ?: -1, d.episode ?: -1)?.infoHash,
            )
            // Drop the row BEFORE deciding on eviction so the still-referenced check below sees the
            // remaining rows only.
            dao.deleteByKey(d.mediaId, d.mediaType, d.season ?: -1, d.episode ?: -1)
            setNote(d.key, null)
            // Let the worker let go of its file. Bounded: it may be inside a blocking socket read, after
            // which it stops without touching the disk again.
            worker?.let { withTimeoutOrNull(WORKER_STOP_TIMEOUT_MS) { it.join() } }
            hashes.forEach { hash ->
                // SEASON-PACK GUARD: every episode downloaded from one pack shares this infoHash, and
                // evict() deletes ALL of the torrent's files. Only unpin+evict when no other download
                // row still references the hash — otherwise deleting E02 would nuke E01's finished file.
                val stillReferenced = hashUsedByOtherRow(hash, d.key)
                if (!stillReferenced) {
                    cache.unpin(hash)
                    // Playback may currently own the same cached torrent. Never delete its backing file;
                    // once unpinned it becomes normal LRU data and the next budget pass can remove it.
                    if (!torrentStreamer.isStreaming(hash)) cache.evict(hash)
                }
            }
            // By key, not by the row's path: while a torrent is being saved that still points at the cache.
            deleteLocalFiles(d.key)
        }
    }

    /** Everything in the downloads dir that belongs to [key]: the video, a partial, its resume info. */
    private fun deleteLocalFiles(key: String) {
        downloadsDir.listFiles()?.filter { downloadKeyOf(it) == key }?.forEach { it.delete() }
    }

    private fun setNote(key: String, note: String?) =
        failureNotes.update { if (note == null) it - key else it + (key to note) }

    /** The local file path to play offline, or null if not (yet) downloaded. */
    suspend fun completedFilePath(mediaId: Int, type: MediaType, season: Int?, episode: Int?): String? =
        dao.get(mediaId, type, season ?: -1, episode ?: -1)
            ?.toDownload()?.takeIf { it.isComplete }?.filePath

    /** The full completed download row (title/poster/path), or null. Lets the player render + play a
     *  downloaded title with NO network — the row carries everything, so no TMDB fetch is needed. */
    suspend fun completedDownload(mediaId: Int, type: MediaType, season: Int?, episode: Int?): Download? =
        dao.get(mediaId, type, season ?: -1, episode ?: -1)?.toDownload()?.takeIf { it.isComplete }

    // --- queue worker --------------------------------------------------------

    private fun kick(d: Download) {
        // One worker per key, ATOMICALLY. A plain containsKey→put is check-then-act: a double-tap (or
        // a tap racing launch-resume) could slip two workers through, and the second put would
        // overwrite the first job so delete() cancelled the wrong one. LAZY start = the loser of
        // putIfAbsent never runs at all.
        val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            workLock.withLock {
                // Re-read the freshest state; skip if already done or removed.
                val cur = dao.get(d.mediaId, d.mediaType, d.season ?: -1, d.episode ?: -1)?.toDownload() ?: return@withLock
                if (cur.isComplete) return@withLock
                runCatching { runDownload(cur) }.onFailure {
                    // A cancelled worker (delete()/shutdown) must propagate, not be recorded as FAILED
                    // on a row that's being torn down.
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    Log.w(TAG, "runDownload failed for ${cur.key}", it)
                    setStatus(cur, DownloadStatus.FAILED)
                }
            }
        }
        if (activeJobs.putIfAbsent(d.key, job) != null) {
            job.cancel()   // never started (LAZY) — a worker for this key already exists
            return
        }
        job.invokeOnCompletion { activeJobs.remove(d.key, job) }
        job.start()
    }

    private suspend fun runDownload(first: Download) {
        setNote(first.key, null)
        var d = first
        while (true) {
            awaitNetwork()
            try {
                if (tryAllSources(d)) return
                if (network.isOnline()) break
            } catch (e: WaitingForNetworkException) {
                Log.i(TAG, "${d.key}: network lost, will continue when it is back (${e.cause?.message})")
            } catch (e: NotEnoughSpaceException) {
                Log.w(TAG, "${d.key}: ${e.message}")
                fail(d, NOT_ENOUGH_SPACE_NOTE)
                return
            }
            // Offline: keep the row's source and its bytes, and go again once there is a network.
            d = dao.get(d.mediaId, d.mediaType, d.season ?: -1, d.episode ?: -1)?.toDownload() ?: return
            setStatus(d, DownloadStatus.QUEUED)
            delay(NETWORK_SETTLE_MS)
        }
        fail(d, null)
    }

    private suspend fun fail(d: Download, note: String?) {
        deleteLocalFiles(d.key)   // a partial is no use to a failed row: retry picks a source afresh
        setNote(d.key, note)
        setStatus(d.copy(downloadedBytes = 0L, totalBytes = 0L), DownloadStatus.FAILED)
    }

    private suspend fun awaitNetwork() {
        if (network.isOnline()) return
        _waitingForNetwork.value = true
        try {
            network.awaitOnline()
        } finally {
            _waitingForNetwork.value = false
        }
    }

    /** True once one source is saved. False when every candidate failed on its own merits. */
    private suspend fun tryAllSources(d: Download): Boolean {
        // FAILOVER: new releases are riddled with fake/decoy sources (a 2 MB "movie" that downloads to
        // an honest 100%). One junk source must advance to the next-best candidate, not strand the row
        // as FAILED — and NEVER be presented as Downloaded. Each attempt persists its source + resets
        // progress so the UI never shows a stale size from a junk try. User cancellation (delete())
        // rethrows and stops the loop; only real failures fail over.
        val minBytes = minBytesFor(d)
        val tried = mutableSetOf<String>()
        suspend fun attempt(source: StreamSource, resuming: Boolean = false): Boolean {
            tried += source.attemptKey()
            val withSource = d.copy(
                quality = source.quality, sizeBytes = source.sizeBytes ?: 0L,
                infoHash = source.infoHash.takeIf { !source.isDirect }, magnetUri = source.magnetUri.takeIf { it.isNotBlank() },
                fileIndex = source.fileIndex.takeIf { !source.isDirect },
                directUrl = source.directUrl, status = DownloadStatus.DOWNLOADING,
                downloadedBytes = if (resuming) d.downloadedBytes else 0L,
                totalBytes = if (resuming) d.totalBytes else 0L,
                filePath = null,
            )
            dao.upsert(DownloadEntity.from(withSource))
            return try {
                if (source.isDirect) downloadDirect(withSource, source, minBytes) else downloadTorrent(withSource, source, minBytes)
                true
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: NotEnoughSpaceException) {
                throw e
            } catch (e: WaitingForNetworkException) {
                throw e
            } catch (e: Exception) {
                if (e !is SourceRejectedException && !network.isOnline()) throw WaitingForNetworkException(e)
                Log.w(TAG, "source failed for ${d.key} (${source.provider} ${source.quality} ${source.sizeBytes ?: "?"}B): ${e.message}")
                false
            }
        }
        // Resume path first (the persisted source), then fresh ranked candidates. Details fetched to
        // renumber the resumed source are handed on, so a failed resume doesn't ask TMDB a second time.
        var details: MediaDetails? = null
        d.pickedSource()?.let { picked ->
            val resume = if (picked.expectedSeason != null && picked.expectedEpisode != null) {
                details = detailsFor(d)
                inIndexerNumbering(picked, details)
            } else {
                picked
            }
            if (attempt(resume, resuming = true)) return true
        }
        for (source in resolveCandidates(d, minBytes, details)) {
            if (source.attemptKey() in tried) continue
            if (attempt(source)) return true
        }
        return false
    }

    /** Identity of an attempt for the failover tried-set: URL for directs, infoHash for torrents. */
    private fun StreamSource.attemptKey(): String = directUrl ?: infoHash

    private fun Download.pickedSource(): StreamSource? {
        // Rebuild the source from what we stored (resume path) — torrent has infoHash+magnet, direct has url.
        if (directUrl != null) {
            // infoHash is null for persisted directs (only torrents store it) and unused on the direct
            // path — attemptKey() and the player key directs off the URL. Don't let it block the resume.
            return StreamSource(title = title, magnetUri = "", infoHash = infoHash ?: "", quality = quality,
                sizeBytes = sizeBytes.takeIf { it > 0 }, seeders = null, provider = "Download", directUrl = directUrl)
        }
        if (infoHash != null && !magnetUri.isNullOrBlank()) {
            // Carry the stored fileIndex so a resumed SEASON-PACK episode re-selects the exact file
            // instead of the largest one (which would silently download the wrong episode).
            return StreamSource(title = title, magnetUri = magnetUri, infoHash = infoHash, quality = quality,
                sizeBytes = sizeBytes.takeIf { it > 0 }, seeders = null, provider = "Download", fileIndex = fileIndex,
                expectedSeason = season, expectedEpisode = episode)
        }
        return null
    }

    /**
     * The persisted resume source with its season put back into the numbering its infoHash + fileIndex
     * were chosen in. The row stores TMDB (season, episode) — the app's key — but the torrent came from an
     * indexer queried in IMDB numbering. Measured case: "Monster: The Lizzie Borden Story" is TMDB S1 but
     * IMDB tt13207736 S4; resuming a complete "Monster" pack with expectedSeason = 1 would let the engine's
     * filename match pick DAHMER's S01E01 over the stored, correct fileIndex. So the engine gets the IMDB
     * season as expectedSeason and the TMDB season as [StreamSource.alternateSeason], exactly as a fresh
     * resolve would hand it over.
     *
     * Titles whose TMDB record has an imdb id map to themselves (no Cinemeta call). With no details this
     * returns [picked] unchanged — the pre-mapping behaviour, right for every title TMDB has an id for.
     *
     * A title TMDB has NO id for whose mapping can't be established right now (Cinemeta down or slow) is
     * the dangerous case: its TMDB numbers are exactly the ones that name a DIFFERENT show inside a
     * multi-season pack. So the episode identity is dropped and the engine uses the stored fileIndex —
     * the index this very torrent was picked with — instead of a filename match in the wrong numbering.
     * No stored index means the engine refuses an ambiguous pack, and the download fails over honestly.
     */
    private suspend fun inIndexerNumbering(picked: StreamSource, details: MediaDetails?): StreamSource {
        val season = picked.expectedSeason ?: return picked
        val episode = picked.expectedEpisode ?: return picked
        if (details == null) return picked
        val unmapped = if (details.imdbId.isNullOrBlank()) {
            picked.copy(expectedSeason = null, expectedEpisode = null)
        } else {
            picked
        }
        val coords = try {
            // Bounded like minBytesFor: this runs while holding workLock.
            kotlinx.coroutines.withTimeoutOrNull(TMDB_LOOKUP_TIMEOUT_MS) {
                imdbIdResolver.coordinates(details, season, episode)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        } ?: return unmapped
        val imdbSeason = coords.season ?: return unmapped
        return picked.copy(
            expectedSeason = imdbSeason,
            expectedEpisode = coords.episode ?: episode,
            alternateSeason = season.takeIf { it != imdbSeason },
        )
    }

    /** TMDB details for [d], or null on failure/timeout (bounded: runs while holding workLock).
     *  Cancellation (delete()/shutdown) propagates. */
    private suspend fun detailsFor(d: Download): MediaDetails? = try {
        kotlinx.coroutines.withTimeoutOrNull(TMDB_LOOKUP_TIMEOUT_MS) {
            (catalogRepository.getDetails(d.mediaId, d.mediaType) as? DataResult.Success)?.data
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    /** Resolve once, then rank up to [MAX_SOURCE_ATTEMPTS] candidates by repeatedly asking the SAME
     *  picker the player trusts (pick best → remove → pick next), so failover order == picker order.
     *  The [minBytesFor] floor makes SMALLEST mean "smallest REAL release": a 2 MB fake no longer wins
     *  the min-size sort just because it's tiny. [knownDetails] (from the resume path) skips a repeat
     *  TMDB fetch. */
    private suspend fun resolveCandidates(
        d: Download,
        minBytes: Long,
        knownDetails: MediaDetails? = null,
    ): List<StreamSource> {
        val details: MediaDetails = knownDetails
            ?: (catalogRepository.getDetails(d.mediaId, d.mediaType) as? DataResult.Success)?.data
            ?: return emptyList()
        val list = (sourceRepository.resolve(details, d.season, d.episode) as? DataResult.Success)?.data ?: return emptyList()
        if (list.isEmpty()) return emptyList()
        val s = settings.current()
        // Clamp downloads to what the panel can show too — a 4K file on a 1080p device wastes GBs of
        // storage and often can't hardware-decode (black screen). Same rule as streaming.
        val cap = minOf(s.downloadQuality.maxTier, deviceProfile.maxDisplayTier)
        val capped = list.filter { QualityPreference.tierOf(it.quality) <= cap }.ifEmpty { list }
        val pool = capped.toMutableList()
        val ranked = mutableListOf<StreamSource>()
        while (ranked.size < MAX_SOURCE_ATTEMPTS && pool.isNotEmpty()) {
            val next = StreamPicker.pick(pool, cap, s.downloadSize, engine.isLowPower, minBytes) ?: break
            ranked += next
            if (!pool.remove(next)) break   // defensive: picker returned something not in the pool
        }
        return ranked
    }

    /** Anti-fake floor for this download, RUNTIME-AWARE so legit short-form content is never rejected.
     *  ~1 MB/min is far below any real encode (480p x265 runs 2–4 MB/min), so a 7-minute kids episode
     *  (Bluey/Peppa, ~20 MB real) or a Pixar short passes, while the 2 MB fake class never does (10 MB
     *  absolute floor). Unknown runtime falls back to conservative static ceilings (150 MB movie /
     *  40 MB standard episode); known runtime is capped at those same ceilings so a 3-hour epic doesn't
     *  demand more. */
    private suspend fun minBytesFor(d: Download): Long {
        val isEpisode = (d.episode ?: -1) >= 0
        val ceiling = if (isEpisode) EPISODE_MIN_BYTES else MOVIE_MIN_BYTES
        // Bounded so a hung TMDB request can't pin workLock (this runs inside the one-at-a-time queue).
        // On timeout/failure the runtime is unknown → the static ceiling, same as the offline case.
        val runtimeMin: Int? = kotlinx.coroutines.withTimeoutOrNull(TMDB_LOOKUP_TIMEOUT_MS) {
            runCatching {
                if (isEpisode) {
                    (catalogRepository.getEpisodes(d.mediaId, d.season ?: -1) as? DataResult.Success)
                        ?.data?.firstOrNull { it.episodeNumber == d.episode }?.runtimeMinutes
                } else {
                    (catalogRepository.getDetails(d.mediaId, d.mediaType) as? DataResult.Success)
                        ?.data?.runtimeMinutes
                }
            }.getOrNull()
        }
        return if (runtimeMin != null && runtimeMin > 0) {
            (runtimeMin * PER_MINUTE_MIN_BYTES).coerceIn(ABSOLUTE_MIN_BYTES, ceiling)
        } else ceiling
    }

    private suspend fun downloadTorrent(d: Download, source: StreamSource, minBytes: Long) {
        // Ownership from start().first() ends as soon as the final status arrives, but persisting a
        // multi-GB file continues afterward. Pin across the entire attempt so cache pressure cannot
        // delete the completed sparse file halfway through that copy.
        cache.pin(source.infoHash)
        deleteLocalFiles(d.key)   // a partial left by an earlier direct source
        try {
            downloadPinnedTorrent(d, source, minBytes)
        } catch (e: Exception) {
            // Not the swarm's fault: keep the pin and every byte, so the retry carries on from here.
            if (e !is kotlinx.coroutines.CancellationException && e !is SourceRejectedException &&
                e !is NotEnoughSpaceException && !network.isOnline()
            ) throw WaitingForNetworkException(e)
            // Cancellation is normally delete()/shutdown: retain the pin for resumable shutdown, while
            // delete() explicitly drops it after removing the row. A real failed candidate is unpinned
            // and evicted only when no sibling download still depends on the same season pack.
            if (e !is kotlinx.coroutines.CancellationException && !hashUsedByOtherRow(source.infoHash, d.key)) {
                cache.unpin(source.infoHash)
                // Fully fetched and only the copy didn't fit: leave it as ordinary cache, so a retry
                // after freeing space has nothing to download again.
                if (e is NotEnoughSpaceException && isFullyFetched(source.infoHash)) throw e
                scope.launch {
                    repeat(20) {
                        if (!torrentStreamer.isStreaming(source.infoHash)) {
                            runCatching { cache.evict(source.infoHash) }
                            return@launch
                        }
                        delay(100)
                    }
                }
            }
            throw e
        }
    }

    private suspend fun downloadPinnedTorrent(d: Download, source: StreamSource, minBytes: Long) {
        var lastWrite = 0L
        var lastBytes = -1L
        // uptimeMillis, not elapsedRealtime: time the device spent asleep says nothing about the swarm.
        var lastAdvanceAt = android.os.SystemClock.uptimeMillis()
        var completedPath: String? = null
        var spaceChecked = false
        // first { done } CANCELS the (hot, never-completing) streamer flow the instant the file is fully
        // downloaded — releasing workLock so the next queued item (e.g. the rest of a season) can run.
        // A plain collect{ return@collect } would loop forever and jam the queue. A terminal ERROR
        // throws out to the failover loop, which tries the next source.
        // concentrate=false: an offline download wants EVERY piece on disk, and nothing reads to advance a
        // moving window — so it must fetch the whole file, not just a head/playhead window.
        val finalStatus = try {
            torrentStreamer.start(source, startPositionFraction = 0f, concentrate = false, background = true)
                .onEach { status ->
                    if (status.state == StreamState.ERROR) {
                        throw java.io.IOException(status.errorMessage ?: "torrent error")
                    }
                    // FAKE-TORRENT GUARD: totalBytes is the SELECTED file's real size (or the advertised
                    // size pre-metadata). Fake torrents ship a ~2 MB decoy .mkv that dodges the "sample"
                    // name check, downloads to an honest 100%, and looked Downloaded. A movie can't be
                    // 2 MB — abort the moment the size is known instead of saving junk.
                    if (status.totalBytes in 1 until minBytes) {
                        throw SourceRejectedException("selected file too small to be real (${status.totalBytes} B < $minBytes B)")
                    }
                    // Once the file is selected (before that, totalBytes is only what the indexer claimed).
                    if (!spaceChecked && engine.fileLength(source.infoHash) > 0L) {
                        spaceChecked = true
                        val total = engine.fileLength(source.infoHash)
                        val onDisk = engine.filePath(source.infoHash)?.let { cache.allocatedBytes(File(it)) } ?: 0L
                        requireSpace(toFetch = (total - onDisk).coerceAtLeast(0L), toCopy = total)
                    }
                    if (status.progress >= 0.999f && status.totalBytes > 0) {
                        // Capture while this flow still owns the hash/file selection. A player may
                        // select another episode from the pack immediately after first{} cancels us.
                        completedPath = engine.filePath(source.infoHash)
                    }
                    // STALL GUARD: many fakes resolve metadata then deliver nothing (fabricated seeder
                    // counts, dead swarm). Without an escape, first{} would hang forever, holding
                    // workLock and jamming every queued download behind this one.
                    // Having no network is not a dead swarm: the clock only runs while there is one.
                    val online = network.isOnline()
                    _waitingForNetwork.value = !online
                    val uptime = android.os.SystemClock.uptimeMillis()
                    if (status.downloadedBytes > lastBytes || !online) {
                        lastBytes = maxOf(lastBytes, status.downloadedBytes); lastAdvanceAt = uptime
                    } else if (uptime - lastAdvanceAt > STALL_TIMEOUT_MS) {
                        throw java.io.IOException("no progress in ${STALL_TIMEOUT_MS / 60_000} min — dead swarm")
                    }
                    val now = System.currentTimeMillis()
                    if (now - lastWrite > PROGRESS_WRITE_MS) {
                        lastWrite = now
                        dao.updateProgress(
                            d.mediaId, d.mediaType, d.season ?: -1, d.episode ?: -1,
                            (if (online) DownloadStatus.DOWNLOADING else DownloadStatus.QUEUED).name,
                            status.downloadedBytes, status.totalBytes,
                            engine.filePath(source.infoHash),
                        )
                    }
                }
                .first { it.progress >= 0.999f && it.totalBytes > 0 }
                // Belt-and-braces: never mark a sub-floor file COMPLETED. Inside the try so the same
                // guarded cleanup below applies.
                .also { fin ->
                    if (fin.totalBytes < minBytes) {
                        throw SourceRejectedException("downloaded file too small to be real (${fin.totalBytes} B < $minBytes B)")
                    }
                }
        } finally {
            _waitingForNetwork.value = false
        }
        // DURABLE RELOCATION: the torrent's file lives in the app CACHE dir, which the OS can reclaim
        // under storage pressure — so "downloaded for the plane" could silently vanish. Copy it into the
        // persistent downloads dir (same place direct downloads land) and point the row THERE, so offline
        // playback reads a file the system won't delete. A short/failed copy is treated as an attempt
        // failure (failover tries the next source) rather than a bogus COMPLETED.
        val src = completedPath?.let { File(it) }
            ?: throw java.io.IOException("engine reported no file for completed torrent")
        val ext = src.name.substringAfterLast('.', "mkv")
        val dest = File(downloadsDir, "${d.key}.$ext")
        requireSpace(toFetch = 0L, toCopy = src.length())   // hours may have passed since the first check
        // Until the COMPLETED row is written nothing owns dest, so any exit before that removes it.
        try {
            copyCancellable(src, dest)
            if (dest.length() < minBytes || dest.length() < src.length()) {
                throw IOException("persisted copy incomplete (${dest.length()} of ${src.length()} B)")
            }
            // We now own a durable copy, so the cache torrent no longer needs protection — unpin and let the
            // LRU reclaim it normally. Do NOT evict: a season-pack sibling may still be downloading from the
            // same torrent, and evict() deletes ALL the torrent's files.
            // NonCancellable: a cancel landing on the commit must not leave a COMPLETED row whose file the
            // catch below then deletes.
            withContext(NonCancellable) {
                dao.updateProgress(
                    d.mediaId, d.mediaType, d.season ?: -1, d.episode ?: -1,
                    DownloadStatus.COMPLETED.name, finalStatus.totalBytes, finalStatus.totalBytes,
                    dest.absolutePath,
                )
            }
        } catch (t: Throwable) {
            runCatching { dest.delete() }
            if (isOutOfSpace(t)) throw NotEnoughSpaceException("disk filled while saving")
            throw t
        }
        // The durable row is committed. Keep the cache pinned only if another non-durable/legacy row
        // still relies on this same hash.
        if (!hashUsedByOtherRow(source.infoHash, d.key)) runCatching { cache.unpin(source.infoHash) }
    }

    /** Every byte of the selected file is physically on disk. */
    private fun isFullyFetched(hash: String): Boolean = engine.snapshot(hash)?.isFinished == true

    /** Make sure the rest of a file and its durable copy fit, clearing old cache first if they don't. */
    private suspend fun requireSpace(toFetch: Long, toCopy: Long) {
        if (shortfall(toFetch, toCopy) == 0L) return
        torrentStreamer.makeRoom(toFetch + toCopy)
        val missing = shortfall(toFetch, toCopy)
        if (missing > 0L) throw NotEnoughSpaceException("$missing more bytes of storage needed")
    }

    private fun shortfall(toFetch: Long, toCopy: Long): Long {
        val cacheDir = context.cacheDir
        if (downloadsDir.totalSpace <= 0L || cacheDir.totalSpace <= 0L) return 0L   // unreadable: just try
        return storageShortfall(
            toFetch, toCopy, cacheDir.usableSpace, downloadsDir.usableSpace,
            sameVolume = cacheDir.totalSpace == downloadsDir.totalSpace, margin = SPACE_MARGIN_BYTES,
        )
    }

    /**
     * Fetch a direct/RD file, continuing a partial of the same URL if one is on disk. A dropped
     * connection continues where it stopped; the partial is only thrown away when the source turns out to
     * be bad, changes under us, or is swapped for another one.
     */
    private suspend fun downloadDirect(d: Download, source: StreamSource, minBytes: Long) {
        val url = source.directUrl ?: return
        // Keep the real container extension so ExoPlayer infers the right extractor for offline play
        // (a downloaded .mkv saved as .mp4 could mis-sniff). Fall back to mp4 when the URL has none.
        val ext = url.substringBefore('?').substringAfterLast('.', "")
            .lowercase().takeIf { it in setOf("mp4", "mkv", "webm", "mov", "m4v", "avi", "ts") } ?: "mp4"
        val out = File(downloadsDir, "${d.key}.$ext")
        val infoFile = File(downloadsDir, "${d.key}.partial")
        var info = runCatching { infoFile.takeIf { it.exists() }?.readText() }.getOrNull()
            ?.let { PartialInfo.decode(it) }?.takeIf { it.url == url && out.length() > 0L }
        if (info == null) deleteLocalFiles(d.key)

        var failures = 0
        while (true) {
            val before = out.length()
            try {
                val done = transferDirect(d, source, url, out, info, minBytes) { fresh ->
                    info = fresh
                    infoFile.writeText(fresh.encode())
                }
                if (done) break
                info = null
                deleteLocalFiles(d.key)
                if (++failures > MAX_DIRECT_RETRIES) throw SourceRejectedException("file keeps changing")
            } catch (e: SourceRejectedException) {
                deleteLocalFiles(d.key)
                throw e
            } catch (e: NotEnoughSpaceException) {
                throw e
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                if (isOutOfSpace(e)) throw NotEnoughSpaceException("disk filled while downloading")
                val have = out.length()
                if (!network.isOnline()) {
                    if (have == 0L) throw WaitingForNetworkException(e)
                    // Wait right here rather than going back through the row, which doesn't store the
                    // request headers some hosts insist on.
                    setStatus(d.copy(downloadedBytes = have, totalBytes = info?.total ?: 0L), DownloadStatus.QUEUED)
                    awaitNetwork()
                    delay(NETWORK_SETTLE_MS)
                    continue
                }
                if (have == 0L) throw e   // never delivered anything: a dead link, not a dropped one
                if (have - before >= RETRY_RESET_BYTES) failures = 0
                if (++failures > MAX_DIRECT_RETRIES) throw e
                Log.i(TAG, "${d.key}: connection dropped at $have B, continuing ($failures): ${e.message}")
                delay(DIRECT_RETRY_BASE_MS shl (failures - 1))
            }
        }
        val size = out.length()
        dao.updateProgress(d.mediaId, d.mediaType, d.season ?: -1, d.episode ?: -1,
            DownloadStatus.COMPLETED.name, size, size, out.absolutePath)
        infoFile.delete()
    }

    /** One request. True when [out] is complete, false when the partial is stale and must be dropped. */
    private suspend fun transferDirect(
        d: Download,
        source: StreamSource,
        url: String,
        out: File,
        info: PartialInfo?,
        minBytes: Long,
        onFileStarted: (PartialInfo) -> Unit,
    ): Boolean {
        currentCoroutineContext().ensureActive()   // never re-create a file delete() has just removed
        val have = if (info != null) out.length() else 0L
        if (info != null && info.total > 0L && have == info.total) return true
        val req = Request.Builder().url(url).apply {
            source.requestHeaders.forEach { (k, v) -> if (k.isNotBlank() && v.isNotBlank()) header(k, v) }
            header("Accept-Encoding", "identity")   // byte offsets must mean file bytes
            if (have > 0L) {
                header("Range", "bytes=$have-")
                info?.validator?.let { header("If-Range", it) }
            }
        }.build()
        http.newCall(req).execute().use { resp ->
            val plan = planTransfer(
                resp.code, have, info?.total ?: 0L, resp.header("Content-Range"), resp.body?.contentLength() ?: -1L,
            )
            val append: Boolean
            val total: Long
            when (plan) {
                TransferPlan.AlreadyComplete -> return true
                TransferPlan.StartOver -> return false
                is TransferPlan.Reject -> throw SourceRejectedException(plan.reason)
                is TransferPlan.Retry -> throw IOException(plan.reason)
                is TransferPlan.Append -> { append = true; total = plan.total }
                is TransferPlan.WriteFromStart -> { append = false; total = plan.total }
            }
            val body = resp.body ?: throw IOException("empty body")
            // DEAD/PLACEHOLDER GUARD: expired RD links and "configure this addon" placeholders come
            // back HTTP 200 with an HTML/JSON body — that used to be saved as a 2 MB ".mp4" and
            // shown as Downloaded. Reject non-media bodies and implausibly small advertised sizes
            // BEFORE wasting the transfer.
            val ct = body.contentType()?.toString()?.lowercase() ?: ""
            if (ct.startsWith("text/") || ct.contains("json") || ct.contains("xml") || ct.contains("html")) {
                throw SourceRejectedException("non-media response: $ct")
            }
            if (total in 1 until minBytes) {
                throw SourceRejectedException("response too small to be real ($total B < $minBytes B)")
            }
            var downloaded = if (append) have else 0L
            if (!append) out.delete()
            if (total > 0L) requireSpace(toFetch = 0L, toCopy = total - downloaded)
            if (!append) {
                onFileStarted(PartialInfo(url, total, rangeValidator(resp.header("ETag"), resp.header("Last-Modified"))))
            }
            val shownTotal = total.takeIf { it > 0L } ?: d.sizeBytes
            var lastWrite = 0L
            var sincePause = 0L
            body.byteStream().use { input ->
                FileOutputStream(out, append).use { output ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buf); if (n < 0) break
                        output.write(buf, 0, n); downloaded += n
                        // Give way to a stream being watched, like a torrent download does.
                        sincePause += n
                        if (sincePause >= PACED_CHUNK_BYTES) {
                            sincePause = 0L
                            if (torrentStreamer.isPlaybackDownloading()) delay(PACED_CHUNK_DELAY_MS)
                        }
                        val now = System.currentTimeMillis()
                        if (now - lastWrite > PROGRESS_WRITE_MS) {
                            lastWrite = now
                            dao.updateProgress(d.mediaId, d.mediaType, d.season ?: -1, d.episode ?: -1,
                                DownloadStatus.DOWNLOADING.name, downloaded, shownTotal, out.absolutePath)
                        }
                    }
                }
            }
            if (total > 0L && downloaded < total) throw IOException("connection closed at $downloaded of $total B")
            // ACTUAL-size floor: catches sources that lie in their metadata (advertise 2 GB, deliver
            // 2 MB) and chunked responses with no Content-Length. Never present junk as Downloaded.
            if (downloaded < minBytes) {
                throw SourceRejectedException("downloaded file too small to be real ($downloaded B < $minBytes B)")
            }
            return true
        }
    }

    /** True when another row still needs cache bytes for [hash]. New completed downloads have durable
     *  copies and do not keep a season pack pinned forever; legacy completed rows whose path still lives
     *  outside [downloadsDir], plus queued/downloading siblings, remain protected. */
    private suspend fun hashUsedByOtherRow(hash: String, exceptKey: String): Boolean =
        dao.getAll().any { row ->
            if (row.infoHash != hash || row.toDownload().key == exceptKey) return@any false
            val inProgress = row.status == DownloadStatus.QUEUED.name ||
                row.status == DownloadStatus.DOWNLOADING.name
            val legacyCompleted = row.status == DownloadStatus.COMPLETED.name &&
                row.filePath?.startsWith(downloadsDir.absolutePath) != true
            inProgress || legacyCompleted
        }

    private suspend fun setStatus(d: Download, status: DownloadStatus) =
        dao.updateProgress(d.mediaId, d.mediaType, d.season ?: -1, d.episode ?: -1, status.name, d.downloadedBytes, d.totalBytes, d.filePath)

    private companion object {
        const val TAG = "DownloadManager"
        const val PROGRESS_WRITE_MS = 1_500L

        /** Anti-fake floor ceilings (used directly when runtime is unknown): a real FEATURE is never
         *  under ~300 MB even at 480p; a real STANDARD (40+ min) episode never under ~60 MB. Well below
         *  those so no legitimate release is rejected, well above the 2–150 MB fake/sample/error-page
         *  class. Short-form content gets a runtime-scaled floor instead — see [minBytesFor]. */
        const val MOVIE_MIN_BYTES = 150L * 1024 * 1024   // 150 MB
        const val EPISODE_MIN_BYTES = 40L * 1024 * 1024  // 40 MB
        const val PER_MINUTE_MIN_BYTES = 1L * 1024 * 1024 // 1 MB/min — under any real encode's bitrate
        const val ABSOLUTE_MIN_BYTES = 10L * 1024 * 1024  // nothing real is under 10 MB

        /** How many distinct sources to try before marking a download FAILED. New releases often lead
         *  with fakes — a handful of alternates usually contains a real encode. */
        const val MAX_SOURCE_ATTEMPTS = 4

        /** No bytes for this long = dead/fake swarm → fail the attempt so the failover loop advances
         *  (and releases workLock for the rest of the queue) instead of hanging forever. */
        const val STALL_TIMEOUT_MS = 3L * 60 * 1000

        /** Breather after a network failure, so a flapping connection can't spin the queue. */
        const val NETWORK_SETTLE_MS = 2_000L

        /** How long delete() waits for its worker to let go of the file. */
        const val WORKER_STOP_TIMEOUT_MS = 2_000L

        /** Kept free on top of a download, so finishing one never leaves the device full. */
        const val SPACE_MARGIN_BYTES = 200L * 1024 * 1024
        const val NOT_ENOUGH_SPACE_NOTE = "Not enough storage. Free up space and retry."

        /** Dropped connections in a row before a direct source is given up. Waits 1, 2, 4, 8, 16 s; real
         *  progress in between starts the count again. */
        const val MAX_DIRECT_RETRIES = 5
        const val DIRECT_RETRY_BASE_MS = 1_000L
        const val RETRY_RESET_BYTES = 8L * 1024 * 1024

        /** ~1.5 MB/s for a direct download while a torrent is being watched. */
        const val PACED_CHUNK_BYTES = 256L * 1024
        const val PACED_CHUNK_DELAY_MS = 170L

        /** Cap on the runtime lookup so a hung TMDB call can't pin the download queue's workLock. */
        const val TMDB_LOOKUP_TIMEOUT_MS = 8_000L
    }
}
