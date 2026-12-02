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

// MIRROR: copied from audio/tempered/TemperedConstants.kt per charter.H1.
// Diff on any change to the engine's stage: the DspParityTest goldens and the register pin the pair.
package com.voxmachinaaudio.player.heretical.dsp

import kotlin.math.pow

/**
 * The Basshead's Benediction's constants: the one home for every figure the low-end correction stage and its scan
 * scalars use. None is user-adjustable.
 *
 * Provenance: the bench (`tools/tempered_bench/`); the slider's targets and tier 2's profile come from
 * `tools/tempered_bench/targets.py` → `out/targets.json`.
 */
object TemperedConstants {

    /** `f_c`: the shelf corner, and the corner of `B_t` and of the production first-order low-pass `LP1`. */
    const val SHELF_CORNER_HZ: Double = 120.0

    /**
     * `f_h`: the corner of the Basshead's Coda's upper-band compensation, a first-order high-pass `HP1` (the parallel
     * branch `g·HP1(x)`, one fixed shape for every track). First-order, 3 kHz.
     * The scan builds `HP1` from it (`LowBandScanSeries`; a scan rate whose Nyquist is at or below it builds no `HP1` and stores no
     * upper-band figure), and the resolver and the stage read it (the Nyquist withhold, `HP1`).
     */
    const val UPPER_CORNER_HZ: Double = 3000.0

    /** `f_T`: the floor of synthesis. Tier 2 is admissible only when the track's `f_corner` lies above it. */
    const val SYNTHESIS_FLOOR_HZ: Double = 40.0

    /** `X`: how far below the 100–125 Hz reference a third-octave band may sit and still count toward `f_corner`. */
    const val CORNER_DROP_DB: Double = 8.0

    /**
     * The "measured, no low band" sentinel's threshold: a track whose `LP1` true peak lies below this, in dBFS,
     * resolves to identity. Digital silence and a track with no gated block resolve to identity too.
     */
    const val NO_LOW_BAND_DBTP: Double = -90.0

    /**
     * The nine third-octave bands that place `f_corner`: base-ten centres `1000·10^(n/10)` for n = −17 … −9, and
     * their nominal names in hertz (20 … 125). `f_corner` is reported as a nominal value, as the fit was.
     */
    val THIRD_OCTAVE_CENTRES_HZ: DoubleArray = DoubleArray(9) { Math.pow(10.0, (it - 17) / 10.0) * 1000.0 }
    val THIRD_OCTAVE_NOMINAL_HZ: DoubleArray = doubleArrayOf(20.0, 25.0, 31.5, 40.0, 50.0, 63.0, 80.0, 100.0, 125.0)

    /** Orders of the scan's filters, as the bench measured them. */
    const val LOW_BAND_LEVEL_ORDER: Int = 2 // B_t: Butterworth low-pass at f_c
    const val THIRD_OCTAVE_ORDER: Int = 3   // Butterworth band-pass, one third-octave wide
    const val SOURCE_BAND_ORDER: Int = 4    // tier 2's source band [2·f_T, 2·f_corner·2^(−1/6)]

    /**
     * The `f_corner` values at which tier 2 is admissible (`f_corner > f_T`). `f_corner` is at most 100 Hz by its
     * definition (the walk starts at 80 Hz and falls back to 100 Hz), so these four are every admissible case, and
     * the scan measures `P_A` and the synthesis band energies through each one's chain.
     */
    val ADMISSIBLE_CORNERS_HZ: DoubleArray = THIRD_OCTAVE_NOMINAL_HZ
        .filter { it > SYNTHESIS_FLOOR_HZ && it <= 100.0 }
        .toDoubleArray()

    /** Whether [cornerHz] is one of tier 2's [ADMISSIBLE_CORNERS_HZ]: the one test the resolver's corner pick and the re-measure predicate share. */
    fun isAdmissibleCorner(cornerHz: Double): Boolean = ADMISSIBLE_CORNERS_HZ.any { it == cornerHz }

    // ---- The slider ----

    /** The slider's notches: 1 … [NOTCHES]; 0 is off. The engine carries the notch as an `Int`, never a Double. */
    const val NOTCHES: Int = 10

    /** "1 dB per notch": notch n targets `B_t`(120) = [FULL_TARGET_DB] − (10 − n)·this. */
    const val NOTCH_STEP_DB: Double = 1.0

    /**
     * The full slider's `B_t`(120) target, dB re the track's own K-weighted gated mean-square: the `B_t` of the
     * bassiest modern electronic track of one listener's library (`targets.json`
     * `full_target_bt120_db`; cohort 292 tracks, 91 artists; the next two sit at +1.70 and +1.52), frozen. Never a
     * population figure.
     */
    const val FULL_TARGET_DB: Double = 1.7527

    /** Notch [notch]'s tier-1 target, `FULL_TARGET_DB − (NOTCHES − notch)·NOTCH_STEP_DB`; notch 1 is −7.2473 dB. */
    fun notchTargetDb(notch: Int): Double = FULL_TARGET_DB - (NOTCHES - notch) * NOTCH_STEP_DB

    /**
     * The shelf's bound, +dB on `1 + a`: tier 1 lifts as far toward the target as this permits, and no further;
     * it never cuts, and a track at or above its notch's target is untouched. The same 12 dB as tier 3's [D_MAX_DB]. A fixed cap on one gain per
     * track, never on the signal's level, so not a limiter. A track that would need more falls short of the
     * target, and the resolver says so.
     */
    const val SHELF_BOUND_DB: Double = 12.0

    // ---- Tier 2 ----

    /**
     * The bands tier 2 can fill, nominal Hz (40, 50, 63, 80: those at or above `f_T` and below the highest
     * admissible corner), and the full slider's profile at each, dB re the power mean of the 100 and 125 Hz bands:
     * the median third-octave shape of the bassiest tenth (30 tracks) of the cohort above (`targets.json`
     * `profile_re_ref_db`). Notch n's profile is this lowered by `(NOTCHES − n)·NOTCH_STEP_DB`, the same dB as tier
     * 1's target ("Same shape, slides with target"). Synthesis only adds: a band already above gets none.
     */
    val SYNTHESIS_BANDS_HZ: DoubleArray = doubleArrayOf(40.0, 50.0, 63.0, 80.0)
    val SYNTHESIS_PROFILE_DB: DoubleArray = doubleArrayOf(2.185, 7.625, 5.104, 2.292)

