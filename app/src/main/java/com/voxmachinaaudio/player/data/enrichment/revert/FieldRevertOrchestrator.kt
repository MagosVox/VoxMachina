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
import android.util.Log
import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.enrichment.EnrichmentDao
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField
import com.voxmachinaaudio.player.data.enrichment.writeback.FieldMergeSpec
import com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestrator
import com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackOutcome
import com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackRequest
import org.json.JSONException
import org.json.JSONObject

/**
 * Field-level revert orchestrator: restores selected fields of a song's file
 * from its backup, leaving every other field as it currently is.
 *
 * [RevertOrchestrator] is the whole-blob single-row core; this class is the
 * field-selective counterpart, kept OUT of that class because the underlying
 * operation is a real field-level tag merge
 * ([com.voxmachinaaudio.player.audio.tagworker.TaglibNativeBridge.mergeTagBlobs] /
 * `taglib_native_bridge.cpp`'s `MergeTagBlobs`). This class is the thin
 * Kotlin orchestration wrapping it.
 *
 * **Capture and merge do NOT happen here.** This class builds an ordinary
 * [WriteBackRequest] with [WriteBackRequest.fieldMergeSpec] set (the row's OWN
 * immutable `backupTagBlob` plus the selected [FieldRevertCodes]) and
 * [WriteBackRequest.intendedTagBlob] left `null`, and dispatches it to
 * [writeBackOrchestrator] exactly as [RevertOrchestrator] dispatches an
 * ordinary whole-blob request — **this class adds NO revert-only
 * branch into `writeBack`'s motion**, mirroring [RevertOrchestrator]'s own
 * "thin wrapper" discipline. Capturing the file here and again under the
 * write-lock would leave a capture-TOCTOU window: a concurrent writer could
 * slip between the two captures and the merge would be computed against a
 * state already stale by the time the write landed. So
 * [TagWriteBackOrchestrator] itself owns capturing current AND merging
 * against it, both under the SAME held lock — see that class's own KDoc. A
 * merge failure aborts BEFORE any write (surfaced as
 * [WriteBackOutcome.AbortedFieldMergeFailed], folded into
 * [FieldRevertOutcome.MergeFailed] below) and this class touches
 * nothing on disk itself.
 *
 * **Provenance is PRUNED, not wholesale-nulled.** Nulling the row's ENTIRE
 * `appliedFieldsJson`/`appliedProvenanceJson` is correct for a WHOLE-row
 * revert (nothing is "still applied" after one) but WRONG for a PARTIAL
 * field revert: reverting only TITLE from a row with `{"title":...,
 * "album_artist":...}` applied would null the WHOLE column, so the
 * still-applied ALBUM_ARTIST would lose its provenance badge AND the row
 * would drop out of [EnrichmentDao.allApplied]/
 * [EnrichmentDao.appliedHistory]/album-readiness queries even though a real
 * fetched field is still live on the file. **This is handled caller-side,
 * NOT inside `writeBack`'s `rebind()` step-8** — `rebind()` only ever
 * persists whatever [WriteBackRequest.appliedFieldsJson]/
 * [WriteBackRequest.appliedProvenanceJson] it is handed; it does not (and,
 * per [RevertOrchestrator]'s own "thin wrapper"/"no revert-only branch"
 * discipline, must not) know a revert is even happening. [pruneJsonKeys]
 * below computes the RESIDUAL JSON (the row's current applied JSON with the
 * REVERTED fields' own keys removed) and this class passes THAT as the
 * request's `appliedFieldsJson`/`appliedProvenanceJson` — null only if
 * removing the reverted keys leaves nothing behind.
 *
 * **Applied-JSON key convention.** [pruneJsonKeys] and [jsonKeyOf] below
 * assume a flat JSON object keyed by [EnrichmentField.name] lowercased (e.g.
 * `"album_artist"`, matching the test fixture's `"title"` key —
 * [RevertOrchestratorTest]'s `seedEnrichmentRow` helper). **Whatever builds
 * the forward-apply JSON MUST use this exact convention, or [pruneJsonKeys]
 * silently prunes nothing** (an unrecognized key is left untouched, per
 * [pruneJsonKeys]'s own fail-open-on-unknown-keys discipline below).
 *
 * **Live.**
 * [com.voxmachinaaudio.player.MainActivity]'s `ReviewQueuePaneHost`/hub
 * Route wires both
 * [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.revertWholeSong]
 * and
 * [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.revertFields]
 * to [revertFields] below (`MainActivity.kt`'s `onRevertWholeSong`/
 * `onRevertField` callbacks) — every method here executes in the shipped
 * build whenever a listener confirms a revert from that route.
 *
 * **File-locator gap.** Same as [RevertOrchestrator]:
 * [EnrichmentEntity][com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity]
 * carries no parent-directory URI, so every method below takes it as a
 * caller-supplied argument rather than inventing new SAF parent-lookup
 * machinery.
 */
