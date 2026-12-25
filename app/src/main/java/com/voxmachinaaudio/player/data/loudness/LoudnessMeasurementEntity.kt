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

package com.voxmachinaaudio.player.data.loudness

import androidx.room.TypeConverter
import androidx.room.TypeConverters
import com.voxmachinaaudio.player.audio.assay.TempoGrid
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.voxmachinaaudio.player.audio.tempered.TemperedConstants

/** True when any end or block carries a beat. */
private fun TempoGrid.hasBeat(): Boolean =
    head.periodSec > 0.0 || tail.periodSec > 0.0 || blocks.any { it.periodSec > 0.0 }

/** Stores a [TempoGrid] as its [TempoGrid.encode] bytes. */
internal class TempoGridConverter {
    @TypeConverter
    fun toBytes(value: TempoGrid?): ByteArray? = value?.encode()

    @TypeConverter
    fun fromBytes(value: ByteArray?): TempoGrid? = value?.let { TempoGrid.decode(it) }
}

/**
 * Room entity for `loudness_measurements` — the per-file EBU R128 measurement
 * cache backing Loudness Normalization.
 *
 * **Own table, NOT columns on [com.voxmachinaaudio.player.data.db.SongEntity].**
 * `songs` rows die and re-mint on library
 * rebuild/re-index (new synthetic/MediaStore `_ID`); a measurement must outlive
 * the row that produced it exactly as `sanctum_events` outlives the library.
 * A same-table column would be
 * destroyed by every destructive `songs` migration and every MediaStore re-key.
 *
 * **Primary key = volatile `songId`.** Chosen
 * over a fingerprint-keyed primary key because loudness is a **per-file**
 * property: two colliding files (same `fingerprintOf` — title/artist/duration
 * bucket, `Fingerprinter.kt`) can have materially different masters/gain and
 * must never share a measurement row. Keying on the volatile id makes the
 * hot-path lookup (`findBySongId`) a plain single-row PK read; the anchor
 * columns below exist purely for the READ-TIME remap the [LoudnessAnchor]
 * resolver performs when a `songId` goes stale (rebuild/re-index/restore) —
 * never a second identity system: never persist a volatile-id mirror; derive
 * old→current from live truth at read.
 *
 * **Anchor stamp — format-discriminated (stricter than the
 * Sanctum Refrain's group-level anchor).** [fingerprint] alone is
 * dedup-collision-by-design — insufficient alone for
 * a per-file cache. The full anchor tuple is
 * `(fingerprint, bitDepth, sampleRate, mimeType, fileSize)`: the four
 * extraction-derived axes `Fingerprinter` deliberately excludes from its own
 * text fingerprint are exactly the axes needed
 * here to discriminate same-fingerprint files at file granularity. See
 * [LoudnessAnchor] for the tier-1 (all five) / tier-2 (all but [fileSize])
 * match cascade this stamp feeds.
 *
 * **Mutable value cache, semantics differ from the Sanctum ledger.**
 * One row per file, overwritten wholesale on re-measure
 * (`upsert`) — not an append-only event log. A stale row is simply replaced
 * or orphaned-then-dropped; there is no history to preserve.
 */
