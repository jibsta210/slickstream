package com.slickstream.feature.details

import com.slickstream.core.model.MediaItem
import com.slickstream.core.model.MediaType

/**
 * The last few tapped cards, so a details screen can open with the title and artwork it already has
 * instead of a blank spinner. Written by the navigation hosts, read once by [DetailsViewModel].
 */
object MediaPreviews {
    private const val MAX = 16

    private val items = object : LinkedHashMap<String, MediaItem>(MAX, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, MediaItem>): Boolean = size > MAX
    }

    fun put(item: MediaItem) {
        synchronized(items) { items[key(item.id, item.mediaType)] = item }
    }

    fun get(id: Int, type: MediaType): MediaItem? = synchronized(items) { items[key(id, type)] }

    private fun key(id: Int, type: MediaType) = "${type.name}:$id"
}
