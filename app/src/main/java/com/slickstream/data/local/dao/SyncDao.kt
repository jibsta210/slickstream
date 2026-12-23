package com.slickstream.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.slickstream.core.model.MediaType
import com.slickstream.data.local.entity.FavoriteEntity
import com.slickstream.data.local.entity.ProfileEntity
import com.slickstream.data.local.entity.SyncTombstoneEntity
import com.slickstream.data.local.entity.WatchHistoryEntity
import com.slickstream.data.sync.SyncKeys
import com.slickstream.data.sync.SyncKind
import kotlinx.coroutines.flow.Flow

/**
 * Multi-table transactions shared by the library repository and cloud sync: every delete leaves a
 * tombstone, every re-add clears it, and remote rows are merged atomically by "newest wins".
 */
@Dao
abstract class SyncDao {

    // --- change signals: Room re-emits on every write to the table, whatever the value ---

    @Query("SELECT COUNT(*) FROM favorites")
    abstract fun favoritesChanged(): Flow<Int>

    @Query("SELECT COUNT(*) FROM watch_history")
    abstract fun historyChanged(): Flow<Int>

    @Query("SELECT COUNT(*) FROM profiles")
    abstract fun profilesChanged(): Flow<Int>

    @Query("SELECT COUNT(*) FROM sync_tombstones")
    abstract fun tombstonesChanged(): Flow<Int>

    // --- tombstones ---

    @Query("SELECT * FROM sync_tombstones WHERE kind = :kind")
    abstract suspend fun tombstones(kind: String): List<SyncTombstoneEntity>

    @Query("SELECT * FROM sync_tombstones WHERE kind = :kind AND docKey = :key LIMIT 1")
    abstract suspend fun tombstone(kind: String, key: String): SyncTombstoneEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun putTombstone(t: SyncTombstoneEntity)

    @Query("DELETE FROM sync_tombstones")
    abstract suspend fun clearAllTombstones()

    @Query("DELETE FROM sync_tombstones WHERE kind = :kind AND docKey = :key")
    abstract suspend fun clearTombstone(kind: String, key: String)

    // --- favourites ---

    @Query("SELECT * FROM favorites WHERE id = :id AND mediaType = :type AND profileId = :profileId LIMIT 1")
    protected abstract suspend fun favorite(id: Int, type: MediaType, profileId: String): FavoriteEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    protected abstract suspend fun putFavorite(e: FavoriteEntity)

    @Query("DELETE FROM favorites WHERE id = :id AND mediaType = :type AND profileId = :profileId")
    protected abstract suspend fun dropFavorite(id: Int, type: MediaType, profileId: String)

    /** Add if absent, remove if present. */
    @Transaction
    open suspend fun toggleFavorite(entity: FavoriteEntity) {
        val key = SyncKeys.favorite(entity.profileId, entity.mediaType, entity.id)
        val existing = favorite(entity.id, entity.mediaType, entity.profileId)
        if (existing != null) {
            dropFavorite(entity.id, entity.mediaType, entity.profileId)
            putTombstone(
                SyncTombstoneEntity(
                    FAVORITE, key, entity.profileId, maxOf(entity.addedAt, existing.addedAt + 1),
                ),
            )
        } else {
            // Must out-rank the earlier deletion even if this device's clock is a little behind.
            val removedAt = tombstone(FAVORITE, key)?.deletedAt ?: 0L
            putFavorite(entity.copy(addedAt = maxOf(entity.addedAt, removedAt + 1)))
            clearTombstone(FAVORITE, key)
        }
    }

    @Transaction
    open suspend fun mergeFavorite(entity: FavoriteEntity) {
        val key = SyncKeys.favorite(entity.profileId, entity.mediaType, entity.id)
        if ((tombstone(FAVORITE, key)?.deletedAt ?: Long.MIN_VALUE) >= entity.addedAt) return
        val existing = favorite(entity.id, entity.mediaType, entity.profileId)
        if (existing != null && existing.addedAt >= entity.addedAt) return
        putFavorite(entity)
        clearTombstone(FAVORITE, key)
    }

    // --- history ---

    @Query(
        "SELECT * FROM watch_history WHERE id = :id AND mediaType = :type " +
            "AND seasonKey = :s AND episodeKey = :e AND profileId = :profileId LIMIT 1",
    )
    protected abstract suspend fun historyRow(
        id: Int, type: MediaType, s: Int, e: Int, profileId: String,
    ): WatchHistoryEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    protected abstract suspend fun putHistory(e: WatchHistoryEntity)

    @Query(
        "DELETE FROM watch_history WHERE id = :id AND mediaType = :type " +
            "AND seasonKey = :s AND episodeKey = :e AND profileId = :profileId",
    )
    protected abstract suspend fun dropHistory(id: Int, type: MediaType, s: Int, e: Int, profileId: String)

    /**
     * Save progress made on THIS device. The stored timestamp always moves forward, so a TV box whose
     * clock runs behind can still update a row last written by another device. A save that is only
     * slightly older than the stored one is a late asynchronous write for a moment already superseded
     * (e.g. the 10-second tick landing after "episode finished") and is dropped, unless the user asked for it ([explicit]).
     */
    @Transaction
    open suspend fun saveLocalProgress(entity: WatchHistoryEntity, explicit: Boolean = false) {
        val key = keyOf(entity)
        val existing =
            historyRow(entity.id, entity.mediaType, entity.seasonKey, entity.episodeKey, entity.profileId)
        val floor = maxOf(existing?.updatedAt ?: 0L, tombstone(HISTORY, key)?.deletedAt ?: 0L)
        val behind = floor - entity.updatedAt
        if (!explicit && behind in 1..LATE_WRITE_WINDOW_MS) return
        putHistory(if (behind >= 0) entity.copy(updatedAt = floor + 1) else entity)
        clearTombstone(HISTORY, key)
    }

