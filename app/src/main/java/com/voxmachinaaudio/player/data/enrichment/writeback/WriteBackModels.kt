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

package com.voxmachinaaudio.player.data.enrichment.writeback

import android.net.Uri

/**
 * Input to [TagWriteBackOrchestrator.writeBack] — one file, one motion.
 *
 * The caller is responsible for having already decided WHAT to
 * write: [intendedTagBlob] is opaque to this orchestrator, exactly as it is
 * opaque to [com.voxmachinaaudio.player.audio.tagworker.TagWorkerClient.writeTag].
 * [appliedFieldsJson]/[appliedProvenanceJson] are the caller's own record of
 * which fields that blob represents and their provenance — this orchestrator
 * only persists them, it does not interpret them.
 *
 * **Exactly one of [intendedTagBlob] / [fieldMergeSpec] must be supplied —
 * [TagWriteBackOrchestrator.writeBack] enforces this at entry.** An ordinary
 * forward-apply or a whole-blob revert
 * ([com.voxmachinaaudio.player.data.enrichment.revert.RevertOrchestrator])
 * sets [intendedTagBlob] and leaves [fieldMergeSpec] `null`. A field-level revert
 * ([com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertOrchestrator])
 * sets [fieldMergeSpec] and leaves [intendedTagBlob] `null` — see
 * [fieldMergeSpec]'s own KDoc.
 */
