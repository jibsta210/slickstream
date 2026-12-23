package com.slickstream.feature.home

import android.content.Context
import com.slickstream.core.model.MediaItem
import com.slickstream.core.model.MediaType
import com.slickstream.core.model.PlaybackProgress
import com.slickstream.core.model.WatchHistoryItem
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/** Last session's Home for one profile. */
internal data class HomeSnapshot(
    val content: PageContent,
    val newEpisodes: List<WatchHistoryItem>,
)

/**
 * Keeps the last Home on disk so the next launch paints at once, plus the known "next episode" answers
 * so Continue Watching needs no network. One file per profile; a file is only used for the same profile
 * with the same kids flag. Losing or failing to read a file just means a normal cold load.
 */
@Singleton
class HomeSnapshotStore internal constructor(
    private val folder: () -> File,
    private val json: Json,
) {
    @Inject
    constructor(@ApplicationContext context: Context, json: Json) : this({ File(context.filesDir, "home") }, json)

    private val lock = Mutex()

    internal suspend fun read(profileId: String, isKids: Boolean): HomeSnapshot? =
        load(fileFor(profileId), SnapshotDto.serializer())
            ?.takeIf { it.profileId == profileId && it.isKids == isKids }
            ?.let { dto ->
                HomeSnapshot(
                    content = PageContent(
                        rows = dto.rows.map { row -> MediaRowUi(row.title, row.items.map { it.toDomain() }) },
                        featured = dto.featured?.toDomain(),
                    ),
                    newEpisodes = dto.newEpisodes.map { it.toDomain() },
                )
            }

    internal suspend fun write(profileId: String, isKids: Boolean, snapshot: HomeSnapshot) {
        val dto = SnapshotDto(
            profileId = profileId,
            isKids = isKids,
            featured = snapshot.content.featured?.let { ItemDto(it) },
            rows = snapshot.content.rows.map { row -> RowDto(row.title, row.items.map { ItemDto(it) }) },
            newEpisodes = snapshot.newEpisodes.map { EpisodeDto(it) },
        )
        save(fileFor(profileId), SnapshotDto.serializer(), dto)
    }

    internal suspend fun readNextEpisodes(): Map<String, NextEpisode> = load(NEXT_FILE, NEXT_SERIALIZER).orEmpty()

    internal suspend fun writeNextEpisodes(answers: Map<String, NextEpisode>) =
        save(NEXT_FILE, NEXT_SERIALIZER, answers)

    private fun fileFor(profileId: String) =
        "profile_${profileId.replace(Regex("[^A-Za-z0-9_-]"), "_")}.json"

    private suspend fun <T : Any> load(name: String, serializer: KSerializer<T>): T? = withContext(Dispatchers.IO) {
        lock.withLock {
            try {
                File(folder(), name).takeIf { it.exists() }?.let { json.decodeFromString(serializer, it.readText()) }
            } catch (e: IOException) {
                null
            } catch (e: IllegalArgumentException) { // includes SerializationException
                null
            }
        }
    }

    private suspend fun <T : Any> save(name: String, serializer: KSerializer<T>, value: T): Unit =
        withContext(Dispatchers.IO) {
            lock.withLock {
                try {
                    val dir = folder().apply { mkdirs() }
                    // Written aside and renamed, so a kill halfway never leaves half a file.
                    val temp = File(dir, "$name.tmp")
                    temp.writeText(json.encodeToString(serializer, value))
                    if (!temp.renameTo(File(dir, name))) temp.delete()
                } catch (e: IOException) {
                    // Disk full or similar: the next launch simply loads from the network.
                }
                Unit
            }
        }

    @Serializable
    private data class SnapshotDto(
        val profileId: String,
        val isKids: Boolean,
        val featured: ItemDto? = null,
        val rows: List<RowDto> = emptyList(),
        val newEpisodes: List<EpisodeDto> = emptyList(),
    )

    @Serializable
    private data class RowDto(val title: String, val items: List<ItemDto>)

    @Serializable
    private data class EpisodeDto(val show: ItemDto, val season: Int? = null, val episode: Int? = null) {
        constructor(item: WatchHistoryItem) : this(ItemDto(item.media), item.progress.season, item.progress.episode)

        fun toDomain() = newEpisodeItem(show.toDomain(), season, episode)
    }

    @Serializable
    private data class ItemDto(
        val id: Int,
        val tv: Boolean,
        val title: String,
        val overview: String = "",
        val poster: String? = null,
        val backdrop: String? = null,
        val vote: Double = 0.0,
        val date: String? = null,
        val genres: List<Int> = emptyList(),
        val imdb: String? = null,
        val language: String? = null,
    ) {
        constructor(item: MediaItem) : this(
            id = item.id,
            tv = item.mediaType == MediaType.TV,
            title = item.title,
            overview = item.overview,
            poster = item.posterUrl,
            backdrop = item.backdropUrl,
            vote = item.voteAverage,
            date = item.releaseDate,
            genres = item.genreIds,
            imdb = item.imdbId,
            language = item.originalLanguage,
        )

        fun toDomain() = MediaItem(
            id = id,
            mediaType = if (tv) MediaType.TV else MediaType.MOVIE,
            title = title,
            overview = overview,
            posterUrl = poster,
            backdropUrl = backdrop,
            voteAverage = vote,
            releaseDate = date,
            genreIds = genres,
            imdbId = imdb,
            originalLanguage = language,
        )
    }

    private companion object {
        const val NEXT_FILE = "next_episodes.json"
        val NEXT_SERIALIZER = MapSerializer(String.serializer(), NextEpisode.serializer())
    }
}

/** A "New Episodes" entry: the show, with its progress pointing at the unwatched episode. */
internal fun newEpisodeItem(show: MediaItem, season: Int?, episode: Int?) = WatchHistoryItem(
    media = show,
    progress = PlaybackProgress(
        mediaId = show.id, mediaType = MediaType.TV,
        season = season, episode = episode,
        positionMs = 0L, durationMs = 0L, updatedAt = 0L,
    ),
)
