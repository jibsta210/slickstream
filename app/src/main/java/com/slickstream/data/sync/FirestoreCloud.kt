package com.slickstream.data.sync

import com.google.firebase.firestore.CollectionReference
import com.google.firebase.firestore.DocumentChange
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.MetadataChanges
import com.slickstream.core.model.MediaItem
import com.slickstream.core.model.MediaType
import com.slickstream.core.model.PlaybackProgress
import com.slickstream.core.model.Profile
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import java.util.concurrent.Executors

/**
 * Firestore side of [SyncCloud]. [collection] resolves a collection for the signed-in account.
 *
 * Layout:  users/{uid}/profiles/{profileId}
 *          users/{uid}/favorites/{profileId__TYPE_id}
 *          users/{uid}/history/{profileId__TYPE_mediaId_season_episode}
 *
 * A deletion replaces the document with {deleted:true, updatedAt, profileId}. Older app versions skip
 * such documents (no media id in them), so mixed versions stay safe.
 */
class FirestoreCloud(
    private val collection: (SyncKind) -> CollectionReference,
) : SyncCloud {

    override fun changes(kind: SyncKind): Flow<CloudBatch> = callbackFlow {
        var initial = true
        // INCLUDE metadata: when the server merely confirms the cached contents, that confirmation is
        // the only signal that we are up to date. Decoded on our own thread, never on the UI thread
        // (Firestore's default), or a big library would freeze the first seconds of every launch.
        val registration = collection(kind).addSnapshotListener(EXECUTOR, MetadataChanges.INCLUDE) { snap, error ->
            if (error != null) {
                close(error)
                return@addSnapshotListener
            }
            if (snap == null) return@addSnapshotListener
            val removed = ArrayList<String>()
            val changes = ArrayList<SyncRecord>()
            for (c in snap.documentChanges) {
                if (c.type == DocumentChange.Type.REMOVED) removed += c.document.id
                else runCatching { decode(kind, c.document) }.getOrNull()?.let(changes::add)
            }
            trySend(CloudBatch(changes, removed, initial, fromServer = !snap.metadata.isFromCache))
            initial = false
        }
        awaitClose { registration.remove() }
    }.buffer(Channel.UNLIMITED)

    override fun put(kind: SyncKind, records: List<SyncRecord>, onRejected: (Throwable) -> Unit) {
        val col = collection(kind)
        // Firestore persists queued writes on disk and sends them when it can; don't wait for that.
        records.chunked(MAX_BATCH).forEach { chunk ->
            val batch = col.firestore.batch()
            chunk.forEach { batch.set(col.document(it.key), encode(it)) }
            batch.commit().addOnFailureListener(EXECUTOR) { onRejected(it) }
        }
    }

    private fun encode(r: SyncRecord): Map<String, Any?> = when (val p = r.payload) {
        null -> mapOf(
            "deleted" to true, "profileId" to r.profileId, "updatedAt" to r.updatedAt,
            "mergedInto" to r.mergedInto,
        )
        is SyncPayload.ProfileData -> p.profile.toMap()
        is SyncPayload.FavoriteData ->
            p.item.toMap(r.updatedAt) + mapOf("profileId" to r.profileId, "updatedAt" to r.updatedAt)
        is SyncPayload.HistoryData ->
            p.item.toMap(r.updatedAt) + p.progress.toMap() + ("profileId" to r.profileId)
    }

    private fun decode(kind: SyncKind, doc: DocumentSnapshot): SyncRecord? {
        val data = doc.data ?: return null
        val updatedAt = (data["updatedAt"] as? Number)?.toLong()
        if (data["deleted"] == true) {
            return SyncRecord(
                doc.id, data["profileId"] as? String ?: return null, updatedAt ?: 0L, null,
                data["mergedInto"] as? String,
            )
        }
        if (kind == SyncKind.PROFILE) {
            val profile = data.toProfile() ?: return null
            return SyncRecord(doc.id, profile.id, profile.updatedAt, SyncPayload.ProfileData(profile))
        }
        val profileId = data["profileId"] as? String ?: return null
        val item = data.toMediaItem() ?: return null
        if (kind == SyncKind.HISTORY) {
            val progress = data.toPlaybackProgress() ?: return null
            return SyncRecord(doc.id, profileId, progress.updatedAt, SyncPayload.HistoryData(item, progress))
        }
        // Favourites written by older versions have no updatedAt, and their addedAt is re-stamped on
        // every launch, so it can't be trusted: rank them below any deletion or newer-version write.
        return SyncRecord(doc.id, profileId, updatedAt ?: 0L, SyncPayload.FavoriteData(item))
    }

    private fun Profile.toMap(): Map<String, Any?> = mapOf(
        "id" to id, "name" to name, "isKids" to isKids, "colorIndex" to colorIndex,
        "avatarIndex" to avatarIndex, "createdAt" to createdAt, "updatedAt" to updatedAt,
    )

    private fun Map<String, Any?>.toProfile(): Profile? {
        val id = this["id"] as? String ?: return null
        val createdAt = long("createdAt") ?: 0L
        return Profile(
            id = id,
            name = this["name"] as? String ?: "",
            isKids = this["isKids"] as? Boolean ?: false,
            colorIndex = int("colorIndex") ?: 0,
            avatarIndex = int("avatarIndex") ?: 0,
            createdAt = createdAt,
            // Older docs (pre-updatedAt) fall back to createdAt so they never win over a real edit.
            updatedAt = long("updatedAt") ?: createdAt,
        )
    }

    private fun MediaItem.toMap(addedAt: Long): Map<String, Any?> = mapOf(
        "id" to id, "mediaType" to mediaType.name, "title" to title, "overview" to overview,
        "posterUrl" to posterUrl, "backdropUrl" to backdropUrl, "voteAverage" to voteAverage,
        "releaseDate" to releaseDate, "genreIds" to genreIds, "imdbId" to imdbId, "addedAt" to addedAt,
    )

    private fun Map<String, Any?>.toMediaItem(): MediaItem? {
        val id = int("id") ?: return null
        val type = mediaType("mediaType") ?: return null
        return MediaItem(
            id = id,
            mediaType = type,
            title = this["title"] as? String ?: "",
            overview = this["overview"] as? String ?: "",
            posterUrl = this["posterUrl"] as? String,
            backdropUrl = this["backdropUrl"] as? String,
            voteAverage = (this["voteAverage"] as? Number)?.toDouble() ?: 0.0,
            releaseDate = this["releaseDate"] as? String,
            genreIds = (this["genreIds"] as? List<*>)?.mapNotNull { (it as? Number)?.toInt() }.orEmpty(),
            imdbId = this["imdbId"] as? String,
        )
    }

    // "mt"/"mediaId" are separate from the media map's own keys so the two maps can share a document.
    private fun PlaybackProgress.toMap(): Map<String, Any?> = mapOf(
        "mediaId" to mediaId, "mt" to mediaType.name, "season" to season, "episode" to episode,
        "positionMs" to positionMs, "durationMs" to durationMs, "updatedAt" to updatedAt,
        "infoHash" to infoHash,
    )

    private fun Map<String, Any?>.toPlaybackProgress(): PlaybackProgress? {
        val id = int("mediaId") ?: return null
        val type = mediaType("mt") ?: return null
        return PlaybackProgress(
            mediaId = id,
            mediaType = type,
            season = int("season"),
            episode = int("episode"),
            positionMs = long("positionMs") ?: 0L,
            durationMs = long("durationMs") ?: 0L,
            updatedAt = long("updatedAt") ?: 0L,
            infoHash = this["infoHash"] as? String,
        )
    }

    private fun Map<String, Any?>.int(k: String) = (this[k] as? Number)?.toInt()
    private fun Map<String, Any?>.long(k: String) = (this[k] as? Number)?.toLong()
    private fun Map<String, Any?>.mediaType(k: String) =
        (this[k] as? String)?.let { v -> MediaType.entries.firstOrNull { it.name == v } }

    private companion object {
        const val MAX_BATCH = 400   // Firestore allows 500 writes per batch
        val EXECUTOR = Executors.newSingleThreadExecutor { Thread(it, "library-sync").apply { isDaemon = true } }
    }
}
