package com.slickstream.data.sync

import com.slickstream.core.model.MediaItem
import com.slickstream.core.model.MediaType
import com.slickstream.core.model.PlaybackProgress
import com.slickstream.core.model.Profile
import kotlinx.coroutines.flow.Flow

/** The three mirrored collections. [collection] doubles as the Firestore collection name. */
enum class SyncKind(val collection: String) {
    PROFILE("profiles"),
    FAVORITE("favorites"),
    HISTORY("history"),
}

/** What a live record carries. A record with a null payload is a deletion ("tombstone"). */
sealed interface SyncPayload {
    data class ProfileData(val profile: Profile) : SyncPayload
    data class FavoriteData(val item: MediaItem) : SyncPayload
    data class HistoryData(val item: MediaItem, val progress: PlaybackProgress) : SyncPayload
}

/**
 * One replicated row. [key] is the cloud document id and is identical on every device.
 * The highest [updatedAt] wins everywhere; on a tie a deletion wins, so both sides agree.
 */
data class SyncRecord(
    val key: String,
    val profileId: String,
    val updatedAt: Long,
    val payload: SyncPayload?,
    /** Profile tombstones only: the profile this one was folded into (same person, two ids). */
    val mergedInto: String? = null,
) {
    val isDeletion: Boolean get() = payload == null
}

/** Changes from the cloud. [initial] = first batch of a (re)subscription, i.e. the full contents. */
data class CloudBatch(
    val changes: List<SyncRecord>,
    val removedKeys: List<String> = emptyList(),
    val initial: Boolean = false,
    /** False while only the on-device cache has answered; pushes wait for the server's view. */
    val fromServer: Boolean = true,
)

/** The remote side. The Flow fails when the subscription dies, so the caller can resubscribe. */
interface SyncCloud {
    fun changes(kind: SyncKind): Flow<CloudBatch>

    /** Queue writes durably and return at once. NEVER waits for the server: an offline or throttled
     *  device would otherwise hang here. [onRejected] fires if the server refuses them. */
    fun put(kind: SyncKind, records: List<SyncRecord>, onRejected: (Throwable) -> Unit)
}

/** The on-device side. */
interface SyncStore {
    /** Emits whenever rows of [kind] (including deletions) may have changed. */
    fun localChanges(kind: SyncKind): Flow<Unit>

    /** Every live row and tombstone of [kind], across all profiles. */
    suspend fun snapshot(kind: SyncKind): List<SyncRecord>

    /** Apply a remote record if it is newer than what is stored (atomic last-write-wins). */
    suspend fun apply(kind: SyncKind, record: SyncRecord)

    /** Fold same-named duplicate profiles together and repair a dangling active profile. */
    suspend fun reconcileProfiles()

    /** Called before syncing with [accountId]. Deletions made under another account are forgotten: both
     *  accounts use the same row keys, so they would delete the new account's rows. */
    suspend fun bindAccount(accountId: String)

    /** Follow profile merges to the surviving id. */
    suspend fun resolveProfile(profileId: String): String
}

object SyncKeys {
    fun favorite(profileId: String, type: MediaType, id: Int) = "${profileId}__${type.name}_$id"

    fun history(profileId: String, type: MediaType, id: Int, season: Int?, episode: Int?) =
        "${profileId}__${type.name}_${id}_${season ?: -1}_${episode ?: -1}"

    class Parsed(val type: MediaType, val id: Int, val season: Int, val episode: Int)

    /** Reverse of [favorite] / [history]; season and episode are -1 when the key has none. */
    fun parse(key: String): Parsed? {
        val parts = key.substringAfter("__", "").split("_")
        if (parts.size != 2 && parts.size != 4) return null
        val type = MediaType.entries.firstOrNull { it.name == parts[0] } ?: return null
        val nums = parts.drop(1).map { it.toIntOrNull() ?: return null }
        return Parsed(type, nums[0], nums.getOrElse(1) { -1 }, nums.getOrElse(2) { -1 })
    }

    /** The same row under another profile (keys are "profileId__rest"; profile ids never contain "__"). */
    fun rekey(key: String, toProfileId: String) = "${toProfileId}__${key.substringAfter("__")}"
}
