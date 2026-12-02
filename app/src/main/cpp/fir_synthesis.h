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

#pragma once

/**
 * FIR synthesis path.
 *
 * Pure-function synthesis utilities that produce a minimum-phase FIR impulse
 * response from a graphic-EQ band table. These functions own no state and
 * carry no class membership. They are standalone C++
 * utilities, wired into EqProcessor::configure() via mode-aware
 * nativeConfigure; a JVM-side reference artifact verifies the C++ path.
 *
 * Algorithm overview (FIR by frequency-sampling, matching EqualizerAPO):
 *   1. Interpolate band gains linearly in dB on a log-frequency axis.
 *      Outside the table's outermost frequency bounds the response is flat
 *      at the boundary band's gain (NOT flat at 0 dB).
 *      Source: EqualizerAPO Configuration Reference — "The gain values are
 *      interpolated linearly in the logarithmic frequency spectrum."
 *   2. Sample the interpolated curve onto a uniform linear-frequency grid
 *      (FFT bins, bin spacing = sample_rate / tap_count).
 *   3. Apply a numerical magnitude floor of 1e-6 (= −120 dBFS) before any
 *      log() call. Standard practice in REW/rePhase; guards log(0) at deep
 *      notches. Not a perceptual clamp.
 *   4. Inverse FFT to a real impulse response.
 *   5. Apply a Blackman window to the chosen tap length.
 *   6. Convert to minimum-phase via the real-cepstrum / Hilbert method
 *      (Oppenheim & Schafer, Discrete-Time Signal Processing, §13.5):
 *
 *        X[k]   = FFT(h_linear[n])
 *        c[n]   = IFFT(log(max(|X[k]|, 1e-6)))    // real cepstrum
 *        w[n]   = causal lifter:  1 at n=0,
 *                                 2 for 0 < n < N/2,
 *                                 0 for n >= N/2,   (N = tap_count, power-of-2)
 *                                 1 at n = N/2
 *        H_min[k] = exp(FFT(w[n] * c[n]))
 *        h_min[n] = IFFT(H_min[k])   (take real part; imaginary is numerical noise)
 *
 * Float64: the synthesis is computed in double, on resampler_fft::RealFft and resampler_trig (no
 * platform libm), and gives double taps. The EQ's graphic path feeds them to the double convolver face unchanged.
 *
 * Min-phase rationale:
 *   Headphones are themselves minimum-phase systems across most of their
 *   passband (Møller et al., J. Audio Eng. Soc. 43(5), 1995). Correcting
 *   a min-phase target with a min-phase inverse preserves causal coherence.
 *   Pre-ring under linear-phase is the louder perceptual defect on transients
 *   (Lipshitz/Pocock/Vanderkooy, J. Audio Eng. Soc. 30(9), 1982). REW,
 *   rePhase, Hangloose Convolver, and HeSuVi all ship min-phase as the
 *   headphone-EQ default.
 *
 * Runtime convolution:
 *   The synthesized IR is fed into a dedicated ConvolverState instance
 *   (partitioned overlap-save, convolver.h) instantiated
 *   inside the EQ stage's native engine. That Convolver instance is NOT
 *   shared with the DspStage.CONVOLVER stage's user-loaded room/HRTF IR.
 *
 * Tap-count table (bin resolution held constant across rates):
 *   44.1 / 48 kHz    → 4096 taps  (~11.7 Hz / bin @ 48 k)
 *   88.2 / 96 kHz    → 8192 taps
 *   176.4 / 192 kHz  → 16384 taps
 *   352.8 / 384 kHz  → 32768 taps
 *   705.6 / 768 kHz  → 65536 taps  (= kMaxFirTapCount == kConvolverMaxIrTaps; DSD-multiple deviation: ~10.8 Hz/bin)
 */

#include <cstddef>

/** Maximum tap count compute_fir_tap_count can return (top tier,
 *  705.6/768 kHz). Must equal kConvolverMaxIrTaps from convolver.h — enforced
 *  by static_assert in fir_synthesis.cpp. Raise both together. */
static constexpr int kMaxFirTapCount = 65536;

/** Maximum band count accepted by synthesize_graphic_fir. */
static constexpr int FIR_SYNTH_MAX_BANDS = 64;

/**
 * Band descriptor mirroring the fields of Kotlin's BiquadBand that the
 * FIR synthesis path consumes. For graphic mode, q is unused (this path
 * has no Q=4.32 cascade artifact). enabled controls
 * whether this band is included in interpolation. Disabled bands are
 * skipped as if absent from the table.
 */
struct BiquadBandRaw {
    float frequency;  /**< Center frequency in Hz. */
    float gain_db;    /**< Gain in dB. Negative values are cuts. */
    float q;          /**< Unused for FIR graphic synthesis; retained for struct symmetry. */
    bool  enabled;    /**< If false the band is excluded from synthesis. */
};

/**
 * Return the FIR tap count for the given sample rate per the
 * five-tier table. Thresholds at 60 kHz / 120 kHz / 240 kHz / 480 kHz map
 * the ten canonical rates to one of five tap counts: 4096 / 8192 / 16384 /
 * 32768 / kMaxFirTapCount. The final tier (> 480 kHz) returns kMaxFirTapCount
 * (== kConvolverMaxIrTaps). Rates <= 0 are handled by the first guard and return 4096.
 *
 * @param sample_rate_hz  Sample rate in Hz (positive, non-zero).
 * @return                Tap count (always a power of 2).
 */
size_t compute_fir_tap_count(int sample_rate_hz);

