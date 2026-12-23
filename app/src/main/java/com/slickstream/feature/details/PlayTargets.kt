package com.slickstream.feature.details

import com.slickstream.core.model.Episode
import com.slickstream.core.model.MediaDetails
import com.slickstream.core.model.MediaType
import com.slickstream.core.model.PlaybackProgress
import com.slickstream.core.model.Season
import com.slickstream.core.model.hasAired
import com.slickstream.core.model.isDownloadable

/** The newest episode that is out. TMDB can leave today's episode under "next" for a while. */
internal fun MediaDetails.latestAiredEpisode(): Episode? =
    nextEpisodeToAir?.takeIf { it.hasAired() } ?: lastEpisodeToAir

/**
 * Where Play should go. [seasons] are needed to cross a season boundary; [latestAired] stops it offering
 * an episode that isn't out yet (TMDB's episode counts include scheduled ones). Null = unknown, no limit.
 */
internal fun resumeTargetFor(
    mediaType: MediaType,
    latest: PlaybackProgress?,
    seasons: List<Season>,
    latestAired: Episode?,
): ResumeTarget {
    if (mediaType == MediaType.MOVIE) {
        return when {
            latest == null || latest.positionMs <= 0L -> ResumeTarget(null, null, "Play")
            latest.isFinished -> ResumeTarget(null, null, "Play again")
            else -> ResumeTarget(null, null, "Resume")
        }
    }
    if (latest == null) {
        val s = seasons.firstOrNull()?.seasonNumber ?: 1
        return ResumeTarget(s, 1, "Play S${s}E1")
    }
    val s = latest.season ?: 1
    val e = latest.episode ?: 1
    if (!latest.isFinished) return ResumeTarget(s, e, "Resume S${s}E$e")

    // Finished -> next episode (cross the season boundary when the seasons are known).
    val epCount = seasons.firstOrNull { it.seasonNumber == s }?.episodeCount ?: Int.MAX_VALUE
    val next = if (e < epCount) {
        s to e + 1
    } else {
        seasons.firstOrNull { it.seasonNumber > s }?.let { it.seasonNumber to 1 }
    }
    return if (next != null && isOut(next.first, next.second, latestAired)) {
        ResumeTarget(next.first, next.second, "Play S${next.first}E${next.second}")
    } else {
        ResumeTarget(s, e, "Replay S${s}E$e")  // nothing newer to watch
    }
}

private fun isOut(season: Int, episode: Int, latestAired: Episode?): Boolean {
    // A special (season 0) says nothing about where the real seasons are up to.
    if (latestAired == null || latestAired.seasonNumber <= 0) return true
    return season < latestAired.seasonNumber ||
        (season == latestAired.seasonNumber && episode <= latestAired.episodeNumber)
}

/**
 * The episode of [season] worth prewarming: the one Play will open, else the first unwatched one that is
 * out. Null when there is none. Unaired episodes are never warmed; they resolve to nothing.
 */
internal fun warmEpisodeFor(
    season: Int,
    episodes: List<Episode>,
    progress: Map<Int, Float>,
    resume: ResumeTarget?,
): Int? {
    val out = episodes.filter { it.isDownloadable() }
    if (resume != null && resume.season == season) {
        out.firstOrNull { it.episodeNumber == resume.episode }?.let { return it.episodeNumber }
    }
    return out.firstOrNull { (progress[it.episodeNumber] ?: 0f) < 0.92f }?.episodeNumber
}
