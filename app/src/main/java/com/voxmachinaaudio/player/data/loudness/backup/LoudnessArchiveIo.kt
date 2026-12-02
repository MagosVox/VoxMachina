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

package com.voxmachinaaudio.player.data.loudness.backup

import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.LoudnessAnchorScanRow
import com.voxmachinaaudio.player.data.dedup.fingerprintOf
import com.voxmachinaaudio.player.data.loudness.LoudnessAnchor
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity
import com.voxmachinaaudio.player.data.loudness.LoudnessProvenance
import androidx.room.withTransaction
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Archive orchestrator for the loudness backup file.
 *
 * Sibling of [com.voxmachinaaudio.player.share.SanctumArchiveIo] (same
 * collect → seal / preview → commit shape; no SAF awareness lives here —
 * the caller feeds plain `ByteArray`s in and out, SAF reading/writing is the
 * screen layer's responsibility, per that class's own house convention).
 * Diverges from it in these ways:
 *  - **GZIP, not AES-GCM** — see [LoudnessArchive]'s class KDoc for the
 *    rationale (the Sanctum archive's seal guards against
 *    fabrication, a risk this archive format does not share; nothing here
 *    is sealed because nothing here needs sealing). Compression is done by
 *    [java.util.zip.GZIPOutputStream], the JDK's own
 *    primitive — no new dependency, no hand-rolled parallel container format.
 *  - **Restore is a mass run of the REAL anchor cascade**
 *    ([LoudnessAnchor.resolve]), not a table-replace — a restored file from a
 *    different device or churned library state must land correctly or not at
 *    all, which a bare INSERT-by-songId could never
 *    guarantee (the archive carries no songId at all — see the never-mirror
 *    law on [LoudnessArchive]).
 */
object LoudnessArchiveIo {

    /** The LN target. Duplicated as a constant here
     *  (rather than importing an apply-gate constant) because the archive is a
     *  side-effect-free data/export concern with no dependency on the
     *  apply seam — see [LoudnessMeasurementExporter] for the same constant, used identically
     *  for the derived-field computation there. */
    internal const val RATIFIED_TARGET_LUFS: Double = -18.0

    /** [commitRestore] Phase 2 chunk size — staged rows per `db.withTransaction`
     *  block. One transaction PER ROW does not scale to a 30k-track library:
     *  up to 30,000 individual SQLite transactions (each with its own
     *  commit/fsync overhead), ~15-60s wall time for a
     *  full-library restore. Chunking to ~500 rows per transaction amortizes
     *  that per-transaction overhead to ~2-4s while preserving the EXACT same
     *  per-row correctness guarantee: the precedence read
     *  ([com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDao.findBySongId])
     *  and the conditional write for a given songId still happen inside the
     *  SAME transaction as each other (sharing that transaction with
     *  up to 499 siblings) — the race this class's own Phase 2 KDoc describes
     *  curing (a concurrent scanner/backfill write landing between a stale
     *  read and a delayed write) is unaffected by the chunk boundary, since
     *  the read+write pairing for any ONE songId is still atomic. */
    internal const val RESTORE_CHUNK_SIZE = 500

    /** Lenient JSON — same house convention as
     *  [com.voxmachinaaudio.player.share.SanctumArchiveIo]'s own `json`:
     *  accepts archives produced by a future version whose formatVersion
     *  still matches but that may carry extra fields. */
    private val json: Json = Json {
        ignoreUnknownKeys = true
        prettyPrint = false
    }

    /** Outcome of a restore-file-parse attempt, prior to touching the
     *  database. Mirrors [com.voxmachinaaudio.player.share.SanctumArchiveIo.ImportPreview]'s
     *  shape. Every branch here is a **lawful refusal** —
     *  never a crash, never a partial import. */
    sealed interface ImportPreview {
        /** Archive parsed and its header validated; safe to run the anchor
         *  cascade and commit. */
        data class Ok(val archive: LoudnessArchive) : ImportPreview
        /** Bytes are not valid GZIP, or the decompressed content is not valid
         *  JSON, or does not decode into [LoudnessArchive], or the archive's
         *  own header lies about its own row count
         *  (see [preview]'s rowCount-integrity check) — corrupted or
         *  truncated file, or simply not a Vox loudness archive. */
        data class Malformed(val message: String) : ImportPreview
        /** [LoudnessArchive.formatVersion] exceeds this Engine's
         *  [LoudnessArchive.CURRENT_FORMAT_VERSION]. */
        data class FormatTooNew(val archiveVersion: Int, val appVersion: Int) : ImportPreview
        /** [LoudnessArchive.formatVersion] falls below
         *  [LoudnessArchive.UPGRADE_FLOOR_VERSION]. Unreachable today (no
         *  version has ever shipped below the floor) — carried for the same
         *  reason [com.voxmachinaaudio.player.share.SanctumArchiveIo]
         *  carries its own floor check: a named seam for the day a floor
         *  raise is needed, rather than an unbounded-backward-compat promise. */
        data class FormatTooOld(val archiveVersion: Int, val appVersion: Int) : ImportPreview
    }

