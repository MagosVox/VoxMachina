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

package com.voxmachinaaudio.player.data.enrichment.revert

import com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackOutcome

/** Per-row terminal outcome of [RevertOrchestrator]'s single-row restore path. */
sealed class RevertOutcome {
    /** The restore-write succeeded — [outcome] is the underlying
     *  [WriteBackOutcome.Success] the sealed `writeBack` motion returned
     *  (carrying the FINAL, re-read/re-keyed `songId`). [RevertOrchestrator] has already stamped
     *  `lastRevertedAtMs` by the time this is returned. */
    data class Reverted(val outcome: WriteBackOutcome.Success) : RevertOutcome()

    /** No row exists at the target `songId`, or the row exists but carries
     *  no currently-applied overlay ([com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity.appliedFieldsJson]
     *  is null) — there is nothing to undo. Never attempted a write.
     *
     *  **Discriminator.** The gate is
     *  [com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity.appliedFieldsJson],
     *  NOT [com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity.appliedAtMs]
     *  — `appliedAtMs` is re-stamped on EVERY successful `writeBack` call,
     *  INCLUDING a revert (see [com.voxmachinaaudio.player.data.enrichment.EnrichmentDao.appliedHistory]
     *  KDoc for the full rationale), so testing it here would have made a
     *  just-reverted row look STILL revertible — a second `revertTrack` on
     *  the same row would silently re-run the restore-write (harmless in
     *  itself, but masks the real idempotency contract) rather than
     *  correctly reporting [NothingToRevert]. */
    data object NothingToRevert : RevertOutcome()

    /** The file cannot be located/described well enough to dispatch a
     *  restore-write. Fails closed rather than fabricating a MIME or a
     *  document location. Never attempted a write. Three causes, all
     *  folded into this one case:
     *  1. The row's `songId` no longer names a live
     *     [com.voxmachinaaudio.player.data.db.SongEntity].
     *  2. That song carries no `mimeType` this orchestrator could safely use.
     *  3. [com.voxmachinaaudio.player.data.enrichment.writeback.SharedApplyDispatch.deriveDocumentUri]
     *     could not derive a writable SAF document URI for the song (see [RevertOrchestrator.revertRow]'s
     *     own KDoc at that call site). */
    data object SongMissing : RevertOutcome()

    /** The restore-write was attempted but [outcome] is a non-`Success`
     *  [WriteBackOutcome] — the sealed motion's own failure contract
     *  applies verbatim (backup/original posture per whichever branch
     *  fired); [RevertOrchestrator] does not reinterpret it. */
    data class WriteBackFailed(val outcome: WriteBackOutcome) : RevertOutcome()
}

/**
 * Aggregate result of a multi-row [RevertScope] revert — every target
 * `songId` this scope enumerated, partitioned by [RevertOutcome] shape.
 * `songId` here is always the PRE-restore id (the one the scope enumerated
 * by); a [Reverted] entry's OWN [WriteBackOutcome.Success.songId] may differ
 * (re-key) and is recoverable from [reverted]'s values.
 */
data class RevertBatchResult(
    val reverted: Map<Long, WriteBackOutcome.Success>,
    val skipped: List<Long>,
    val failed: Map<Long, RevertOutcome>,
) {
    companion object {
        val EMPTY = RevertBatchResult(emptyMap(), emptyList(), emptyMap())
    }
}
