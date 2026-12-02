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

/**
 * Per-call terminal outcome of [FieldRevertOrchestrator.revertFields] (field-level
 * revert).
 *
 * Deliberately a SEPARATE sealed class from [RevertOutcome], not a shared
 * supertype — [RevertOutcome.NothingToRevert]'s gate
 * (`appliedFieldsJson == null`) does not apply here (see
 * [FieldRevertOrchestrator]'s class KDoc for why a field-level revert's
 * "nothing to do" gate is narrower), and this call has a failure leg
 * ([MergeFailed]) [RevertOutcome] has no equivalent for — reusing that type
 * would mean either silently repurposing an existing case for a new meaning
 * or bolting on a case [RevertOrchestrator] never produces.
 *
 * There is no distinct capture-failure case. [FieldRevertOrchestrator] does not
 * capture the live file itself — [TagWriteBackOrchestrator] does,
 * under its own held lock (see that class's KDoc). A capture failure
 * surfaces exactly as it does for an ordinary whole-blob
 * request: [WriteBackOutcome.AbortedNoBackup], wrapped in [WriteBackFailed]
 * below.
 */
sealed class FieldRevertOutcome {
    /** The merge + restore-write succeeded — [outcome] is the underlying
     *  [WriteBackOutcome.Success] the sealed `writeBack` motion returned
     *  (re-read/re-key inherited verbatim, exactly as
     *  [RevertOutcome.Reverted]). [FieldRevertOrchestrator] has already
     *  stamped `lastRevertedAtMs` by the time this is returned. */
    data class Reverted(val outcome: WriteBackOutcome.Success) : FieldRevertOutcome()

    /** [fields] was empty, or no [com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity]
         *  row exists at the target `songId` — there is no backup blob to merge
         *  from. Never dispatched a [com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackRequest].
         *
         *  **Gate is row-existence, NOT `appliedFieldsJson` (unlike the whole-blob
         *  [RevertOutcome.NothingToRevert]).** A row's mere existence is
         *  sufficient to ATTEMPT this operation — [FieldRevertOrchestrator]
         *  restores individual fields from the backup regardless of whether a
         *  forward-apply overlay is currently live, so gating on
         *  `appliedFieldsJson` too would wrongly refuse a legitimate "restore
         *  just the Title from backup" call against a row that was captured
         *  (backed up) but never had a fetch-and-apply overlay written on top of
         *  it.
         *
         *  **Row existence does not prove a non-null `backupTagBlob`.**
         *  [com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity.backupTagBlob]'s
         *  own KDoc: a sidecar-carrier ART accept mints a MINIMAL anchoring row
         *  with no text-tag backup at all (there is no tag write to back up). A
         *  row existing at this gate therefore ATTEMPTS the operation, but
         *  [FieldRevertOrchestrator.revertFields] has its OWN, separate null
         *  check on `backupTagBlob` immediately after this gate — a row that
         *  passes THIS check can still fail closed to [NothingToRevert] a
         *  second time, this time genuinely meaning "no backup blob to merge
         *  from" (that check's own inline comment). The two-tier reality: row
         *  existence names "a backup-commit attempt happened for this song, OR a
         *  sidecar-only accept anchored it"; `backupTagBlob != null` names
         *  "and that attempt actually captured a text-tag backup." */
    data object NothingToRevert : FieldRevertOutcome()

    /** The row's `songId` no longer names a live [com.voxmachinaaudio.player.data.db.SongEntity]
     *  (or that song carries no `mimeType`) — mirrors [RevertOutcome.SongMissing]
     *  verbatim. Never dispatched a request. */
    data object SongMissing : FieldRevertOutcome()

    /**
     * `writeBack`'s own step 2.5 (FIELD MERGE) failed — mapped directly from
     * [WriteBackOutcome.AbortedFieldMergeFailed] (a malformed current/backup
     * blob, a `TagKind` mismatch, a worker crash/timeout, or a transport
     * failure inside [com.voxmachinaaudio.player.audio.tagworker.TaglibNativeBridge.mergeTagBlobs]).
     * **The write is NEVER dispatched on this path** — `writeBack` itself
     * aborts BEFORE step 3 (backup-commit) and step 4 (write); nothing on
     * disk or in Room is touched. Kept as its OWN [FieldRevertOutcome] case
     * (rather than folded into [WriteBackFailed]) because it is the one
     * failure shape unique to a field-level request — an ordinary whole-blob
     * [RevertOrchestrator] call can never produce it.
     */
    data object MergeFailed : FieldRevertOutcome()

    /** The restore-write was attempted but [outcome] is a non-`Success`
         *  [WriteBackOutcome] OTHER than [WriteBackOutcome.AbortedFieldMergeFailed]
         *  (which maps to [MergeFailed] instead) — the sealed motion's own
         *  failure contract applies verbatim, mirroring [RevertOutcome.WriteBackFailed].
         *  Includes a capture failure ([WriteBackOutcome.AbortedNoBackup]) —
         *  see the class KDoc. */
    data class WriteBackFailed(val outcome: WriteBackOutcome) : FieldRevertOutcome()
}