data class WriteBackRequest(
    /** The song's CURRENT (pre-write) library id — the anchor-CURRENT leg
     *  of the two-leg rebind. */
    val songId: Long,
    /** The ORIGINAL file's SAF document URI. */
    val documentUri: Uri,
    /** [documentUri]'s parent directory — needed to create the temp
     *  document alongside it. */
    val parentDocumentUri: Uri,
    /** [documentUri]'s current display name (e.g. `Track.flac`). */
    val displayName: String,
    /** The file's MIME type — drives both the fenced-format guard and
     *  the temp document's own MIME at creation. */
    val mimeType: String,
    /**
     * [com.voxmachinaaudio.player.data.db.SongEntity.compressionType].
     * WavPack-DSD content carries the GENERIC WavPack container MIME, not a
     * `dsf`/`dff` MIME, so [mimeType] alone cannot detect it — the codebase's own
     * `SongEntity.isDsd` derivation requires BOTH `mimeType` in
     * [com.voxmachinaaudio.player.data.db.SongEntity.DSD_MIME_TYPES] AND
     * `compressionType` in
     * [com.voxmachinaaudio.player.data.db.SongEntity.DSD_COMPRESSION_TYPES].
     * The fenced-format guard checks this field against that SAME canonical set
     * (never a locally-redefined copy) so a `.wv` file whose
     * `compressionType == "WVDSD"` is refused exactly like a `.dsf`/`.dff`
     * file, never reaching the taglib write path.
     */
    val compressionType: String?,
    /** The complete, ready-to-write tag blob — opaque to this orchestrator.
     *  `null` iff [fieldMergeSpec] is supplied instead (see class KDoc) —
     *  [TagWriteBackOrchestrator.writeBack] then computes the actual write
     *  payload itself and this field is never read. */
    val intendedTagBlob: ByteArray?,
    /**
     * When non-null,
     * [TagWriteBackOrchestrator.writeBack] computes [intendedTagBlob] itself:
     * `TagWorkerPort.mergeTagBlobs(currentBlob, backupBlob, fieldCodes)`
     * against ITS OWN step-2 capture (`currentBlob`) of the file, taken
     * under the SAME held write-lock this whole motion runs under — never
     * against a caller-side capture taken earlier, unlocked. This closes a
     * capture-TOCTOU window: a caller-side (unlocked) capture used to build the
     * merge before calling `writeBack` could go stale, because a concurrent
     * writer could slip between that capture and `writeBack`'s own lock-held
     * one, so the merge could apply against a state already stale by the time
     * the write landed. Merging INSIDE `writeBack`, against `writeBack`'s
     * OWN capture, leaves exactly one capture, taken under the lock the whole
     * motion (including the eventual write) holds.
     *
     * [backupBlob] is the field-level revert's restore SOURCE — the row's
     * OWN (immutable, see [TagWriteBackOrchestrator] class KDoc)
     * `EnrichmentEntity.backupTagBlob`, never a caller-side capture.
     * [fieldCodes] are the stable ints
     * [com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertCodes]
     * maps
     * [com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField]
     * onto — passed straight through to
     * [com.voxmachinaaudio.player.audio.tagworker.TaglibNativeBridge.mergeTagBlobs]'s
     * native contract, uninterpreted by this class or by
     * [TagWriteBackOrchestrator].
     *
     * A merge failure inside `writeBack` (malformed blob, worker crash/
     * timeout, transport failure) aborts BEFORE step 3 (backup-commit) and
     * step 4 (write) — see [WriteBackOutcome.AbortedFieldMergeFailed].
     */
    val fieldMergeSpec: FieldMergeSpec? = null,
    /** Anchor-stamp inputs (backup-commit-time; [com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity]
     *  class KDoc) — used to compute [com.voxmachinaaudio.player.data.dedup.fingerprintOf]
     *  and populate the backup row's anchor columns. */
    val title: String,
    val artist: String,
    val durationMs: Long,
    val bitDepth: Int?,
    val sampleRate: Int?,
    val fileSize: Long?,
    /**
     * [com.voxmachinaaudio.player.data.db.SongEntity.canonicalLocation]/
     * [com.voxmachinaaudio.player.data.db.SongEntity.fileName] at
     * backup-commit time, from the PRE-write `songs` row. The path-stable
     * re-anchor key [com.voxmachinaaudio.player.data.enrichment.EnrichmentAnchorReconciler]'s
     * primary tier matches on — see [com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity.canonicalLocation]'s
     * own KDoc for the full contract. Every production caller supplies these
     * from its own already-loaded, pre-write `SongEntity` (never re-derived
     * post-write).
     */
    val canonicalLocation: String,
    val fileName: String,
    /** What the caller intends to record as landed once the write succeeds
     *  (the applied-record update — opaque JSON blobs). */
    val appliedFieldsJson: String?,
    val appliedProvenanceJson: String?,
    /**
     * Forward-path batch group key. Every
     * file accepted in ONE enrichment gesture (e.g. "apply to this whole
     * album") shares the same [batchId], stamped verbatim onto
     * [com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity.batchId]
     * by `rebind()`'s applied-overlay update — purely additive to the write
     * motion (no other orchestrator behavior changes). Read back by
     * [com.voxmachinaaudio.player.data.enrichment.revert.RevertOrchestrator.revertBatch]
     * for the STRONG-FORM batch-undo. `null` for a single-track
     * apply (no batch context) — including every revert-write
     * [com.voxmachinaaudio.player.data.enrichment.revert.RevertOrchestrator]
     * itself dispatches (a restore is not itself part of a forward batch).
     */
    val batchId: String?,
    /**
     * Guards against a concurrent cross-VM accept bookkeeping race.
     * `false` (default — every pre-existing call site
     * stays source- AND behavior-compatible) preserves the ORIGINAL
     * wholesale-replace: [appliedFieldsJson]/[appliedProvenanceJson] are
     * stored EXACTLY as supplied, no merge. This is the correct, REQUIRED
     * behavior for every revert path
     * ([com.voxmachinaaudio.player.data.enrichment.revert.RevertOrchestrator]/
     * [com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertOrchestrator]) —
     * those callers already compute [appliedFieldsJson] as the FULL, FINAL
     * intended state (often `null`, or a deliberately PRUNED/shrunk JSON);
     * merging it onto the row's current value would silently UN-PRUNE a key
     * the revert exists to remove.
     *
     * `true` (set by the two accept paths —
     * [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.performAccept]/
     * [com.voxmachinaaudio.player.ui.viewmodel.DiscogsReviewViewModel.performAccept])
     * tells [TagWriteBackOrchestrator.performMotion] to re-merge
     * [appliedFieldsJson]/[appliedProvenanceJson] ONE MORE TIME, inside the
     * held lock, onto the row it reads fresh at that step — those two
     * callers already compute their OWN [appliedFieldsJson] via a
     * PRE-LOCK `mergeAppliedJson(existingRow?.appliedFieldsJson, ...)` read
     * (honest at the moment it was taken, but stale by the time this motion
     * reaches its own lock-held bookkeeping step if a second, independent
     * accept dispatch — e.g. AcoustID racing Discogs on the SAME song —
     * lands its own write in the gap). The in-lock re-merge closes that
     * window: the caller's own union wins on any genuine field collision,
     * but a DIFFERENT field the other writer just landed survives rather
     * than being silently erased by a wholesale overwrite.
     */
    val mergeAppliedJsonOntoCurrent: Boolean = false,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WriteBackRequest) return false
        return songId == other.songId &&
            documentUri == other.documentUri &&
            parentDocumentUri == other.parentDocumentUri &&
            displayName == other.displayName &&
            mimeType == other.mimeType &&
            compressionType == other.compressionType &&
            intendedTagBlobEquals(intendedTagBlob, other.intendedTagBlob) &&
            fieldMergeSpec == other.fieldMergeSpec &&
            title == other.title &&
            artist == other.artist &&
            durationMs == other.durationMs &&
            bitDepth == other.bitDepth &&
            sampleRate == other.sampleRate &&
            fileSize == other.fileSize &&
            canonicalLocation == other.canonicalLocation &&
            fileName == other.fileName &&
            appliedFieldsJson == other.appliedFieldsJson &&
            appliedProvenanceJson == other.appliedProvenanceJson &&
            batchId == other.batchId &&
            mergeAppliedJsonOntoCurrent == other.mergeAppliedJsonOntoCurrent
    }

    override fun hashCode(): Int {
        var result = songId.hashCode()
        result = 31 * result + documentUri.hashCode()
        result = 31 * result + parentDocumentUri.hashCode()
        result = 31 * result + displayName.hashCode()
        result = 31 * result + mimeType.hashCode()
        result = 31 * result + (compressionType?.hashCode() ?: 0)
        result = 31 * result + (intendedTagBlob?.contentHashCode() ?: 0)
        result = 31 * result + (fieldMergeSpec?.hashCode() ?: 0)
        result = 31 * result + title.hashCode()
        result = 31 * result + artist.hashCode()
        result = 31 * result + durationMs.hashCode()
        result = 31 * result + (bitDepth?.hashCode() ?: 0)
        result = 31 * result + (sampleRate?.hashCode() ?: 0)
        result = 31 * result + (fileSize?.hashCode() ?: 0)
        result = 31 * result + canonicalLocation.hashCode()
        result = 31 * result + fileName.hashCode()
        result = 31 * result + (appliedFieldsJson?.hashCode() ?: 0)
        result = 31 * result + (appliedProvenanceJson?.hashCode() ?: 0)
        result = 31 * result + (batchId?.hashCode() ?: 0)
        result = 31 * result + mergeAppliedJsonOntoCurrent.hashCode()
        return result
    }

    private companion object {
        fun intendedTagBlobEquals(a: ByteArray?, b: ByteArray?): Boolean = when {
            a == null && b == null -> true
            a == null || b == null -> false
            else -> a.contentEquals(b)
        }
    }
}

