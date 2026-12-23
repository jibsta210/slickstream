package com.slickstream.data.torrent

/** Who yields bandwidth to whom. The session has one shared download cap. */
internal object BandwidthPolicy {
    /**
     * True when something being watched still has bytes to fetch, and it isn't [infoHash] itself: a
     * download and a player on the same torrent want the same bytes, so slowing one slows both.
     */
    fun playbackNeedsBandwidth(infoHash: String?, playing: Set<String>, finished: Set<String>): Boolean =
        infoHash !in playing && playing.any { it !in finished }
}
