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
 * Per-fingerprint denormalized snapshot of title/artist/last-witness-time.
 * Table `sanctum_song_witness`.
 *
 * Populated by `SanctumWriter` on every qualified `whole_track` play.
 * Survives `songs`-row deletion by design — the record is keyed by the stable
 * logical identity of the song, not by its current MediaStore row.
 *
 * **Fingerprint format (load-bearing):**
 * `title | artist | durationBucket30ms` per
 * [com.voxmachinaaudio.player.data.dedup.Fingerprinter] `:30`.
 * NOT `durationBucket10ms`. The `|` separator
 * is a literal pipe; the canonical value is lowercased and trimmed.
 * Joins `logical_song.fingerprint` via the two-query path:
 * `song_logical_membership.logicalSongId` → `logical_song.fingerprint`.
 *
 * **Upsert semantics:** on every qualified `whole_track` event, `INSERT OR REPLACE`
 * by `fingerprint`. Title/artist always reflect the most recent observation.
 * Different `songId`s that share the same fingerprint (same logical track scanned
 * under two MediaStore IDs) converge to the same witness row — correct by design.
 *
 * **Role in the ledger:** this table is the sole source of
 * title/artist for fingerprints whose `songs` row has been deleted before the
 * ledger-write can resolve them. The ledger writer joins through here at
 * graduation time.
 *
 * **Witnessed-only:** rows exist only for songs the listener PLAYED.
 * Songs scanned-but-never-played leave no witness row; they leave no ledger entry.
 *
 * @param fingerprint Stable logical identity — `title | artist | durationBucket30ms`
 *   per `Fingerprinter.kt:55`. Joins `logical_song.fingerprint`.
 * @param title Captured from `SongEntity.title` at last witness.
 * @param artist Captured from `SongEntity.artist` at last witness; null if
 *   unavailable at witness time.
 * @param lastWitnessTs Wall-clock milliseconds of the most recent qualified
 *   `whole_track` event.
 * @param lastWitnessedSongId Denorm for debug — the `songs.id` observed at
 *   last witness.
 */
@Entity(tableName = "sanctum_song_witness")
data class SanctumSongWitnessEntity(
    @PrimaryKey
    val fingerprint: String,
    val title: String,
    val artist: String?,
    val lastWitnessTs: Long,
    val lastWitnessedSongId: Long,
)