    /** Outcome of [commitRestore] — the listener-facing counts
     *  (report counts to the listener). */
    data class RestoreResult(
        /** Rows whose anchor resolved against a live song AND were written
         *  as a gap-fill (see [matchedButSkippedAlreadyMeasured] for the
         *  resolved-but-not-written case). */
        val matched: Int,
        /** Rows whose anchor cascade dropped — ambiguous or zero candidates;
         *  never written, never a wrong-gain guess. */
        val skippedAmbiguous: Int,
        /** Rows whose anchor matched a live song that ALREADY carries a
         *  SCANNED or ASSAY_HARVEST measurement — the live measurement
         *  outranks the imported one (a live
         *  SCANNED/ASSAY_HARVEST row is NEVER overwritten by a RESTORED
         *  row); the archive row is discarded, not written. */
        val matchedButSkippedAlreadyMeasured: Int,
    )

    /**
     * Collect every row of `loudness_measurements` into a [LoudnessArchive].
     * Reads the store directly — each row already carries its own anchor
     * stamp (see [LoudnessMeasurementEntity]), so no join
     * against `songs` (and no `songId`) is ever needed to build the archive.
     * Sorted deterministically (class KDoc on [LoudnessArchive]) by
     * fingerprint then the four discriminator columns (nulls sorted first
     * via a sentinel-minimum comparator key) so two exports of an unchanged
     * store are byte-identical.
     */
    suspend fun collect(db: AppDatabase, issuedSec: Long): LoudnessArchive {
        val dao = db.loudnessMeasurementDao()
        val allRows = dao.allRowsForExport()
        val sortedRows = allRows.sortedWith(
            compareBy(
                { it.fingerprint },
                { it.bitDepth ?: Int.MIN_VALUE },
                { it.sampleRate ?: Int.MIN_VALUE },
                { it.mimeType ?: "" },
                { it.fileSize ?: Long.MIN_VALUE },
            ),
        )
        val archiveRows = sortedRows.map { it.toArchiveRow() }
        return LoudnessArchive(
            formatVersion = LoudnessArchive.CURRENT_FORMAT_VERSION,
            issuedSec = issuedSec,
            targetLufs = RATIFIED_TARGET_LUFS,
            rowCount = archiveRows.size,
            rows = archiveRows,
        )
    }

    /**
     * [collect] + JSON-encode + GZIP-compress into the final on-disk bytes.
     * **Never carries a songId** (the never-mirror law — see
     * [LoudnessArchive] class KDoc and [LoudnessArchiveIoTest]'s byte-level
     * assertion): [LoudnessMeasurementEntity.songId] is never read by
     * [LoudnessMeasurementDao.allRowsForExport]'s projection, so there is no
     * songId in scope to accidentally serialize.
     */
    suspend fun collectAndCompress(db: AppDatabase, issuedSec: Long): ByteArray {
        val archive = collect(db, issuedSec)
        val plaintext = json.encodeToString(archive).toByteArray(Charsets.UTF_8)
        return gzip(plaintext)
    }

