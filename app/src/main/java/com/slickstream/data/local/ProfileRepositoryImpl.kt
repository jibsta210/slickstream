package com.slickstream.data.local

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.slickstream.core.model.Profile
import com.slickstream.core.repository.ProfileRepository
import com.slickstream.data.local.dao.ProfileDao
import com.slickstream.data.local.dao.SyncDao
import com.slickstream.data.local.entity.ProfileEntity
import com.slickstream.data.local.entity.ProfileEntity.Companion.DEFAULT_PROFILE_ID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Active-profile source of truth. The active profile id is persisted in the shared Preferences
 * [DataStore] (next to the app settings + auth keys); the profiles themselves live in Room.
 * On first run a "Me" default profile is seeded so there is always at least one profile.
 */
@Singleton
class ProfileRepositoryImpl @Inject constructor(
    private val dao: ProfileDao,
    private val syncDao: SyncDao,
    private val dataStore: DataStore<Preferences>,
) : ProfileRepository {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        // The seeded default must LOSE to any real edit, so it carries the oldest possible updatedAt:
        // stamped "now", a fresh install outranked the account's own profile and renamed it back to
        // "Me" on every device.
        scope.launch {
            syncDao.seedProfile(
                ProfileEntity(
                    id = DEFAULT_PROFILE_ID, name = SEED_NAME, isKids = false, colorIndex = 0,
                    createdAt = System.currentTimeMillis(), updatedAt = SEED_UPDATED_AT,
                ),
            )
            // Same repair for installs seeded by an older version and never edited since.
            dao.getById(DEFAULT_PROFILE_ID)?.let {
                val untouched = it.name == SEED_NAME && !it.isKids && it.colorIndex == 0 &&
                    it.avatarIndex == 0 && (it.updatedAt == 0L || it.updatedAt == it.createdAt)
                if (untouched) dao.upsert(it.copy(updatedAt = SEED_UPDATED_AT))
            }
        }
    }

    override fun observeProfiles(): Flow<List<Profile>> =
        dao.observeAll().map { rows -> rows.map(ProfileEntity::toProfile) }

    override val storedProfileId: Flow<String> =
        dataStore.data
            .map { it[KEY_ACTIVE_PROFILE] ?: DEFAULT_PROFILE_ID }
            .distinctUntilChanged()

    override val activeProfileId: StateFlow<String> =
        storedProfileId.stateIn(scope, SharingStarted.Eagerly, DEFAULT_PROFILE_ID)

    override val activeProfile: StateFlow<Profile?> =
        combine(storedProfileId, observeProfiles()) { id, profiles ->
            profiles.firstOrNull { it.id == id }
                ?: profiles.firstOrNull { it.id == DEFAULT_PROFILE_ID }
                ?: profiles.firstOrNull()
        }.stateIn(scope, SharingStarted.Eagerly, null)

    override suspend fun currentProfileId(): String =
        dataStore.data.first()[KEY_ACTIVE_PROFILE] ?: DEFAULT_PROFILE_ID

    override suspend fun setActiveProfile(profileId: String) {
        dataStore.edit { it[KEY_ACTIVE_PROFILE] = profileId }
    }

    override suspend fun createProfile(name: String, isKids: Boolean, colorIndex: Int, avatarIndex: Int): Profile {
        val now = System.currentTimeMillis()
        val profile = Profile(
            id = UUID.randomUUID().toString(),
            name = name,
            isKids = isKids,
            colorIndex = colorIndex,
            avatarIndex = avatarIndex,
            createdAt = now,
            updatedAt = now,
        )
        dao.upsert(ProfileEntity.from(profile))
        return profile
    }

    override suspend fun updateProfile(profile: Profile) {
        // Bump updatedAt so the edit (rename/avatar/kids) is detected as a change and pushed to other
        // devices, and so last-write-wins picks it over a stale remote copy.
        dao.upsert(ProfileEntity.from(profile.copy(updatedAt = System.currentTimeMillis())))
    }

    override suspend fun deleteProfile(profileId: String) {
        // The default profile is permanent.
        if (profileId == DEFAULT_PROFILE_ID) return
        syncDao.deleteProfile(profileId, System.currentTimeMillis())
        // If we just deleted the active profile, fall back to the default.
        if (currentProfileId() == profileId) {
            setActiveProfile(DEFAULT_PROFILE_ID)
        }
    }

    private companion object {
        const val SEED_NAME = "Me"
        const val SEED_UPDATED_AT = 1L
        val KEY_ACTIVE_PROFILE = stringPreferencesKey("active_profile_id")
    }
}
