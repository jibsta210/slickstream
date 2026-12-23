package com.slickstream.core.catalog

import com.slickstream.core.model.MediaItem

/** The "hide Indian content" rule, shared by live lists and rows restored from disk. */
object RegionFilter {
    /** Original-language codes treated as "Indian content". */
    private val INDIAN_LANGS = setOf("hi", "ta", "te", "ml", "kn", "bn", "pa", "gu", "mr", "or", "as")

    fun isIndian(item: MediaItem): Boolean = item.originalLanguage?.lowercase() in INDIAN_LANGS
}