    /**
     * Decompress + parse [fileBytes] WITHOUT touching the database — parse
     * fully, validate fully, THEN write. Every failure mode returns a typed
     * [ImportPreview] variant, never throws past this boundary (mirrors
     * [com.voxmachinaaudio.player.share.SanctumArchiveIo.preview]'s own
     * try/catch-to-sealed-result shape).
     *
     * **rowCount integrity.** [LoudnessArchive.rowCount]
     * is a self-describing header field that must equal `rows.size` by
     * construction (every production writer — [collect] — sets it that way);
     * a mismatch means the file was hand-edited or corrupted in a way GZIP's
     * own checksum and JSON parsing didn't catch, and is refused as
     * [ImportPreview.Malformed] rather than silently trusting whichever of
     * the two numbers the caller reads.
     */
    fun preview(fileBytes: ByteArray): ImportPreview {
        val plaintext: ByteArray = try {
            gunzip(fileBytes)
        } catch (e: Exception) {
            return ImportPreview.Malformed(e.message ?: "not a valid compressed archive")
        }
        val archive: LoudnessArchive = try {
            json.decodeFromString(LoudnessArchive.serializer(), plaintext.decodeToString())
        } catch (e: Exception) {
            return ImportPreview.Malformed(e.message ?: "invalid archive JSON")
        }
        if (archive.formatVersion > LoudnessArchive.CURRENT_FORMAT_VERSION) {
            return ImportPreview.FormatTooNew(archive.formatVersion, LoudnessArchive.CURRENT_FORMAT_VERSION)
        }
        if (archive.formatVersion < LoudnessArchive.UPGRADE_FLOOR_VERSION) {
            return ImportPreview.FormatTooOld(archive.formatVersion, LoudnessArchive.CURRENT_FORMAT_VERSION)
        }
        if (archive.rowCount != archive.rows.size) {
            return ImportPreview.Malformed(
                "declared row count (${archive.rowCount}) does not match the number of rows carried (${archive.rows.size})",
            )
        }
        return ImportPreview.Ok(archive)
    }

