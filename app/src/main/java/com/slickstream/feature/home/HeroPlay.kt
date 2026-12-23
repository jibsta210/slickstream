package com.slickstream.feature.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.slickstream.core.model.MediaItem
import com.slickstream.core.model.MediaType
import com.slickstream.core.model.WatchHistoryItem
import com.slickstream.core.repository.LibraryRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

/** What the hero's Play button does for a title. */
internal sealed interface HeroPlay {
    data object FromStart : HeroPlay
    data class Resume(val history: WatchHistoryItem) : HeroPlay

    /** Watched up to the end of an episode: Details knows what comes next. */
    data object OpenDetails : HeroPlay
}

/**
 * Playing S1E1 of a show the user is partway through would move their resume point back to the start,
 * so only a show with no watch history starts there. Films resume by themselves in the player.
 */
internal fun heroPlayFor(item: MediaItem, history: List<WatchHistoryItem>): HeroPlay {
    if (item.mediaType != MediaType.TV) return HeroPlay.FromStart
    val latest = selectContinueWatchingRow(
        history.filter { it.media.mediaType == MediaType.TV && it.media.id == item.id },
    ) ?: return HeroPlay.FromStart
    return if (latest.progress.isFinished) HeroPlay.OpenDetails else HeroPlay.Resume(latest)
}

/** Decides [HeroPlay] from the active profile's library for the Home, Movies and TV heroes. */
@HiltViewModel
class HeroPlayViewModel @Inject constructor(
    private val library: LibraryRepository,
) : ViewModel() {

    fun play(
        item: MediaItem,
        onFromStart: (MediaItem) -> Unit,
        onResume: (WatchHistoryItem) -> Unit,
        onDetails: (MediaItem) -> Unit,
    ) {
        if (item.mediaType != MediaType.TV) return onFromStart(item)
        viewModelScope.launch {
            val action = try {
                heroPlayFor(item, library.observeHistory().first())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                HeroPlay.OpenDetails
            }
            when (action) {
                HeroPlay.FromStart -> onFromStart(item)
                is HeroPlay.Resume -> onResume(action.history)
                HeroPlay.OpenDetails -> onDetails(item)
            }
        }
    }
}
