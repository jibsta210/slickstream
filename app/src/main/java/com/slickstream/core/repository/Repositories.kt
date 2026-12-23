package com.slickstream.core.repository

import android.app.Activity
import com.slickstream.core.model.DataResult
import com.slickstream.core.model.Episode
import com.slickstream.core.model.FavoriteItem
import com.slickstream.core.model.Genre
import com.slickstream.core.model.MediaDetails
import com.slickstream.core.model.MediaItem
import com.slickstream.core.model.MediaType
import com.slickstream.core.model.PlaybackProgress
import com.slickstream.core.model.Profile
import com.slickstream.core.model.StreamSource
import com.slickstream.core.model.StreamStatus
import com.slickstream.core.model.UserProfile
import com.slickstream.core.model.WatchHistoryItem
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** One page of a catalog list. [items] is after filtering; [hasMore] is about the unfiltered list. */
data class CatalogPage(val items: List<MediaItem>, val hasMore: Boolean)

/**
 * Catalog metadata (TMDB). Implemented by data/tmdb.
 * Implementations resolve all image paths to full URLs before returning.
 */
interface CatalogRepository {
    suspend fun getTrending(mediaType: MediaType?, page: Int = 1): DataResult<List<MediaItem>>
    suspend fun getPopular(mediaType: MediaType, page: Int = 1): DataResult<List<MediaItem>>
    suspend fun getTopRated(mediaType: MediaType, page: Int = 1): DataResult<List<MediaItem>>
    /** Now playing (movies) / on the air (tv). */
    suspend fun getNewAndUpcoming(mediaType: MediaType, page: Int = 1): DataResult<List<MediaItem>>
    suspend fun getByGenre(mediaType: MediaType, genreId: Int, page: Int = 1): DataResult<List<MediaItem>>
    /** [getByGenre] plus whether TMDB has more pages: filters can empty a page mid-list. */
    suspend fun getGenrePage(mediaType: MediaType, genreId: Int, page: Int): DataResult<CatalogPage>
    suspend fun getGenres(mediaType: MediaType): DataResult<List<Genre>>
    /** One browse shelf at [page] (see [com.slickstream.core.catalog.Shelves]). Adult profiles only:
     *  a kids profile gets an empty list (its Home/tabs keep their own kid-safe rows). */
    suspend fun getShelf(shelf: com.slickstream.core.catalog.Shelf, page: Int = 1): DataResult<List<MediaItem>>
    suspend fun getDetails(id: Int, mediaType: MediaType): DataResult<MediaDetails>
    suspend fun getEpisodes(tvId: Int, seasonNumber: Int): DataResult<List<Episode>>
    suspend fun getSimilar(id: Int, mediaType: MediaType): DataResult<List<MediaItem>>
    /** Multi-search across movies + tv. */
    suspend fun search(query: String, page: Int = 1): DataResult<List<MediaItem>>
}

/**
 * Local library: favourites + "continue watching" history. Implemented by data/local (Room).
 */
interface LibraryRepository {
    fun observeFavorites(): Flow<List<FavoriteItem>>
    suspend fun isFavorite(id: Int, type: MediaType): Boolean
    fun observeIsFavorite(id: Int, type: MediaType): Flow<Boolean>
    suspend fun toggleFavorite(item: MediaItem)

    fun observeHistory(): Flow<List<WatchHistoryItem>>
    suspend fun saveProgress(item: MediaItem, progress: PlaybackProgress)
    suspend fun getProgress(id: Int, type: MediaType, season: Int?, episode: Int?): PlaybackProgress?
    suspend fun removeFromHistory(id: Int, type: MediaType)
    suspend fun clearHistory()

    /** Mark a movie (season/episode null) or a specific episode as fully watched (a finished row). */
    suspend fun markWatched(item: MediaItem, season: Int?, episode: Int?)

    /** Clear the watched/in-progress row for a movie or a specific episode. */
    suspend fun markUnwatched(item: MediaItem, season: Int?, episode: Int?)
}

