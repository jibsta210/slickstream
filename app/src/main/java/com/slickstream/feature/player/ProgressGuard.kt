package com.slickstream.feature.player

import com.slickstream.core.model.PlaybackProgress
import kotlin.math.abs

/**
 * Decides which watch-progress saves are real for ONE title or episode at a time. Every save carries
 * the newest timestamp and wins on every device, so a save that says nothing new is not harmless: a
 * paused screen would keep overwriting progress made elsewhere. Main thread only.
 */
internal class ProgressGuard {
    private var loaded = false
    private var priorFinished = false
    private var last: PlaybackProgress? = null
    private var lastStampMs = 0L

    /** The release hash already stored for this title, for sources that have none of their own. */
    val savedInfoHash: String? get() = last?.infoHash

    /** Moving to another title/episode: nothing may be saved until [begin] says what is stored for it. */
    fun reset() {
        loaded = false
        priorFinished = false
        last = null
    }

    fun begin(prior: PlaybackProgress?) {
        loaded = true
        priorFinished = prior?.isFinished == true
        last = prior
        lastStampMs = maxOf(lastStampMs, prior?.updatedAt ?: 0L)
    }

    /** A timestamp newer than anything stored or stamped so far, with 1 ms of room after it. */
    fun stamp(nowMs: Long = System.currentTimeMillis()): Long {
        lastStampMs = maxOf(nowMs, lastStampMs + 2)
        return lastStampMs
    }

    /** True when [progress] should be written; the caller must then write it. */
    fun accept(progress: PlaybackProgress): Boolean {
        if (!loaded) return false
        if (priorFinished) {
            // Opening something already watched must not un-watch it after a few seconds.
            if (isBriefLook(progress.positionMs, progress.durationMs)) return false
            priorFinished = false
        } else {
            val prev = last
            if (prev != null && abs(progress.positionMs - prev.positionMs) < MIN_MOVE_MS &&
                !(progress.durationMs > 0L && prev.durationMs <= 0L)
            ) return false
        }
        last = progress
        return true
    }

    companion object {
        const val MIN_MOVE_MS = 1_000L
        const val REWATCH_MIN_MS = 60_000L
        const val REWATCH_MIN_FRACTION = 0.02f

        fun isBriefLook(positionMs: Long, durationMs: Long): Boolean =
            positionMs < REWATCH_MIN_MS ||
                (durationMs > 0L && positionMs < durationMs * REWATCH_MIN_FRACTION)
    }
}