@Entity(
    tableName = "loudness_measurements",
    indices = [
        // Composite covering index for the anchor-match cascade (tier 1: all
        // four; tier 2 drops fileSize from the WHERE clause but the leading
        // three columns of this index still serve that scan).
        Index(value = ["fingerprint", "bitDepth", "sampleRate", "mimeType"]),
    ],
)
@TypeConverters(TempoGridConverter::class)
data class LoudnessMeasurementEntity(
    /** Volatile library song id (`songs.id` — MediaStore `_ID` / filesystem
     *  synthetic id). Primary key: loudness is a per-file property, and this
     *  is the per-file identity (see class KDoc). */
    @PrimaryKey val songId: Long,


    /** [com.voxmachinaaudio.player.data.dedup.fingerprintOf] text fingerprint
     *  at measurement time — `title|artist|durationBucket30ms`, lowercased/trimmed.
     *  Dedup-collision-by-design; combined with the three columns below to
     *  reach file-level discrimination. */
    val fingerprint: String,
    /** [com.voxmachinaaudio.player.data.db.SongEntity.bitDepth] at measurement
     *  time. Null mirrors the source column's own nullability (lossy sources,
     *  unwitnessed rows). */
    val bitDepth: Int?,
    /** [com.voxmachinaaudio.player.data.db.SongEntity.sampleRate] at
     *  measurement time. */
    val sampleRate: Int?,
    /** [com.voxmachinaaudio.player.data.db.SongEntity.mimeType] at
     *  measurement time. */
    val mimeType: String?,
    /** [com.voxmachinaaudio.player.data.db.SongEntity.fileSize] at
     *  measurement time. The tier-2 anchor cascade excludes exactly this column
     *  (metadata-only retag changes file size; audio content does not) — see
     *  [LoudnessAnchor]. */
    val fileSize: Long?,


    /** EBU R128 integrated loudness, LUFS. Whole-file only — never a partial
     *  integration ([com.voxmachinaaudio.player.audio.assay.LoudnessAccumulator.finish]
     *  is only ever called after a full decoded stream is folded in). */
    val integratedLufs: Double,
    /** 4x-oversampled true peak, dBTP — the clip-safety bound for boost. */
    val truePeakDbtp: Double,
    /** Wall-clock measurement completion time (epoch ms). */
    val measuredAtMs: Long,
    /** How this row's value was acquired — see [LoudnessProvenance]. */
    val provenance: LoudnessProvenance,
    /**
     * Set true by the tier-2 anchor-match cascade acceptance:
     * all anchor columns matched except [fileSize], i.e. a
     * metadata-only retag (tag-block churn) — accepted as the same audio
     * content, [fileSize] refreshed to the new live value, but flagged for a
     * future low-priority opportunistic re-verify pass (guards the
     * vanishingly-rare identical-metadata-different-master swap).
     */
    val reverifyPending: Boolean = false,

    // The low-band scan scalars, measured on the same pass as the loudness figure (`audio.assay.LowBandScanSeries` holds each definition).
    // All twenty-seven are NULL on a row no scan has measured them for (a row from before they existed, an enrichment insert,
    // an assay harvest or an old archive with nothing to preserve): [lacksLowBandScalars], re-measured once.
    // The resolver reads the four K products (the size's clamp and the stated level) and the peak for presence only (its value sets nothing), besides [lowBandScalarsAbsent].

    /**
     * `B_t` at `f_c`, dB re the K-weighted gated mean-square. NULL on a measured row when no block survived the gate,
     * or when the surviving blocks hold no energy in the `B_t` low-pass (the ratio is then not finite).
     */
    val lowBandLevelDb: Double? = null,
    /** `f_corner`, a nominal third-octave value in Hz. NULL on a measured row when no block survived the gate. */
    val lowCornerHz: Double? = null,
    /** `P_low`, the true peak of the production first-order low-pass `LP1` at `f_c`, dBTP. Non-NULL on every measured row. */
    val lowPeakDbtp: Double? = null,
    /** `P_A`, the peak of the phase-halving divider's envelope `A = √(I² + Q²)` for [lowCornerHz], in dB. NULL when tier 2 is inadmissible or no block survived the gate. */
    val sourceEnvelopePeakDbtp: Double? = null,
    /** `c`, the shelf's cross term in the `B_t` low-pass, re its gated energy. NULL with no gated block or no low-band energy. */
    val shelfLowCross: Double? = null,
    /** `d`, the shelf's own energy in the `B_t` low-pass, re the same. NULL as [shelfLowCross]. */
    val shelfLowPower: Double? = null,
    /** `c_K`, the shelf's cross term in the K-weighted view, re its gated energy. NULL when no block survived the gate. */
    val shelfLoudnessCross: Double? = null,
    /** `d_K`, the shelf's own K-weighted energy, re the same. NULL when no block survived the gate. */
    val shelfLoudnessPower: Double? = null,
    /** `E_b`: the 40, 50, 63 and 80 Hz band levels re the 100/125 Hz power mean, dB. NULL where a band or the reference has no energy, or no block survived the gate. */
    val emptyBand40Db: Double? = null,
    val emptyBand50Db: Double? = null,
    val emptyBand63Db: Double? = null,
    val emptyBand80Db: Double? = null,
    /** `S_b`: the synthesis energy at σ = 1 through [lowCornerHz]'s chain in each band below it, re the same reference, dB. NULL at or above the corner, when tier 2 is inadmissible, or with no energy. */
    val synthBand40Db: Double? = null,
    val synthBand50Db: Double? = null,
    val synthBand63Db: Double? = null,
    val synthBand80Db: Double? = null,
    /** `P_shape`, the true peak of `d(t)·LP1(x)` at k = 1 with `d` clamped at `d_max`, dBTP. Non-NULL on every row a scan measured. */
    val shapingPeakDbtp: Double? = null,
    /** The 100/125 Hz power-mean reference, dB re `K0`. NULL with no gated block or no energy in either band. */
    val bandReferenceDb: Double? = null,
    /** `xs` = ⟨`K(x)·K(s)`⟩/`K0`, `s = d·LP1(x)` at k = 1 (the net level's tier-3 cross term). NULL with no gated block. */
    val shapingLoudnessCross: Double? = null,
    /** `ls` = ⟨`K(LP1 x)·K(s)`⟩/`K0`. NULL with no gated block. */
    val shapingShelfLoudnessCross: Double? = null,
    /** `ss` = ⟨`K(s)²`⟩/`K0`. NULL with no gated block. */
    val shapingLoudnessPower: Double? = null,
    /**
     * The sample rate, Hz, the low-band scan actually ran at (`source.sampleRateHz` of the decode: the file's own rate, or
     * the DSD decimator's intermediate rate for a DSD source), the key of tier 2's absolute rate term `D`
     * (`TemperedConstants.rateTransferL1`). NOT the library's [sampleRate] stamp, which for a DSD file is not the
     * rate the scan ran at. NULL on a row no current scan has measured: on an admissible-corner row that re-measures
     * ([lowBandScalarsAbsent]).
     */
    val scanSampleRateHz: Int? = null,
    /**
     * `P_high`, the SAMPLE peak of `HP1(x)` (`HP1` the first-order high-pass at `TemperedConstants.UPPER_CORNER_HZ`) over the whole track and all channels, dB.
     * It is the row's "upper band measured" marker: not a true peak and not a clip bound; the name keeps `Dbtp` for schema stability only. NULL on a row scanned before the column existed (it re-measures, [lowBandScalarsAbsent]) and, by design, on a
     * row scanned at a rate whose Nyquist is at or below the corner (it does not).
     */
    val upperPeakDbtp: Double? = null,
    /** `xh` = ⟨`K(x)·K(HP1 x)`⟩/`K0`. NULL as [upperPeakDbtp], and with no gated block. */
    val upperLoudnessCross: Double? = null,
    /** `lh` = ⟨`K(LP1 x)·K(HP1 x)`⟩/`K0`. NULL as [upperLoudnessCross]. */
    val upperShelfLoudnessCross: Double? = null,
    /** `sh` = ⟨`K(s)·K(HP1 x)`⟩/`K0`, `s = d·LP1(x)` at k = 1. NULL as [upperLoudnessCross]. */
    val upperShapingLoudnessCross: Double? = null,
    /** `hh` = ⟨`K(HP1 x)²`⟩/`K0`. NULL as [upperLoudnessCross]. */
    val upperLoudnessPower: Double? = null,

    /**
     * The track's beat grid (stored as [TempoGrid.encode] bytes). NULL on a row whose tempo was never tried. A grid
     * with no beat means it was tried and none was kept: the track has no steady one, the first measurement failed,
     * or the track is over three hours.
     */
    val tempoGrid: TempoGrid? = null,
) {
    /** True when this row's tempo was never tried. */
    fun lacksTempo(): Boolean = tempoGrid == null

    /**
     * This row with [source]'s tempo grid, when [source] is a measurement of the same audio (the anchor columns of
     * [withLowBandScalarsPreservedFrom]) and this row has no grid, or a grid with no beat anywhere where [source]'s
     * has one; otherwise this row unchanged. The same audio gives the same estimate, so an empty one can only be a
     * fault.
     */
    fun withTempoPreservedFrom(source: LoudnessMeasurementEntity?): LoudnessMeasurementEntity {
        val kept = source?.tempoGrid ?: return this
        val own = tempoGrid
        if (own != null && (own.hasBeat() || !kept.hasBeat())) return this
        if (!isSameAudioAs(source)) return this
        return copy(tempoGrid = kept)
    }

    /**
     * True when no scan has measured this row's low-band scalars ([lowBandScalarsAbsent]). A standing predicate, never a flag: it clears when a scan writes the row, and only a writer that cannot measure the
     * scalars and has nothing to preserve leaves it set.
     */
    fun lacksLowBandScalars(): Boolean =
        lowBandScalarsAbsent(lowPeakDbtp, lowCornerHz, shelfLoudnessCross, shapingPeakDbtp, shapingLoudnessPower, sourceEnvelopePeakDbtp, scanSampleRateHz, upperPeakDbtp)

    /**
     * The "measured, no low band" sentinel: a measured row with no gated block (no `B_t`, no
     * `f_corner`, no shelf ratios), no energy in the `B_t` low-pass (no `c`, `d`), or whose `LP1` true peak lies below
     * [com.voxmachinaaudio.player.audio.tempered.TemperedConstants.NO_LOW_BAND_DBTP]. It resolves to identity.
     * False on an unmeasured row: that is a different state ([lacksLowBandScalars]).
     */
    fun measuredWithNoLowBand(): Boolean {
        if (lacksLowBandScalars()) return false
        val peak = lowPeakDbtp ?: return false
        return lowBandLevelDb == null || lowCornerHz == null || shelfLowCross == null || shelfLowPower == null ||
            shelfLoudnessCross == null || shelfLoudnessPower == null ||
            peak < TemperedConstants.NO_LOW_BAND_DBTP
    }

    /**
     * This row with [source]'s low-band scalars, when it lacks its own and [source] is a measurement of the same
     * audio (the anchor columns `LoudnessAnchor`'s tier 2 compares: everything but [fileSize], which a retag
     * changes); otherwise this row unchanged. The column-preserving half of a writer that cannot measure them.
     */
    fun withLowBandScalarsPreservedFrom(source: LoudnessMeasurementEntity?): LoudnessMeasurementEntity {
        if (source == null || !lacksLowBandScalars() || source.lacksLowBandScalars() || !isSameAudioAs(source)) return this
        return copy(
            lowBandLevelDb = source.lowBandLevelDb,
            lowCornerHz = source.lowCornerHz,
            lowPeakDbtp = source.lowPeakDbtp,
            sourceEnvelopePeakDbtp = source.sourceEnvelopePeakDbtp,
            shelfLowCross = source.shelfLowCross,
            shelfLowPower = source.shelfLowPower,
            shelfLoudnessCross = source.shelfLoudnessCross,
            shelfLoudnessPower = source.shelfLoudnessPower,
            emptyBand40Db = source.emptyBand40Db,
            emptyBand50Db = source.emptyBand50Db,
            emptyBand63Db = source.emptyBand63Db,
            emptyBand80Db = source.emptyBand80Db,
            synthBand40Db = source.synthBand40Db,
            synthBand50Db = source.synthBand50Db,
            synthBand63Db = source.synthBand63Db,
            synthBand80Db = source.synthBand80Db,
            shapingPeakDbtp = source.shapingPeakDbtp,
            bandReferenceDb = source.bandReferenceDb,
            shapingLoudnessCross = source.shapingLoudnessCross,
            shapingShelfLoudnessCross = source.shapingShelfLoudnessCross,
            shapingLoudnessPower = source.shapingLoudnessPower,
            scanSampleRateHz = source.scanSampleRateHz,
            upperPeakDbtp = source.upperPeakDbtp,
            upperLoudnessCross = source.upperLoudnessCross,
            upperShelfLoudnessCross = source.upperShelfLoudnessCross,
            upperShapingLoudnessCross = source.upperShapingLoudnessCross,
            upperLoudnessPower = source.upperLoudnessPower,
        )
    }

    /** The anchor columns `LoudnessAnchor`'s tier 2 compares: everything but [fileSize], which a retag changes. */
    private fun isSameAudioAs(other: LoudnessMeasurementEntity): Boolean =
        other.fingerprint == fingerprint && other.bitDepth == bitDepth &&
            other.sampleRate == sampleRate && other.mimeType == mimeType

    /**
     * True when this row's [truePeakDbtp] was measured before the true-peak
     * cure and so carries a sample peak, not
     * a true peak. Such a row is re-measured in place by the BACKFILL
     * stale-measurement lane ([com.voxmachinaaudio.player.data.db.SongDao.staleTruePeakCandidates])
     * and bypasses the cache-first skip in both measuring workers. A
     * standing predicate, never a one-shot flag — a restored archive row
     * keeps its own [measuredAtMs] and is caught by the same test.
     */
    fun carriesSamplePeak(): Boolean = measuredAtMs < TRUE_PEAK_CUTOFF_MS

    /**
     * True when this row was measured before the DSD decimator cascade ([DSD_DECIMATOR_CUTOFF_MS]).
     * Only a DSD song's figure is stale by this test: the decimator changed what DSD
     * decimates to, and no other source passes through it. A row alone cannot say whether its song is DSD, so
     * callers decide with [needsRemeasure].
     */
    fun predatesDsdDecimator(): Boolean = measuredAtMs < DSD_DECIMATOR_CUTOFF_MS

    /**
     * The one cache-first test of both measuring workers: true when this stored row must be re-measured and
     * overwritten in place instead of skipped. A sample-peak row is stale for every song ([carriesSamplePeak]);
     * a row that [predatesDsdDecimator] is stale for a DSD song only. [isDsd] is asked of the SONG (never of the
     * row), and only when the row predates the decimator cutoff, does not carry a sample peak and is not already stale by the
     * low-band test below; for a row predating the cutoff, a non-DSD hit pays one primary-key song read, and a row at
     * or after the cutoff pays none.
     *
     * A row without the low-band scan scalars ([lacksLowBandScalars]) is stale
     * only when [remeasureLowBand] is set. Backfill sets it and re-measures such a row once. The queue scan does not:
     * it runs in the foreground beside playback, so a row that already carries
     * loudness is left to Backfill, and the queue scan keeps its cache-first skip.
     *
     * A row whose tempo was never tried ([lacksTempo]) is stale only when [remeasureTempo] is set, which Backfill does
     * while tempo is wanted. The queue scan never does.
     */
    inline fun needsRemeasure(remeasureLowBand: Boolean, remeasureTempo: Boolean, isDsd: () -> Boolean): Boolean =
        carriesSamplePeak() || (remeasureLowBand && lacksLowBandScalars()) || (remeasureTempo && lacksTempo()) ||
            (predatesDsdDecimator() && isDsd())

    companion object {
        /**
         * The de facto true-peak algorithm version, as a date: 2026-10-30
         * 00:00 UTC, the build date of the true-peak cure.
         * Rows with [measuredAtMs] before it were measured by the linear
         * interpolation that could never exceed the sample peak
         * and carry a sample peak in
         * [truePeakDbtp]. No schema column records the algorithm; this
         * constant stands in for one until a release tag permits a bump.
         */
        const val TRUE_PEAK_CUTOFF_MS: Long = 1_793_318_400_000L

        /**
         * The DSD decimator version, as a date: a stored DSD loudness
         * figure measured BEFORE this instant went through the previous decimator and is re-measured in place by
         * the same two lanes as a sample-peak row, scoped to DSD songs. Mirrors [TRUE_PEAK_CUTOFF_MS]; no schema
         * column records the decimator, so this constant stands in for one until a release tag permits a bump.
         *
         * SET AT RELEASE: 2026-11-10 00:00 UTC, the build date of 2.4, the release that ships the cascade.
         * Should that build slip to a later day, it is set again to that day's
         * 00:00 UTC. A device clock behind a cutoff cannot keep a row stale forever: every writer builds its row through
         * [measurementRowFor], which floors `measuredAtMs` at [NEWEST_CUTOFF_MS].
         * Only an archive import keeps the archived stamp.
         */
        const val DSD_DECIMATOR_CUTOFF_MS: Long = 1_794_268_800_000L

        /**
         * The newest of the stale-measurement cutoffs. A freshly measured row is stamped no earlier than this
         * ([measurementRowFor]), so a clock behind the cutoffs cannot make a row that was just measured read as stale
         * (a re-measure loop). The floored stamp is never displayed. A new cutoff constant must be folded in here.
         */
        const val NEWEST_CUTOFF_MS: Long = DSD_DECIMATOR_CUTOFF_MS
    }
}