/**
 * The active-profile source of truth + CRUD over the named profiles. Implemented by data/local.
 * The active profile drives which favourites/watch-history rows the [LibraryRepository] reads/writes.
 */
interface ProfileRepository {
    /** All profiles (always contains at least the default). */
    fun observeProfiles(): Flow<List<Profile>>

    /** The active profile id, persisted across launches. Never empty (defaults to the default profile). */
    val activeProfileId: StateFlow<String>

    /** The same id without the placeholder: emits nothing until the saved choice has been read, so a
     *  cold start never queries the default profile's library on behalf of someone else. */
    val storedProfileId: Flow<String> get() = activeProfileId

    /** The active profile object (kids flag etc.), or null until first load. */
    val activeProfile: StateFlow<Profile?>

    suspend fun currentProfileId(): String
    suspend fun setActiveProfile(profileId: String)
    suspend fun createProfile(name: String, isKids: Boolean, colorIndex: Int, avatarIndex: Int = 0): Profile
    suspend fun updateProfile(profile: Profile)
    suspend fun deleteProfile(profileId: String)
}

/**
 * Resolves a title (by IMDB id) into a ranked list of playable torrent sources.
 * Implemented by data/source (Stremio/Torrentio-compatible indexer).
 */
interface SourceRepository {
    suspend fun resolve(
        details: MediaDetails,
        season: Int? = null,
        episode: Int? = null,
    ): DataResult<List<StreamSource>>
}

/**
 * The torrent streaming engine (libtorrent4j + local HTTP bridge). Implemented by data/torrent.
 * Sequential download: emits [StreamStatus] until a [StreamStatus.streamUrl] is available,
 * then keeps emitting progress. Recently used torrents are cached for fast resume.
 */
interface TorrentStreamer {
    /** Begin streaming. [startPositionFraction] (0f..1f) anchors the bulk download at a RESUME position
     *  so playback buffers where the user will actually start, not the file head; 0f = play from start.
     *  [concentrate] (streaming default) bases the file at IGNORE so the swarm fills a MOVING WINDOW at the
     *  head/playhead instead of scattering; offline downloads pass false to fetch every piece.
     *  [background] marks an offline download: it yields bandwidth to whatever is being watched, and its
     *  own service keeps the app alive. The returned flow stays hot until cancelled. */
    fun start(
        source: StreamSource,
        startPositionFraction: Float = 0f,
        concentrate: Boolean = true,
        background: Boolean = false,
    ): Flow<StreamStatus>
    suspend fun pause(infoHash: String)
    suspend fun resume(infoHash: String)
    /** Stop a stream. [removeFiles]=false keeps the partial download in cache. */
    suspend fun stop(infoHash: String, removeFiles: Boolean = false)

    /**
     * Warm a source for instant start later: add the magnet, fetch/cache metadata, buffer a small
     * head, then PAUSE. Does NOT create a player, stream URL, or foreground stream — the partial
     * download stays in the LRU cache. Returns the warmed info-hash, or null on failure.
     * [protectedHashes] are never evicted while making room (pass the playing torrent).
     */
    suspend fun prefetch(source: StreamSource, protectedHashes: Set<String> = emptySet()): String?

    /**
     * Did a warm actually put a playable STARTING POINT on disk — the head, plus the EOF index when the
     * container needs one?
     *
     * Asked separately because [prefetch] returns its info-hash as soon as the torrent is ATTACHED, and
     * it deliberately keeps returning it when the head loop runs out of budget (those partial bytes are
     * worth protecting). Treating "attached" as "ready" is how a 3-seeder magnet with 1.2 MB of head got
     * announced to the user as "next episode ready" and then started with a one-entry candidate list and
     * nothing to fail over to — strictly worse than the "Finding sources…" it replaced. Recomputed from
     * the engine, so it cannot drift from what the readiness gate will decide.
     */
    suspend fun warmHeadReady(infoHash: String): Boolean