class FieldRevertOrchestrator(
    private val enrichmentDao: EnrichmentDao,
    // Not read by [revertFields] itself (the caller supplies the loaded
    // [song], see that method's KDoc) — kept on the constructor
    // for interface stability with every existing call site/test fixture
    // and parity with [RevertOrchestrator]'s own shape, not because this
    // class still queries it.
    private val songDao: SongDao,
    private val writeBackOrchestrator: TagWriteBackOrchestrator,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    /**
     * Restores [fields] of `songId`'s file from its backup, keeping every
     * other field's CURRENT (on-disk) value untouched. [parentDocumentUri]
     * is the file-locator-gap argument (class KDoc) — same shape as
     * [RevertOrchestrator.revertTrack]'s own parameter.
     *
     * [fields] empty is a no-op ([FieldRevertOutcome.NothingToRevert]) —
     * there is nothing to select, and dispatching a "merge zero fields"
     * call would be a wasted round trip through `:tagworker` that returns
     * the current blob byte-identical to itself.
     *
     * **No capture, no merge, here.** This method builds ONE
     * [WriteBackRequest] (with [WriteBackRequest.fieldMergeSpec] set) and
     * dispatches it — [writeBackOrchestrator] performs the capture AND the
     * merge itself, under its own held lock. See class KDoc.
     *
     * **[documentUri] — caller-derived, non-optional.**
     * The writable SAF tree document URI for this
     * song's file — NOT `song.uri` (which for a MediaStore-origin row stays
     * `content://media` for PLAYBACK and is not itself
     * tag-writable). The caller derives this via
     * [com.voxmachinaaudio.player.data.enrichment.writeback.SharedApplyDispatch.deriveDocumentUri] —
     * the SAME accept-path derivation
     * [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.performAccept]
     * uses — mirroring the accept path so a revert on a
     * MediaStore-origin song can actually write instead of failing every
     * time with [WriteBackOutcome.AbortedWriteFailed]. Kept NON-OPTIONAL
     * deliberately: a default falling back to `Uri.parse(song.uri)` here
     * would silently reintroduce that bug at any
     * call site an author forgets to update.
     *
     * **[song] — caller-supplied, no internal re-read.**
     * Every production caller ([com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.dispatchFieldRevert]
     * and its own [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.revertMixedFields]
     * sibling) already loads the [SongEntity] itself to derive [documentUri]
     * above, so this method does not call [songDao] a SECOND time for the
     * SAME row; that would be a double-read
     * against this codebase's own single-load discipline (see
     * [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel]'s
     * own "resolved ONCE" house rule, `EnrichmentReviewViewModel.kt`'s
     * `performAccept` comment at its `effectiveCandidate` read). The caller
     * threads its own already-loaded row through instead. [mimeType]
     * being `null` on it fails closed to [FieldRevertOutcome.SongMissing].
     */
    suspend fun revertFields(
        songId: Long,
        fields: Set<EnrichmentField>,
        parentDocumentUri: Uri,
        documentUri: Uri,
        song: SongEntity,
    ): FieldRevertOutcome {
        if (fields.isEmpty()) return FieldRevertOutcome.NothingToRevert

        // A row's mere existence proves a backup-commit WAS ATTEMPTED for
        // this songId — it does not
        // prove backupTagBlob is non-null (EnrichmentEntity.backupTagBlob's own
        // KDoc: a sidecar-carrier ART
        // accept mints a minimal anchoring row with NO text-tag backup). The
        // real null-check is 6 lines below (backupBlob); see
        // FieldRevertOutcome.NothingToRevert's own KDoc for why this row-
        // existence gate is narrower than the whole-row revert's appliedFieldsJson gate.
        val row = enrichmentDao.findBySongId(songId) ?: return FieldRevertOutcome.NothingToRevert

        // A row's mere existence does not prove a non-null backupTagBlob (see
        // EnrichmentEntity.backupTagBlob's own KDoc: a sidecar-carrier ART
        // accept mints a minimal anchoring row with no text-tag backup).
        // There is nothing for THIS class to merge fields from; the caller
        // (EnrichmentReviewViewModel) is expected to route such a row's
        // revert through SidecarArtWritePort instead — this is the
        // defensive fail-closed guard for a caller that does not.
        val backupBlob = row.backupTagBlob ?: return FieldRevertOutcome.NothingToRevert

        // No second songDao.findSongById here — [song] is the caller's own
        // already-loaded row (this method's own KDoc).
        // Fails closed on a null mimeType (mirrors RevertOrchestrator.revertRow
        // verbatim) — never fabricate a MIME the write path would then trust;
        // FieldRevertOutcome.SongMissing's own KDoc already names this case.
        val mimeType = song.mimeType ?: return FieldRevertOutcome.SongMissing

        // Residual JSON, reverted-field keys removed — see
        // class KDoc. Computed BEFORE dispatch since it only ever reads the
        // row's CURRENT applied JSON, never writeBack's own outcome.
        val revertedKeys = fields.mapTo(mutableSetOf(), ::jsonKeyOf)
        val residualFieldsJson = pruneJsonKeys(row.appliedFieldsJson, revertedKeys)
        val residualProvenanceJson = pruneJsonKeys(row.appliedProvenanceJson, revertedKeys)

        val request = WriteBackRequest(
            songId = songId,
            documentUri = documentUri,
            parentDocumentUri = parentDocumentUri,
            displayName = song.fileName,
            mimeType = mimeType,
            compressionType = song.compressionType,
            intendedTagBlob = null,
            fieldMergeSpec = FieldMergeSpec(
                backupBlob = backupBlob,
                fieldCodes = FieldRevertCodes.codesOf(fields),
            ),
            title = song.title,
            artist = song.artist,
            durationMs = song.durationMs,
            bitDepth = song.bitDepth,
            sampleRate = song.sampleRate,
            fileSize = song.fileSize,
            canonicalLocation = song.canonicalLocation,
            fileName = song.fileName,
            appliedFieldsJson = residualFieldsJson,
            appliedProvenanceJson = residualProvenanceJson,
            // A field-level restore-write is never itself part of a
            // forward batch — mirrors RevertOrchestrator.revertRow verbatim.
            batchId = null,
        )

        val outcome = writeBackOrchestrator.writeBack(request)
        return when (outcome) {
            is WriteBackOutcome.Success -> {
                enrichmentDao.stampReverted(outcome.songId, clock())
                FieldRevertOutcome.Reverted(outcome)
            }
            WriteBackOutcome.AbortedFieldMergeFailed -> FieldRevertOutcome.MergeFailed
            else -> FieldRevertOutcome.WriteBackFailed(outcome)
        }
    }

    private companion object {
        private const val TAG = "FieldRevertOrchestrator"

        /** See class KDoc's "Applied-JSON key convention" note. */
        fun jsonKeyOf(field: EnrichmentField): String = field.name.lowercase()

        /**
         * Removes [keys] from the JSON OBJECT string [json], returning the
         * residual JSON — or `null` if [json] is `null`/blank/unparseable,
         * OR if removing [keys] leaves the object empty. Unrecognized keys already absent
         * from [json] are a no-op, never an error — a caller reverting a
         * field that was never forward-applied in the first place (e.g. a
         * row backed up but never enriched) is a legitimate call, not a
         * malformed one.
         *
         * Fails safe on an unparseable [json] by returning `null` rather
         * than propagating the original string untouched — an unparseable
         * applied-overlay column is itself already a data-integrity
         * anomaly this method should not paper over by pretending pruning
         * succeeded.
         */
        fun pruneJsonKeys(json: String?, keys: Set<String>): String? {
            if (json.isNullOrBlank()) return null
            val obj = try {
                JSONObject(json)
            } catch (e: JSONException) {
                Log.e(TAG, "pruneJsonKeys: unparseable applied-overlay JSON, dropping to null", e)
                return null
            }
            for (key in keys) obj.remove(key)
            return if (obj.length() == 0) null else obj.toString()
        }
    }
}
