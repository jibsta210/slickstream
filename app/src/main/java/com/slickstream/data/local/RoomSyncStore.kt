package com.slickstream.data.local

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.slickstream.core.repository.ProfileRepository
import com.slickstream.data.local.dao.SyncDao
import com.slickstream.data.local.entity.FavoriteEntity
import com.slickstream.data.local.entity.ProfileEntity
import com.slickstream.data.local.entity.SyncTombstoneEntity
import com.slickstream.data.local.entity.WatchHistoryEntity
import com.slickstream.data.sync.SyncKeys
import com.slickstream.data.sync.SyncKind
import com.slickstream.data.sync.SyncPayload
import com.slickstream.data.sync.SyncRecord
import com.slickstream.data.sync.SyncStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/** Room side of cloud sync. Covers every profile, never just the active one. */
@Singleton
class RoomSyncStore @Inject constructor(
    private val dao: SyncDao,
    private val profiles: ProfileRepository,
    private val prefs: DataStore<Preferences>,
) : SyncStore {

    private val reconcileLock = Mutex()

    override suspend fun bindAccount(accountId: String) {
        val previous = prefs.data.first()[KEY_ACCOUNT]
        if (previous == accountId) return
        if (previous != null) dao.clearAllTombstones()
        prefs.edit { it[KEY_ACCOUNT] = accountId }
    }

    override fun localChanges(kind: SyncKind): Flow<Unit> {
        val rows = when (kind) {
            SyncKind.PROFILE -> dao.profilesChanged()
            SyncKind.FAVORITE -> dao.favoritesChanged()
            SyncKind.HISTORY -> dao.historyChanged()
        }
        return merge(rows, dao.tombstonesChanged()).map { }
    }

    override suspend fun snapshot(kind: SyncKind): List<SyncRecord> {
        val live = when (kind) {
            SyncKind.PROFILE -> dao.profiles().map { e ->
                val p = e.toProfile()
                SyncRecord(p.id, p.id, p.updatedAt, SyncPayload.ProfileData(p))
            }
            SyncKind.FAVORITE -> dao.allFavorites().map { e ->
                SyncRecord(
                    SyncKeys.favorite(e.profileId, e.mediaType, e.id), e.profileId, e.addedAt,
                    SyncPayload.FavoriteData(e.toMediaItem()),
                )
            }
            SyncKind.HISTORY -> dao.allHistory().map { e ->
                SyncRecord(
                    SyncKeys.history(e.profileId, e.mediaType, e.id, e.season, e.episode), e.profileId,
                    e.updatedAt, SyncPayload.HistoryData(e.toMediaItem(), e.toPlaybackProgress()),
                )
            }
        }
        return live + dao.tombstones(kind.name).map {
            SyncRecord(it.docKey, it.profileId, it.deletedAt, null, it.mergedInto)
        }
    }

    override suspend fun apply(kind: SyncKind, record: SyncRecord) {
        if (kind == SyncKind.PROFILE) return applyProfile(record)

        val pid = resolveProfile(record.profileId)
        val key = if (pid == record.profileId) record.key else SyncKeys.rekey(record.key, pid)
        when (val p = record.payload) {
            null -> dao.mergeDeletion(SyncTombstoneEntity(kind.name, key, pid, record.updatedAt))
            is SyncPayload.FavoriteData ->
                dao.mergeFavorite(FavoriteEntity.from(p.item, addedAt = record.updatedAt, profileId = pid))
            is SyncPayload.HistoryData ->
                dao.mergeHistory(
                    WatchHistoryEntity.from(p.item, p.progress, addedAt = record.updatedAt, profileId = pid),
                )
            is SyncPayload.ProfileData -> Unit
        }
    }

    private suspend fun applyProfile(record: SyncRecord) {
        val payload = record.payload as? SyncPayload.ProfileData
        if (payload != null) {
            dao.mergeProfile(ProfileEntity.from(payload.profile))
            return
        }
        if (record.key == ProfileEntity.DEFAULT_PROFILE_ID) return   // permanent
        val local = dao.profile(record.key)?.toProfile()
        if (local != null && local.updatedAt > record.updatedAt) return
        // Follow a merge: the person watching under the old id keeps their library and their place.
        val target = record.mergedInto?.let { resolveProfile(it) }
        val wasActive = profiles.currentProfileId() == record.key
        dao.deleteProfile(record.key, record.updatedAt, target)
        if (wasActive) profiles.setActiveProfile(target ?: ProfileEntity.DEFAULT_PROFILE_ID)
    }

    override suspend fun resolveProfile(profileId: String): String {
        var id = profileId
        repeat(MAX_MERGE_HOPS) {
            id = dao.tombstone(SyncDao.PROFILE, id)?.mergedInto ?: return id
        }
        return id
    }

    /**
     * Two devices that each created "Jake" gave him two random ids, so his library never met. Fold
     * same-named profiles into one id that every device picks the same way: the built-in default if it
     * is among them (it can't be deleted), otherwise the oldest.
     */
    override suspend fun reconcileProfiles() = reconcileLock.withLock {
        dao.profiles().map { it.toProfile() }
            .groupBy { it.name.trim().lowercase() }
            .values
            .filter { it.size > 1 }
            .forEach { same ->
                val keep = same.firstOrNull { it.id == ProfileEntity.DEFAULT_PROFILE_ID }
                    ?: same.minWith(compareBy({ it.createdAt }, { it.id }))
                same.filter { it.id != keep.id }.forEach { dup ->
                    val wasActive = profiles.currentProfileId() == dup.id
                    dao.deleteProfile(dup.id, System.currentTimeMillis(), mergedInto = keep.id)
                    if (wasActive) profiles.setActiveProfile(keep.id)
                }
            }
        // An active id with no profile behind it reads and writes an invisible library while the UI
        // shows the default profile. Bring that library back to where the user thinks they are.
        val active = profiles.currentProfileId()
        if (dao.profile(active) == null && dao.profile(ProfileEntity.DEFAULT_PROFILE_ID) != null) {
            val target = resolveProfile(active).takeIf { dao.profile(it) != null }
                ?: ProfileEntity.DEFAULT_PROFILE_ID
            dao.reassign(active, target)
            profiles.setActiveProfile(target)
        }
    }

    private companion object {
        const val MAX_MERGE_HOPS = 8
        val KEY_ACCOUNT = stringPreferencesKey("library_sync_account")
    }
}