    /**
     * SEASON-PACK precache: warm ANOTHER episode's file inside a torrent that is already attached and
     * streaming. [prefetch] cannot do this — one ActiveTorrent has one selected file, and re-selecting
     * would mutate the HTTP route under the live player — so a pack-sourced series got no precache at
     * all. Raises (never lowers) the target file's head + EOF-index pieces with NO deadline, so the
     * bytes come from spare capacity and never from the episode on screen.
     *
     * Returns true when a band was actually raised.
     *
     * [alternateSeason] is the app's (TMDB) season when [season] is in the indexer's (IMDB) numbering —
     * a last-resort matching hint for a pack named the other way (see
     * [com.slickstream.core.model.StreamSource.alternateSeason]).
     */
    suspend fun warmPackFile(
        infoHash: String,
        fileIndex: Int?,
        season: Int?,
        episode: Int?,
        alternateSeason: Int? = null,
    ): Boolean

    /** Info-hashes currently held in the on-disk cache. */
    fun cachedTorrents(): List<String>
    suspend fun clearCache()
    fun cacheSizeBytes(): Long
    /** True while at least one playback/download collector owns this torrent's selected file. */
    fun isStreaming(infoHash: String): Boolean

    /** True while something is being watched whose torrent is still downloading. */
    fun isPlaybackDownloading(): Boolean

    /** Evict least-recently-used cache until [bytes] fit on disk, or nothing evictable is left. */
    suspend fun makeRoom(bytes: Long)

    /**
     * System memory pressure (onTrimMemory): trim the on-disk cache back to the user's chosen size on a
     * background thread, protecting the currently-streaming + warmed torrents. Non-blocking — safe to
     * call from the main thread.
     */
    fun onMemoryPressure()

    /** Length (bytes) of the selected file for a stream, or 0 until known. */
    fun fileLength(infoHash: String): Long

    /** On-disk absolute path of the selected video file, or null until known. Lets the thumbnail
     *  extractor decode frames straight off disk — far more reliable than MediaMetadataRetriever over
     *  the local HTTP server (which silently fails on some TVs). */
    fun filePath(infoHash: String): String?

    /**
     * Best-effort, NON-BLOCKING: nudge the engine to fetch the slices covering these file byte-offsets
     * for scrub-preview thumbnails, at a relaxed priority so playback's head/read-ahead always wins.
     */
    fun prefetchPreviewOffsets(infoHash: String, offsets: List<Long>)

    /** Non-blocking: is the slice covering this file byte-offset on disk yet? */
    fun isByteAvailable(infoHash: String, byteOffset: Long): Boolean

    /** Batched variant used by thumbnail sampling. Performs one native piece-bitfield snapshot for all
     *  offsets instead of one synchronous JNI/status call per timeline point. */
    fun availableByteOffsets(infoHash: String, byteOffsets: List<Long>): BooleanArray

    /** Downsample the file's downloaded-piece state into [buckets] fill fractions (0f..1f), start→end,
     *  for the player's chunk/piece bar. Empty until pieces exist. */
    fun pieceMap(infoHash: String, buckets: Int): FloatArray
}

/** Google OAuth via Credential Manager. Implemented by feature/auth. */
interface AuthRepository {
    val currentUser: StateFlow<UserProfile?>
    /** Signed in to Google but not linked for cloud sync, so nothing syncs until the user signs in again. */
    val needsSignInToSync: StateFlow<Boolean>
    /** Launches the Google credential flow; requires an Activity context. */
    suspend fun signIn(activity: Activity): DataResult<UserProfile>
    /** Complete sign-in from a Google ID token obtained out-of-band (e.g. handed over from a phone). */
    suspend fun signInWithIdToken(idToken: String): DataResult<UserProfile>
    /** Fetch a fresh Google ID token for the current account (used to link a TV from the phone). */
    suspend fun acquireIdToken(activity: Activity): DataResult<String>
    suspend fun signOut()
    /** Restore a previously authorized session silently (no UI). */
    suspend fun restoreSession()
}
