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

import kotlinx.serialization.Serializable

/**
 * Loudness-store backup payload.
 *
 * A device-independent snapshot of the loudness store
 * ([com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity])
 * suitable for SAF export/import. Sibling of [com.voxmachinaaudio.player.share.SanctumArchive]
 * (same house shape — versioned header, plaintext JSON body, one row type per
 * archived table) but deliberately NOT sealed/encrypted. Compressed instead
 * (GZIP — see [LoudnessArchiveIo]), which the Sanctum archive does not do
 * (AES-GCM ciphertext does not meaningfully compress; a plaintext JSON
 * loudness archive does).
 *
 * **What this file plainly contains.** Every field on
 * [Row] is plaintext: the measured loudness values (LUFS, true-peak) AND the
 * matching identity — [Row.fingerprint]
 * ([com.voxmachinaaudio.player.data.dedup.fingerprintOf]'s own output,
 * `"{title}|{artist}|{durationBucket}"` — track title, artist, and a duration
 * bucket) plus the audio parameters ([Row.bitDepth]/[Row.sampleRate]/
 * [Row.mimeType]/[Row.fileSize]) that discriminate one file from another.
 * This is a deliberate design choice, not an oversight: the matching cascade
 * ([com.voxmachinaaudio.player.data.loudness.LoudnessAnchor.resolve])
 * must compare EXACT values to land a restored measurement on the correct
 * live song ("lands correctly or not at all") — opacity here
 * would buy nothing a listener has asked for and would risk silently
 * degrading the very matching guarantee the archive exists to provide.
 *
 * **The contrast with [com.voxmachinaaudio.player.share.SanctumArchive]
 * (the two archives are NOT on the same axis at all):**
 * the Sanctum archive is sealed under the Engine's own hallmark to guard
 * against **fabrication** — a tampered or foreign archive smuggling false
 * listening statistics back into the Sanctum, which the AES-GCM tag
 * (authentication, not confidentiality — see that class's own KDoc) detects
 * and refuses. This archive carries no comparable fabrication risk worth
 * guarding: an imported measurement that doesn't match a live song simply
 * fails to resolve ([LoudnessAnchor.MatchResult.Dropped]); there is no
 * "fabricated stat" a foreign `.gz` file could inject that the anchor
 * cascade wouldn't already refuse to land. Nothing here is sealed because
 * nothing here needs sealing — this is not a claim that the CONTENTS lack
 * privacy weight, it is a claim that the FAILURE MODE this archive format
 * must defend against (mismatched/fabricated identity) is already defended
 * by the matching cascade itself, independent of any cryptographic seal.
 *
 * **The never-mirror law (load-bearing): NO `songId` anywhere
 * in this class or its serialized bytes.** [Row.fingerprint] +
 * [Row.bitDepth]/[Row.sampleRate]/[Row.mimeType]/[Row.fileSize] are the
 * complete identity a restored row carries — exactly the five columns
 * [com.voxmachinaaudio.player.data.loudness.LoudnessAnchor.Stamp] compares.
 * `songId` is volatile per-device (MediaStore `_ID` / filesystem synthetic id)
 * and carrying it into an export would be a hollow value on any other
 * device's library — the anchor stamp is the only device-independent
 * identity a loudness row has, per the Stable-Anchor Recovery doctrine this
 * store was built on. See [LoudnessArchiveIoTest] for the
 * byte-level assertion (no songId field in the archive bytes).
 *
 * **Deterministic ordering ("reproducible files").**
 * [rows] is sorted by [Row.fingerprint] then the four discriminator
 * columns (nulls first) at collection time ([LoudnessArchiveIo.collect]) —
 * two exports of an unchanged store byte-for-byte identical, useful for
 * listener-side diffing/version-control of their own backups.
 */