    /**
     * Restore [archive] against the LIVE library — a mass run of the REAL
     * anchor cascade ([LoudnessAnchor.resolve]), never a bare
     * table-replace (class KDoc). This function IS the cascade's call site —
     * no other production caller exists (see `LoudnessMeasurementDao` KDoc,
     * "callers supply the candidate rows...
     * persistence is the caller's responsibility").
     *
     * **Two phases — resolution (read-only, no precedence decision), then
     * per-row transactional commit:**
     *
     * **Phase 1 — resolve every live song against the archive (per live
     * song, grouped by fingerprint):**
     * 1. Derive the live anchor stamp — [fingerprintOf] over
     *    [LoudnessAnchorScanRow.title]/[LoudnessAnchorScanRow.artist]/
     *    [LoudnessAnchorScanRow.durationMs] (same inputs
     *    [com.voxmachinaaudio.player.data.dedup.computeFingerprint] uses
     *    for a [com.voxmachinaaudio.player.data.db.SongEntity]) plus the
     *    four discriminator columns.
     * 2. Filter the archive's rows to those sharing that fingerprint (the
     *    archive-side candidate set — the mirror image of
     *    [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDao.anchorCandidatesByFingerprint]'s
     *    live-DB candidate set; restore has no DB row to query, the
     *    candidates ARE the archive rows).
     * 3. [LoudnessAnchor.resolve] the live stamp against those candidates —
     *    the EXACT SAME side-effect-free resolver that runs against live DB
     *    candidates; here the candidate source is
     *    an archive file instead of `loudness_measurements`, but the
     *    resolver's tier/ambiguity/drop-on-ambiguity contract is identical
     *    (same no-wrong-gain guarantee — lands correctly or
     *    not at all).
     * 4. On [LoudnessAnchor.MatchResult.Dropped] — skip (counted in
     *    [RestoreResult.skippedAmbiguous]) — no DB write of any kind, no
     *    precedence decision needed.
     * 5. On [LoudnessAnchor.MatchResult.Matched] — stage `(songId, candidate
     *    row)` for phase 2. **No precedence check happens here** — see why
     *    below.
     *
     * **Phase 2 — chunked transactional commit with an in-transaction
     * precedence re-check.** Reading
     * [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDao.findBySongId]
     * once per matched row OUTSIDE any transaction, staging a decision from
     * that stale snapshot, and only later replaying the writes inside one
     * batched `db.withTransaction` block would be a real lost-update race: a concurrent
     * `BackfillWorker`/`QueueDomainScanner` pass writing a genuine SCANNED
     * measurement for the SAME song between the stale read and the delayed
     * write would be silently REPLACE-clobbered by this function's queued
     * RESTORED row — violating the live-row precedence rule and the
     * requirement that the store self-heal, never regress a real measurement.
     * So **each staged row is re-checked and written inside a
     * `db.withTransaction` block, back-to-back with its own
     * `findBySongId`** — the read and the write for a given songId are
     * atomic with respect to each other (SQLite's own transaction isolation
     * makes a concurrent writer's commit either fully visible to this
     * re-check or not yet started; there is no window for a write to land
     * between this function's read and its own write for that songId).
     * **Live-row precedence, race-free:** if the
     * live song carries a SCANNED or ASSAY_HARVEST measurement AT
     * WRITE TIME, the archive row is discarded (counted in
     * [RestoreResult.matchedButSkippedAlreadyMeasured]); a live RESTORED row
     * (from an earlier restore) OR no existing row at all is gap-filled
     * (counted in [RestoreResult.matched]) — "restore fills gaps only." The
     * REVERSE ordering (a concurrent scanner's SCANNED write lands AFTER this
     * function's RESTORED write) is lawful precedence and needs no guard —
     * the store already treats a later SCANNED upsert as authoritative
     * regardless of who wrote the prior row.
     *
     * **[RESTORE_CHUNK_SIZE]-row chunking.**
     * One transaction per row does not scale to a 30k-track
     * library (up to 30,000 individual SQLite commits, ~15-60s wall
     * time). Staged rows are grouped into [RESTORE_CHUNK_SIZE]-sized
     * chunks, each chunk sharing ONE `db.withTransaction` block — the
     * per-songId read+write pairing described above stays inside that SAME
     * transaction (a chunk boundary is invisible to the race it closes, since the boundary
     * falls BETWEEN songIds, never between a songId's own read and write).
     * **Failure mid-restore:** if a
     * chunk's transaction throws partway through the archive (e.g. the
     * caller's coroutine is cancelled, or a device I/O fault strikes), every
     * EARLIER chunk already committed stays committed — restore is not
     * all-or-nothing across the whole archive. The listener-facing copy at the restore call
     * site is worded accordingly ("tracks already restored are kept — try
     * again to continue"), never claiming a rolled-back no-op.
     *
     * **Why no [com.voxmachinaaudio.player.data.loudness.scan.LoudnessDecodeBroker]
     * single-flight claim is needed here:**
     * that broker arbitrates concurrent DECODE attempts (scanner vs backfill
     * vs assay, all producing a NEW measurement via real audio decode);
     * restore never decodes anything — it only reads archive bytes already
     * on disk and writes a value. The per-row write-time precedence re-check
     * above IS the complete and sufficient arbitration for a non-decoding
     * writer; adding a broker claim here would arbitrate a resource
     * (the decode pipeline) this function never touches.
     */
    suspend fun commitRestore(db: AppDatabase, archive: LoudnessArchive): RestoreResult {
        val songDao = db.songDao()
        val loudnessDao = db.loudnessMeasurementDao()

        val rowsByFingerprint: Map<String, List<LoudnessArchive.Row>> =
            archive.rows.groupBy { it.fingerprint }

        var skippedAmbiguous = 0
        // Phase 1 output: every live song the resolver matched, paired with
        // the archive row it matched to and the tier it matched at. No
        // precedence decision, no DB write yet — see function KDoc "Phase 1."
        // `tier` is carried through to
        // Phase 2 so a METADATA_RETAG match can force `reverifyPending = true`
        // on write, per the anchor's tier-2 opportunistic-re-verify contract —
        // the archive's carried `reverifyPending` value reflects whatever it
        // was on the EXPORTING device, not whether THIS restore itself just
        // performed a tier-2 (all-but-fileSize) accept.
        data class StagedMatch(
            val liveSong: LoudnessAnchorScanRow,
            val archiveRow: LoudnessArchive.Row,
            val tier: LoudnessAnchor.MatchTier,
        )
        val staged = mutableListOf<StagedMatch>()

        val liveSongs = songDao.loudnessAnchorScanRows()
        for (liveSong in liveSongs) {
            val liveFingerprint = fingerprintOf(
                title = liveSong.title,
                artist = liveSong.artist,
                durationMs = liveSong.durationMs,
            )
            val candidates = rowsByFingerprint[liveFingerprint] ?: continue
            val liveStamp = LoudnessAnchor.Stamp(
                fingerprint = liveFingerprint,
                bitDepth = liveSong.bitDepth,
                sampleRate = liveSong.sampleRate,
                mimeType = liveSong.mimeType,
                fileSize = liveSong.fileSize,
            )
            // The archive candidates are indexed 0..n within this fingerprint
            // group; LoudnessAnchor.Candidate requires a songId-shaped key, so
            // the candidate's OWN index within this group is used as a
            // throwaway correlation key purely to recover WHICH archive Row
            // the resolver matched — it is never persisted and never the live
            // song's actual songId (that comes from liveSong.songId below).
            val resolverCandidates = candidates.mapIndexed { index, row ->
                LoudnessAnchor.Candidate(
                    songId = index.toLong(),
                    stamp = LoudnessAnchor.Stamp(
                        fingerprint = row.fingerprint,
                        bitDepth = row.bitDepth,
                        sampleRate = row.sampleRate,
                        mimeType = row.mimeType,
                        fileSize = row.fileSize,
                    ),
                )
            }
            when (val verdict = LoudnessAnchor.resolve(liveStamp, resolverCandidates)) {
                is LoudnessAnchor.MatchResult.Dropped -> {
                    skippedAmbiguous++
                }
                is LoudnessAnchor.MatchResult.Matched -> {
                    staged += StagedMatch(liveSong, candidates[verdict.songId.toInt()], verdict.tier)
                }
            }
        }

        // Phase 2 — chunked transactional commit (function KDoc). Every
        // RESTORE_CHUNK_SIZE staged matches share ONE transaction; the
        // precedence read and the conditional write for a GIVEN songId
        // remain atomic with respect to each other (both happen inside the
        // same transaction, back-to-back, regardless of chunk size), closing
        // the lost-update race a concurrent scanner write could otherwise
        // exploit between a stale read and a delayed batched write.
        var matched = 0
        var skippedAlreadyMeasured = 0
        for (chunk in staged.chunked(RESTORE_CHUNK_SIZE)) {
            db.withTransaction {
                for (stagedMatch in chunk) {
                    val (liveSong, archiveRow, tier) = stagedMatch
                    val existing = loudnessDao.findBySongId(liveSong.songId)
                    if (existing != null &&
                        (existing.provenance == LoudnessProvenance.SCANNED ||
                            existing.provenance == LoudnessProvenance.ASSAY_HARVEST)
                    ) {
                        // Live-row precedence — the
                        // device's own measurement outranks an import. Checked
                        // and enforced atomically with the write below, never a
                        // stale snapshot from before this transaction opened.
                        skippedAlreadyMeasured++
                    } else {
                        matched++
                        // Preserving: a v1 archive carries no low-band scan scalars, and the row it replaces may
                        // hold them for the same audio.
                        loudnessDao.upsertPreservingLowBand(
                            LoudnessMeasurementEntity(
                                songId = liveSong.songId,
                                fingerprint = fingerprintOf(
                                    title = liveSong.title,
                                    artist = liveSong.artist,
                                    durationMs = liveSong.durationMs,
                                ),
                                bitDepth = liveSong.bitDepth,
                                sampleRate = liveSong.sampleRate,
                                mimeType = liveSong.mimeType,
                                fileSize = liveSong.fileSize,
                                integratedLufs = archiveRow.integratedLufs,
                                truePeakDbtp = archiveRow.truePeakDbtp,
                                measuredAtMs = archiveRow.measuredAtMs,
                                provenance = LoudnessProvenance.RESTORED,
                                // A
                                // METADATA_RETAG match means THIS restore just
                                // accepted the row on the all-but-fileSize
                                // tier — the anchor's tier-2 contract (class KDoc,
                                // LoudnessAnchor) is "flag reverifyPending =
                                // true on the accepted row," unconditionally,
                                // not "carry over whatever the archive's own
                                // exporting device happened to have flagged."
                                // A STRICT match still carries the archive's
                                // own value verbatim.
                                reverifyPending = if (tier == LoudnessAnchor.MatchTier.METADATA_RETAG) {
                                    true
                                } else {
                                    archiveRow.reverifyPending
                                },
                                lowBandLevelDb = archiveRow.lowBandLevelDb,
                                lowCornerHz = archiveRow.lowCornerHz,
                                lowPeakDbtp = archiveRow.lowPeakDbtp,
                                sourceEnvelopePeakDbtp = archiveRow.sourceEnvelopePeakDbtp,
                                scanSampleRateHz = archiveRow.scanSampleRateHz,
                                shelfLowCross = archiveRow.shelfLowCross,
                                shelfLowPower = archiveRow.shelfLowPower,
                                shelfLoudnessCross = archiveRow.shelfLoudnessCross,
                                shelfLoudnessPower = archiveRow.shelfLoudnessPower,
                                emptyBand40Db = archiveRow.emptyBand40Db,
                                emptyBand50Db = archiveRow.emptyBand50Db,
                                emptyBand63Db = archiveRow.emptyBand63Db,
                                emptyBand80Db = archiveRow.emptyBand80Db,
                                synthBand40Db = archiveRow.synthBand40Db,
                                synthBand50Db = archiveRow.synthBand50Db,
                                synthBand63Db = archiveRow.synthBand63Db,
                                synthBand80Db = archiveRow.synthBand80Db,
                                shapingPeakDbtp = archiveRow.shapingPeakDbtp,
                                bandReferenceDb = archiveRow.bandReferenceDb,
                                shapingLoudnessCross = archiveRow.shapingLoudnessCross,
                                shapingShelfLoudnessCross = archiveRow.shapingShelfLoudnessCross,
                                shapingLoudnessPower = archiveRow.shapingLoudnessPower,
                                upperPeakDbtp = archiveRow.upperPeakDbtp,
                                upperLoudnessCross = archiveRow.upperLoudnessCross,
                                upperShelfLoudnessCross = archiveRow.upperShelfLoudnessCross,
                                upperShapingLoudnessCross = archiveRow.upperShapingLoudnessCross,
                                upperLoudnessPower = archiveRow.upperLoudnessPower,
                            ),
                        )
                    }
                }
            }
        }

        return RestoreResult(
            matched = matched,
            skippedAmbiguous = skippedAmbiguous,
            matchedButSkippedAlreadyMeasured = skippedAlreadyMeasured,
        )
    }