/**
 * Pre-synthesis flatness predicate.
 *
 * Returns true iff every enabled band's gain_db is within float epsilon of
 * zero. Inspects band gains before synthesis — the gain-only graphic FIR gate
 * (enabled cut bands are not considered here). The synthesized FIR itself would never be numerically bit-flat
 * (windowing and min-phase conversion introduce floating-point noise); this
 * pre-synthesis check is the chain-membership gate used by DspChainManager.
 *
 * @param bands       Band table. May be null if band_count == 0.
 * @param band_count  Number of entries in bands[].
 * @return            true if all enabled bands have gain_db ≈ 0.
 */
bool is_band_table_flat(const BiquadBandRaw* bands, size_t band_count);

/**
 * Peak magnitude of the synthesized FIR.
 *
 * Computes max|H(ω)| in dB across the FFT frequency grid of the supplied
 * impulse response. Measurement is taken on the final deployed IR (after
 * min-phase conversion) so auto-attenuation sees the actual peak the
 * convolver will render, including any magnitude deviations introduced by
 * windowing and the min-phase transform near bin edges.
 *
 * Used by the EQ stage's auto-attenuation path to guard against
 * clipping when the FIR peak exceeds the max band gain (constructive
 * inter-bin interference under steep magnitude transitions can push the
 * actual peak above the band-table maximum).
 *
 * @param taps       IR taps (tap_count real samples, float64).
 * @param tap_count  Length of taps[]. Must be a power of 2 in resampler_fft::RealFft's range (>= 1024; every
 *                   compute_fir_tap_count tier, 4096 .. kMaxFirTapCount, qualifies).
 * @return           Peak magnitude in dB (20 * log10(max|H|)), measured and returned in double.
 *                   Returns 0.0 if tap_count is invalid.
 */
double compute_fir_peak_db(const double* taps, size_t tap_count);

/**
 * Peak gain of a room kernel: the maximum over channels of 20 * log10(max|H(f)|), in double.
 *
 * Each channel is zero-padded to max(1024, nextpow2(8 * frames)) and transformed with the same RealFft and magnitude rule as
 * compute_fir_peak_db; the 8x grid reads between-bin peaks to within 0.06 dB. A kernel of 65,536 frames pads to 2^19; the room's top, 131,072 frames (kConvolverMaxRoomTaps), pads to 2^20 = kMaxSize, the most it admits.
 * An all-zero kernel reads -infinity. compute_fir_peak_db is a separate function and is not changed by this one.
 * The peak's frequency is the lowest bin, over both channels, whose magnitude is within a relative 1e-9 of the maximum (a flat response
 * reads 0), as a fraction k/n of the sample rate: DC is 0, Nyquist exactly 0.5. It takes no rate. An all-zero kernel has no frequency: NaN.
 *
 * @param taps      Interleaved taps (frames * channels samples).
 * @param frames    Taps per channel, >= 1; the padded size must fit resampler_fft::kMaxSize.
 * @param channels  1 or 2.
 * @param out_db        Receives the peak gain in dB (possibly -infinity). Written only on success.
 * @param out_fraction  Receives the peak's frequency as a fraction of the sample rate (NaN for an all-zero kernel). Written only on success.
 * @return              true on success; false on invalid arguments, a non-finite tap or an allocation failure (outputs untouched).
 */
bool compute_kernel_peak_gain_db(const float* taps, size_t frames, int channels, double* out_db, double* out_fraction);
bool compute_kernel_peak_gain_db(const double* taps, size_t frames, int channels, double* out_db, double* out_fraction);
/** The dB alone, as the same measurement. */
bool compute_kernel_peak_gain_db(const float* taps, size_t frames, int channels, double* out_db);
bool compute_kernel_peak_gain_db(const double* taps, size_t frames, int channels, double* out_db);

/**
 * Synthesize a minimum-phase graphic-EQ FIR from a band table.
 *
 * Pure function; owns no state. Thread-safe: concurrent calls on separate
 * band tables are independent.
 *
 * Synthesis contract on edge inputs:
 *   - Zero enabled bands (band_count == 0 or all disabled):
 *       Returns an identity impulse: out_taps[0] = 1.0, all others 0.0.
 *   - Single enabled band:
 *       That band's gain extends flat to ±∞ Hz inside the table range; the
 *       normal flat-boundary extension applies outside the single entry.
 *   - Bands with nominal frequency below 20 Hz or above 20 kHz:
 *       Included in the interpolation domain. The 20–20000 Hz canonical
 *       range applies to the manual-edit envelope, not to synthesis.
 *       Flat-extension applies only outside the table's actual outermost
 *       frequencies (below the lowest enabled band, above the highest).
 *
 * @param bands          Band table (may be null if band_count == 0).
 * @param band_count     Number of entries in bands[]. Clamped to
 *                       FIR_SYNTH_MAX_BANDS; excess bands are ignored.
 * @param sample_rate_hz Sample rate in Hz (positive, non-zero).
 * @param out_taps       Output buffer for the synthesized IR taps (float64).
 *                       Caller must pre-allocate ≥ compute_fir_tap_count(
 *                       sample_rate_hz) doubles.
 * @param out_tap_count  Receives the actual number of taps written.
 *                       Always equals compute_fir_tap_count(sample_rate_hz)
 *                       on success.
 */
void synthesize_graphic_fir(
    const BiquadBandRaw* bands, size_t band_count,
    int sample_rate_hz,
    double* out_taps, size_t* out_tap_count);
