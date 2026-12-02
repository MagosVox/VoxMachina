/*
 * Vox Machina
 * Copyright (C) 2026 MagosVox
 *
 * This file is part of Vox Machina. Vox Machina is free software: you can
 * redistribute it and/or modify it under the terms of the GNU General
 * Public License, version 3 only, as published by the Free Software
 * Foundation, with the additional terms and the additional permission in
 * ADDITIONAL-TERMS.md.
 *
 * Vox Machina is distributed WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.voxmachinaaudio.player.data.db.sanctum

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Tier-1 BLOB snapshot of album art for cornerstone-class relics.
 * Table `sanctum_relic_art`.
 *
 * **Two writer paths.** The table holds at most one row per
 * `relicKey` slot. (1) Initial capture — `SanctumRelicArtDao.insert` (IGNORE,
 * first-wins, a defense against the burst-qualify race). (2) Cornerstone
 * reconciliation — `SanctumRelicArtDao.upsert` (REPLACE): the reconciler in
 * `SanctumWriter` DELIBERATELY overwrites the `first_song_whole` row to retarget the
 * relic to the listener's TRUE first whole-track (the earliest `sanctum_events`
 * row), which can differ from the first capture observed after this infrastructure
 * was deployed. It is NOT a no-op-if-present idempotent insert. Wholesale replace
 * also occurs during a [com.voxmachinaaudio.player.data.sanctum.SanctumArchiveIo]
 * `commitRestore` (`insertAll`, REPLACE).
 *
 * **No fingerprint dependency.** This table records the art for a named relic slot
 * (`relicKey`). It is intentionally decoupled from `logical_song.fingerprint` — the
 * relic is attributed by `songId`, but the stored BLOB survives `songs`-row deletion.
 * (The durable NAME of the cornerstone lives in `sanctum_song_witness`, not here.)
 *
 * **Tier-1 scope:** only `relicKey = "first_song_whole"` is used. Further
 * `relicKey` slots may be added without schema changes.
 *
 * @param relicKey Short string identifying which relic slot.
 *   Tier-1 uses `"first_song_whole"`.
 * @param songId The `songs.id` of the track the relic is attributed to at
 *   snapshot time. Nullable — future relics may have no song-row referent.
 * @param thumbnailBlob 256×256 WebP bytes captured at snapshot time. Null when
 *   art was unavailable at first-witness time (honest absence; no
 *   retry, no synthesis).
 * @param capturedTs Milliseconds-epoch of the relic's crossing. For a reconciled
 *   cornerstone this is the true-first event's `startTs` (the
 *   actual first crossing, potentially long in the past), NOT wall-clock-now at
 *   snapshot time.
 */
@Entity(tableName = "sanctum_relic_art")
data class SanctumRelicArtEntity(
    @PrimaryKey
    val relicKey: String,
    val songId: Long?,
    val thumbnailBlob: ByteArray?,
    val capturedTs: Long,
) {
    // ByteArray equality and hashCode must be structural, not referential.
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SanctumRelicArtEntity) return false
        if (relicKey != other.relicKey) return false
        if (songId != other.songId) return false
        if (capturedTs != other.capturedTs) return false
        if (thumbnailBlob != null && other.thumbnailBlob != null) {
            if (!thumbnailBlob.contentEquals(other.thumbnailBlob)) return false
        } else if (thumbnailBlob !== other.thumbnailBlob) return false
        return true
    }

    override fun hashCode(): Int {
        var result = relicKey.hashCode()
        result = 31 * result + (songId?.hashCode() ?: 0)
        result = 31 * result + (thumbnailBlob?.contentHashCode() ?: 0)
        result = 31 * result + capturedTs.hashCode()
        return result
    }
}