    /** The third-octave band index (into [THIRD_OCTAVE_CENTRES_HZ]'s nine) of each synthesis band 40, 50, 63, 80 Hz. */
    val SYNTHESIS_BAND_INDEX: IntArray = intArrayOf(3, 4, 5, 6)

    /** The four per-band figures as one array indexed as [SYNTHESIS_BANDS_HZ]: the one accessor for `E_b` and `S_b`. */
    fun synthesisBandArray(band40: Double?, band50: Double?, band63: Double?, band80: Double?): Array<Double?> =
        arrayOf(band40, band50, band63, band80)

    /**
     * Tier 2's post-filter: a 2nd-order Butterworth high-pass at
     * [POST_FILTER_HIGH_PASS_HZ] (`f_T·2^(−1/2)`) and a [POST_FILTER_LOW_PASS_ORDER]th-order Butterworth low-pass at
     * `f_corner·`[POST_FILTER_PASS_TOP_RATIO] (8th order, lower edge; a 6th-order low-pass at the corner
     * fails the third-octave residue at the 80 and 100 Hz corners and lets synthesis leak into the corner's own
     * band). The phase-halving divider leaves no strong product above the octave-down for it to remove (the zero-crossing
     * divider's 60 dB elliptic filter existed for those); the steeper low-pass and its lower edge keep the residue a
     * third-octave above the corner under -40 dB. [POST_FILTER_PASS_TOP_RATIO] (`2^(−1/6)`, a sixth of an octave under the
     * corner) is also the source band's upper edge's half: the source band is `[2·f_T, 2·f_corner·2^(−1/6)]`, twice it.
     */
    const val POST_FILTER_HIGH_PASS_ORDER: Int = 2
    const val POST_FILTER_LOW_PASS_ORDER: Int = 8
    val POST_FILTER_HIGH_PASS_HZ: Double = SYNTHESIS_FLOOR_HZ * 2.0.pow(-1.0 / 2.0)
    val POST_FILTER_PASS_TOP_RATIO: Double = 2.0.pow(-1.0 / 6.0)

    /**
     * `‖h‖₁`, the post-filter's impulse-response ℓ1 norm, taken as its supremum over every family rate up to
     * 768 kHz, indexed as [ADMISSIBLE_CORNERS_HZ]: the ONE source of the figure tier 2's bound term
     * `σ·‖h‖₁·(…)` uses, at every rate. Computed by
     * the bench's 8 s impulse-response walk of the post-filter (`phase_halver.impulse_l1`, scipy; the per-rate figures are the g3a golden
     * fixture's "quadrature" section) over the family rates 8 k … 768 k (the norm is all but
     * rate-independent: its largest values over the family rates are 1.149988, 1.287592, 1.404771 and 1.494199, all at 8 kHz,
     * within 4e-4 of the 768 kHz figures), rounded up at the fourth decimal; pinned against the production post-filter by
     * `SubOctaveSynthesiserTest`'s own impulse walk. (The 6th-order
     * low-pass at the corner it replaced: 1.1420, 1.2709, 1.4091, 1.5017.)
     */
    val POST_FILTER_L1_SUPREMUM: DoubleArray = doubleArrayOf(1.1500, 1.2876, 1.4048, 1.4942)

    /**
     * The phase-halving divider's quadrature pair: the break frequencies, Hz, of the two
     * first-order all-pass sections of branch I (`I = AP_I(band)`) and of branch Q. The digital section at rate `fs`
     * is `(a + z⁻¹)/(1 + a·z⁻¹)` with `a = (tan(π·f_b/fs) − 1)/(tan(π·f_b/fs) + 1)`; the two sections of a branch are
     * carried as one biquad with distinct real poles (`SubOctaveSynthesiser.allPassBiquad`).
     *
     * **Derivation** (`tools/tempered_bench/allpass_pair.py`, committed with its output): the Engine's own minimax over
     * the widest source band the stage feeds the divider, `[2·f_T, 2·100·2^(−1/6)]` = 80 … 178.2 Hz, so one pair serves
     * every corner: minimise the worst `|D(f) − 90°|` with `D` the analog phase difference of the two branches,
     * `2·[atan(f/fI1) + atan(f/fI2) − atan(f/fQ1) − atan(f/fQ2)]`, on a fixed 600-point log grid by SLSQP from a fixed
     * analytic start (no random seed). The result is equiripple (five alternating extrema of ±0.0219°, the optimum for
     * four parameters), rounded here at the fourth decimal of a hertz. The half-angle identity the divider computes is
     * mathematics (`cos(x/2) = ±√((1 + cos x)/2)`); the pair, the design and the bound are
     * the Engine's own.
     */
    val ALL_PASS_I_HZ: DoubleArray = doubleArrayOf(22.8989, 181.3987)
    val ALL_PASS_Q_HZ: DoubleArray = doubleArrayOf(78.5804, 622.4911)

    /**
     * The pair's worst departure from a quarter-cycle over 80 … 178.2 Hz, degrees, through the DIGITAL response at the
     * family rates (pinned by `SubOctaveSynthesiserTest`): the analog design's figure [QUADRATURE_ERROR_ANALOG_DEG]; at
     * 44.1 kHz and above at most [QUADRATURE_ERROR_FROM_44K_DEG]; over the whole family (the bilinear warp of the
     * 953 Hz-class break, largest at 8 kHz) at most [QUADRATURE_ERROR_FAMILY_DEG]. Every figure is re-measured at
     * every family rate and rounded up.
     */
    const val QUADRATURE_ERROR_ANALOG_DEG: Double = 0.0219
    const val QUADRATURE_ERROR_FROM_44K_DEG: Double = 0.038
    const val QUADRATURE_ERROR_FAMILY_DEG: Double = 0.508

    /**
     * `ε_A`, now the divider's INTER-SAMPLE allowance alone.
     * `P_A` is the scan's SAMPLE peak of `A` at the file's rate, so the continuous `A` can sit above it between samples; this
     * relative term is that excess, BENCHED, not derived (`tools/tempered_bench/eps_a_bench.py`: the largest figure found
     * over the family rates of `peak(A at one rate) / peak(A at another)` on synthetic stress signals and the eight
     * listening inputs: 0.592 % ([EPSILON_A_MEASURED]; a tone on the source band's high skirt at the 100 Hz corner)).
     * Pinned at [EPSILON_A] = 0.6 %, rounded up at the third decimal: the bound is `P_A·(1 + ε_A)`. The rate-to-rate part of
     * the same spread, which a relative term cannot cover out of band, is [rateTransferL1]'s absolute term (per file rate); this name and figure are kept for the inter-sample part alone. No rigorous bound is
     * offered for it: the fronts' outputs carry the input's whole spectrum up to its Nyquist (the skirts), so no band-limit
     * smaller than Nyquist supports a Bernstein-type sample-to-continuous bound, and the relative figure stays BENCHED.
     */
    const val EPSILON_A_MEASURED: Double = 0.00592
    const val EPSILON_A: Double = 0.006