@Serializable
data class LoudnessArchive(
    /** Bumped on any structural change to [Row]'s shape. See
     *  [CURRENT_FORMAT_VERSION] KDoc for the governing rule. */
    val formatVersion: Int,
    /** Unix epoch seconds at export time — surfaced in the restore-consent
     *  disclosure ("last measured / exported on…"), never used for any
     *  matching decision. */
    val issuedSec: Long,
    /** The ratified LN target (−18 LUFS) at export time —
     *  self-describing header field (a header with format
     *  version + target LUFS + counts). Carried so a FUTURE Engine that
     *  ships a different ratified target can detect and disclose the
     *  mismatch on import, rather than silently importing measurements
     *  referenced to a target its own apply-gate no longer uses. Import
     *  does not act on a mismatch (no re-derivation exists — LUFS is an
     *  absolute measurement, not a target-relative one; only the DERIVED
     *  export's REPLAYGAIN_TRACK_GAIN fields are target-relative, and those
     *  live in the separate CSV export, not this archive). */
    val targetLufs: Double,
    /** Row count at export time — self-describing header field, matches
     *  `rows.size` by construction; carried explicitly so the restore
     *  consent dialog can disclose "N measurements" without deserializing
     *  the full row list first (a future streaming-preview optimization;
     *  not exploited today — [LoudnessArchiveIo.preview] deserializes fully
     *  either way per the atomicity requirement: parse fully, validate fully, THEN write). */
    val rowCount: Int,
    val rows: List<Row> = emptyList(),
) {
    /**
     * One archived measurement — the anchor stamp
     * ([fingerprint]/[bitDepth]/[sampleRate]/[mimeType]/[fileSize], field-for-
     * field mirror of [com.voxmachinaaudio.player.data.loudness.LoudnessAnchor.Stamp])
     * plus the measured value and its provenance. **No `songId` field exists
     * on this class — see the never-mirror law in the class KDoc.**
     */
    @Serializable
    data class Row(
        /** Plaintext [com.voxmachinaaudio.player.data.dedup.fingerprintOf]
         *  output (`"{title}|{artist}|{durationBucket}"`) — the matching
         *  identity's text component. Deliberately plaintext (class KDoc):
         *  the anchor cascade compares this value exactly against the live
         *  library's own fingerprint, and opacity here would buy nothing
         *  while risking the matching guarantee itself. */
        val fingerprint: String,
        val bitDepth: Int?,
        val sampleRate: Int?,
        val mimeType: String?,
        val fileSize: Long?,
        val integratedLufs: Double,
        val truePeakDbtp: Double,
        val measuredAtMs: Long,
        /** Serialized name of the [com.voxmachinaaudio.player.data.loudness.LoudnessProvenance]
         *  this row carried AT EXPORT TIME — informational only (surfaced in
         *  a future diagnostic/inspection view of an archive's contents, not
         *  read by [LoudnessArchiveIo.commitRestore]'s own logic). Stored as
         *  [String] here rather than the enum type directly so an archive
         *  written by a FUTURE Engine carrying a provenance value this
         *  Engine doesn't yet know about still deserializes cleanly (a
         *  benign unknown string, never a decode failure). **On restore, the
         *  committed row is ALWAYS stamped
         *  [com.voxmachinaaudio.player.data.loudness.LoudnessProvenance.RESTORED]
         *  regardless of what this field says** — a restored measurement is
         *  provenance-RESTORED by definition, never a re-stamp of whatever the
         *  exporting device originally measured it as. */
        val provenance: String,
        /** [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity.reverifyPending]
         *  at export time — carried through so a restored row keeps whatever
         *  opportunistic-re-verify flag it already had. */
        val reverifyPending: Boolean,
        /** The low-band scan scalars (format v2), mirroring
         *  [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity]'s columns of the same names.
         *  Absent from a v1 archive, which therefore restores them as NULL (the restore keeps a live row's own for
         *  the same audio). */
        val lowBandLevelDb: Double? = null,
        val lowCornerHz: Double? = null,
        val lowPeakDbtp: Double? = null,
        val sourceEnvelopePeakDbtp: Double? = null,
        val shelfLowCross: Double? = null,
        val shelfLowPower: Double? = null,
        val shelfLoudnessCross: Double? = null,
        val shelfLoudnessPower: Double? = null,
        val emptyBand40Db: Double? = null,
        val emptyBand50Db: Double? = null,
        val emptyBand63Db: Double? = null,
        val emptyBand80Db: Double? = null,
        val synthBand40Db: Double? = null,
        val synthBand50Db: Double? = null,
        val synthBand63Db: Double? = null,
        val synthBand80Db: Double? = null,
        val shapingPeakDbtp: Double? = null,
        val bandReferenceDb: Double? = null,
        val shapingLoudnessCross: Double? = null,
        val shapingShelfLoudnessCross: Double? = null,
        val shapingLoudnessPower: Double? = null,
        /** The rate the low-band scan ran at, Hz (inside v2). Absent from an older archive: NULL, which
         *  the shared re-measure predicate treats as unmeasured on an admissible-corner row. */
        val scanSampleRateHz: Int? = null,
        /** The upper band's five figures (inside v2: no hop), mirroring
         *  [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity]'s columns of the same names. Absent from
         *  an older archive: NULL, which the shared re-measure predicate treats as unmeasured where the scan's rate puts
         *  Nyquist above the corner, so the row re-measures once. `upperPeakDbtp` is the SAMPLE peak of `HP1(x)` in dB, the row's "upper band
         *  measured" marker: not a true peak and not a clip bound; the name keeps `Dbtp` for schema stability only. */
        val upperPeakDbtp: Double? = null,
        val upperLoudnessCross: Double? = null,
        val upperShelfLoudnessCross: Double? = null,
        val upperShapingLoudnessCross: Double? = null,
        val upperLoudnessPower: Double? = null,
    )

    companion object {
        /**
         * Current archive format version.
         *
         * **Governing rule:** bump on any structural
         * change to [Row] (add/remove/rename/retype a field) or to this
         * class's own header fields. A bump requires a corresponding
         * upgrade-hop function in [LoudnessArchiveIo] (mirroring
         * [com.voxmachinaaudio.player.share.SanctumArchiveIo]'s named-hop
         * discipline) UNLESS the new field is nullable/defaulted such that an
         * older archive deserializes cleanly (the same "hop only re-stamps
         * the version" shape the Sanctum archive's own hops mostly are).
         *
         * **Versions:** v1 = first shipped shape. v2: [Row]
         * gains the twenty-seven nullable low-band scan scalars. No hop:
         * a v1 archive deserializes with them absent (NULL). `sourceBandPeakDbtp` was renamed
         * `sourceEnvelopePeakDbtp` inside v2 with no version bump, because the v2 format never
         * shipped under the old name. An archive written before the
         * rename imports the field as NULL (the old key is unknown and ignored), and the shared
         * re-measure predicate ([com.voxmachinaaudio.player.data.loudness.lowBandScalarsAbsent]: an
         * admissible corner with no `sourceEnvelopePeakDbtp`) marks such a row unmeasured, so Backfill
         * re-measures it once instead of tier 2 being withheld on it for good.
         *
         * **Co-bump check:** `LoudnessArchiveCoBumpTest` pins [Row]'s field
         * set against this version and against the entity's columns.
         */
        const val CURRENT_FORMAT_VERSION: Int = 2

        /** Floor of what this Engine will import. No archive has ever
         *  shipped below v1 — this constant exists so a future floor-raise
         *  (should an early archive shape ever need retiring) has a named
         *  seam, mirroring [com.voxmachinaaudio.player.share.SanctumArchiveIo]'s
         *  `UPGRADE_FLOOR_VERSION`. */
        const val UPGRADE_FLOOR_VERSION: Int = 1
    }
}
