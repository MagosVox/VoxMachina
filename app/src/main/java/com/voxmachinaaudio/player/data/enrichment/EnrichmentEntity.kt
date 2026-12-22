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

package com.voxmachinaaudio.player.data.enrichment

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Room entity for `enrichment_records` — the applied-overlay + original-tag
 * backup record.
 *
 * **Own table, keyed by the volatile `songId` (the same primary-key +
 * anchor-stamp idiom as
 * [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity]).**
 * A library row dies and re-mints (new synthetic/MediaStore id) on
 * rebuild/re-index, and — uniquely for this table — a SUCCESSFUL tag write it
 * itself performs also re-keys the song. The anchor-stamp columns below are
 * NOT a fingerprint-match resolution cascade like
 * [com.voxmachinaaudio.player.data.loudness.LoudnessAnchor] — a
 * title/artist write defeats that cascade. They exist purely so the
 * write-path coordinator can identify and re-anchor THIS row:
 * **anchor-CURRENT, then REBIND-TO-OBSERVED** — durably anchored to the
 * pre-write `songId` before the write dispatches (a crash mid-write leaves
 * revert reachable via the still-current id), then re-anchored to the ACTUAL
 * observed post-re-read `songId` the coordinator holds directly once the
 * write/re-read/re-key motion completes. [reanchorSongId] in [EnrichmentDao]
 * is the bare re-key primitive for both legs of that rebind.
 *
 * **Two-phase row lifecycle (capture → commit → write → swap → re-read →
 * rebind), reflected in nullability.** A row is created the moment a
 * text-tag write's backup CAPTURE durably commits (the write is FORBIDDEN and
 * honestly skipped without a committed backup for THAT text-tag write) — but
 * [backupTagBlob] itself is nullable: a row's mere EXISTENCE proves it was
 * durably anchored (a text-tag backup-commit, OR a sidecar-carrier ART
 * accept's minimal anchoring row), NOT that a text-tag backup specifically
 * was ever captured — [backupTagBlob]'s own KDoc is the authority on that
 * narrower claim. [appliedFieldsJson] / [appliedProvenanceJson] /
 * [appliedAtMs] stay null until a write (of either carrier) succeeds — a row
 * with a non-null [backupTagBlob] but a null [appliedAtMs] names the
 * crash-safety window between "backup committed" and "write landed" (a
 * capture-side crash leaves no backup, so the write is forbidden; this window
 * is the SYMMETRIC one, after backup but before/during write).
 *
 * **Backup is VALUE-faithful, not byte-faithful.**
 * [backupTagBlob] is the format-specific COMPLETE tag block — every frame/
 * field (including exotic/non-standard frames the simplified property-map
 * drops) plus all embedded pictures — captured by `:tagworker`'s complete-tag
 * JNI (beyond the Kyant0 fork's `propertyMap`). NOT a whole-file backup
 * (audio is untouched by contract; whole-file backup would duplicate hundreds
 * of MB of unchanged PCM). The blob's own internal shape
 * (container-format-specific serialization) is the write-back layer's
 * concern, not this schema's — this column is opaque storage.
 *
 * **Table definition and insert payload, not a read result.** A row holding a
 * large backup cannot be returned through one CursorWindow, so [EnrichmentDao]
 * reads rows as [EnrichmentRecordRow] and reads the backup on its own, in pieces.
 *
 * **[appliedFieldsJson] / [appliedProvenanceJson] are JSON blobs, not
 * per-field columns.**
 * The matching engine's exact per-field vocabulary
 * (recording/release/artist/art/etc.) is not fixed by this schema;
 * enumerating explicit nullable columns would either guess that field list
 * wrong (risking another additive migration) or duplicate
 * [com.voxmachinaaudio.player.data.db.TagEnrichmentUpdate]'s shape — a
 * false cognate, not to be conflated (that carrier is tag-PASSTHROUGH from
 * local file metadata, not a fetch-and-apply overlay).
 * [appliedProvenanceJson] carries the same key-set as [appliedFieldsJson],
 * each value one of [EnrichmentProvenance]'s names — the substrate for
 * provenance-badging every fetched field.
 *
 * **Revert's schema is frozen with the row.** [lastRevertedAtMs] is declared
 * now, null until a revert writes it, so recording a restore's timestamp
 * needs no schema change.
 *
 * **[batchId].** A forward-path group key — every file accepted in one
 * enrichment gesture (e.g. "apply to this whole album") shares the SAME
 * [batchId], stamped by
 * [com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestrator]'s
 * `rebind()` step alongside the rest of the applied-overlay ([appliedFieldsJson]
 * class KDoc). Read back by [com.voxmachinaaudio.player.data.enrichment.revert.RevertOrchestrator.revertBatch]
 * to select every row from one gesture for a single durable batch-undo — an
 * explicit group key, not a weaker session/timestamp-window heuristic. Null
 * for rows never written under a batch context (single-track applies, or any
 * row predating this column).
 */
@Entity(
    tableName = "enrichment_records",
    indices = [
        // Mirrors LoudnessMeasurementEntity's own composite anchor index —
        // same four-column discriminator leading edge, same rationale (the
        // re-anchor lookup narrows candidates by fingerprint first).
        Index(value = ["fingerprint", "bitDepth", "sampleRate", "mimeType"]),
    ],
)
data class EnrichmentEntity(
    /** Volatile library song id (`songs.id`). Primary key — see class KDoc's
     *  anchor-CURRENT-then-rebind-to-OBSERVED account. */
    @PrimaryKey val songId: Long,


    /** [com.voxmachinaaudio.player.data.dedup.fingerprintOf] text
     *  fingerprint at backup-commit time.
     *
     *  **The FALLBACK match-cascade tier, not the primary one.**
     *  [EnrichmentAnchorReconciler] tries [canonicalLocation] +
     *  [fileName] FIRST — the path-stable key a successful enrichment write
     *  never mutates. This fingerprint (`title|artist|durationMs`) is tried
     *  only when the path anchor is null (a row predating the path anchor, or
     *  already orphaned at the `33→34` backfill) or finds no live song (a
     *  genuinely MOVED file) — because a successful enrichment write's whole
     *  job is to RENAME the song, which permanently defeats a
     *  fingerprint-only re-anchor for exactly the rows this table exists to
     *  protect. Preserved BYTE-for-BYTE as the fallback cascade (contrast
     *  [com.voxmachinaaudio.player.data.loudness.LoudnessAnchor], the
     *  resolver this fallback tier still reuses verbatim). */
    val fingerprint: String,
    /** [com.voxmachinaaudio.player.data.db.SongEntity.bitDepth] at
     *  backup-commit time. */
    val bitDepth: Int?,
    /** [com.voxmachinaaudio.player.data.db.SongEntity.sampleRate] at
     *  backup-commit time. */
    val sampleRate: Int?,
    /** [com.voxmachinaaudio.player.data.db.SongEntity.mimeType] at
     *  backup-commit time. */
    val mimeType: String?,
    /** [com.voxmachinaaudio.player.data.db.SongEntity.fileSize] at
     *  backup-commit time — the pre-write file size (the write, by
     *  definition, may change it). */
    val fileSize: Long?,

    /**
     * [com.voxmachinaaudio.player.data.db.SongEntity.canonicalLocation]
     * at backup-commit time.
     *
     * **The path-stable re-anchor key, paired with [fileName], PRIMARY over
     * [fingerprint] for [EnrichmentAnchorReconciler]'s re-anchor cascade.**
     * `(canonicalLocation, fileName)` is the engine's own durable
     * cross-rescan file identity — a `unique = true` index on
     * [com.voxmachinaaudio.player.data.db.SongEntity], "one row per
     * physical file" — unlike [fingerprint] (`title|artist|durationMs`),
     * which a successful enrichment write DELIBERATELY MUTATES (the write's
     * whole job is to rename the song), permanently defeating a
     * fingerprint-only re-anchor for exactly the successfully-enriched rows.
     * A write never moves a file's path, so this key survives the exact
     * churn [fingerprint] cannot.
     *
     * **Captured from the PRE-write `songs` row, never re-derived from
     * post-write state** — a write must not be able to move the
     * anchor onto its own result. Nullable — rows predating this column (or
     * an already-orphaned row at the moment of the `33→34` backfill, whose
     * `songId` names no live `songs` row to backfill FROM) land
     * `NULL` and degrade gracefully to the [fingerprint] fallback cascade
     * — no fabricated path, no guessed re-anchor.
     */
    val canonicalLocation: String? = null,
    /** [com.voxmachinaaudio.player.data.db.SongEntity.fileName] at
     *  backup-commit time — see [canonicalLocation]'s own KDoc; the two
     *  columns together are the composite path-stable re-anchor key.
     *  Null under the exact same conditions as [canonicalLocation]. */
    val fileName: String? = null,


    /** Complete format-specific tag block (all frames/fields + all embedded
     *  pictures) captured from the ORIGINAL file by `:tagworker`'s
     *  complete-tag JNI, BEFORE the write dispatches. A non-null value
     *  proves a text-tag backup was durably committed (class KDoc: no
     *  TEXT-TAG write without a committed backup). Opaque to this schema —
     *  the write-back layer defines the blob's internal shape.
     *
     *  **Nullable.** A row's mere EXISTENCE does not prove a tag backup
     *  exists: a SIDECAR-carrier ART
     *  accept on a song with no prior [EnrichmentEntity] row mints a MINIMAL
     *  anchoring row (see
     *  [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.recordSidecarArtAppliedHistory])
     *  so that accept is reachable from Recent Updates and revertable — but
     *  a sidecar art write never captures a text-tag backup (there is no tag
     *  write to back up), so fabricating one would be dishonest. `null`
     *  here names EXACTLY that case: an art-provenance-only row with no
     *  text-tag backup to restore. [com.voxmachinaaudio.player.data.enrichment.revert.RevertOrchestrator]
     *  and [com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertOrchestrator]
     *  both refuse (honest [com.voxmachinaaudio.player.data.enrichment.revert.RevertOutcome.NothingToRevert]/
     *  [com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertOutcome.NothingToRevert])
     *  rather than dispatch a tag write against a null backup — the
     *  ViewModel routes a null-backup row's revert through
     *  [com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtWritePort]
     *  instead (its own class KDoc). [com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestrator]'s
     *  own step 3 treats a null-backup existing row as equivalent to
     *  "no prior backup" and captures one fresh the FIRST time a real
     *  text-tag write reaches this song (that class's own KDoc). */
    val backupTagBlob: ByteArray?,
    /** Wall-clock instant [backupTagBlob] was durably committed (epoch ms) —
     *  BEFORE the write dispatches. Null under the exact
     *  same condition as [backupTagBlob] (no text-tag backup ever
     *  captured for this row) — see that field's own KDoc. */
    val backupCapturedAtMs: Long?,


    /** JSON object of field-name → applied (post-write) value, or null if no
     *  write has yet succeeded for this row (class KDoc's crash-safety
     *  window). The matching engine and the write-back layer define the field
     *  vocabulary; this schema treats it as opaque storage (class KDoc). */
    val appliedFieldsJson: String? = null,
    /** JSON object of field-name → [EnrichmentProvenance] name, same
     *  key-set as [appliedFieldsJson] — the provenance badge. Null under
     *  the same condition as [appliedFieldsJson]. */
    val appliedProvenanceJson: String? = null,
    /** Wall-clock instant the write succeeded and was witnessed (epoch ms),
     *  or null if no write has yet succeeded (class KDoc). */
    val appliedAtMs: Long? = null,


    /** Wall-clock instant of the most recent restore-from-backup action
     *  affecting this row, or null if never reverted. Stamped by
     *  [com.voxmachinaaudio.player.data.enrichment.revert.RevertOrchestrator]
     *  on a successful restore — see [batchId] for the sibling
     *  forward-path stamp.
     *
     *  **Survives a later write's backup-commit.**
     *  [com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestrator]'s
     *  step 3 updates only the anchor and backup columns of an existing row — this
     *  field is carried through untouched by every subsequent backup-commit,
     *  and is overwritten ONLY by an actual later
     *  [com.voxmachinaaudio.player.data.enrichment.revert.RevertOrchestrator]
     *  restore, never as a side effect of an ordinary forward apply. */
    val lastRevertedAtMs: Long? = null,

    /** Forward-path batch group key — see class KDoc [batchId] paragraph
     *  (schema migration `MIGRATION_30_31`). Null for
     *  single-track applies and every row that predates this column. */
    val batchId: String? = null,

    /**
     * The orphan-onset clock — schema v32 → v33 (additive).
     *
     * Wall-clock instant (epoch ms) [EnrichmentAnchorReconciler] first
     * observed this row's `songId` no longer naming a live song AND could
     * not re-anchor it to a live song this pass (a fully-failed match, drop
     * or ambiguity, in a completed reconcile pass — never set mid-pass).
     * **Null while the row is anchored to a live song** — a never-orphaned
     * row, or a row predating this column (a purely-additive v32→v33
     * migration; every pre-existing row lands here `NULL`, i.e.
     * "not currently known to be orphaned," the honest default for a
     * migration that cannot retroactively know an orphan's true onset).
     *
     * **Cleared to `null` whenever the row is observed live by any path
     * during a reconcile pass — not only this
     * reconciler's own remap.** [EnrichmentAnchorReconciler.runReconcile]
     * opens every pass with [com.voxmachinaaudio.player.data.enrichment.EnrichmentDao.clearOrphanedSinceForLiveRows],
     * an unconditional sweep clearing the clock on EVERY row currently keyed
     * to a live song — this covers the reconciler's own remap step, a re-key
     * performed by [com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestrator.rebind],
     * AND a same-`songId` resurrection (a row whose owning song vanished and
     * reappeared at the SAME id, never actually leaving the live set from
     * this reconciler's point of view, so no remap step would otherwise ever
     * touch its clock). A later re-orphan (a different churn event) always
     * starts a FRESH 5-day window, never inherits a stale clock from a prior
     * orphan episode — see [com.voxmachinaaudio.player.data.enrichment.EnrichmentDao.clearOrphanedSinceForLiveRows]'s
     * own KDoc.
     *
     * **One residual, documented edge — deliberately out of scope.**
     * A row that goes orphaned → live → orphaned entirely
     * BETWEEN two scan generations, with no reconcile pass ever observing it
     * live in between (an extreme, multi-churn-coalesced-scan window — e.g.
     * two library rebuilds landing back-to-back before this reconciler's
     * `.drop(1)`-gated subscription ever fires on the intermediate state),
     * is not caught by the live-row sweep above: the row's clock would still
     * read as the ORIGINAL orphan episode's onset when the second orphan
     * episode is observed, because no pass ever ran while it was live. This
     * is accepted as an extremely rare timing window, not a correctness
     * defect.
     *
     * Evicted (row deleted) once `now - orphanedSinceMs` exceeds the 5-day
     * grace window AND the row is still genuinely orphaned at eviction time
     * — [com.voxmachinaaudio.player.data.enrichment.EnrichmentAnchorReconciler]'s
     * own eviction pass re-checks liveness rather than trusting a stale
     * clock alone (a resurrected-but-not-yet-reclocked row must never be
     * evicted out from under itself).
     *
     * **The ONE specialization vs. [com.voxmachinaaudio.player.data.loudness.LoudnessAnchorReconciler]'s
     * own precedent.**
     * The loudness
     * reconciler deletes an unmatched orphan IMMEDIATELY (a lost LUFS is
     * cheaply re-measurable). This column exists because
     * [EnrichmentEntity.backupTagBlob] is NOT cheaply re-derivable — it is
     * the ONLY surviving copy of the pre-write tags, so an orphan
     * here gets a grace window before permanent loss, never an immediate
     * delete on the very first pass that fails to re-anchor it.
     */
    val orphanedSinceMs: Long? = null,
) {
    // ByteArray equality/hashCode must be structural, not referential —
    // precedent: SanctumRelicArtEntity.thumbnailBlob (data-class default
    // equals/hashCode is referential on ByteArray, which is wrong for a
    // Room row compared by value in tests/diffing).
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EnrichmentEntity) return false
        if (songId != other.songId) return false
        if (fingerprint != other.fingerprint) return false
        if (bitDepth != other.bitDepth) return false
        if (sampleRate != other.sampleRate) return false
        if (mimeType != other.mimeType) return false
        if (fileSize != other.fileSize) return false
        if (canonicalLocation != other.canonicalLocation) return false
        if (fileName != other.fileName) return false
        if (!backupTagBlobEquals(backupTagBlob, other.backupTagBlob)) return false
        if (backupCapturedAtMs != other.backupCapturedAtMs) return false
        if (appliedFieldsJson != other.appliedFieldsJson) return false
        if (appliedProvenanceJson != other.appliedProvenanceJson) return false
        if (appliedAtMs != other.appliedAtMs) return false
        if (lastRevertedAtMs != other.lastRevertedAtMs) return false
        if (batchId != other.batchId) return false
        if (orphanedSinceMs != other.orphanedSinceMs) return false
        return true
    }

    override fun hashCode(): Int {
        var result = songId.hashCode()
        result = 31 * result + fingerprint.hashCode()
        result = 31 * result + (bitDepth?.hashCode() ?: 0)
        result = 31 * result + (sampleRate?.hashCode() ?: 0)
        result = 31 * result + (mimeType?.hashCode() ?: 0)
        result = 31 * result + (fileSize?.hashCode() ?: 0)
        result = 31 * result + (canonicalLocation?.hashCode() ?: 0)
        result = 31 * result + (fileName?.hashCode() ?: 0)
        result = 31 * result + (backupTagBlob?.contentHashCode() ?: 0)
        result = 31 * result + (backupCapturedAtMs?.hashCode() ?: 0)
        result = 31 * result + (appliedFieldsJson?.hashCode() ?: 0)
        result = 31 * result + (appliedProvenanceJson?.hashCode() ?: 0)
        result = 31 * result + (appliedAtMs?.hashCode() ?: 0)
        result = 31 * result + (lastRevertedAtMs?.hashCode() ?: 0)
        result = 31 * result + (batchId?.hashCode() ?: 0)
        result = 31 * result + (orphanedSinceMs?.hashCode() ?: 0)
        return result
    }

    private companion object {
        fun backupTagBlobEquals(a: ByteArray?, b: ByteArray?): Boolean = when {
            a == null && b == null -> true
            a == null || b == null -> false
            else -> a.contentEquals(b)
        }
    }
}
