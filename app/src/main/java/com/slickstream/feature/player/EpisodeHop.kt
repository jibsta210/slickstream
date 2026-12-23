package com.slickstream.feature.player

import com.slickstream.core.model.PlaybackProgress

/** Pure decisions behind moving from one episode to another inside the player. */
internal object EpisodeHop {

    /**
     * The row to write for the episode being entered, so it outranks the one being left. [started] is
     * the empty "just started" row. An existing position is kept, and a watched episode gets no row at
     * all (null) until it is really being rewatched.
     */
    fun targetRow(prior: PlaybackProgress?, started: PlaybackProgress): PlaybackProgress? = when {
        prior == null -> started
        prior.isFinished -> null
        prior.positionMs > 0L ->
            prior.copy(updatedAt = started.updatedAt, infoHash = started.infoHash ?: prior.infoHash)
        else -> started
    }

    /**
     * The next downloaded episode, or null. Never skips a gap: with E4 missing, E3 has no next, because
     * jumping to E5 would spoil the one in between. A new season must start at its first episode.
     */
    fun nextDownloaded(available: Collection<Pair<Int, Int>>, season: Int, episode: Int): Pair<Int, Int>? {
        val following = season to episode + 1
        if (following in available) return following
        if (available.any { it.first == season && it.second > episode }) return null
        val nextSeason = available.map { it.first }.filter { it > season && season >= 1 }.minOrNull() ?: return null
        return (nextSeason to 1).takeIf { nextSeason == season + 1 && it in available }
    }

    fun previousDownloaded(available: Collection<Pair<Int, Int>>, season: Int, episode: Int): Pair<Int, Int>? {
        if (episode > 1) return (season to episode - 1).takeIf { it in available }
        return available.filter { it.first == season - 1 && it.first >= 1 }.maxByOrNull { it.second }
    }
}
