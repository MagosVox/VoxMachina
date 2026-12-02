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
 * Append-only, monotonic ledger of confirmed losses. Table `sanctum_loss_ledger`.
 *
 * One row per fingerprint whose witnessed song was confirmed absent from the
 * library across the graduation window — `consecutiveMissingScans >= N` (3) AND
 * `(now - firstMissingTs) >= M` (30 days) — evaluated by
 * [com.voxmachinaaudio.player.data.sanctum.SanctumReconciler] against the
 * `sanctum_reconciler_memo` running counters.
 *
 * **Doctrine — "what came back is no longer the same thing."** The ledger records
 * the EVENT of loss, never the current state of the library. A row, once written,
 * stays forever. If the lost song is later re-added (restored from backup,
 * re-imported, re-scanned), the ledger does NOT update or delete the row — a
 * re-presence does not retroactively un-absence the absence. The library is alive;
 * the chamber is memory. This is the same monotonic-append posture the Sanctum
 * event spine and the Open Hand discipline apply elsewhere.
 *
 * **Identity key = fingerprint** (`title | artist | durationBucket30ms`,
 * `Fingerprinter.kt`), key-continuous with the shipped
 * [SanctumSongWitnessEntity] / [SanctumReconcilerMemoEntity] substrate — the row
 * is a pure read of the fingerprint-keyed witness/memo rows the reconciler already
 * produces. URI is not the key: it is mechanically
 * unavailable at the graduation write (the file is gone), and it would graduate
 * permanent false losses on URI churn (remount / re-index / SAF re-grant). A
 * fingerprint's only cost is a rare, benign under-report (two distinct tracks
 * sharing title|artist|duration-bucket coalesce to one row) — the lawful cost of
 * an append-only record whose error is omission, never fabrication.
 *
 * **Insert-only, always — including on restore.** Graduation inserts (never
 * updates, never deletes). Backup restore UNION-MERGEs archived rows into this
 * table keyed by [fingerprint] — NOT the
 * wholesale-replace `commitRestore` semantic the other archived Sanctum tables
 * use — so a loss graduated after an older snapshot is never erased by restoring
 * that snapshot. No code path removes a row.
 *
 * **Archived.** This table is created at schema v40 and IS carried in the
 * `SanctumArchive` envelope: the envelope co-bump
 * ([com.voxmachinaaudio.player.share.SanctumArchive.CURRENT_SCHEMA_VERSION]
 * 26 -> 27 + the paired `Hop26to27` mapper step) and the union-merge restore path
 * (see [SanctumLossLedgerDao.insertAll]) landed together. A `.vox-annal` restore
 * union-merges archived losses into the on-device ledger.
 *
 * @param fingerprint Stable logical identity — `title | artist | durationBucket30ms`
 *   per `Fingerprinter.kt`. PRIMARY KEY; the monotonic dedupe axis.
 * @param title Song title at last witness, read from [SanctumSongWitnessEntity]
 *   at graduation time (the witness table is the sole durable title/artist source
 *   once the `songs` row is gone).
 * @param artist Artist at last witness; null if unavailable at witness time
 *   (Open Hand — the ledger row's `— {artist}` sub-clause then drops).
 * @param firstHeldTs Earliest `sanctum_events` whole-track timestamp stamped with
 *   this fingerprint — the "held since" moment; null if unretrievable (Open Hand —
 *   the "Held since" sub-clause then drops).
 * @param detectedTs Wall-clock milliseconds at which the loss graduated (the
 *   confirmation window closed). The ledger renders oldest-first by this column.
 */
@Entity(tableName = "sanctum_loss_ledger")
data class SanctumLossLedgerEntity(
    @PrimaryKey
    val fingerprint: String,
    val title: String,
    val artist: String?,
    val firstHeldTs: Long?,
    val detectedTs: Long,
)