/**
 * Provenance of a [LoudnessMeasurementEntity] row — how the value was acquired.
 */
enum class LoudnessProvenance {
    /** Measured by the dedicated background scanner via the decode
     *  primitive ([com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoder]). The steady-state provenance for the large majority of rows. */
    SCANNED,
    /** Harvested from a completed Pressing Sheet assay decode
     *  (completion-conditional, one-way assay → store). */
    ASSAY_HARVEST,
    /** Restored from a backup/export archive via the anchor-match cascade. */
    RESTORED,
}

/**
 * The one builder of a freshly measured [LoudnessMeasurementEntity] row, shared by every writer that stamps a measurement
 * from a live song ([com.voxmachinaaudio.player.data.loudness.scan.BackfillPass],
 * [com.voxmachinaaudio.player.data.loudness.scan.QueueDomainScanner],
 * [com.voxmachinaaudio.player.data.loudness.scan.AssayHarvest] and the enrichment fingerprint worker), so the stamp
 * floor lives in one place.
 *
 * `measuredAtMs` is [nowMs] floored at [LoudnessMeasurementEntity.NEWEST_CUTOFF_MS]: a wall clock behind the cutoffs
 * would otherwise stamp a row that reads as stale the moment it lands, and the stale lanes would re-measure it forever.
 * The floored stamp is never displayed. The archive import keeps the archived stamp and does not come through here.
 * [lowBand] is the scan's low-band scalars (null for a writer that does not measure them).
 * [tempo] is the pass's tempo grid (null when the pass did not look for one).
 */
