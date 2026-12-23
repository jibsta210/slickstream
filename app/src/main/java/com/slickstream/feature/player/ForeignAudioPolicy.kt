package com.slickstream.feature.player

/** Whether to leave a source whose audio is confidently not in the viewer's language. */
internal object ForeignAudioPolicy {
    /** For a title made in another language, look this many times for a dub, then settle. */
    const val MAX_ORIGINAL_LANGUAGE_ADVANCES = 2

    /** All codes normalized. Only called when no declared track is in the preferred language. */
    fun shouldAdvance(
        declared: List<String>,
        originalLanguage: String?,
        pickedByUser: Boolean,
        advancesSoFar: Int,
    ): Boolean = when {
        pickedByUser -> false
        isOriginalAudio(declared, originalLanguage) -> advancesSoFar < MAX_ORIGINAL_LANGUAGE_ADVANCES
        else -> true
    }

    fun isOriginalAudio(declared: List<String>, originalLanguage: String?): Boolean =
        originalLanguage != null && originalLanguage in declared
}