    @Transaction
    open suspend fun mergeHistory(entity: WatchHistoryEntity) {
        val key = keyOf(entity)
        if ((tombstone(HISTORY, key)?.deletedAt ?: Long.MIN_VALUE) >= entity.updatedAt) return
        val existing =
            historyRow(entity.id, entity.mediaType, entity.seasonKey, entity.episodeKey, entity.profileId)
        if (existing != null && existing.updatedAt >= entity.updatedAt) return
        putHistory(entity)
        clearTombstone(HISTORY, key)
    }

    @Transaction
    open suspend fun deleteEpisode(id: Int, type: MediaType, s: Int, e: Int, profileId: String, now: Long) {
        val row = historyRow(id, type, s, e, profileId) ?: return
        putTombstone(SyncTombstoneEntity(HISTORY, keyOf(row), profileId, maxOf(now, row.updatedAt + 1)))
        dropHistory(id, type, s, e, profileId)
    }

    @Transaction
    open suspend fun deleteTitle(id: Int, type: MediaType, profileId: String, now: Long) {
        historyOf(profileId).filter { it.id == id && it.mediaType == type }.forEach {
            deleteEpisode(id, type, it.seasonKey, it.episodeKey, profileId, now)
        }
    }

    @Transaction
    open suspend fun clearHistory(profileId: String, now: Long) {
        historyOf(profileId).forEach {
            deleteEpisode(it.id, it.mediaType, it.seasonKey, it.episodeKey, profileId, now)
        }
    }

    @Query("SELECT * FROM watch_history WHERE profileId = :profileId")
    protected abstract suspend fun historyOf(profileId: String): List<WatchHistoryEntity>

    @Query("SELECT * FROM favorites WHERE profileId = :profileId")
    protected abstract suspend fun favoritesOf(profileId: String): List<FavoriteEntity>

    @Query("SELECT * FROM favorites")
    abstract suspend fun allFavorites(): List<FavoriteEntity>

    @Query("SELECT * FROM watch_history")
    abstract suspend fun allHistory(): List<WatchHistoryEntity>

    /** Apply a deletion made on another device (only if it is at least as new as our row). */
    @Transaction
    open suspend fun mergeDeletion(t: SyncTombstoneEntity) {
        val local = tombstone(t.kind, t.docKey)
        if (local != null && local.deletedAt >= t.deletedAt) return
        val k = SyncKeys.parse(t.docKey) ?: return
        // A live row and a tombstone for the same key never coexist: the newer one stays.
        if (t.kind == FAVORITE) {
            val row = favorite(k.id, k.type, t.profileId)
            if (row != null && row.addedAt > t.deletedAt) return
            if (row != null) dropFavorite(k.id, k.type, t.profileId)
        } else {
            val row = historyRow(k.id, k.type, k.season, k.episode, t.profileId)
            if (row != null && row.updatedAt > t.deletedAt) return
            if (row != null) dropHistory(k.id, k.type, k.season, k.episode, t.profileId)
        }
        putTombstone(t)
    }

    // --- profiles ---

    @Query("SELECT * FROM profiles ORDER BY createdAt ASC")
    abstract suspend fun profiles(): List<ProfileEntity>

    @Query("SELECT * FROM profiles WHERE id = :id LIMIT 1")
    abstract suspend fun profile(id: String): ProfileEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun putProfile(e: ProfileEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun seedProfile(e: ProfileEntity)

    @Query("DELETE FROM profiles WHERE id = :id")
    protected abstract suspend fun dropProfile(id: String)

    @Transaction
    open suspend fun mergeProfile(e: ProfileEntity) {
        if ((tombstone(PROFILE, e.id)?.deletedAt ?: Long.MIN_VALUE) >= e.updatedAt) return
        val existing = profile(e.id)
        if (existing != null && existing.toProfile().updatedAt >= e.updatedAt) return
        putProfile(e)
        clearTombstone(PROFILE, e.id)
    }

    @Transaction
    open suspend fun deleteProfile(id: String, now: Long, mergedInto: String? = null) {
        val row = profile(id)
        if (mergedInto != null) reassign(id, mergedInto)
        dropProfile(id)
        val at = maxOf(now, (row?.toProfile()?.updatedAt ?: 0L) + 1)
        val existing = tombstone(PROFILE, id)
        if (existing == null || at > existing.deletedAt) {
            putTombstone(SyncTombstoneEntity(PROFILE, id, id, at, mergedInto ?: existing?.mergedInto))
        }
    }

    /** Move a profile's whole library to another profile, keeping the NEWER row wherever both have one. */
    @Transaction
    open suspend fun reassign(fromId: String, toId: String) {
        if (fromId == toId) return
        favoritesOf(fromId).forEach {
            mergeFavorite(it.copy(profileId = toId))
            dropFavorite(it.id, it.mediaType, fromId)
        }
        historyOf(fromId).forEach {
            mergeHistory(it.copy(profileId = toId))
            dropHistory(it.id, it.mediaType, it.seasonKey, it.episodeKey, fromId)
        }
    }

    private fun keyOf(e: WatchHistoryEntity) =
        SyncKeys.history(e.profileId, e.mediaType, e.id, e.season, e.episode)

    companion object {
        val PROFILE = SyncKind.PROFILE.name
        val FAVORITE = SyncKind.FAVORITE.name
        val HISTORY = SyncKind.HISTORY.name

        /** How much older than the stored row a local save may be and still count as merely late. */
        const val LATE_WRITE_WINDOW_MS = 60_000L
    }
}