internal fun measurementRowFor(
    song: com.voxmachinaaudio.player.data.db.SongEntity,
    integratedLufs: Double,
    truePeakDbtp: Double,
    provenance: LoudnessProvenance,
    lowBand: com.voxmachinaaudio.player.audio.assay.LowBandScanSeries.LowBandScalars? = null,
    nowMs: Long = System.currentTimeMillis(),
    tempo: TempoGrid? = null,
): LoudnessMeasurementEntity = LoudnessMeasurementEntity(
    songId = song.id,
    fingerprint = com.voxmachinaaudio.player.data.dedup.computeFingerprint(song),
    bitDepth = song.bitDepth,
    sampleRate = song.sampleRate,
    mimeType = song.mimeType,
    fileSize = song.fileSize,
    integratedLufs = integratedLufs,
    truePeakDbtp = truePeakDbtp,
    measuredAtMs = maxOf(nowMs, LoudnessMeasurementEntity.NEWEST_CUTOFF_MS),
    provenance = provenance,
    // The low-band scan scalars, from the same pass.
    lowBandLevelDb = lowBand?.lowBandLevelDb,
    lowCornerHz = lowBand?.cornerHz,
    lowPeakDbtp = lowBand?.lowPeakDbtp,
    sourceEnvelopePeakDbtp = lowBand?.sourceEnvelopePeakDbtp,
    scanSampleRateHz = lowBand?.scanSampleRateHz,
    shelfLowCross = lowBand?.shelfLowCross,
    shelfLowPower = lowBand?.shelfLowPower,
    shelfLoudnessCross = lowBand?.shelfLoudnessCross,
    shelfLoudnessPower = lowBand?.shelfLoudnessPower,
    emptyBand40Db = lowBand?.emptyBand40Db,
    emptyBand50Db = lowBand?.emptyBand50Db,
    emptyBand63Db = lowBand?.emptyBand63Db,
    emptyBand80Db = lowBand?.emptyBand80Db,
    synthBand40Db = lowBand?.synthBand40Db,
    synthBand50Db = lowBand?.synthBand50Db,
    synthBand63Db = lowBand?.synthBand63Db,
    synthBand80Db = lowBand?.synthBand80Db,
    shapingPeakDbtp = lowBand?.shapingPeakDbtp,
    bandReferenceDb = lowBand?.bandReferenceDb,
    shapingLoudnessCross = lowBand?.shapingLoudnessCross,
    shapingShelfLoudnessCross = lowBand?.shapingShelfLoudnessCross,
    shapingLoudnessPower = lowBand?.shapingLoudnessPower,
    // The upper band's five figures, from the same pass (NULL below the corner's Nyquist).
    upperPeakDbtp = lowBand?.upperPeakDbtp,
    upperLoudnessCross = lowBand?.upperLoudnessCross,
    upperShelfLoudnessCross = lowBand?.upperShelfLoudnessCross,
    upperShapingLoudnessCross = lowBand?.upperShapingLoudnessCross,
    upperLoudnessPower = lowBand?.upperLoudnessPower,
    tempoGrid = tempo,
)

