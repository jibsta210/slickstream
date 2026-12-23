package com.slickstream.feature.live

import androidx.media3.common.Player
import kotlinx.coroutines.flow.StateFlow

/**
 * What every multiview tile reports, whatever it is playing. Shared by the live-sports
 * [LiveSession] and the movie/episode [MediaSession] so the layout never has to know which is which.
 */
sealed interface TileUiState {
    data object Buffering : TileUiState
    data object Playing : TileUiState

    /** Playing-but-broken and being repaired: a small badge over the last frame, not an overlay. */
    data class Recovering(val message: String) : TileUiState
    data class Error(val message: String) : TileUiState
    data object NoStream : TileUiState
}

/** Some hosts reject the default player User-Agent with a 403. */
internal const val BROWSER_USER_AGENT =
    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124 Mobile Safari/537.36"

/**
 * Tracks whether a tile is off screen, and remembers a repair that came due meanwhile. Repairs wait
 * for the return: a sleeping device often has no network, and would burn through every source.
 */
internal class BackgroundGate {
    var inBackground = false
        private set
    private var restartDue = false

    /** @return true when the state actually changed. */
    fun set(value: Boolean): Boolean {
        if (inBackground == value) return false
        inBackground = value
        return true
    }

    /** @return true when off screen: the caller must stop, and restart on return. */
    fun deferRestart(): Boolean {
        if (inBackground) restartDue = true
        return inBackground
    }

    /** @return true once if a restart was put off. Also used to drop one that is no longer needed. */
    fun consumeRestart(): Boolean = restartDue.also { restartDue = false }
}

/**
 * One multiview tile. A live game and a movie are entirely different players underneath — an HLS
 * feed with a stall watchdog versus a torrent-backed VOD with a resume point — but the coordinator
 * only ever needs this much: a picture, a state, and the three resource knobs the decoder budget is
 * enforced through.
 */
interface TileSession {
    val id: Int
    val title: String
    val uiState: StateFlow<TileUiState>
    val player: StateFlow<Player?>

    /** Only one tile is heard at a time. */
    fun setAudible(value: Boolean)

    /** Off-screen tiles hand their hardware decoder back (video track disabled, session kept). */
    fun setVideoEnabled(value: Boolean)

    /** Decode no larger than the tile is drawn. */
    fun setVideoCap(cap: LiveMultiView.VideoCap?)

    /** The app left (or returned to) the screen: hold playback without releasing anything. */
    fun setBackgrounded(value: Boolean)

    fun retry()
    fun release()
}