/**
 * See [WriteBackRequest.fieldMergeSpec]'s own KDoc for the full contract —
 * this is purely the value-holder shape (with `ByteArray`/`IntArray`-aware
 * `equals`/`hashCode`, the same discipline [WriteBackRequest] itself
 * already carries for its own `ByteArray` field).
 */
data class FieldMergeSpec(
    val backupBlob: ByteArray,
    val fieldCodes: IntArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is FieldMergeSpec) return false
        return backupBlob.contentEquals(other.backupBlob) && fieldCodes.contentEquals(other.fieldCodes)
    }

    override fun hashCode(): Int {
        var result = backupBlob.contentHashCode()
        result = 31 * result + fieldCodes.contentHashCode()
        return result
    }
}

/**
 * Terminal outcome of [TagWriteBackOrchestrator.writeBack] — every branch
 * of the write motion / failure contract.
 */
sealed class WriteBackOutcome {
    /** The full motion completed: backup committed, write landed, witnessed
     *  equal, swapped, re-read, and rebound. [songId] is the FINAL id the
     *  enrichment row lives at (may equal or differ from the request's pre-write id;
     *  a rebind that meets a sibling collision leaves it at the old id).
     *  [songRowId] is the id of the song's `songs` row after the re-read, which
     *  can differ from [songId]. */
    data class Success(val songId: Long, val songRowId: Long) : WriteBackOutcome()