/**
 * True when no scan has measured a row's low-band scalars: `P_low` and
 * `P_shape` are measured on every pass, so either's absence is the first test (a row without `P_shape` was measured
 * by a build before the tier inputs joined the schema); and a row with a gated block (`f_corner` present) but no
 * K-weighted shelf ratio was measured before the shelf ratios joined, or with no K-weighted shaping power
 * before the shaping's K products joined, so it is not measured either. A row whose `f_corner` is one of tier 2's
 * admissible corners ([TemperedConstants.isAdmissibleCorner]) but which has no `P_A` ([sourceEnvelopePeakDbtp]) was
 * measured before the phase-halving divider (an old archive's `P_band` column imports as NULL here): a current scan
 * writes `P_A` for every admissible corner, so the row is re-measured, not left with tier 2 withheld for good; likewise an admissible-corner row with no `scanSampleRateHz`
 * (the rate the scan ran at, tier 2's rate-term key; a row from before the column joined). One more
 * clause, on the upper band's peak: a row with no [upperPeakDbtp] is absent when its scan could have measured one, that is when
 * its [scanSampleRateHz] puts Nyquist above `TemperedConstants.UPPER_CORNER_HZ`
 * ([com.voxmachinaaudio.player.audio.assay.LowBandScanSeries.upperBandMeasurable], `scanSampleRateHz > 6000` in SQL), so an
 * older row, or an archive's, re-measures once; a row scanned at a rate whose Nyquist is at or below the corner is measured
 * without it (the scan writes none there) and never re-measures for it. **A NULL [scanSampleRateHz] reads as "could have
 * measured it", hence absent**: the rate the scan ran at is not known, so a missing figure cannot be
 * shown to be the scan's rule rather than its age; every current scan stamps the rate, so the one re-measure clears it and it
 * cannot recur. (A row with no `lowPeakDbtp` is absent by the first clause in any case.) The one
 * definition [LoudnessMeasurementEntity.lacksLowBandScalars], the backfill lane's SQL
 * (`SongDao.lowBandUnmeasuredCandidates`, which writes the corner list out as SQL) and the resolver
 * ([TemperedResolution]) share.
 */
