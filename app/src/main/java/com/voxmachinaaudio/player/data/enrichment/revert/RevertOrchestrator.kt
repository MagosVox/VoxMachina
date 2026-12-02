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

import android.net.Uri
import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.enrichment.EnrichmentDao
import com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity
import com.voxmachinaaudio.player.data.enrichment.writeback.SharedApplyDispatch
import com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestrator
import com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackOutcome
import com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackRequest

/**
 * Revert orchestrator.
 *
 * A revert is itself just another [TagWriteBackOrchestrator.writeBack] call —
 * dispatch the row's OWN [EnrichmentEntity.backupTagBlob] as the
 * `intendedTagBlob`, and the sealed motion carries every invariant this
 * class needs for free (witnessed write, re-read + re-key + rebind, all
 * inherited verbatim). **This class is a THIN WRAPPER — it adds NO
 * revert-ONLY branch into `writeBack`'s motion.** Rather than teach
 * `writeBack` a "this is a restore" mode, this class only ever dispatches
 * ordinary [WriteBackRequest]s. (The step-3 merge-onto-existing-row fix DOES
 * touch `writeBack` itself — but as a shared bugfix every caller receives
 * identically, forward-apply and revert alike, never as a revert-specific
 * carve-out.)
 *
 * **Backup does NOT re-capture on a revert.** [TagWriteBackOrchestrator]
 * makes the backup IMMUTABLE once first captured — an EXISTING row's
 * `backupTagBlob` is never overwritten again, by a forward-apply OR a revert.
 * Otherwise a revert's own capture would silently decay the backup toward
 * whatever state the file was in immediately BEFORE that revert, so a LATER
 * revert (of a different field, under [FieldRevertOrchestrator], or of the
 * same row again) could restore a decayed, non-pristine value while still
 * reporting success. This class's restore-write therefore leaves
 * `backupTagBlob` UNCHANGED (the same pristine original survives repeat
 * reverts too). See [TagWriteBackOrchestrator] class KDoc for the full
 * account.
 *
 * **DORMANT — [revertTrack] has NO production caller.**
 * [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel]
 * DOES still construct a real instance of this class (`MainActivity`'s
 * ViewModel factory: `RevertOrchestrator(db.enrichmentDao(), db.songDao(),
 * writeBackOrchestrator)`, retained on that ViewModel's own constructor for
 * interface stability — see its own KDoc on the `revertOrchestrator`
 * parameter) — but that ViewModel's `revertWholeSong` does not dispatch
 * [revertTrack]; the whole-song revert surface is routed through
 * [com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertOrchestrator.revertFields]
 * instead (enumerating every currently-applied field from the row, then
 * restoring exactly those — a whole-blob restore would silently clobber fields
 * a cross-source or out-of-band-edited row never named in its own confirm
 * dialog). Every scope method below (including [revertTrack]) is
 * still a `suspend fun` a FUTURE caller could invoke — this class remains
 * structurally sound and is not itself broken — but NONE of them execute in
 * the shipped build.
 *
 * **Field-selective (single-field) revert lives in [FieldRevertOrchestrator].**
 * This class restores only a row's COMPLETE backup blob;
 * [FieldRevertOrchestrator] is the sibling class that wraps the SAME sealed
 * `writeBack` motion via [com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackRequest.fieldMergeSpec]
 * and does not touch this class. Do not extend THIS class toward partial
 * restore; that is [FieldRevertOrchestrator]'s own, separate, scope.
 *
 * **File-locator gap (not resolved here).** [EnrichmentEntity] does
 * not itself carry the file's document URI, parent directory, or MIME —
 * those live on [com.voxmachinaaudio.player.data.db.SongEntity], read
 * fresh via [songDao] at revert time (title/artist/durationMs/uri/fileName/
 * mimeType/compressionType/bitDepth/sampleRate/fileSize — all reused
 * directly, no new derivation). The ONE piece no stored data supplies is the
 * document's PARENT directory URI ([WriteBackRequest.parentDocumentUri]) —
 * SAF does not expose a generic child→parent docId resolution, and no
 * existing mechanism in this codebase persists it per-song. Every scope
 * method below therefore takes a caller-supplied `parentDocumentUriFor`
 * resolver rather than inventing new SAF parent-lookup machinery (this class
 * is a pure-Kotlin reuse of the sealed write path) — resolving that gap for
 * a real caller belongs to the integration layer, most likely the SAME
 * folder-browse/tree context a forward-apply UI caller already needs for
 * [WriteBackRequest] itself.
 */
