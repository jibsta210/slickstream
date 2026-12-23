package com.slickstream.feature.home

import com.slickstream.core.model.MediaType
import com.slickstream.core.model.WatchHistoryItem
import kotlinx.serialization.Serializable

/** A finished episode, asking "what comes next?". */
internal data class EpisodeRef(val showId: Int, val season: Int, val episode: Int) {
    val key: String get() = "$showId:$season:$episode"
}

/** The answer: the next aired episode, or nulls when there is none yet. */
@Serializable
internal data class NextEpisode(
    val season: Int? = null,
    val episode: Int? = null,
    val resolvedAt: Long,
) {
    /** A next episode stays the next episode; "none yet" is worth asking again the same day. */
    fun isStale(now: Long): Boolean {
        val age = now - resolvedAt
        return age < 0 || age > (if (season != null) FOUND_TTL_MS else NONE_TTL_MS)
    }
}

private const val FOUND_TTL_MS = 7L * 24 * 60 * 60 * 1000
private const val NONE_TTL_MS = 6L * 60 * 60 * 1000

private fun rowsToContinue(history: List<WatchHistoryItem>): List<WatchHistoryItem> =
    // Room supplies newest rows first; groupBy preserves the first-seen key order, so the final
    // title list remains most-recent-first while retaining every episode for causal recovery.
    history.groupBy { it.media.id to it.media.mediaType }.values.mapNotNull(::selectContinueWatchingRow)

private fun WatchHistoryItem.finishedEpisode(threshold: Float): EpisodeRef? {
    if (media.mediaType != MediaType.TV || progress.percent < threshold) return null
    return EpisodeRef(media.id, progress.season ?: return null, progress.episode ?: return null)
}

/** The finished episodes whose follow-up the rail needs to know. */
internal fun finishedEpisodes(history: List<WatchHistoryItem>, tvThreshold: Float): Set<EpisodeRef> =
    rowsToContinue(history).mapNotNullTo(LinkedHashSet()) { it.finishedEpisode(tvThreshold) }

/**
 * Turn raw history into the Continue-Watching rail, from local data alone:
 *  - below the threshold → resume the SAME episode/movie in place;
 *  - a TV episode at/over the up-next threshold → the NEXT AIRED episode (fresh, 0%) from [next], or
 *    off the rail when there is none (you finished it / are caught up);
 *  - no answer for that episode yet, or the lookup failed → the stored row, so the show never vanishes;
 *  - a movie at/over the movie threshold → off the rail (genuinely done).
 */
internal fun buildContinueWatching(
    history: List<WatchHistoryItem>,
    tvThreshold: Float,
    movieThreshold: Float,
    next: Map<String, NextEpisode>,
): List<WatchHistoryItem> = rowsToContinue(history).mapNotNull { row ->
    if (row.media.mediaType == MediaType.MOVIE) return@mapNotNull row.takeIf { it.progress.percent < movieThreshold }
    val answer = row.finishedEpisode(tvThreshold)?.let { next[it.key] } ?: return@mapNotNull row
    if (answer.season == null || answer.episode == null) return@mapNotNull null
    row.copy(progress = row.progress.copy(season = answer.season, episode = answer.episode, positionMs = 0L))
}
