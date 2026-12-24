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

/**
 * Side-effect-free library-wide coverage computation.
 *
 * **Denominator = MEASURABLE tracks: unsupported formats and
 * retry-parked unreadable files are EXCLUDED — the bar can reach a true
 * 100%.** This codebase's decoder selection
 * ([com.voxmachinaaudio.player.audio.decode.DecoderSelectionPolicy])
 * has no format this Engine structurally refuses to attempt measuring — every
 * PCM format routes to FLAC-native or FFmpeg-software decode, and DSD (any
 * cohort) is measured by decimation — so the "N excluded"
 * unsupported-format bucket is always **zero** in the current codebase
 * (documented here rather than silently omitted — a future format addition that
 * genuinely cannot be measured would need to wire a real exclusion count
 * here, not assume one exists today). "N unreadable" is
 * [LoudnessScanFailureDao.countParked] — the one real exclusion this Engine
 * has.
 *
 * Measured = [LoudnessMeasurementDao.count]. Coverage percent is measured /
 * (total − unreadable), clamped to [0, 100] and rounded down (a track is
 * either measured or not; rounding UP would claim more coverage than exists).
 */
public object LoudnessCoverageWitness {

    /** One coverage snapshot — every field named for meaning (diagnostic surface charter D1), no fabricated value. */
    public data class Snapshot(
        /** Total library track count ([com.voxmachinaaudio.player.data.db.SongDao.countAll]). */
        val totalTracks: Long,
        /** Rows in `loudness_measurements` — tracks the Engine has actually
         *  measured, regardless of provenance (SCANNED/ASSAY_HARVEST/RESTORED). */
        val measuredTracks: Int,
        /** Retry-parked (unreadable, disclosed) tracks — excluded from the
         *  denominator. */
        val unreadableTracks: Int,
        /** Unsupported-format tracks excluded from the denominator — always
         *  zero in this codebase today (class KDoc). Carried as a named
         *  field, not omitted, so a future format-exclusion need has a
         *  wiring target without a schema/shape change. */
        val unsupportedFormatTracks: Int = 0,
        /** Measured rows (`loudness_measurements`) that lack the low-band scan scalars and are
         *  not retry-parked: the stage's re-measure lane (`SongDao.countLowBandUnmeasured`, the worker's own predicate).
         *  A count of rows, never of tracks the denominator excludes. Derived per poll, never latched. */
        val staleLowBandTracks: Int = 0,
        /** Measured tracks whose true peak is a pre-cure sample peak
         *  (`SongDao.countStaleTruePeak`), the second stale lane. */
        val staleTruePeakTracks: Int = 0,
        /** DSD tracks measured through the previous decimator
         *  (`SongDao.countStaleDsdDecimator`), the third stale lane. */
        val staleDsdDecimatorTracks: Int = 0,
        /** Measured rows that carry the low-band scan scalars, parked or not, counted
         *  directly (`SongDao.countLowBandReady`): the "N" in "N of M ready" ([benedictionDenominator] is
         *  the M). Unmeasured, re-measure-pending and low-band-parked tracks are not ready. */
        val lowBandReadyTracks: Int = 0,
        /** Measured rows lacking the low-band scalars that are retry-parked (`LoudnessScanFailureDao.countLowBandParked`): they keep a
         *  valid loudness measurement and stay in [measurableDenominator], but BassPrint can never prepare them. */
        val lowBandParkedTracks: Int = 0,
        /** Measured rows whose tempo was never tried (`SongDao.countTempoUnmeasured`), the fourth stale lane; 0 while
         *  tempo is not wanted. */
        val staleTempoTracks: Int = 0,
    ) {
        /** BassPrint's own denominator: [measurableDenominator] less the low-band-parked tracks, never negative. The
         *  loudness coverage bar keeps [measurableDenominator]. */
        val benedictionDenominator: Long
            get() = (measurableDenominator - lowBandParkedTracks).coerceAtLeast(0L)

        /** The measurable denominator — total minus every excluded
         *  cohort. Never negative (coerced) — a defensive floor against a
         *  hypothetical inconsistent read (e.g. a parked count exceeding
         *  total due to a race between two independent queries; the
         *  percentage below degrades to 0% rather than a nonsensical
         *  negative-denominator division in that case). */
        val measurableDenominator: Long
            get() = (totalTracks - unreadableTracks - unsupportedFormatTracks).coerceAtLeast(0L)

        /** Coverage percentage, [0, 100], floor-rounded (class KDoc — never
         *  overstates coverage). A zero denominator (empty library, or every
         *  track excluded) reports 0%, never a divide-by-zero or a
         *  vacuous 100%. */
        val coveragePercent: Int
            get() {
                val denominator = measurableDenominator
                if (denominator <= 0L) return 0
                return ((measuredTracks.toLong() * 100L) / denominator).toInt().coerceIn(0, 100)
            }

        /** True once every measurable track has been measured — the bar's
         *  true 100%. */
        val isFullyCovered: Boolean
            get() = measurableDenominator > 0L && measuredTracks.toLong() >= measurableDenominator

        /** The four stale lanes' counts, summed. Lanes overlap (a song may sit in two), so this
         *  is a presence test for "work remains", never a count of tracks. */
        val staleTracksAnyLane: Int
            get() = staleLowBandTracks + staleTruePeakTracks + staleDsdDecimatorTracks + staleTempoTracks

        /**
         * True iff measurable work is still pending — a non-empty measurable
         * denominator with at least one unmeasured track, OR at least one measured track
         * waiting in any of the four stale lanes (low band, true peak, DSD decimator, tempo), so the status block does not
         * fall silent while a re-measure waits: the status block stays visible, with the governor's reason, even at a true 100% measured (the coverage line itself still counts measured tracks). This is the display
         * gate for the transient acquisition status: the "Measuring…" sigil and the `PAUSED_*` reasons are owed
         * ONLY while this holds.
         *
         * **Distinct from `!isFullyCovered`.**
         * `!isFullyCovered` is ALSO true for an EMPTY library (denominator 0), where the sigil must
         * NOT show — a library with nothing to measure has no pending work, and a
         * spinning "Measuring…" there would spin forever. The `measurableDenominator > 0L` guard excludes that
         * cohort. It equals `measurableDenominator > 0 && !isFullyCovered` only while no stale lane waits: with a stale
         * lane waiting it stays true at a true 100% measured, so it is NOT equivalent to `!isFullyCovered` and is not
         * a synonym for "unmeasured tracks remain" (use `measuredTracks < measurableDenominator` for that).
         */
        val hasMeasurableWorkRemaining: Boolean
            get() = measurableDenominator > 0L &&
                (measuredTracks.toLong() < measurableDenominator || staleTracksAnyLane > 0)

        /** True iff every measurable track is measured and only stale-lane re-measure work
         *  remains (the case the BACKFILL governor's verdict, not the queue scan's, speaks for). */
        val onlyStaleWorkRemains: Boolean
            get() = measurableDenominator > 0L && measuredTracks.toLong() >= measurableDenominator && staleTracksAnyLane > 0
    }
}