    /** Fenced-format refusal — [WriteBackRequest.mimeType] names a fenced
     *  (non-writable) format (WAV/AIFF/DSD) OR [WriteBackRequest.compressionType]
     *  names DSD content carried under a generic container MIME
     *  (WavPack-DSD). Nothing was touched;
     *  the lock was never acquired for this outcome. */
    data object AbortedFencedFormat : WriteBackOutcome()

    /** Step 2 (CAPTURE) did not produce a backup — writing without a backup is forbidden.
     *  Original untouched, no Room row written. */
    data object AbortedNoBackup : WriteBackOutcome()

    /**
     * Step 2.5 (FIELD
     * MERGE) ran because [WriteBackRequest.fieldMergeSpec] was non-null, and
     * [com.voxmachinaaudio.player.data.enrichment.writeback.TagWorkerPort.mergeTagBlobs]
     * reported anything other than
     * [com.voxmachinaaudio.player.audio.tagworker.TagWorkerClient.MergeOutcome.Success]
     * (a malformed current/backup blob, a `TagKind` mismatch, a worker
     * crash/timeout, or a transport failure). Fires BEFORE step 3
     * (backup-commit) and step 4 (write) — same posture as [AbortedNoBackup]:
     * original untouched, no Room row written, honest outcome. Never fires
     * for an ordinary [WriteBackRequest.intendedTagBlob]-based request
     * ([fieldMergeSpec] `null`).
     */
    data object AbortedFieldMergeFailed : WriteBackOutcome()

    /** Step 4 (WRITE to TEMP) failed — temp reaped (best-effort), original
     *  untouched. The backup row from step 3 remains, still anchored at the
     *  pre-write `songId` (revert-reachable). */
    data object AbortedWriteFailed : WriteBackOutcome()

    /** Step 5 (WITNESS) RAN and the pre/post checksums DIFFERED — a genuine
     *  post-write corruption catch. Temp reaped, original untouched.
     *  Same backup-row posture as [AbortedWriteFailed]. Distinct from
     *  [WitnessUnavailable]: this is the signal that must never drown in
     *  expected-[WitnessUnavailable] noise. */
    data object AbortedWitnessFailed : WriteBackOutcome()

    /** Step 5 (WITNESS) could not be run — [AudioPayloadWitness.checksumOf]
     *  reported `null` on one or both sides ([AudioPayloadWitness.Verdict.Unavailable]) —
     *  an unopenable fd, an undemuxable container, no audio stream found, or
     *  the native `voxmachina_ffmpeg` library unavailable (see
     *  [AudioPayloadWitness.Real]'s own KDoc for the full enumeration).
     *  Fail-closed identically to [AbortedWitnessFailed] (temp reaped,
     *  original untouched, backup still revert-reachable at the pre-write
     *  id) — kept as a SEPARATE outcome purely for observability: "could not verify" must never be conflated with
     *  "verified corrupt." */
    data object WitnessUnavailable : WriteBackOutcome()

    /** Step 6 (SWAP) orphaned the temp (original removed, promote-rename
     *  failed even after retry) — [orphanedTempUri] is the sole surviving
     *  file and must be recovered by [SafDocumentWritePort.recoverOrphanedTemps],
     *  never reaped. The backup row remains at the pre-write `songId`. */
    data class SwapOrphaned(val orphanedTempUri: Uri) : WriteBackOutcome()

    /** The swap physically landed but step 7 (RE-READ) could not resolve an
     *  observed `songId` — [staleSongId] is where the backup row (and, if
     *  present, the loudness row) remain anchored; both are still
     *  revert-reachable via that id (a failed/mispredicted write leaves the backup
     *  reachable via the still-CURRENT id). No rebind was attempted — substituting a guess is forbidden. */
    data class WriteLandedRebindIncomplete(val staleSongId: Long) : WriteBackOutcome()
}