class RevertOrchestrator(
    private val enrichmentDao: EnrichmentDao,
    private val songDao: SongDao,
    private val writeBackOrchestrator: TagWriteBackOrchestrator,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    /** Reverts ONE song — the primitive every scope method below calls
     *  repeatedly. [parentDocumentUri] is the file-locator gap (class KDoc)
     *  the caller supplies directly for this single-track case. */
    suspend fun revertTrack(songId: Long, parentDocumentUri: Uri): RevertOutcome {
        val row = enrichmentDao.findBySongId(songId) ?: return RevertOutcome.NothingToRevert
        return revertRow(row, parentDocumentUri)
    }

    /**
         * Reverts every song in album [albumId] carrying a currently-applied
         * overlay. Album membership resolved via
         * [SongDao.songIdsByAlbum] — no new album-key
         * derivation (class KDoc file-locator paragraph; [albumId] IS the clean
         * reuse this scope needed, unlike the parent-URI gap).
         */
    suspend fun revertAlbum(albumId: Long, parentDocumentUriFor: suspend (Long) -> Uri?): RevertBatchResult {
        val songIds = songDao.songIdsByAlbum(albumId)
        if (songIds.isEmpty()) return RevertBatchResult.EMPTY
        val rows = enrichmentDao.findBySongIds(songIds)
        return revertRows(rows, parentDocumentUriFor)
    }

    /** Reverts every row sharing the STRONG-FORM [batchId] — see
     *  [com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity.batchId]. */
    suspend fun revertBatch(batchId: String, parentDocumentUriFor: suspend (Long) -> Uri?): RevertBatchResult {
        val rows = enrichmentDao.findByBatchId(batchId)
        return revertRows(rows, parentDocumentUriFor)
    }

    /** Reverts every currently-applied row, library-wide. */
    suspend fun revertAll(parentDocumentUriFor: suspend (Long) -> Uri?): RevertBatchResult {
        val rows = enrichmentDao.allApplied()
        return revertRows(rows, parentDocumentUriFor)
    }

    private suspend fun revertRows(
        rows: List<EnrichmentEntity>,
        parentDocumentUriFor: suspend (Long) -> Uri?,
    ): RevertBatchResult {
        val reverted = mutableMapOf<Long, WriteBackOutcome.Success>()
        val skipped = mutableListOf<Long>()
        val failed = mutableMapOf<Long, RevertOutcome>()

        for (row in rows) {
            val parentDocumentUri = parentDocumentUriFor(row.songId)
            val outcome = if (parentDocumentUri == null) {
                RevertOutcome.SongMissing
            } else {
                revertRow(row, parentDocumentUri)
            }
            when (outcome) {
                is RevertOutcome.Reverted -> reverted[row.songId] = outcome.outcome
                RevertOutcome.NothingToRevert -> skipped += row.songId
                RevertOutcome.SongMissing, is RevertOutcome.WriteBackFailed -> failed[row.songId] = outcome
            }
        }
        return RevertBatchResult(reverted, skipped, failed)
    }

    /**
         * The single-row restore core every scope method funnels through.
         *
         * **Revert-marking choice.**
         * The [WriteBackRequest] this dispatches carries `appliedFieldsJson =
         * null` / `appliedProvenanceJson = null` — so `writeBack`'s own sealed
         * `rebind()` step ALREADY clears the applied-overlay back to "nothing
         * currently applied" as an ordinary consequence of the normal motion (no
         * special-casing needed there). `appliedAtMs` is still stamped
         * (non-null) by that same `rebind()` step, because it means "a write
         * landed at this time" — true for a restore exactly as it is for a
         * forward apply (both are `writeBack` calls); it is NOT an
         * "is-currently-enriched" flag (see [EnrichmentEntity.appliedAtMs]
         * class KDoc: "the write succeeded and was witnessed", full stop). This
         * class then adds the ONE fact `writeBack` genuinely cannot know on its
         * own — that THIS write was a revert — via the separate
         * [EnrichmentDao.stampReverted] call after [WriteBackOutcome.Success].
         * Clear-to-null is chosen over a distinct "reverted" marker column/value
         * because [EnrichmentEntity]'s own KDoc already names this exact
         * precedent (`deleteBySongId`'s KDoc: "distinct from `lastRevertedAtMs`
         * which records a partial-field restore that KEEPS THE ROW") — nulling
         * the overlay while keeping the row (backup — UNCHANGED, still the
         * pristine original, per [TagWriteBackOrchestrator]'s immutable-backup
         * rule — and anchor stamp) is precisely that KEEPS-THE-ROW
         * restore, letting a future re-revert (undo-the-undo) work by the exact
         * same mechanism.
         *
         * **Re-read/re-key inherited, asserted not assumed.** [WriteBackOutcome.Success.songId]
         * is whatever `writeBack`'s own step 7 observed — this method
         * does not special-case or bypass it; a restore that skipped it would be
         * "revert does nothing" (row silently orphaned at a stale id). Verified
         * by [RevertOrchestratorTest]'s dedicated re-key assertion.
         */
    private suspend fun revertRow(row: EnrichmentEntity, parentDocumentUri: Uri): RevertOutcome {
        // The "currently has a live overlay" gate is appliedFieldsJson, NOT
        // appliedAtMs -- see RevertOutcome.NothingToRevert KDoc for the full
        // rationale (appliedAtMs is re-stamped on every successful writeBack
        // call, including this very revert, so gating on it would make a
        // just-reverted row look re-revertible forever).
        if (row.appliedFieldsJson == null) return RevertOutcome.NothingToRevert

        // Guard — a row can exist with backupTagBlob == null (a
        // sidecar-carrier ART accept's minimal anchoring row, EnrichmentEntity.backupTagBlob
        // own KDoc). This class is a THIN WRAPPER over the tag-write-back motion
        // (class KDoc) and has no business dispatching a tag write with no backup
        // to restore — the caller (EnrichmentReviewViewModel) is expected to
        // route a null-backup row's revert through SidecarArtWritePort
        // instead of this method; this is the defensive fail-closed guard
        // for a caller that does not.
        val backupBlob = row.backupTagBlob ?: return RevertOutcome.NothingToRevert

        val song = songDao.findSongById(row.songId)
        val mimeType = song?.mimeType ?: return RevertOutcome.SongMissing

        // Same substitution
        // as FieldRevertOrchestrator.revertFields (that class's own KDoc):
        // song.uri stays content://media for a MediaStore-origin row
        // (the PLAYBACK URI) and is not itself tag-writable. This
        // class has no production callers (class KDoc), but
        // the rule is "every write-dispatch site routes through
        // deriveDocumentUri," so this dormant-but-structurally-sound path gets
        // the same treatment rather than diverging silently from its live sibling.
        val documentUri = SharedApplyDispatch.deriveDocumentUri(
            songUri = song.uri,
            parentDocId = song.parentDocId,
            fileName = song.fileName,
            parentDocumentUri = parentDocumentUri,
            songId = row.songId,
            logTag = TAG,
        ) ?: return RevertOutcome.SongMissing

        val request = WriteBackRequest(
            songId = row.songId,
            documentUri = documentUri,
            parentDocumentUri = parentDocumentUri,
            displayName = song.fileName,
            mimeType = mimeType,
            compressionType = song.compressionType,
            intendedTagBlob = backupBlob,
            title = song.title,
            artist = song.artist,
            durationMs = song.durationMs,
            bitDepth = song.bitDepth,
            sampleRate = song.sampleRate,
            fileSize = song.fileSize,
            canonicalLocation = song.canonicalLocation,
            fileName = song.fileName,
            appliedFieldsJson = null,
            appliedProvenanceJson = null,
            // A restore-write is never itself part of a forward batch.
            batchId = null,
        )

        val outcome = writeBackOrchestrator.writeBack(request)
        return when (outcome) {
            is WriteBackOutcome.Success -> {
                enrichmentDao.stampReverted(outcome.songId, clock())
                RevertOutcome.Reverted(outcome)
            }
            else -> RevertOutcome.WriteBackFailed(outcome)
        }
    }

    private companion object {
        private const val TAG = "RevertOrchestrator"
    }
}
