package com.slickstream.data.local.dao

import androidx.room.Dao
import androidx.room.Query
import com.slickstream.core.model.MediaType
import com.slickstream.data.local.entity.WatchHistoryEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface WatchHistoryDao {

    /** Most recently watched first — every per-episode row for a profile. */
    @Query("SELECT * FROM watch_history WHERE profileId = :profileId ORDER BY updatedAt DESC")
    fun observeAll(profileId: String): Flow<List<WatchHistoryEntity>>

    /**
     * The exact per-episode row. [seasonKey]/[episodeKey] are the non-null key mirrors
     * (-1 == movie / no season-episode).
     */
    @Query(
        "SELECT * FROM watch_history WHERE id = :id AND mediaType = :type " +
            "AND seasonKey = :seasonKey AND episodeKey = :episodeKey AND profileId = :profileId LIMIT 1",
    )
    suspend fun getByEpisode(
        id: Int,
        type: MediaType,
        seasonKey: Int,
        episodeKey: Int,
        profileId: String,
    ): WatchHistoryEntity?

    /** Most-recently-touched row for a title — used to resume "this show" from the rail. */
    @Query(
        "SELECT * FROM watch_history WHERE id = :id AND mediaType = :type AND profileId = :profileId " +
            "ORDER BY updatedAt DESC LIMIT 1",
    )
    suspend fun getLatestForMedia(id: Int, type: MediaType, profileId: String): WatchHistoryEntity?
}