    /**
     * The family of file and session rates the Engine's tempered stage and scan are benched over (Hz), both the 44.1 and the
     * 48 kHz multiples from 8 kHz to 768 kHz. [rateTransferL1] is keyed by these.
     */
    val FAMILY_RATES_HZ: IntArray = intArrayOf(
        8000, 11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000, 705600, 768000,
    )

    /** Whether [rateHz] is one of the [FAMILY_RATES_HZ]. */
    fun isFamilyRate(rateHz: Int): Boolean = FAMILY_RATES_HZ.any { it == rateHz }

    /**
     * `D(file rate, session rate, corner)`, BENCHED by `tools/tempered_bench/eps_abs_bench.py --table` (fixture
     * `eps_abs_l1.json`), indexed `[file rate][session rate][corner]` over [FAMILY_RATES_HZ] and [ADMISSIBLE_CORNERS_HZ]: for the
     * composite fronts (the source band, then each all-pass branch) at the file's rate and at the session's, `√(L1_I² + L1_Q²)`
     * of the difference of their band-limited continuous-time impulse responses on a common fine grid (FFT interpolation at
     * the lower Nyquist, 8x the bandwidth; the figure moved by under 1e-5 relative when the grid was doubled; every one of the
     * 136 unordered pairs x 4 corners computed directly). Symmetric; a same-rate pair is exactly 0; every other entry is
     * rounded UP at the fourth decimal, so a non-zero figure never pins 0.0000.
     */
    private val RATE_TRANSFER_L1_TABLE: Array<Array<DoubleArray>> = arrayOf(
        arrayOf( // file 8000 Hz
            doubleArrayOf(0.0000, 0.0000, 0.0000, 0.0000), // session 8000
            doubleArrayOf(0.0043, 0.0051, 0.0063, 0.0077), // session 11025
            doubleArrayOf(0.0050, 0.0059, 0.0074, 0.0091), // session 12000
            doubleArrayOf(0.0067, 0.0080, 0.0100, 0.0122), // session 16000
            doubleArrayOf(0.0078, 0.0093, 0.0115, 0.0141), // session 22050
            doubleArrayOf(0.0080, 0.0095, 0.0118, 0.0145), // session 24000
            doubleArrayOf(0.0084, 0.0100, 0.0124, 0.0152), // session 32000
            doubleArrayOf(0.0087, 0.0103, 0.0128, 0.0157), // session 44100
            doubleArrayOf(0.0087, 0.0103, 0.0129, 0.0158), // session 48000
            doubleArrayOf(0.0089, 0.0106, 0.0131, 0.0161), // session 88200
            doubleArrayOf(0.0089, 0.0106, 0.0132, 0.0161), // session 96000
            doubleArrayOf(0.0089, 0.0106, 0.0132, 0.0162), // session 176400
            doubleArrayOf(0.0089, 0.0106, 0.0132, 0.0162), // session 192000
            doubleArrayOf(0.0089, 0.0106, 0.0132, 0.0162), // session 352800
            doubleArrayOf(0.0089, 0.0106, 0.0133, 0.0162), // session 384000
            doubleArrayOf(0.0090, 0.0106, 0.0133, 0.0163), // session 705600
            doubleArrayOf(0.0090, 0.0106, 0.0133, 0.0163), // session 768000
        ),
        arrayOf( // file 11025 Hz
            doubleArrayOf(0.0043, 0.0051, 0.0063, 0.0077), // session 8000
            doubleArrayOf(0.0000, 0.0000, 0.0000, 0.0000), // session 11025
            doubleArrayOf(0.0008, 0.0009, 0.0011, 0.0014), // session 12000
            doubleArrayOf(0.0025, 0.0030, 0.0037, 0.0045), // session 16000
            doubleArrayOf(0.0036, 0.0042, 0.0053, 0.0064), // session 22050
            doubleArrayOf(0.0037, 0.0044, 0.0055, 0.0068), // session 24000
            doubleArrayOf(0.0042, 0.0050, 0.0062, 0.0076), // session 32000
            doubleArrayOf(0.0044, 0.0053, 0.0066, 0.0080), // session 44100
            doubleArrayOf(0.0045, 0.0053, 0.0066, 0.0081), // session 48000
            doubleArrayOf(0.0047, 0.0055, 0.0069, 0.0084), // session 88200
            doubleArrayOf(0.0047, 0.0055, 0.0069, 0.0084), // session 96000
            doubleArrayOf(0.0047, 0.0056, 0.0070, 0.0085), // session 176400
            doubleArrayOf(0.0047, 0.0056, 0.0070, 0.0085), // session 192000
            doubleArrayOf(0.0047, 0.0056, 0.0070, 0.0086), // session 352800
            doubleArrayOf(0.0047, 0.0056, 0.0070, 0.0086), // session 384000
            doubleArrayOf(0.0047, 0.0056, 0.0070, 0.0086), // session 705600
            doubleArrayOf(0.0047, 0.0056, 0.0070, 0.0086), // session 768000
        ),
        arrayOf( // file 12000 Hz
            doubleArrayOf(0.0050, 0.0059, 0.0074, 0.0091), // session 8000
            doubleArrayOf(0.0008, 0.0009, 0.0011, 0.0014), // session 11025
            doubleArrayOf(0.0000, 0.0000, 0.0000, 0.0000), // session 12000
            doubleArrayOf(0.0018, 0.0021, 0.0026, 0.0032), // session 16000
            doubleArrayOf(0.0028, 0.0034, 0.0042, 0.0051), // session 22050
            doubleArrayOf(0.0030, 0.0036, 0.0044, 0.0054), // session 24000
            doubleArrayOf(0.0034, 0.0041, 0.0051, 0.0062), // session 32000
            doubleArrayOf(0.0037, 0.0044, 0.0055, 0.0067), // session 44100
            doubleArrayOf(0.0037, 0.0045, 0.0055, 0.0068), // session 48000
            doubleArrayOf(0.0039, 0.0047, 0.0058, 0.0071), // session 88200
            doubleArrayOf(0.0039, 0.0047, 0.0058, 0.0071), // session 96000
            doubleArrayOf(0.0040, 0.0047, 0.0059, 0.0072), // session 176400
            doubleArrayOf(0.0040, 0.0047, 0.0059, 0.0072), // session 192000
            doubleArrayOf(0.0040, 0.0047, 0.0059, 0.0072), // session 352800
            doubleArrayOf(0.0040, 0.0047, 0.0059, 0.0072), // session 384000
            doubleArrayOf(0.0040, 0.0047, 0.0059, 0.0072), // session 705600
            doubleArrayOf(0.0040, 0.0047, 0.0059, 0.0072), // session 768000
        ),
        arrayOf( // file 16000 Hz
            doubleArrayOf(0.0067, 0.0080, 0.0100, 0.0122), // session 8000
            doubleArrayOf(0.0025, 0.0030, 0.0037, 0.0045), // session 11025
            doubleArrayOf(0.0018, 0.0021, 0.0026, 0.0032), // session 12000
            doubleArrayOf(0.0000, 0.0000, 0.0000, 0.0000), // session 16000
            doubleArrayOf(0.0011, 0.0013, 0.0016, 0.0020), // session 22050
            doubleArrayOf(0.0013, 0.0015, 0.0019, 0.0023), // session 24000
            doubleArrayOf(0.0017, 0.0020, 0.0025, 0.0031), // session 32000
            doubleArrayOf(0.0020, 0.0023, 0.0029, 0.0036), // session 44100
            doubleArrayOf(0.0020, 0.0024, 0.0030, 0.0036), // session 48000
            doubleArrayOf(0.0022, 0.0026, 0.0032, 0.0040), // session 88200
            doubleArrayOf(0.0022, 0.0026, 0.0032, 0.0040), // session 96000
            doubleArrayOf(0.0022, 0.0027, 0.0033, 0.0041), // session 176400
            doubleArrayOf(0.0023, 0.0027, 0.0033, 0.0041), // session 192000
            doubleArrayOf(0.0023, 0.0027, 0.0033, 0.0041), // session 352800
            doubleArrayOf(0.0023, 0.0027, 0.0033, 0.0041), // session 384000
            doubleArrayOf(0.0023, 0.0027, 0.0033, 0.0041), // session 705600
            doubleArrayOf(0.0023, 0.0027, 0.0033, 0.0041), // session 768000
        ),
        arrayOf( // file 22050 Hz
            doubleArrayOf(0.0078, 0.0093, 0.0115, 0.0141), // session 8000
            doubleArrayOf(0.0036, 0.0042, 0.0053, 0.0064), // session 11025
            doubleArrayOf(0.0028, 0.0034, 0.0042, 0.0051), // session 12000
            doubleArrayOf(0.0011, 0.0013, 0.0016, 0.0020), // session 16000
            doubleArrayOf(0.0000, 0.0000, 0.0000, 0.0000), // session 22050
            doubleArrayOf(0.0002, 0.0003, 0.0003, 0.0004), // session 24000
            doubleArrayOf(0.0007, 0.0008, 0.0010, 0.0012), // session 32000
            doubleArrayOf(0.0009, 0.0011, 0.0013, 0.0016), // session 44100
            doubleArrayOf(0.0010, 0.0011, 0.0014, 0.0017), // session 48000
            doubleArrayOf(0.0011, 0.0014, 0.0017, 0.0020), // session 88200
            doubleArrayOf(0.0012, 0.0014, 0.0017, 0.0021), // session 96000
            doubleArrayOf(0.0012, 0.0014, 0.0018, 0.0021), // session 176400
            doubleArrayOf(0.0012, 0.0014, 0.0018, 0.0021), // session 192000
            doubleArrayOf(0.0012, 0.0014, 0.0018, 0.0022), // session 352800
            doubleArrayOf(0.0012, 0.0014, 0.0018, 0.0022), // session 384000
            doubleArrayOf(0.0012, 0.0014, 0.0018, 0.0022), // session 705600
            doubleArrayOf(0.0012, 0.0014, 0.0018, 0.0022), // session 768000
        ),
        arrayOf( // file 24000 Hz
            doubleArrayOf(0.0080, 0.0095, 0.0118, 0.0145), // session 8000
            doubleArrayOf(0.0037, 0.0044, 0.0055, 0.0068), // session 11025
            doubleArrayOf(0.0030, 0.0036, 0.0044, 0.0054), // session 12000
            doubleArrayOf(0.0013, 0.0015, 0.0019, 0.0023), // session 16000
            doubleArrayOf(0.0002, 0.0003, 0.0003, 0.0004), // session 22050
            doubleArrayOf(0.0000, 0.0000, 0.0000, 0.0000), // session 24000
            doubleArrayOf(0.0005, 0.0006, 0.0007, 0.0008), // session 32000
            doubleArrayOf(0.0007, 0.0009, 0.0011, 0.0013), // session 44100
            doubleArrayOf(0.0008, 0.0009, 0.0011, 0.0014), // session 48000
            doubleArrayOf(0.0010, 0.0011, 0.0014, 0.0017), // session 88200
            doubleArrayOf(0.0010, 0.0011, 0.0014, 0.0017), // session 96000
            doubleArrayOf(0.0010, 0.0012, 0.0015, 0.0018), // session 176400
            doubleArrayOf(0.0010, 0.0012, 0.0015, 0.0018), // session 192000
            doubleArrayOf(0.0010, 0.0012, 0.0015, 0.0018), // session 352800
            doubleArrayOf(0.0010, 0.0012, 0.0015, 0.0018), // session 384000
            doubleArrayOf(0.0010, 0.0012, 0.0015, 0.0018), // session 705600
            doubleArrayOf(0.0010, 0.0012, 0.0015, 0.0018), // session 768000
        ),
        arrayOf( // file 32000 Hz
            doubleArrayOf(0.0084, 0.0100, 0.0124, 0.0152), // session 8000
            doubleArrayOf(0.0042, 0.0050, 0.0062, 0.0076), // session 11025
            doubleArrayOf(0.0034, 0.0041, 0.0051, 0.0062), // session 12000
            doubleArrayOf(0.0017, 0.0020, 0.0025, 0.0031), // session 16000
            doubleArrayOf(0.0007, 0.0008, 0.0010, 0.0012), // session 22050
            doubleArrayOf(0.0005, 0.0006, 0.0007, 0.0008), // session 24000
            doubleArrayOf(0.0000, 0.0000, 0.0000, 0.0000), // session 32000
            doubleArrayOf(0.0003, 0.0004, 0.0004, 0.0005), // session 44100
            doubleArrayOf(0.0004, 0.0004, 0.0005, 0.0006), // session 48000
            doubleArrayOf(0.0005, 0.0006, 0.0008, 0.0009), // session 88200
            doubleArrayOf(0.0005, 0.0006, 0.0008, 0.0009), // session 96000
            doubleArrayOf(0.0006, 0.0007, 0.0008, 0.0010), // session 176400
            doubleArrayOf(0.0006, 0.0007, 0.0008, 0.0010), // session 192000
            doubleArrayOf(0.0006, 0.0007, 0.0009, 0.0010), // session 352800
            doubleArrayOf(0.0006, 0.0007, 0.0009, 0.0011), // session 384000
            doubleArrayOf(0.0006, 0.0007, 0.0009, 0.0011), // session 705600
            doubleArrayOf(0.0006, 0.0007, 0.0009, 0.0011), // session 768000
        ),
        arrayOf( // file 44100 Hz
            doubleArrayOf(0.0087, 0.0103, 0.0128, 0.0157), // session 8000
            doubleArrayOf(0.0044, 0.0053, 0.0066, 0.0080), // session 11025
            doubleArrayOf(0.0037, 0.0044, 0.0055, 0.0067), // session 12000
            doubleArrayOf(0.0020, 0.0023, 0.0029, 0.0036), // session 16000
            doubleArrayOf(0.0009, 0.0011, 0.0013, 0.0016), // session 22050
            doubleArrayOf(0.0007, 0.0009, 0.0011, 0.0013), // session 24000
            doubleArrayOf(0.0003, 0.0004, 0.0004, 0.0005), // session 32000
            doubleArrayOf(0.0000, 0.0000, 0.0000, 0.0000), // session 44100
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0001), // session 48000
            doubleArrayOf(0.0003, 0.0003, 0.0004, 0.0004), // session 88200
            doubleArrayOf(0.0003, 0.0003, 0.0004, 0.0005), // session 96000
            doubleArrayOf(0.0003, 0.0004, 0.0005, 0.0005), // session 176400
            doubleArrayOf(0.0003, 0.0004, 0.0005, 0.0006), // session 192000
            doubleArrayOf(0.0003, 0.0004, 0.0005, 0.0006), // session 352800
            doubleArrayOf(0.0003, 0.0004, 0.0005, 0.0006), // session 384000
            doubleArrayOf(0.0003, 0.0004, 0.0005, 0.0006), // session 705600
            doubleArrayOf(0.0003, 0.0004, 0.0005, 0.0006), // session 768000
        ),
        arrayOf( // file 48000 Hz
            doubleArrayOf(0.0087, 0.0103, 0.0129, 0.0158), // session 8000
            doubleArrayOf(0.0045, 0.0053, 0.0066, 0.0081), // session 11025
            doubleArrayOf(0.0037, 0.0045, 0.0055, 0.0068), // session 12000
            doubleArrayOf(0.0020, 0.0024, 0.0030, 0.0036), // session 16000
            doubleArrayOf(0.0010, 0.0011, 0.0014, 0.0017), // session 22050
            doubleArrayOf(0.0008, 0.0009, 0.0011, 0.0014), // session 24000
            doubleArrayOf(0.0004, 0.0004, 0.0005, 0.0006), // session 32000
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0001), // session 44100
            doubleArrayOf(0.0000, 0.0000, 0.0000, 0.0000), // session 48000
            doubleArrayOf(0.0002, 0.0003, 0.0003, 0.0004), // session 88200
            doubleArrayOf(0.0002, 0.0003, 0.0003, 0.0004), // session 96000
            doubleArrayOf(0.0003, 0.0003, 0.0004, 0.0005), // session 176400
            doubleArrayOf(0.0003, 0.0003, 0.0004, 0.0005), // session 192000
            doubleArrayOf(0.0003, 0.0003, 0.0004, 0.0005), // session 352800
            doubleArrayOf(0.0003, 0.0003, 0.0004, 0.0005), // session 384000
            doubleArrayOf(0.0003, 0.0003, 0.0004, 0.0005), // session 705600
            doubleArrayOf(0.0003, 0.0003, 0.0004, 0.0005), // session 768000
        ),
        arrayOf( // file 88200 Hz
            doubleArrayOf(0.0089, 0.0106, 0.0131, 0.0161), // session 8000
            doubleArrayOf(0.0047, 0.0055, 0.0069, 0.0084), // session 11025
            doubleArrayOf(0.0039, 0.0047, 0.0058, 0.0071), // session 12000
            doubleArrayOf(0.0022, 0.0026, 0.0032, 0.0040), // session 16000
            doubleArrayOf(0.0011, 0.0014, 0.0017, 0.0020), // session 22050
            doubleArrayOf(0.0010, 0.0011, 0.0014, 0.0017), // session 24000
            doubleArrayOf(0.0005, 0.0006, 0.0008, 0.0009), // session 32000
            doubleArrayOf(0.0003, 0.0003, 0.0004, 0.0004), // session 44100
            doubleArrayOf(0.0002, 0.0003, 0.0003, 0.0004), // session 48000
            doubleArrayOf(0.0000, 0.0000, 0.0000, 0.0000), // session 88200
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0001), // session 96000
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0001), // session 176400
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0002), // session 192000
            doubleArrayOf(0.0001, 0.0001, 0.0002, 0.0002), // session 352800
            doubleArrayOf(0.0001, 0.0001, 0.0002, 0.0002), // session 384000
            doubleArrayOf(0.0001, 0.0001, 0.0002, 0.0002), // session 705600
            doubleArrayOf(0.0001, 0.0001, 0.0002, 0.0002), // session 768000
        ),
        arrayOf( // file 96000 Hz
            doubleArrayOf(0.0089, 0.0106, 0.0132, 0.0161), // session 8000
            doubleArrayOf(0.0047, 0.0055, 0.0069, 0.0084), // session 11025
            doubleArrayOf(0.0039, 0.0047, 0.0058, 0.0071), // session 12000
            doubleArrayOf(0.0022, 0.0026, 0.0032, 0.0040), // session 16000
            doubleArrayOf(0.0012, 0.0014, 0.0017, 0.0021), // session 22050
            doubleArrayOf(0.0010, 0.0011, 0.0014, 0.0017), // session 24000
            doubleArrayOf(0.0005, 0.0006, 0.0008, 0.0009), // session 32000
            doubleArrayOf(0.0003, 0.0003, 0.0004, 0.0005), // session 44100
            doubleArrayOf(0.0002, 0.0003, 0.0003, 0.0004), // session 48000
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0001), // session 88200
            doubleArrayOf(0.0000, 0.0000, 0.0000, 0.0000), // session 96000
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0001), // session 176400
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0001), // session 192000
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0002), // session 352800
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0002), // session 384000
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0002), // session 705600
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0002), // session 768000
        ),
        arrayOf( // file 176400 Hz
            doubleArrayOf(0.0089, 0.0106, 0.0132, 0.0162), // session 8000
            doubleArrayOf(0.0047, 0.0056, 0.0070, 0.0085), // session 11025
            doubleArrayOf(0.0040, 0.0047, 0.0059, 0.0072), // session 12000
            doubleArrayOf(0.0022, 0.0027, 0.0033, 0.0041), // session 16000
            doubleArrayOf(0.0012, 0.0014, 0.0018, 0.0021), // session 22050
            doubleArrayOf(0.0010, 0.0012, 0.0015, 0.0018), // session 24000
            doubleArrayOf(0.0006, 0.0007, 0.0008, 0.0010), // session 32000
            doubleArrayOf(0.0003, 0.0004, 0.0005, 0.0005), // session 44100
            doubleArrayOf(0.0003, 0.0003, 0.0004, 0.0005), // session 48000
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0001), // session 88200
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0001), // session 96000
            doubleArrayOf(0.0000, 0.0000, 0.0000, 0.0000), // session 176400
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0001), // session 192000
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0001), // session 352800
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0001), // session 384000
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0001), // session 705600
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0001), // session 768000
        ),
        arrayOf( // file 192000 Hz
            doubleArrayOf(0.0089, 0.0106, 0.0132, 0.0162), // session 8000
            doubleArrayOf(0.0047, 0.0056, 0.0070, 0.0085), // session 11025
            doubleArrayOf(0.0040, 0.0047, 0.0059, 0.0072), // session 12000
            doubleArrayOf(0.0023, 0.0027, 0.0033, 0.0041), // session 16000
            doubleArrayOf(0.0012, 0.0014, 0.0018, 0.0021), // session 22050
            doubleArrayOf(0.0010, 0.0012, 0.0015, 0.0018), // session 24000
            doubleArrayOf(0.0006, 0.0007, 0.0008, 0.0010), // session 32000
            doubleArrayOf(0.0003, 0.0004, 0.0005, 0.0006), // session 44100
            doubleArrayOf(0.0003, 0.0003, 0.0004, 0.0005), // session 48000
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0002), // session 88200
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0001), // session 96000
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0001), // session 176400
            doubleArrayOf(0.0000, 0.0000, 0.0000, 0.0000), // session 192000
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0001), // session 352800
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0001), // session 384000
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0001), // session 705600
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0001), // session 768000
        ),
        arrayOf( // file 352800 Hz
            doubleArrayOf(0.0089, 0.0106, 0.0132, 0.0162), // session 8000
            doubleArrayOf(0.0047, 0.0056, 0.0070, 0.0086), // session 11025
            doubleArrayOf(0.0040, 0.0047, 0.0059, 0.0072), // session 12000
            doubleArrayOf(0.0023, 0.0027, 0.0033, 0.0041), // session 16000
            doubleArrayOf(0.0012, 0.0014, 0.0018, 0.0022), // session 22050
            doubleArrayOf(0.0010, 0.0012, 0.0015, 0.0018), // session 24000
            doubleArrayOf(0.0006, 0.0007, 0.0009, 0.0010), // session 32000
            doubleArrayOf(0.0003, 0.0004, 0.0005, 0.0006), // session 44100
            doubleArrayOf(0.0003, 0.0003, 0.0004, 0.0005), // session 48000
            doubleArrayOf(0.0001, 0.0001, 0.0002, 0.0002), // session 88200
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0002), // session 96000
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0001), // session 176400
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0001), // session 192000
            doubleArrayOf(0.0000, 0.0000, 0.0000, 0.0000), // session 352800
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0001), // session 384000
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0001), // session 705600
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0001), // session 768000
        ),
        arrayOf( // file 384000 Hz
            doubleArrayOf(0.0089, 0.0106, 0.0133, 0.0162), // session 8000
            doubleArrayOf(0.0047, 0.0056, 0.0070, 0.0086), // session 11025
            doubleArrayOf(0.0040, 0.0047, 0.0059, 0.0072), // session 12000
            doubleArrayOf(0.0023, 0.0027, 0.0033, 0.0041), // session 16000
            doubleArrayOf(0.0012, 0.0014, 0.0018, 0.0022), // session 22050
            doubleArrayOf(0.0010, 0.0012, 0.0015, 0.0018), // session 24000
            doubleArrayOf(0.0006, 0.0007, 0.0009, 0.0011), // session 32000
            doubleArrayOf(0.0003, 0.0004, 0.0005, 0.0006), // session 44100
            doubleArrayOf(0.0003, 0.0003, 0.0004, 0.0005), // session 48000
            doubleArrayOf(0.0001, 0.0001, 0.0002, 0.0002), // session 88200
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0002), // session 96000
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0001), // session 176400
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0001), // session 192000
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0001), // session 352800
            doubleArrayOf(0.0000, 0.0000, 0.0000, 0.0000), // session 384000
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0001), // session 705600
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0001), // session 768000
        ),
        arrayOf( // file 705600 Hz
            doubleArrayOf(0.0090, 0.0106, 0.0133, 0.0163), // session 8000
            doubleArrayOf(0.0047, 0.0056, 0.0070, 0.0086), // session 11025
            doubleArrayOf(0.0040, 0.0047, 0.0059, 0.0072), // session 12000
            doubleArrayOf(0.0023, 0.0027, 0.0033, 0.0041), // session 16000
            doubleArrayOf(0.0012, 0.0014, 0.0018, 0.0022), // session 22050
            doubleArrayOf(0.0010, 0.0012, 0.0015, 0.0018), // session 24000
            doubleArrayOf(0.0006, 0.0007, 0.0009, 0.0011), // session 32000
            doubleArrayOf(0.0003, 0.0004, 0.0005, 0.0006), // session 44100
            doubleArrayOf(0.0003, 0.0003, 0.0004, 0.0005), // session 48000
            doubleArrayOf(0.0001, 0.0001, 0.0002, 0.0002), // session 88200
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0002), // session 96000
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0001), // session 176400
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0001), // session 192000
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0001), // session 352800
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0001), // session 384000
            doubleArrayOf(0.0000, 0.0000, 0.0000, 0.0000), // session 705600
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0001), // session 768000
        ),
        arrayOf( // file 768000 Hz
            doubleArrayOf(0.0090, 0.0106, 0.0133, 0.0163), // session 8000
            doubleArrayOf(0.0047, 0.0056, 0.0070, 0.0086), // session 11025
            doubleArrayOf(0.0040, 0.0047, 0.0059, 0.0072), // session 12000
            doubleArrayOf(0.0023, 0.0027, 0.0033, 0.0041), // session 16000
            doubleArrayOf(0.0012, 0.0014, 0.0018, 0.0022), // session 22050
            doubleArrayOf(0.0010, 0.0012, 0.0015, 0.0018), // session 24000
            doubleArrayOf(0.0006, 0.0007, 0.0009, 0.0011), // session 32000
            doubleArrayOf(0.0003, 0.0004, 0.0005, 0.0006), // session 44100
            doubleArrayOf(0.0003, 0.0003, 0.0004, 0.0005), // session 48000
            doubleArrayOf(0.0001, 0.0001, 0.0002, 0.0002), // session 88200
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0002), // session 96000
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0001), // session 176400
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0001), // session 192000
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0001), // session 352800
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0001), // session 384000
            doubleArrayOf(0.0001, 0.0001, 0.0001, 0.0001), // session 705600
            doubleArrayOf(0.0000, 0.0000, 0.0000, 0.0000), // session 768000
        ),
    )

    /**
     * `D` for a session that runs at [sessionRateHz] on a file scanned at [fileRateHz], keyed by the
     * pair: `|A_session − A_file| ≤ D·P_full` for a file band-limited to the lower Nyquist, BENCHED (see
     * [RATE_TRANSFER_L1_TABLE]), not proof. Fails loud, as [POST_FILTER_L1_SUPREMUM]'s indexing does: both rates must be
     * [FAMILY_RATES_HZ] members and [cornerHz] an admissible corner.
     */
    fun rateTransferL1(fileRateHz: Int, sessionRateHz: Int, cornerHz: Double): Double {
        val f = FAMILY_RATES_HZ.indexOf(fileRateHz)
        require(f >= 0) { "file rate $fileRateHz Hz is not a family rate" }
        val s = FAMILY_RATES_HZ.indexOf(sessionRateHz)
        require(s >= 0) { "session rate $sessionRateHz Hz is not a family rate" }
        val c = ADMISSIBLE_CORNERS_HZ.indexOfFirst { it == cornerHz }
        require(c >= 0) { "corner $cornerHz Hz is not admissible" }
        return RATE_TRANSFER_L1_TABLE[f][s][c]
    }

    /** `max` over the session rates of the same table, per file rate and corner, computed at class init (not a second literal). */
    private val RATE_TRANSFER_L1_WORST: Array<DoubleArray> = Array(FAMILY_RATES_HZ.size) { f ->
        DoubleArray(ADMISSIBLE_CORNERS_HZ.size) { c -> RATE_TRANSFER_L1_TABLE[f].maxOf { it[c] } }
    }

    /**
     * The worst case of [rateTransferL1] over every family session rate for a file at [fileRateHz]: what a bound uses while
     * the session's rate is not yet known (it is conservative, and costs level). Fails loud on a non-family rate or an
     * inadmissible corner.
     */
    fun rateTransferL1WorstCase(fileRateHz: Int, cornerHz: Double): Double {
        val f = FAMILY_RATES_HZ.indexOf(fileRateHz)
        require(f >= 0) { "file rate $fileRateHz Hz is not a family rate" }
        val c = ADMISSIBLE_CORNERS_HZ.indexOfFirst { it == cornerHz }
        require(c >= 0) { "corner $cornerHz Hz is not admissible" }
        return RATE_TRANSFER_L1_WORST[f][c]
    }

    /**
     * The divider's gate after a mid-track reset: each of the divider's two composite fronts (the source band-pass, then one all-pass branch) started
     * from rest at frame `n₀` lacks the history the scan's had, by `Σ_{k>n} h_X(k)·x(n₀ + n − k)` at its `n`-th frame, at most
     * `P_full·R_X(n)` with `R_X(n) = Σ_{k>n} |h_X(k)|`, the front's impulse-response ℓ1 tail. The divider is fed zeros until
     * BOTH `R_I(n)` and `R_Q(n)` are `≤ this` (the gate, computed at construction from the fronts' own impulse responses at
     * the session rate, `SubOctaveSynthesiser.gateFrames`: 726 ms at the 50 Hz corner, 230 at 63, 137 at 80, 101 at 100,
     * rate-free in milliseconds (the frame count scales with the session rate); the zero-crossing divider's gate on the source band alone was 723, 227, 134, 98), so from the
     * gate's end `|I − I_true| ≤ P_full·this` and `|Q − Q_true| ≤ P_full·this`, hence `A ≤ A_true + √2·P_full·this`
     * (`‖(ΔI, ΔQ)‖₂ ≤ √2·max`), and `σ·‖h‖₁·√2·P_full·this` is tier 2's margin term in `B` (`TemperedResolution`):
     * `T2 = σ·‖h‖₁·(P_A·(1 + ε_A) + D·P_full + √2·P_full·this)`, `D` = [rateTransferL1] (the file/session pair). One figure for every corner and rate, because the gate is DEFINED as the
     * first frame at which the tails fall to it; `SubOctaveSynthesiserTest` pins that the production gate's `R(gate) ≤ this <
     * R(gate − 1)` against an independent impulse walk at every family rate. A from-rest reset (a join) is the scan's own
     * trajectory and takes no gate.
     */
    const val DIVIDER_GATE_TAIL_L1: Double = 1.0e-3

    // ---- Tier 3 (`measure.py` PUNCH_*, `render.shaper_d`) ----

    /** `d_max`: the cap on the shaping depth `d(t)`, dB. A cap on the depth, never on the output. */
    const val D_MAX_DB: Double = 12.0

    /**
     * Tier 3's cost law:
     * the shaping's stated peak cost at the full slider, dB re the track's own dry peak; notch n costs
     * `this·n/NOTCHES` (0.3 dB at notch 1). `k` is solved per track so `k·P_shape` is exactly that cost in `B`
     * (`TemperedResolution.shapingGainFor`); the cost is paid as up to that much lower level through `H_t`.
     */
    const val SHAPING_COST_FULL_DB: Double = 3.0

    /** The punch band on the channel mean, 2nd-order Butterworth band-pass 40–120 Hz (`PUNCH_BAND_HZ`). */
    const val PUNCH_BAND_LOW_HZ: Double = 40.0
    const val PUNCH_BAND_HIGH_HZ: Double = 120.0
    const val PUNCH_BAND_ORDER: Int = 2

    /** The followers run on the band decimated to about this rate (`PUNCH_FS_TARGET`), by `round(fs / 4000)`. */
    const val PUNCH_FS_TARGET_HZ: Double = 4000.0

    /** The anti-alias low-pass before decimation: 4th-order Butterworth at 0.4 × the decimated rate (`shaper_d`). */
    const val PUNCH_ANTI_ALIAS_ORDER: Int = 4
    const val PUNCH_ANTI_ALIAS_RATIO: Double = 0.4

    /** The fast and slow envelope followers' attack and release times, seconds (`PUNCH_ATT_*`, `PUNCH_REL_*`). */
    const val PUNCH_ATTACK_FAST_S: Double = 0.001
    const val PUNCH_RELEASE_FAST_S: Double = 0.020
    const val PUNCH_ATTACK_SLOW_S: Double = 0.020
    const val PUNCH_RELEASE_SLOW_S: Double = 0.150

    /** The slow follower's floor in the ratio (`PUNCH_E_SLOW_FLOOR`) and the fast one's (the bench's 1e-9). */
    const val PUNCH_SLOW_FLOOR: Double = 1.0e-4
    const val PUNCH_FAST_FLOOR: Double = 1.0e-9

    /** The level gate: `d` is 0 while the fast envelope sits at or below this, dBFS (`PUNCH_GATE_DBFS`). */
    const val PUNCH_GATE_DBFS: Double = -30.0

    /** The 2 ms one-pole smoother on `d` at the decimated rate (`shaper_d`, desk bench 5b). */
    const val PUNCH_SMOOTHER_S: Double = 0.002

    /**
     * `‖h‖₁` of the follower's band-pass + anti-alias chain, its supremum over the family rates 8 k … 768 kHz
     * (1.639816 at 8 kHz; 1.639687 at 48 kHz and above, the chain all but rate-free), with a 0.1 % allowance for the
     * band residue's convolution into the slow envelope (under 0.05 %, `PunchFollower`'s KDoc) and rounded up at the
     * fourth decimal. Pinned against the impulse walk by `PunchFollowerTest`. The envelopes are convex combinations
     * of `|v|`, so on a full-scale input (`|x| ≤ 1`) neither ever exceeds this: it is the largest memory gap a
     * mid-track reset can open, the ceiling the settle window is derived from.
     */
    const val PUNCH_CHAIN_L1_SUPREMUM: Double = 1.6415

    /**
     * Tier 3's settle window after a mid-track reset: `d` is held at 0 while the follower runs from rest until the band-pass chain's missing
     * history has decayed by [SHAPING_SETTLE_BAND_DECAY_DB] and the slow envelope's memory gap, from its ceiling
     * [PUNCH_CHAIN_L1_SUPREMUM], has fallen at the slow release ([PUNCH_RELEASE_SLOW_S]) below
     * [SHAPING_SETTLE_GAP_RE_FLOOR] of the slow floor ([PUNCH_SLOW_FLOOR]); then tier 3 fades in. The derivation
     * is `PunchFollower.settleFrames`'. A function of time since the reset only, so not a limiter.
     */
    const val SHAPING_SETTLE_BAND_DECAY_DB: Double = 60.0
    const val SHAPING_SETTLE_GAP_RE_FLOOR: Double = 0.01

    /**
     * `Δd`: the residual disagreement in `d` between the stage's follower after its settle window and the scan's, dB:
     * `20·log10(1 + SHAPING_SETTLE_GAP_RE_FLOOR)` = 0.0864 dB, since `d` reads the slow envelope through
     * `max(e_slow, PUNCH_SLOW_FLOOR)` and a gap of at most 1 % of that floor moves the denominator by at most 1 %
     * whatever the envelope (the fast envelope's gap has long closed at its 20 ms release). The stage after a
     * mid-track reset may therefore shape up to `k·Δd·|LP1(x)|` beyond the scan's `k·d·LP1(x)`, which enters `B` as
     * `k·Δd·P_low` (`TemperedResolution`).
     *
     * **Premise: one decimation grid**. The derivation compares two followers on ONE
     * input, which includes one sampling of it: the scan's follower updates at the track's frames `≡ 0 (mod dec)`,
     * and a follower reset mid-track at an unaligned phase samples `|v|` a fraction of a decimated period away from
     * the scan's samples, where no contraction argument closes the difference (measured 0.4–0.6 dB). The
     * stage therefore aligns its follower's phase to the track's absolute frame at every reset
     * (`PunchFollower.reset(trackFrame)`), and the figure here holds under that premise; `PunchFollowerTest` and
     * `TemperedStageTiersTest` measure the residual at every offset against it. The premise holds at the session
     * rate and in a resampled session of the same rate family (the decimated period `dec/fs` is the same 250 or
     * 249.4 µs); across families (a 44.1 kHz track to a 48 kHz session or back) no phase aligns the grids, and the
     * residual there is REPORTED, not covered by this figure.
     */
    val SHAPING_SETTLE_RESIDUAL_D_DB: Double = 20.0 * Math.log10(1.0 + SHAPING_SETTLE_GAP_RE_FLOOR)

    /**
     * The follower's drift across rate families, dB (measured through the production stage): in a session resampled across the 44.1 and 48 kHz ladders the stage's follower cannot
     * share the scan's decimation grid, and its `d` reads up to this far from the scan's. It is the figure behind the USB lane's
     * clip margin (`TemperedResolution.crossFamilyCeilingMarginDb`).
     */
    const val CROSS_FAMILY_FOLLOWER_DRIFT_DB: Double = 0.9

    /** Whether [rateHz] is on the 44.1 kHz ladder (a multiple of 11 025 Hz); every other family rate (8, 12, 16, 24, 32, 48 kHz and up) is on the 48 kHz ladder. */
    fun isRate441Ladder(rateHz: Int): Boolean = rateHz % 11025 == 0
}
