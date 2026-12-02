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
 * Intermediate state for the loss-detection watch.
 * Table `sanctum_reconciler_memo`.
 *
 * A row exists for each fingerprint that `SanctumReconciler` has
 * observed as absent from the current `songs` table at least once since
 * it was last present. The counter increments on each subsequent scan-
 * completion event that still does not see the fingerprint. The row is
 * deleted when the fingerprint reappears.
 *
 * **Fingerprint format (load-bearing):**
 * `title | artist | durationBucket30ms` per
 * [com.voxmachinaaudio.player.data.dedup.Fingerprinter] `:30`.
 * NOT `durationBucket10ms`. Joins `logical_song.fingerprint`.
 *
 * **Controlled-mutation semantics:** this table is NOT insert-only.
 * `SanctumReconciler` performs:
 *  - INSERT on first disappearance of a fingerprint.
 *  - UPDATE on each subsequent scan while the fingerprint remains absent
 *    (increments `consecutiveMissingScans`, updates `lastScanTs`).
 *  - DELETE when the fingerprint reappears in `songs`.
 * No other component writes to this table outside backup-restore.
 *
 * **Not archived.** This table is intentionally absent from the
 * `SanctumArchive` envelope. Memo state is intermediate observation.
 * On restore to a new device, `SanctumReconciler` rebuilds memo state from
 * scratch over the next few scan-completion events. In-flight loss-watch
 * state (counter ≥ 1, threshold not yet crossed) resets to zero; the
 * graduation predicate restarts from fresh observations. This asymmetry is
 * declared and lawful.
 *
 * **No predicate graduation here.** The reconciler maintains running counters;
 * it does not decide what counts as a confirmed loss. That decision lives in
 * the loss-graduation step. `consecutiveMissingScans` can grow indefinitely
 * until either the fingerprint reappears (DELETE) or the loss-graduation step
 * graduates the row to the loss ledger.
 *
 * @param fingerprint Stable logical identity — `title | artist | durationBucket30ms`
 *   per `Fingerprinter.kt:55`. Joins `logical_song.fingerprint`.
 * @param firstMissingTs Wall-clock milliseconds of the first scan that did not
 *   observe this fingerprint.
 * @param consecutiveMissingScans Counter incremented per scan-completion event
 *   while the fingerprint is absent. Starts at 1 on insert.
 * @param lastScanTs Wall-clock milliseconds of the most recent scan that
 *   contributed to the counter.
 */
@Entity(tableName = "sanctum_reconciler_memo")
data class SanctumReconcilerMemoEntity(
    @PrimaryKey
    val fingerprint: String,
    val firstMissingTs: Long,
    val consecutiveMissingScans: Long,
    val lastScanTs: Long,
)
