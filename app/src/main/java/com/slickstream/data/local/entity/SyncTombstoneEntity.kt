package com.slickstream.data.local.entity

import androidx.room.Entity

/**
 * Record of something deleted on purpose, so the deletion can travel to the other devices (even if it
 * happened offline) and so a stale copy arriving from the cloud can't bring the row back.
 * [kind] is a [com.slickstream.data.sync.SyncKind] name and [docKey] the cloud document id.
 */
@Entity(tableName = "sync_tombstones", primaryKeys = ["kind", "docKey"])
data class SyncTombstoneEntity(
    val kind: String,
    val docKey: String,
    val profileId: String,
    val deletedAt: Long,
    /** Profiles only: the surviving profile this one was merged into. */
    val mergedInto: String? = null,
)