fun lowBandScalarsAbsent(
    lowPeakDbtp: Double?,
    lowCornerHz: Double?,
    shelfLoudnessCross: Double?,
    shapingPeakDbtp: Double?,
    shapingLoudnessPower: Double?,
    sourceEnvelopePeakDbtp: Double?,
    scanSampleRateHz: Int?,
    upperPeakDbtp: Double?,
): Boolean =
    lowPeakDbtp == null || shapingPeakDbtp == null ||
        (lowCornerHz != null && (shelfLoudnessCross == null || shapingLoudnessPower == null)) ||
        (lowCornerHz != null && (sourceEnvelopePeakDbtp == null || scanSampleRateHz == null) && TemperedConstants.isAdmissibleCorner(lowCornerHz)) ||
        (upperPeakDbtp == null && (scanSampleRateHz == null || com.voxmachinaaudio.player.audio.assay.LowBandScanSeries.upperBandMeasurable(scanSampleRateHz)))

/**
 * Whether this row's measurement still describes [song]'s audio, for its beats: duration, depth, rate and MIME. A tag
 * edit changes none of them.
 */
internal fun LoudnessMeasurementEntity.describesAudioOf(song: com.voxmachinaaudio.player.data.db.SongEntity): Boolean =
    sameAudio(fingerprint, bitDepth, sampleRate, mimeType, song.durationMs, song.bitDepth, song.sampleRate, song.mimeType)

/** [describesAudioOf] for a [TempoRow], which carries the song's side of the comparison. */
internal fun TempoRow.describesAudioOfSong(): Boolean =
    sameAudio(fingerprint, bitDepth, sampleRate, mimeType, durationMs, songBitDepth, songSampleRate, songMimeType)

private fun sameAudio(
    fingerprint: String,
    bitDepth: Int?,
    sampleRate: Int?,
    mimeType: String?,
    songDurationMs: Long,
    songBitDepth: Int?,
    songSampleRate: Int?,
    songMimeType: String?,
): Boolean =
    com.voxmachinaaudio.player.data.dedup.fingerprintHasDuration(fingerprint, songDurationMs) &&
        bitDepth == songBitDepth && sampleRate == songSampleRate && mimeType == songMimeType