    private fun LoudnessMeasurementEntity.toArchiveRow(): LoudnessArchive.Row =
        LoudnessArchive.Row(
            fingerprint = fingerprint,
            bitDepth = bitDepth,
            sampleRate = sampleRate,
            mimeType = mimeType,
            fileSize = fileSize,
            integratedLufs = integratedLufs,
            truePeakDbtp = truePeakDbtp,
            measuredAtMs = measuredAtMs,
            provenance = provenance.name,
            reverifyPending = reverifyPending,
            lowBandLevelDb = lowBandLevelDb,
            lowCornerHz = lowCornerHz,
            lowPeakDbtp = lowPeakDbtp,
            sourceEnvelopePeakDbtp = sourceEnvelopePeakDbtp,
            scanSampleRateHz = scanSampleRateHz,
            shelfLowCross = shelfLowCross,
            shelfLowPower = shelfLowPower,
            shelfLoudnessCross = shelfLoudnessCross,
            shelfLoudnessPower = shelfLoudnessPower,
            emptyBand40Db = emptyBand40Db,
            emptyBand50Db = emptyBand50Db,
            emptyBand63Db = emptyBand63Db,
            emptyBand80Db = emptyBand80Db,
            synthBand40Db = synthBand40Db,
            synthBand50Db = synthBand50Db,
            synthBand63Db = synthBand63Db,
            synthBand80Db = synthBand80Db,
            shapingPeakDbtp = shapingPeakDbtp,
            bandReferenceDb = bandReferenceDb,
            shapingLoudnessCross = shapingLoudnessCross,
            shapingShelfLoudnessCross = shapingShelfLoudnessCross,
            shapingLoudnessPower = shapingLoudnessPower,
            upperPeakDbtp = upperPeakDbtp,
            upperLoudnessCross = upperLoudnessCross,
            upperShelfLoudnessCross = upperShelfLoudnessCross,
            upperShapingLoudnessCross = upperShapingLoudnessCross,
            upperLoudnessPower = upperLoudnessPower,
        )

    private fun gzip(plaintext: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(plaintext) }
        return out.toByteArray()
    }

    private fun gunzip(compressed: ByteArray): ByteArray =
        GZIPInputStream(compressed.inputStream()).use { it.readBytes() }
}
